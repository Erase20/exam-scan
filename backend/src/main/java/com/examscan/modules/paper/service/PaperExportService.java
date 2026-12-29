package com.examscan.modules.paper.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.examscan.common.PaperAnswerUtil;
import com.examscan.common.QuestionTypeRegistry;
import com.examscan.modules.answer.entity.AnswerSheet;
import com.examscan.modules.answer.mapper.AnswerSheetMapper;
import com.examscan.modules.answer.service.AnswerSheetService;
import com.examscan.modules.paper.entity.Paper;
import com.examscan.modules.paper.entity.PaperItem;
import com.examscan.modules.paper.mapper.PaperItemMapper;
import com.examscan.modules.paper.mapper.PaperMapper;
import com.examscan.modules.question.entity.Question;
import com.examscan.modules.question.mapper.QuestionMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.util.Units;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.*;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTPageMar;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTSectPr;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

/**
 * 试卷 / 答案导出为 Word
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PaperExportService {

    private final PaperMapper paperMapper;
    private final PaperItemMapper itemMapper;
    private final QuestionMapper questionMapper;
    private final AnswerSheetService answerSheetService;
    private final AnswerSheetMapper answerSheetMapper;
    private final QuestionTypeRegistry typeRegistry;
    private final ObjectMapper json = new ObjectMapper();

    /** inline 模式下会把答案填入题干空位的题型（填空逐空填；选择/判断填入括号空位） */
    private static final Set<String> INLINE_FILL_TYPES = Set.of("FILL", "CHOICE", "JUDGE");

    /**
     * 在试卷 Word 末尾追加答题卡：每页答题卡渲染为一张 300dpi 整页图片插入（分页隔开）。
     * 已有答题卡复用最新一张；没有则按当前试卷即时生成。
     */
    private void appendAnswerSheets(XWPFDocument doc, Long paperId) {
        try {
            List<AnswerSheet> exist = answerSheetMapper.selectList(new LambdaQueryWrapper<AnswerSheet>()
                    .eq(AnswerSheet::getPaperId, paperId)
                    .orderByDesc(AnswerSheet::getId)
                    .last("LIMIT 1"));
            AnswerSheet sheet = exist.isEmpty() ? answerSheetService.generate(paperId, null) : exist.get(0);
            int pageCount = sheet.getPageCount() == null ? 1 : Math.max(1, sheet.getPageCount());
            // 页面可用区域（与正文页边距一致）：宽约 482pt、高约 697pt；
            // 答题卡宽高比 2480/3508≈0.707，取宽 480pt 高约 679pt，正好独占一页
            int imgW = 480;
            int imgH = (int) Math.round(imgW * 3508.0 / 2480.0);
            int inserted = 0;
            for (int i = 0; i < pageCount; i++) {
                BufferedImage pageImg = answerSheetService.renderPage(sheet, i, 1);
                if (pageImg == null) {
                    continue;
                }
                ByteArrayOutputStream pb = new ByteArrayOutputStream();
                ImageIO.write(pageImg, "png", pb);
                XWPFParagraph p = doc.createParagraph();
                p.setAlignment(ParagraphAlignment.CENTER);
                p.setSpacingBefore(0);
                p.setSpacingAfter(0);
                XWPFRun r = p.createRun();
                r.addBreak(BreakType.PAGE);   // 每张答题卡独占一页
                try (InputStream in = new ByteArrayInputStream(pb.toByteArray())) {
                    r.addPicture(in, Document.PICTURE_TYPE_PNG, "answer-sheet-" + (i + 1) + ".png",
                            Units.toEMU(imgW), Units.toEMU(imgH));
                }
                inserted++;
            }
            log.info("试卷 {} 导出追加答题卡 {} 页（sheetId={}）", paperId, inserted, sheet.getId());
        } catch (Exception e) {
            log.warn("导出答题卡失败: {}", e.getMessage());
            XWPFParagraph p = doc.createParagraph();
            p.setAlignment(ParagraphAlignment.CENTER);
            XWPFRun r = p.createRun();
            r.setBold(true);
            r.setText("（答题卡追加失败：" + e.getMessage() + "，请到「答题卡管理」单独生成）");
        }
    }

    /** 与 WebConfig 的 /files/** 映射一致，用于把题图 Web 路径还原成磁盘文件 */
    @Value("${exam-scan.storage.root:./data/storage}")
    private String storageRoot;

    /**
     * 导出试卷 Word
     *
     * @param withAnswer 是否附带参考答案与解析（答案集中排在试卷末页）
     */
    public byte[] exportDocx(Long paperId, boolean withAnswer) {
        return exportDocx(paperId, withAnswer ? "separate" : "none");
    }

    /**
     * 导出试卷 Word。
     *
     * @param answerMode 答案呈现方式：
     *                   none     —— 不含答案；
     *                   inline   —— 答案填在相应位置（填空题逐空填入题干空位，选择/判断填入括号，无空位题型题后标【答案】）；
     *                   separate —— 答案与解析集中排在试卷末页（旧行为）；
     *                   sheet    —— 试卷正文（不含答案）末尾追加答题卡整页（每页一张 300dpi 图片，打印清晰）。
     */
    public byte[] exportDocx(Long paperId, String answerMode) {
        String mode = answerMode == null ? "none" : answerMode;
        boolean inline = "inline".equals(mode);
        boolean separate = "separate".equals(mode);
        boolean withSheet = "sheet".equals(mode);
        Paper paper = paperMapper.selectById(paperId);
        if (paper == null) {
            throw new IllegalArgumentException("试卷不存在");
        }
        // 与详情页保持一致：先按大题再按卷内顺序，保证同题型题目连续
        List<PaperItem> items = itemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                .eq(PaperItem::getPaperId, paperId)
                .orderByAsc(PaperItem::getSectionNo)
                .orderByAsc(PaperItem::getSortNo));

        try (XWPFDocument doc = new XWPFDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            // 页边距（A4 纵向）
            CTSectPr sectPr = doc.getDocument().getBody().isSetSectPr()
                    ? doc.getDocument().getBody().getSectPr()
                    : doc.getDocument().getBody().addNewSectPr();
            CTPageMar mar = sectPr.isSetPgMar() ? sectPr.getPgMar() : sectPr.addNewPgMar();
            mar.setLeft(BigInteger.valueOf(1134));
            mar.setRight(BigInteger.valueOf(1134));
            mar.setTop(BigInteger.valueOf(1440));
            mar.setBottom(BigInteger.valueOf(1440));

            // 标题
            XWPFParagraph title = doc.createParagraph();
            title.setAlignment(ParagraphAlignment.CENTER);
            XWPFRun tr = title.createRun();
            tr.setText(paper.getTitle());
            tr.setBold(true);
            tr.setFontSize(18);
            tr.setFontFamily("宋体");

            // 副标题
            XWPFParagraph sub = doc.createParagraph();
            sub.setAlignment(ParagraphAlignment.CENTER);
            XWPFRun sr = sub.createRun();
            StringBuilder sb = new StringBuilder();
            if (paper.getSubject() != null) {
                sb.append(paper.getSubject()).append("　");
            }
            sb.append("（满分：").append(fmt(paper.getTotalScore()))
                    .append("分　考试时间：").append(paper.getDuration()).append("分钟）");
            sr.setText(sb.toString());
            sr.setFontSize(10.5);
            sr.setFontFamily("宋体");

            XWPFParagraph info = doc.createParagraph();
            info.setAlignment(ParagraphAlignment.CENTER);
            XWPFRun ir = info.createRun();
            ir.setText("班级：____________　姓名：____________　学号：____________　得分：________");
            ir.setFontSize(10.5);
            ir.setFontFamily("宋体");

            // 按大题分组
            Map<Integer, List<PaperItem>> sections = new LinkedHashMap<>();
            Map<Long, Question> qMap = new HashMap<>();
            List<Long> qids = items.stream().map(PaperItem::getQuestionId).distinct().toList();
            if (!qids.isEmpty()) {
                for (Question q : questionMapper.selectBatchIds(qids)) {
                    qMap.put(q.getId(), q);
                }
            }
            for (PaperItem it : items) {
                sections.computeIfAbsent(it.getSectionNo(), k -> new ArrayList<>()).add(it);
            }

            String[] cnNums = {"一", "二", "三", "四", "五", "六", "七", "八", "九", "十"};
            int secIdx = 0;
            for (Map.Entry<Integer, List<PaperItem>> e : sections.entrySet()) {
                List<PaperItem> list = e.getValue();
                BigDecimal subtotal = list.stream().map(PaperItem::getScore)
                        .reduce(BigDecimal.ZERO, BigDecimal::add);
                String secName = list.get(0).getSectionName();
                String head = (secIdx < cnNums.length ? cnNums[secIdx] : String.valueOf(secIdx + 1))
                        + "、" + secName + "（共" + list.size() + "小题，"
                        + fmt(subtotal) + "分）";
                secIdx++;

                XWPFParagraph hp = doc.createParagraph();
                hp.setSpacingBefore(200);
                XWPFRun hr = hp.createRun();
                hr.setText(head);
                hr.setBold(true);
                hr.setFontSize(12);
                hr.setFontFamily("宋体");

                int no = 1;
                for (PaperItem it : list) {
                    Question q = qMap.get(it.getQuestionId());
                    if (q == null) {
                        continue;
                    }

                    // inline 模式：把答案按空位填进题干（填空/选择/判断），其余题型保持原题干
                    String stem = safe(q.getStem()).trim();
                    List<String> answers = inline ? PaperAnswerUtil.splitAnswers(q.getAnswer()) : List.of();
                    List<String> leftover = List.of();
                    if (inline && !answers.isEmpty() && INLINE_FILL_TYPES.contains(q.getQType())) {
                        PaperAnswerUtil.FillResult fr = PaperAnswerUtil.fillBlanks(stem, answers);
                        stem = fr.filled();
                        leftover = fr.leftover();
                    }

                    XWPFParagraph p = doc.createParagraph();
                    p.setSpacingBefore(80);
                    XWPFRun r = p.createRun();
                    r.setFontSize(11);
                    r.setFontFamily("宋体");
                    r.setText(no + "．" + stem);

                    // 题库中标记为图片的区域，随题干一起插入试卷
                    appendImages(doc, q);

                    // 选项（随机排序时按映射重排，字母重新编为 A/B/C/D）
                    List<Map<String, String>> opts = orderedOptions(q, it);
                    if (!opts.isEmpty()) {
                        XWPFParagraph op = doc.createParagraph();
                        op.setIndentationLeft(240);
                        XWPFRun or = op.createRun();
                        or.setFontSize(11);
                        or.setFontFamily("宋体");
                        StringBuilder os = new StringBuilder();
                        for (Map<String, String> o : opts) {
                            os.append(o.get("key")).append("．").append(o.get("content"));
                            if (!o.equals(opts.get(opts.size() - 1))) {
                                os.append("　　");
                            }
                        }
                        or.setText(os.toString());
                    }

                    // inline 模式：空位没放下的答案与解析，紧跟本题显示
                    if (inline) {
                        String ansText = null;
                        if (!answers.isEmpty()) {
                            if (INLINE_FILL_TYPES.contains(q.getQType())) {
                                ansText = leftover.isEmpty() ? null : String.join("；", leftover);
                            } else {
                                ansText = remappedAnswer(q, it);
                            }
                        }
                        String analysis = safe(q.getAnalysis());
                        StringBuilder extra = new StringBuilder();
                        if (ansText != null && !ansText.isBlank()) {
                            extra.append("【答案】").append(ansText);
                        }
                        if (!analysis.isBlank()) {
                            if (extra.length() > 0) {
                                extra.append("　");
                            }
                            extra.append("【解析】").append(analysis);
                        }
                        if (extra.length() > 0) {
                            XWPFParagraph ep = doc.createParagraph();
                            ep.setIndentationLeft(240);
                            XWPFRun er = ep.createRun();
                            er.setFontSize(10);
                            er.setFontFamily("宋体");
                            er.setColor("C00000");
                            er.setText(extra.toString());
                        }
                    }
                    no++;
                }
            }

            // 参考答案（separate 模式：集中排在试卷末页）
            if (separate) {
                doc.createParagraph().createRun().addBreak(BreakType.PAGE);
                XWPFParagraph ap = doc.createParagraph();
                XWPFRun ar = ap.createRun();
                ar.setText("参考答案与解析");
                ar.setBold(true);
                ar.setFontSize(14);
                ar.setFontFamily("宋体");

                int no = 1;
                for (Map.Entry<Integer, List<PaperItem>> e : sections.entrySet()) {
                    for (PaperItem it : e.getValue()) {
                        Question q = qMap.get(it.getQuestionId());
                        if (q == null) {
                            continue;
                        }
                        XWPFParagraph p = doc.createParagraph();
                        XWPFRun r = p.createRun();
                        r.setFontSize(10.5);
                        r.setFontFamily("宋体");
                        r.setBold(true);
                        r.setText(no + "．" + remappedAnswer(q, it));
                        if (q.getAnalysis() != null && !q.getAnalysis().isBlank()) {
                            r.setBold(false);
                            r.setText("　【解析】" + q.getAnalysis());
                        }
                        no++;
                    }
                }
            }

            // 试卷末尾追加答题卡整页（word+答题卡 模式）
            if (withSheet) {
                appendAnswerSheets(doc, paperId);
            }

            doc.write(out);
            return out.toByteArray();
        } catch (Exception e) {
            log.error("导出试卷失败", e);
            throw new IllegalStateException("导出失败: " + e.getMessage());
        }
    }

    /** 一道错题的定位信息（卷内题号 + 题库题目ID + 选项重排所需的 paperItem） */
    public record WrongItem(String paperTitle, String qno, String sectionName,
                            Long questionId, Long paperItemId) {
    }

    /** 一名考生的错题分组（用于按考生分组导出错题重测卷） */
    public record WrongGroup(String studentNo, String name, String className, List<WrongItem> items) {
    }

    /**
     * 按考生分组导出错题重测卷（Word）：每名考生单独起页，含姓名/考号/班级与错题题干、
     * 选项、配图，不含答案，供教师打印后对考生重新测试。
     */
    public byte[] exportWrongDocx(List<WrongGroup> groups) {
        try (XWPFDocument doc = new XWPFDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            CTSectPr sectPr = doc.getDocument().getBody().isSetSectPr()
                    ? doc.getDocument().getBody().getSectPr()
                    : doc.getDocument().getBody().addNewSectPr();
            CTPageMar mar = sectPr.isSetPgMar() ? sectPr.getPgMar() : sectPr.addNewPgMar();
            mar.setLeft(BigInteger.valueOf(1134));
            mar.setRight(BigInteger.valueOf(1134));
            mar.setTop(BigInteger.valueOf(1440));
            mar.setBottom(BigInteger.valueOf(1440));

            // 缓存题目与 paperItem，避免同卷多人重复查询
            Map<Long, Question> qMap = new HashMap<>();
            Map<Long, PaperItem> itemMap = new HashMap<>();
            boolean first = true;
            for (WrongGroup g : groups) {
                if (g == null || g.items() == null || g.items().isEmpty()) {
                    continue;
                }
                if (!first) {
                    doc.createParagraph().createRun().addBreak(BreakType.PAGE);
                }
                first = false;

                XWPFParagraph title = doc.createParagraph();
                title.setAlignment(ParagraphAlignment.CENTER);
                XWPFRun tr = title.createRun();
                tr.setText("错题重测卷");
                tr.setBold(true);
                tr.setFontSize(16);
                tr.setFontFamily("宋体");

                XWPFParagraph info = doc.createParagraph();
                info.setAlignment(ParagraphAlignment.CENTER);
                XWPFRun ir = info.createRun();
                ir.setText("考号：" + safe(g.studentNo()) + "　姓名：" + safe(g.name())
                        + "　班级：" + safe(g.className()) + "　得分：________");
                ir.setFontSize(10.5);
                ir.setFontFamily("宋体");

                int no = 1;
                for (WrongItem wi : g.items()) {
                    if (wi == null || wi.questionId() == null) {
                        continue;
                    }
                    Question q = qMap.computeIfAbsent(wi.questionId(), questionMapper::selectById);
                    if (q == null) {
                        continue;
                    }
                    PaperItem it = wi.paperItemId() == null ? null
                            : itemMap.computeIfAbsent(wi.paperItemId(), itemMapper::selectById);

                    XWPFParagraph p = doc.createParagraph();
                    p.setSpacingBefore(100);
                    XWPFRun r = p.createRun();
                    r.setFontSize(11);
                    r.setFontFamily("宋体");
                    String label = (wi.paperTitle() == null || wi.paperTitle().isBlank() ? "" : "【" + wi.paperTitle() + "】")
                            + (wi.sectionName() == null || wi.sectionName().isBlank() ? "" : wi.sectionName() + " ")
                            + "第" + safe(wi.qno()) + "题";
                    r.setText(no + "．(" + label + ") " + safe(q.getStem()).trim());
                    no++;

                    appendImages(doc, q);
                    List<Map<String, String>> opts = orderedOptions(q, it);
                    if (!opts.isEmpty()) {
                        XWPFParagraph op = doc.createParagraph();
                        op.setIndentationLeft(240);
                        XWPFRun or = op.createRun();
                        or.setFontSize(11);
                        or.setFontFamily("宋体");
                        StringBuilder os = new StringBuilder();
                        for (Map<String, String> o : opts) {
                            os.append(o.get("key")).append("．").append(o.get("content"));
                            if (!o.equals(opts.get(opts.size() - 1))) {
                                os.append("　　");
                            }
                        }
                        or.setText(os.toString());
                    }
                    // 留作答空间（不含答案）
                    XWPFParagraph ans = doc.createParagraph();
                    ans.setIndentationLeft(240);
                    XWPFRun ar = ans.createRun();
                    ar.setFontSize(10.5);
                    ar.setFontFamily("宋体");
                    ar.setText("答：________________________________________________");
                }
            }
            doc.write(out);
            return out.toByteArray();
        } catch (Exception e) {
            log.error("导出错题重测卷失败", e);
            throw new IllegalStateException("导出失败: " + e.getMessage());
        }
    }

    /** 题目配图插入 Word：一图一段、居中、等比缩放到不超过 420px 宽 */
    private void appendImages(XWPFDocument doc, Question q) {
        for (Path p : resolveImagePaths(q.getImagePath())) {
            try {
                BufferedImage bi = ImageIO.read(p.toFile());
                if (bi == null || bi.getWidth() <= 0 || bi.getHeight() <= 0) {
                    continue;
                }
                double scale = Math.min(1.0, 420.0 / bi.getWidth());
                int w = Math.max(1, (int) Math.round(bi.getWidth() * scale));
                int h = Math.max(1, (int) Math.round(bi.getHeight() * scale));
                // 96dpi 下 1 像素 = 9525 EMU
                int emuW = w * 9525;
                int emuH = h * 9525;
                XWPFParagraph ip = doc.createParagraph();
                ip.setAlignment(ParagraphAlignment.CENTER);
                try (InputStream in = Files.newInputStream(p)) {
                    ip.createRun().addPicture(in, pictureType(p.getFileName().toString()),
                            p.getFileName().toString(), emuW, emuH);
                }
            } catch (Exception e) {
                log.warn("题图插入失败，跳过 {}: {}", p, e.getMessage());
            }
        }
    }

    /** imagePath（逗号分隔的 /files/... 或绝对路径）还原为真实存在的磁盘文件 */
    private List<Path> resolveImagePaths(String imagePath) {
        List<Path> out = new ArrayList<>();
        if (imagePath == null || imagePath.isBlank()) {
            return out;
        }
        Path root = Paths.get(storageRoot).toAbsolutePath().normalize();
        for (String s : imagePath.split(",")) {
            String t = s.trim();
            if (t.isEmpty()) {
                continue;
            }
            Path p;
            if (t.startsWith("/files/")) {
                p = root.resolve(t.substring("/files/".length()).replace('\\', '/')).normalize();
                if (!p.startsWith(root)) {
                    log.warn("题图路径越界，跳过: {}", t);
                    continue;
                }
            } else {
                p = Paths.get(t).toAbsolutePath().normalize();
            }
            if (Files.isRegularFile(p)) {
                out.add(p);
            } else {
                log.warn("题图文件不存在，跳过: {}", p);
            }
        }
        return out;
    }

    private static int pictureType(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) {
            return XWPFDocument.PICTURE_TYPE_JPEG;
        }
        if (n.endsWith(".gif")) {
            return XWPFDocument.PICTURE_TYPE_GIF;
        }
        if (n.endsWith(".bmp")) {
            return XWPFDocument.PICTURE_TYPE_BMP;
        }
        return XWPFDocument.PICTURE_TYPE_PNG;
    }

    private List<Map<String, String>> parseOptions(String s) {
        if (s == null || s.isBlank()) {
            return List.of();
        }
        try {
            return json.readValue(s, new TypeReference<List<Map<String, String>>>() {
            });
        } catch (Exception e) {
            return List.of();
        }
    }

    /** 选项按重排映射输出：新位置 i 取原选项 order[i]，字母重编为 A/B/C/D；未重排时原样返回 */
    private List<Map<String, String>> orderedOptions(Question q, PaperItem it) {
        List<Map<String, String>> opts = parseOptions(q.getOptions());
        int[] order = parseOrder(it == null ? null : it.getOptionOrder());
        if (order == null || opts.isEmpty()) {
            return opts;
        }
        List<Map<String, String>> out = new ArrayList<>();
        for (int i = 0; i < order.length && i < opts.size(); i++) {
            Map<String, String> m = new LinkedHashMap<>(opts.get(order[i]));
            m.put("key", String.valueOf((char) ('A' + i)));
            out.add(m);
        }
        return out;
    }

    /** 选择题答案字母按选项重排映射转换（其他题型/未重排原样返回） */
    private static String remappedAnswer(Question q, PaperItem it) {
        String ans = safe(q.getAnswer());
        int[] order = parseOrder(it == null ? null : it.getOptionOrder());
        if (order == null || ans.isBlank() || !"CHOICE".equals(q.getQType())) {
            return ans;
        }
        StringBuilder sb = new StringBuilder();
        for (char c : ans.toUpperCase(Locale.ROOT).toCharArray()) {
            int idx = c - 'A';
            if (idx >= 0 && idx < order.length) {
                int p = indexOf(order, idx);
                sb.append(p >= 0 ? (char) ('A' + p) : c);
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** 解析 "[2,0,3,1]" 形式的映射数组；非法返回 null */
    private static int[] parseOrder(String s) {
        try {
            String t = s == null ? "" : s.trim();
            if (t.startsWith("[")) {
                t = t.substring(1, t.length() - 1);
            }
            if (t.isBlank()) {
                return null;
            }
            String[] parts = t.split(",");
            int[] order = new int[parts.length];
            for (int i = 0; i < parts.length; i++) {
                order[i] = Integer.parseInt(parts[i].trim());
            }
            return order;
        } catch (Exception e) {
            return null;
        }
    }

    private static int indexOf(int[] arr, int v) {
        for (int i = 0; i < arr.length; i++) {
            if (arr[i] == v) {
                return i;
            }
        }
        return -1;
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    private static String fmt(BigDecimal b) {
        return b == null ? "0" : b.stripTrailingZeros().toPlainString();
    }

    /**
     * 导出题号对照表（Excel）：卷内大题/题号 与 题库 ID、题型、题干摘要、分值的映射。
     * Word 导出的试卷按大题重编了题号（1．2．3．…），打印后再导入/扫描时
     * 可用本表把卷内题号对照回题库原题（题库 ID 一列即为导入时的对应键）。
     */
    public byte[] exportNumbering(Long paperId) {
        Paper paper = paperMapper.selectById(paperId);
        if (paper == null) {
            throw new IllegalArgumentException("试卷不存在");
        }
        List<PaperItem> items = itemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                .eq(PaperItem::getPaperId, paperId)
                .orderByAsc(PaperItem::getSectionNo)
                .orderByAsc(PaperItem::getSortNo));
        Map<Long, Question> qMap = new HashMap<>();
        List<Long> qids = items.stream().map(PaperItem::getQuestionId).distinct().toList();
        if (!qids.isEmpty()) {
            for (Question q : questionMapper.selectBatchIds(qids)) {
                qMap.put(q.getId(), q);
            }
        }
        try (Workbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("题号对照表");
            String[] headers = {"大题序号", "大题名称", "卷内题号", "题型", "题干摘要", "分值", "题库ID"};
            CellStyle bold = wb.createCellStyle();
            Font f = wb.createFont();
            f.setBold(true);
            bold.setFont(f);
            Row head = sheet.createRow(0);
            for (int i = 0; i < headers.length; i++) {
                Cell c = head.createCell(i);
                c.setCellValue(headers[i]);
                c.setCellStyle(bold);
                sheet.setColumnWidth(i, i == 4 ? 14000 : 4000);
            }
            int row = 1;
            int no = 0;
            int prevSection = -1;
            for (PaperItem it : items) {
                if (it.getSectionNo() != prevSection) {
                    prevSection = it.getSectionNo();
                    no = 1;
                }
                Question q = qMap.get(it.getQuestionId());
                Row r = sheet.createRow(row++);
                r.createCell(0).setCellValue(prevSection);
                r.createCell(1).setCellValue(safe(it.getSectionName()));
                r.createCell(2).setCellValue(no);
                r.createCell(3).setCellValue(typeRegistry.labelOf(it.getQType()));
                r.createCell(4).setCellValue(q == null ? "" : briefStem(q.getStem()));
                r.createCell(5).setCellValue(fmt(it.getScore()));
                r.createCell(6).setCellValue(it.getQuestionId() == null ? "" : String.valueOf(it.getQuestionId()));
                no++;
            }
            wb.write(out);
            return out.toByteArray();
        } catch (Exception e) {
            log.error("导出题号对照表失败", e);
            throw new IllegalStateException("导出失败: " + e.getMessage());
        }
    }

    /** 题干摘要：压掉换行，最多保留 40 字 */
    private static String briefStem(String s) {
        String t = safe(s).replaceAll("\\s+", " ").trim();
        return t.length() > 40 ? t.substring(0, 40) + "…" : t;
    }
}
