package com.examscan.modules.answer.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.examscan.common.BizException;
import com.examscan.modules.answer.dto.AnswerSetRequest;
import com.examscan.modules.answer.dto.CustomSheetRequest;
import com.examscan.modules.answer.entity.AnswerSheet;
import com.examscan.modules.answer.mapper.AnswerSheetMapper;
import com.examscan.modules.grading.service.GradingService;
import com.examscan.modules.paper.entity.Paper;
import com.examscan.modules.paper.entity.PaperItem;
import com.examscan.modules.paper.entity.PaperSection;
import com.examscan.modules.paper.mapper.PaperItemMapper;
import com.examscan.modules.paper.mapper.PaperMapper;
import com.examscan.modules.paper.mapper.PaperSectionMapper;
import com.examscan.modules.question.entity.Question;
import com.examscan.modules.question.mapper.QuestionMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.*;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 答题卡生成服务
 *
 * 生成的答题卡包含：
 *  - 四角定位标记（实心方块，用于扫描时的透视校正）
 *  - 顶部信息区：姓名 / 班级 / 手写考号格（每页都绘制，多页扫描均可识别考生；旧版兼容涂卡考号）
 *  - 客观题区：按 5 题一组排列，每题 A/B/C/D 四个涂点
 *  - 主观题区：预留答题框，标注题号与分值；填空题每题独占一行
 *
 * 布局以 JSON 形式存储（坐标系按 300dpi A4 = 2480×3508 设计），
 * 阅卷端据此把识别到的涂点映射回题目。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AnswerSheetService {

    private final AnswerSheetMapper sheetMapper;
    private final PaperMapper paperMapper;
    private final PaperItemMapper itemMapper;
    private final PaperSectionMapper sectionMapper;
    private final QuestionMapper questionMapper;
    private final GradingService gradingService;
    private final ObjectMapper json = new ObjectMapper();

    @Value("${exam-scan.storage.root:./data/storage}")
    private String storageRoot;

    /** 自定义答题卡原卷图片与区域切图的存储子目录：{storageRoot}/custom-sheet */
    private Path customSheetDir() {
        return Paths.get(storageRoot, "custom-sheet").toAbsolutePath().normalize();
    }

    /** 自定义答题卡背后隐藏试卷的类型标记（不在试卷管理中展示，仅供阅卷/统计复用） */
    public static final String CUSTOM_PAPER_TYPE = "CUSTOM_SHEET";

    // A4 @ 300dpi
    public static final int PAGE_W = 2480;
    public static final int PAGE_H = 3508;
    public static final int MARGIN = 140;
    public static final int MARKER_SIZE = 60;
    /** 信息区（姓名/班级/考号）起始 y：标题基线在 MARGIN+100，留出足够间距 */
    public static final int INFO_Y = MARGIN + MARKER_SIZE + 100;
    /** 解答/计算/实验等主观大题的作答横线最少条数（书写空间下限，紧凑排版也不得突破） */
    public static final int MIN_ANSWER_LINES = 4;

    /**
     * 依据试卷当前题目构建答题卡布局：坐标、页数、作答横线数都在这里确定，
     * 新建与重新排版共用，保证渲染图与阅卷裁剪坐标始终同源。
     */
    private Map<String, Object> buildLayout(Long paperId) {
        Paper paper = paperMapper.selectById(paperId);
        if (paper == null) {
            throw new BizException("试卷不存在");
        }
        // 与试卷详情页、Word 导出保持同一顺序：先大题、再卷内顺序
        List<PaperItem> items = itemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                .eq(PaperItem::getPaperId, paperId)
                .orderByAsc(PaperItem::getSectionNo)
                .orderByAsc(PaperItem::getSortNo));
        if (items.isEmpty()) {
            throw new BizException("试卷没有题目，无法生成答题卡");
        }
        return buildLayoutForItems(paperId, items, null, 0);
    }

    /**
     * 由试卷题目（或自定义答题卡的占位题目明细）构建布局。
     *
     * @param customSections 非空表示自定义答题卡：保存大题配置、标记 custom 并应用自定义大小
     * @param minPages       自定义答题卡的最少页数（0 表示按内容自动）
     */
    private Map<String, Object> buildLayoutForItems(Long paperId, List<PaperItem> items,
                                                    List<Map<String, Object>> customSections,
                                                    int minPages) {
        if (items == null || items.isEmpty()) {
            throw new BizException("试卷没有题目，无法生成答题卡");
        }
        boolean custom = customSections != null;
        Map<Integer, Map<String, Object>> styles = new LinkedHashMap<>();
        if (custom) {
            for (int i = 0; i < customSections.size(); i++) {
                styles.put(i + 1, customSections.get(i));
            }
        }

        // 题号以试卷为准：试卷里是「一、选择题 1. 2. 3.」，答题卡上也必须是同样的编号。
        // 题库里的 qNo 是原卷题号（换个组卷就对不上），不能直接拿来用。
        // noInSection = 大题内序号（与试卷一致），seq = 卷面连续号（全局唯一，便于系统定位）
        Map<Long, String> noInSection = new LinkedHashMap<>();
        Map<Long, Integer> seqOfItem = new LinkedHashMap<>();
        Map<Integer, List<PaperItem>> bySection = new LinkedHashMap<>();
        int seq = 0;
        for (PaperItem it : items) {
            int sec = it.getSectionNo() == null ? 0 : it.getSectionNo();
            List<PaperItem> g = bySection.computeIfAbsent(sec, k -> new ArrayList<>());
            g.add(it);
            noInSection.put(it.getId(), String.valueOf(g.size()));
            seqOfItem.put(it.getId(), ++seq);
        }

        Map<Long, Question> qMap = new HashMap<>();
        List<Long> qids = items.stream().map(PaperItem::getQuestionId)
                .filter(id -> id != null && id > 0).distinct().collect(Collectors.toList());
        if (!qids.isEmpty()) {
            for (Question q : questionMapper.selectBatchIds(qids)) {
                qMap.put(q.getId(), q);
            }
        }

        // 分成客观题（选择题/判断题）与主观题，均保持试卷的大题顺序
        List<PaperItem> objective = items.stream()
                .filter(i -> "CHOICE".equals(i.getQType()) || "JUDGE".equals(i.getQType()))
                .collect(Collectors.toList());
        List<PaperItem> subjective = items.stream()
                .filter(i -> !"CHOICE".equals(i.getQType()) && !"JUDGE".equals(i.getQType()))
                .collect(Collectors.toList());

        Map<String, Object> layout = new LinkedHashMap<>();
        layout.put("pageWidth", PAGE_W);
        layout.put("pageHeight", PAGE_H);
        layout.put("dpi", 300);
        layout.put("paperId", paperId);
        if (custom) {
            layout.put("custom", true);
            layout.put("minPages", Math.max(1, minPages));
            layout.put("config", customSections);
        }

        // 四角定位标记
        layout.put("markers", List.of(
                marker(MARGIN, MARGIN),
                marker(PAGE_W - MARGIN - MARKER_SIZE, MARGIN),
                marker(MARGIN, PAGE_H - MARGIN - MARKER_SIZE),
                marker(PAGE_W - MARGIN - MARKER_SIZE, PAGE_H - MARGIN - MARKER_SIZE)
        ));

        // 每页机器可读页码标识：以二进制方块编码 1-based 页码，画在每页顶部中央，
        // 阅卷时据此自动判定是第几页，使多页答题卡第二页及以后也能正确识别。
        int pageCodeBits = 6;            // 最多支持 2^6=64 页
        int pageCodeSize = 30;
        int pageCodeGap = 16;
        int pageCodeW = pageCodeBits * (pageCodeSize + pageCodeGap) - pageCodeGap;
        layout.put("pageCode", Map.of(
                "bits", pageCodeBits,
                "size", pageCodeSize,
                "gap", pageCodeGap,
                "x", PAGE_W / 2 - pageCodeW / 2,
                "y", MARGIN + 8
        ));

        // 信息区：姓名 / 班级 / 手写考号格 + 4 位考号涂卡区。
        // 涂卡区放在信息区右侧（姓名/班级行下方），4 列（4 位）× 10 行（0-9），
        // 涂点足够大（半径 17 ≈ 3mm，接近标准机读卡）保证涂填与识别准确率；
        // 识别时以涂卡区考号为准核对考生库，手写格作为兜底。
        int infoY = INFO_Y;
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("nameBox", box(MARGIN + 40, infoY, 700, 80));
        info.put("classBox", box(MARGIN + 800, infoY, 500, 80));
        info.put("idDigits", 4);
        info.put("idHandBox", box(MARGIN + 40, infoY + 110, 900, 100));
        // 涂卡区参数：y 330~743，正文统一从 INFO_Y+470=770 起，不重叠
        info.put("idDigitBox", box(1950, 330, 300, 30));
        info.put("idBubbleStartX", 1950);
        info.put("idStartY", 330);
        info.put("idBubbleGapX", 84);
        info.put("idBubbleGapY", 44);
        info.put("idBubbleR", 17);
        layout.put("info", info);

        // 按试卷标准大题顺序（sectionNo 升序）统一排布所有大题：
        // 每道大题内部按其题型渲染——选择/判断题画涂卡格，其余画答题框。
        // 关键：不再把「客观题区」整体放在「主观题区」前面。
        // 否则填空(一)作为主观题会被压到主观题区末尾，最终顺序变成
        // 「判断、选择、填空、解答」，与「一、填空 二、判断 三、选择…」的标准顺序冲突。
        // 两遍排版：先按舒适密度排；若「末页内容偏少」（近乎空白页），
        // 再用紧凑密度重排——只有真正省出一页时才采用紧凑版。
        Map<String, Object> body = buildBody(bySection, noInSection, seqOfItem, false, styles);
        if ((int) body.get("pageCount") > 1 && (double) body.get("lastPageUsed") < 0.85) {
            Map<String, Object> denseBody = buildBody(bySection, noInSection, seqOfItem, true, styles);
            // 紧凑版要么少一页，要么同页数但末页利用率更高（消除接近空白的末页），才采用
            boolean fewerPages = (int) denseBody.get("pageCount") < (int) body.get("pageCount");
            boolean betterPacked = (int) denseBody.get("pageCount") == (int) body.get("pageCount")
                    && (double) denseBody.get("lastPageUsed") > (double) body.get("lastPageUsed");
            if (fewerPages || betterPacked) {
                body = denseBody;
            }
        }

        layout.put("objective", body.get("objective"));
        layout.put("subjective", body.get("subjective"));
        layout.put("cells", body.get("cells"));
        layout.put("sectionHeaders", body.get("sectionHeaders"));

        int pageCount = Math.max((int) body.get("pageCount"), custom ? Math.max(1, minPages) : 1);
        layout.put("pageCount", pageCount);
        log.info("答题卡布局完成: paperId={}, 页数={}, 客观题 {} 道, 主观题 {} 道{}",
                paperId, pageCount, objective.size(), subjective.size(), custom ? "（自定义）" : "");
        return layout;
    }

    /** 新建一张答题卡 */
    @Transactional(rollbackFor = Exception.class)
    public AnswerSheet generate(Long paperId, String title) {
        Map<String, Object> layout = buildLayout(paperId);
        Paper paper = paperMapper.selectById(paperId);
        AnswerSheet sheet = new AnswerSheet();
        sheet.setPaperId(paperId);
        sheet.setTitle(title == null || title.isBlank() ? paper.getTitle() + " 答题卡" : title);
        sheet.setPageCount(Math.max(1, (int) layout.get("pageCount")));
        sheet.setMarkerCount(4);
        sheet.setDeleted(0);
        try {
            sheet.setLayoutJson(json.writeValueAsString(layout));
        } catch (Exception e) {
            throw new BizException("布局序列化失败");
        }
        sheetMapper.insert(sheet);
        log.info("答题卡生成完成: id={}", sheet.getId());
        return sheet;
    }

    /**
     * 按最新规则重新排版已有答题卡：保留 ID、标题和已设置的标准答案快照，
     * 让旧卡不必删除重建也能应用新的作答横线数量。
     */
    @Transactional(rollbackFor = Exception.class)
    public AnswerSheet regenerate(Long sheetId) {
        AnswerSheet sheet = get(sheetId);
        Map<String, Object> oldLayout = readLayout(sheet.getLayoutJson());
        if (isCustomLayout(oldLayout)) {
            List<Map<String, Object>> cfg = customSectionsOf(oldLayout, sheet.getPaperId());
            int minPages = asInt(oldLayout.get("minPages"), 1);
            Paper paper = sheet.getPaperId() == null ? null : paperMapper.selectById(sheet.getPaperId());
            if (paper == null) {
                throw new BizException("答题卡关联信息缺失，无法重新排版");
            }
            List<PaperItem> items = itemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                    .eq(PaperItem::getPaperId, paper.getId())
                    .orderByAsc(PaperItem::getSectionNo)
                    .orderByAsc(PaperItem::getSortNo));
            if (items.isEmpty()) {
                saveCustomItems(paper.getId(), cfg, null);
                items = itemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                        .eq(PaperItem::getPaperId, paper.getId())
                        .orderByAsc(PaperItem::getSectionNo)
                        .orderByAsc(PaperItem::getSortNo));
            }
            Map<String, Object> layout = buildLayoutForItems(paper.getId(), items, cfg, minPages);
            if (oldLayout.get("paperImages") != null) {
                layout.put("paperImages", oldLayout.get("paperImages"));
            }
            applyPreservedAnswers(layout, answersBySectionCell(oldLayout));
            try {
                sheet.setLayoutJson(json.writeValueAsString(layout));
            } catch (Exception e) {
                throw new BizException("布局序列化失败");
            }
            sheet.setPageCount(Math.max(1, (int) layout.get("pageCount")));
            sheetMapper.updateById(sheet);
            log.info("自定义答题卡重新排版完成: id={}, 页数={}", sheetId, sheet.getPageCount());
            return sheet;
        }
        Map<String, Object> layout = buildLayout(sheet.getPaperId());

        Map<Long, String> answers = new LinkedHashMap<>();
        for (Map<String, Object> c : collectCells(oldLayout)) {
            Long qid = asLong(c.get("questionId"));
            Object ans = c.get("answer");
            if (qid != null && ans != null) {
                answers.put(qid, String.valueOf(ans));
            }
        }
        answers.forEach((qid, ans) -> {
            syncCellAnswer(layout, qid, ans);
            syncCellAnswer(layout.get("objective"), qid, ans);
            syncCellAnswer(layout.get("subjective"), qid, ans);
        });

        try {
            sheet.setLayoutJson(json.writeValueAsString(layout));
        } catch (Exception e) {
            throw new BizException("布局序列化失败");
        }
        sheet.setPageCount(Math.max(1, (int) layout.get("pageCount")));
        sheetMapper.updateById(sheet);
        log.info("答题卡重新排版完成: id={}, 页数={}", sheetId, sheet.getPageCount());
        return sheet;
    }

    /** 新建自定义答题卡：自动创建隐藏试卷承载大题/小题分值，供阅卷、统计与设答案复用 */
    @Transactional(rollbackFor = Exception.class)
    public AnswerSheet createCustom(CustomSheetRequest req) {
        if (req == null) {
            throw new BizException("缺少答题卡配置");
        }
        String title = normalizeCustomTitle(req.getTitle());
        List<Map<String, Object>> cfg = normalizeCustomSections(req.getSections());
        List<Map<String, Object>> paperImages = normalizePaperImages(req.getPaperImages(), cfg);
        int minPages = normalizeMinPages(req.getPageCount());

        Paper paper = new Paper();
        paper.setTitle(title);
        paper.setPaperType(CUSTOM_PAPER_TYPE);
        paper.setStatus("CUSTOM");
        paper.setDuration(0);
        applyPaperTotals(paper, cfg);
        paper.setDeleted(0);
        paperMapper.insert(paper);
        // 按框选区域切分原卷试卷图片并保存切图，再把切图地址写回配置（供阅卷分析时展示原题）
        applyPaperCrops(paper.getId(), cfg);
        try {
            paper.setConfigJson(json.writeValueAsString(cfg));
        } catch (Exception e) {
            paper.setConfigJson(null);
        }
        paperMapper.updateById(paper);

        saveCustomSections(paper.getId(), cfg);
        saveCustomItems(paper.getId(), cfg, null);
        List<PaperItem> items = itemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                .eq(PaperItem::getPaperId, paper.getId())
                .orderByAsc(PaperItem::getSectionNo)
                .orderByAsc(PaperItem::getSortNo));
        Map<String, Object> layout = buildLayoutForItems(paper.getId(), items, cfg, minPages);
        layout.put("paperImages", paperImages);

        AnswerSheet sheet = new AnswerSheet();
        sheet.setPaperId(paper.getId());
        sheet.setTitle(title);
        sheet.setPageCount(Math.max(1, (int) layout.get("pageCount")));
        sheet.setMarkerCount(4);
        sheet.setDeleted(0);
        try {
            sheet.setLayoutJson(json.writeValueAsString(layout));
        } catch (Exception e) {
            throw new BizException("布局序列化失败");
        }
        sheetMapper.insert(sheet);
        sheet.setCustom(true);
        log.info("自定义答题卡创建完成: id={}, paperId={}, 页数={}", sheet.getId(), paper.getId(), sheet.getPageCount());
        return sheet;
    }

    /** 编辑自定义答题卡：可改标题、大题顺序/数量/分数/大小与页数，已有标准答案按大题名+题号保留 */
    @Transactional(rollbackFor = Exception.class)
    public AnswerSheet updateCustom(Long sheetId, CustomSheetRequest req) {
        if (req == null) {
            throw new BizException("缺少答题卡配置");
        }
        AnswerSheet sheet = get(sheetId);
        Map<String, Object> oldLayout = readLayout(sheet.getLayoutJson());
        if (!isCustomLayout(oldLayout)) {
            throw new BizException("该答题卡不是自定义答题卡，无法编辑配置");
        }
        String title = normalizeCustomTitle(req.getTitle());
        List<Map<String, Object>> cfg = normalizeCustomSections(req.getSections());
        List<Map<String, Object>> paperImages = normalizePaperImages(req.getPaperImages(), cfg);
        int minPages = normalizeMinPages(req.getPageCount());
        Map<String, String> oldAnswers = answersBySectionCell(oldLayout);
        Set<String> oldImageTokens = paperImageTokensOf(oldLayout);

        Paper paper = sheet.getPaperId() == null ? null : paperMapper.selectById(sheet.getPaperId());
        if (paper == null) {
            paper = new Paper();
            paper.setTitle(title);
            paper.setPaperType(CUSTOM_PAPER_TYPE);
            paper.setStatus("CUSTOM");
            paper.setDuration(0);
            applyPaperTotals(paper, cfg);
            paper.setDeleted(0);
            paperMapper.insert(paper);
            sheet.setPaperId(paper.getId());
        } else {
            paper.setTitle(title);
            applyPaperTotals(paper, cfg);
        }
        // 原卷框选区域重新生成切图，并同步到隐藏试卷配置（阅卷分析展示原题用）
        applyPaperCrops(paper.getId(), cfg);
        try {
            paper.setConfigJson(json.writeValueAsString(cfg));
        } catch (Exception ignored) {
        }
        paperMapper.updateById(paper);
        // 清理本次编辑中已不再引用的旧上传图片
        cleanupUnusedImageTokens(oldImageTokens, paperImages);

        saveCustomSections(paper.getId(), cfg);
        Map<String, PaperItem> reuse = new HashMap<>();
        for (PaperItem old : itemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                .eq(PaperItem::getPaperId, paper.getId()))) {
            if (old.getSectionNo() != null && old.getSortNo() != null) {
                reuse.put(old.getSectionNo() + "|" + old.getSortNo(), old);
            }
        }
        saveCustomItems(paper.getId(), cfg, reuse);
        List<PaperItem> items = itemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                .eq(PaperItem::getPaperId, paper.getId())
                .orderByAsc(PaperItem::getSectionNo)
                .orderByAsc(PaperItem::getSortNo));
        try {
            // 逐小题分值可能变化，同步更新已有阅卷记录的满分、得分上限与总分
            gradingService.syncCustomScores(paper.getId(), scoresByItems(items));
        } catch (Exception e) {
            log.warn("自定义答题卡更新后同步逐小题分值失败: {}", e.getMessage());
        }
        Map<String, Object> layout = buildLayoutForItems(paper.getId(), items, cfg, minPages);
        layout.put("paperImages", paperImages);
        applyPreservedAnswers(layout, oldAnswers);

        sheet.setTitle(title);
        sheet.setPageCount(Math.max(1, (int) layout.get("pageCount")));
        sheet.setMarkerCount(4);
        try {
            sheet.setLayoutJson(json.writeValueAsString(layout));
        } catch (Exception e) {
            throw new BizException("布局序列化失败");
        }
        sheetMapper.updateById(sheet);
        try {
            // 同步已有阅卷记录的参考答案（尤其填空/解答等主观题）
            gradingService.regradeCustomAnswers(paper.getId(), allAnswersOfLayout(layout));
        } catch (Exception e) {
            log.warn("自定义答题卡更新后同步阅卷参考答案失败: {}", e.getMessage());
        }
        log.info("自定义答题卡更新完成: id={}, 页数={}", sheetId, sheet.getPageCount());
        return sheet;
    }

    /** 读取自定义答题卡的配置，供编辑弹窗回填 */
    public Map<String, Object> customConfig(Long sheetId) {
        AnswerSheet sheet = get(sheetId);
        Map<String, Object> layout = readLayout(sheet.getLayoutJson());
        if (!isCustomLayout(layout)) {
            throw new BizException("该答题卡不是自定义答题卡");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", sheet.getId());
        out.put("title", sheet.getTitle());
        out.put("paperId", sheet.getPaperId());
        out.put("pageCount", layout.getOrDefault("pageCount", 1));
        out.put("minPages", asInt(layout.get("minPages"), 1));
        out.put("sections", customSectionsOf(layout, sheet.getPaperId()));
        out.put("paperImages", layout.getOrDefault("paperImages", List.of()));
        return out;
    }

    private String normalizeCustomTitle(String raw) {
        String t = raw == null ? "" : raw.trim();
        if (t.isEmpty()) {
            t = "自定义答题卡";
        }
        if (t.length() > 100) {
            throw new BizException("答题卡标题不能超过 100 字");
        }
        return t;
    }

    private static int normalizeMinPages(Integer raw) {
        int n = raw == null ? 1 : raw;
        if (n < 1) n = 1;
        if (n > 64) throw new BizException("页数不能超过 64 页");
        return n;
    }

    // ---------------- 自定义答题卡：原卷试卷图片与区域切图 ----------------
    private static final String PAPER_IMAGE_TOKEN_RE = "[a-f0-9]{16,64}";

    /** 上传自定义答题卡的原卷试卷图片：统一转 JPEG 保存，返回 token 供框选区域与保存切图 */
    public Map<String, Object> uploadPaperImage(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new BizException("请选择试卷图片");
        }
        if (file.getSize() > 25L * 1024 * 1024) {
            throw new BizException("试卷图片不能超过 25MB");
        }
        BufferedImage raw;
        try (InputStream in = file.getInputStream()) {
            raw = ImageIO.read(in);
        } catch (Exception e) {
            raw = null;
        }
        if (raw == null || raw.getWidth() < 50 || raw.getHeight() < 50) {
            throw new BizException("图片无法识别，请上传 JPG/PNG 格式的试卷图片");
        }
        BufferedImage rgb = toRgb(raw);
        int maxSide = 3200;
        if (Math.max(rgb.getWidth(), rgb.getHeight()) > maxSide) {
            rgb = scaleDown(rgb, maxSide);
        }
        String token = UUID.randomUUID().toString().replace("-", "");
        try {
            Path srcDir = customSheetDir().resolve("src");
            Files.createDirectories(srcDir);
            writeJpeg(rgb, srcDir.resolve(token + ".jpg"), 0.92f);
        } catch (Exception e) {
            log.warn("保存试卷图片失败: {}", e.getMessage());
            throw new BizException("保存试卷图片失败");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("token", token);
        out.put("url", "/api/answer-sheet/paper-image/" + token);
        out.put("width", rgb.getWidth());
        out.put("height", rgb.getHeight());
        return out;
    }

    /** 读取已上传的原卷试卷图片（编辑弹窗框选区域时显示） */
    public byte[] loadPaperImage(String token) {
        if (token == null || !token.matches(PAPER_IMAGE_TOKEN_RE)) {
            return null;
        }
        try {
            Path p = customSheetDir().resolve("src").resolve(token + ".jpg");
            return Files.exists(p) ? Files.readAllBytes(p) : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 读取自定义答题卡保存的原卷区域切图（按隐藏试卷 paperId + 大题序号） */
    public byte[] loadPaperRegion(Long paperId, int sectionNo) {
        if (paperId == null || sectionNo < 1) {
            return null;
        }
        try {
            Path p = customSheetDir().resolve(paperId + "-region-" + sectionNo + ".jpg");
            return Files.exists(p) ? Files.readAllBytes(p) : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 读取自定义答题卡保存的逐小题原卷区域切图（按隐藏试卷 paperId + 大题序号 + 大题内小题序号） */
    public byte[] loadPaperItemRegion(Long paperId, int sectionNo, int sortNo) {
        if (paperId == null || sectionNo < 1 || sortNo < 1) {
            return null;
        }
        try {
            Path p = customSheetDir().resolve(paperId + "-item-" + sectionNo + "-" + sortNo + ".jpg");
            return Files.exists(p) ? Files.readAllBytes(p) : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 收集配置中所有原卷区域引用的图片 token（含大题与逐小题区域） */
    private static void collectRegionTokens(Object pr, Set<String> tokens) {
        if (pr instanceof Map<?, ?> region) {
            Object img = region.get("image");
            if (img != null && !String.valueOf(img).isBlank()) {
                tokens.add(String.valueOf(img).trim());
            }
        }
    }

    /** 校验并整理原卷试卷图片列表：图片需已上传，且覆盖所有大题/小题区域引用的图片 */
    private List<Map<String, Object>> normalizePaperImages(List<CustomSheetRequest.PaperImage> images,
                                                           List<Map<String, Object>> cfg) {
        Set<String> tokens = new LinkedHashSet<>();
        if (images != null) {
            for (CustomSheetRequest.PaperImage im : images) {
                if (im == null || im.getToken() == null || im.getToken().isBlank()) continue;
                String t = im.getToken().trim();
                if (!t.matches(PAPER_IMAGE_TOKEN_RE)) {
                    throw new BizException("试卷图片标识无效，请重新上传试卷图片");
                }
                tokens.add(t);
            }
        }
        for (Map<String, Object> s : cfg) {
            collectRegionTokens(s.get("paperRegion"), tokens);
            if (s.get("subItems") instanceof List<?> subs) {
                for (Object o : subs) {
                    if (o instanceof Map<?, ?> sub) {
                        collectRegionTokens(sub.get("paperRegion"), tokens);
                    }
                }
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (String t : tokens) {
            Path p = customSheetDir().resolve("src").resolve(t + ".jpg");
            if (!Files.exists(p)) {
                throw new BizException("试卷图片不存在或已失效，请重新上传试卷图片");
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("token", t);
            m.put("url", "/api/answer-sheet/paper-image/" + t);
            out.add(m);
        }
        return out;
    }

    /**
     * 按各大题及逐小题框选区域从原卷图片切分并保存切图，同时把切图地址写回配置；清理失效旧切图。
     * 逐小题区域优先，未单独框选时沿用大题区域；同时保留大题级切图以兼容旧配置与旧接口。
     */
    private void applyPaperCrops(Long paperId, List<Map<String, Object>> cfg) {
        if (paperId == null || cfg == null) return;
        Path dir = customSheetDir();
        Set<String> keep = new HashSet<>();
        long stamp = System.currentTimeMillis();
        for (int i = 0; i < cfg.size(); i++) {
            Map<String, Object> sec = cfg.get(i);
            sec.remove("paperCrop");
            int sectionNo = i + 1;
            Map<String, Object> secRegion = sec.get("paperRegion") instanceof Map<?, ?>
                    ? (Map<String, Object>) sec.get("paperRegion") : null;
            if (secRegion != null) {
                writeRegionCrop(dir, paperId, "region-" + sectionNo, secRegion, sectionNo, 0);
                sec.put("paperCrop", "/api/answer-sheet/paper-region/" + paperId + "/" + sectionNo
                        + "?v=" + stamp);
                keep.add("region-" + sectionNo);
            }
            if (!(sec.get("subItems") instanceof List<?> subs)) continue;
            for (int j = 0; j < subs.size(); j++) {
                if (!(subs.get(j) instanceof Map<?, ?> subMap)) continue;
                Map<String, Object> sub = (Map<String, Object>) subMap;
                int sortNo = j + 1;
                sub.remove("paperCrop");
                Object pr = sub.get("paperRegion");
                Map<String, Object> region = pr instanceof Map<?, ?> ? (Map<String, Object>) pr : secRegion;
                if (region == null) continue;
                String suffix = "item-" + sectionNo + "-" + sortNo;
                writeRegionCrop(dir, paperId, suffix, region, sectionNo, sortNo);
                sub.put("paperCrop", "/api/answer-sheet/paper-region/" + paperId + "/" + sectionNo
                        + "/" + sortNo + "?v=" + stamp);
                keep.add(suffix);
            }
        }
        // 清理已删除/已移除切图的大题与逐小题旧文件
        if (Files.isDirectory(dir)) {
            String prefix = paperId + "-region-";
            String itemPrefix = paperId + "-item-";
            try (var stream = Files.list(dir)) {
                stream.filter(Files::isRegularFile).forEach(p -> {
                    String name = p.getFileName().toString();
                    if (!name.endsWith(".jpg")) return;
                    String suffix;
                    if (name.startsWith(prefix)) {
                        suffix = "region-" + name.substring(prefix.length(), name.length() - 4);
                    } else if (name.startsWith(itemPrefix)) {
                        suffix = "item-" + name.substring(itemPrefix.length(), name.length() - 4);
                    } else {
                        return;
                    }
                    if (!keep.contains(suffix)) {
                        try {
                            Files.deleteIfExists(p);
                        } catch (Exception ignored) {
                        }
                    }
                });
            } catch (Exception ignored) {
            }
        }
    }

    /** 按归一化坐标从原卷图片切出一块区域并写成 JPEG */
    @SuppressWarnings("unchecked")
    private void writeRegionCrop(Path dir, Long paperId, String suffix, Map<String, Object> region,
                                 int sectionNo, int sortNo) {
        String token = String.valueOf(region.get("image"));
        String label = sortNo > 0 ? ("第 " + sectionNo + " 大题第 " + sortNo + " 小题")
                : ("第 " + sectionNo + " 大题");
        try {
            Path src = dir.resolve("src").resolve(token + ".jpg");
            if (!Files.exists(src)) {
                throw new BizException(label + "引用的试卷图片不存在，请重新上传");
            }
            BufferedImage img = ImageIO.read(src.toFile());
            if (img == null) {
                throw new BizException("试卷图片无法读取，请重新上传");
            }
            int iw = img.getWidth(), ih = img.getHeight();
            double x = clamp01(asDouble(region.get("x")));
            double y = clamp01(asDouble(region.get("y")));
            double w = clamp01(asDouble(region.get("w")));
            double h = clamp01(asDouble(region.get("h")));
            int px = (int) Math.floor(x * iw);
            int py = (int) Math.floor(y * ih);
            int pw = (int) Math.ceil(w * iw);
            int ph = (int) Math.ceil(h * ih);
            px = Math.max(0, Math.min(iw - 1, px));
            py = Math.max(0, Math.min(ih - 1, py));
            pw = Math.max(1, Math.min(iw - px, pw));
            ph = Math.max(1, Math.min(ih - py, ph));
            BufferedImage crop = toRgb(img.getSubimage(px, py, pw, ph));
            Files.createDirectories(dir);
            writeJpeg(crop, dir.resolve(paperId + "-" + suffix + ".jpg"), 0.92f);
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            log.warn("保存原卷切图失败 paperId={} {}: {}", paperId, suffix, e.getMessage());
            throw new BizException("保存原卷切图失败：" + label + "，请重试");
        }
    }

    private static double asDouble(Object o) {
        if (o instanceof Number n) return n.doubleValue();
        try {
            return Double.parseDouble(String.valueOf(o));
        } catch (Exception e) {
            return 0;
        }
    }

    /** 布局中引用的全部原卷图片 token */
    private static Set<String> paperImageTokensOf(Map<String, Object> layout) {
        Set<String> out = new LinkedHashSet<>();
        if (layout == null) return out;
        Object pi = layout.get("paperImages");
        if (pi instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m && m.get("token") != null) {
                    out.add(String.valueOf(m.get("token")));
                }
            }
        }
        Object cfg = layout.get("config");
        if (cfg instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> s) {
                    collectRegionTokens(s.get("paperRegion"), out);
                    if (s.get("subItems") instanceof List<?> subs) {
                        for (Object so : subs) {
                            if (so instanceof Map<?, ?> sub) {
                                collectRegionTokens(sub.get("paperRegion"), out);
                            }
                        }
                    }
                }
            }
        }
        return out;
    }

    /** 编辑自定义答题卡后，清理已不再被引用的旧上传图片 */
    private void cleanupUnusedImageTokens(Set<String> oldTokens, List<Map<String, Object>> newImages) {
        if (oldTokens == null || oldTokens.isEmpty()) return;
        Set<String> keep = new HashSet<>();
        if (newImages != null) {
            for (Map<String, Object> m : newImages) {
                if (m.get("token") != null) keep.add(String.valueOf(m.get("token")));
            }
        }
        for (String t : oldTokens) {
            if (keep.contains(t) || t == null || !t.matches(PAPER_IMAGE_TOKEN_RE)) continue;
            try {
                Files.deleteIfExists(customSheetDir().resolve("src").resolve(t + ".jpg"));
            } catch (Exception ignored) {
            }
        }
    }

    /** 删除自定义答题卡时清理其原卷图片与区域切图文件 */
    private void cleanupPaperFiles(Long paperId, Map<String, Object> layout) {
        if (paperId == null) return;
        try {
            for (String t : paperImageTokensOf(layout)) {
                if (t != null && t.matches(PAPER_IMAGE_TOKEN_RE)) {
                    Files.deleteIfExists(customSheetDir().resolve("src").resolve(t + ".jpg"));
                }
            }
            Path dir = customSheetDir();
            if (Files.isDirectory(dir)) {
                String prefix = paperId + "-region-";
                String itemPrefix = paperId + "-item-";
                try (var stream = Files.list(dir)) {
                    stream.filter(Files::isRegularFile)
                            .filter(p -> {
                                String name = p.getFileName().toString();
                                return name.endsWith(".jpg")
                                        && (name.startsWith(prefix) || name.startsWith(itemPrefix));
                            })
                            .forEach(p -> {
                                try {
                                    Files.deleteIfExists(p);
                                } catch (Exception ignored) {
                                }
                            });
                }
            }
        } catch (Exception e) {
            log.warn("清理自定义答题卡原卷图片失败 paperId={}: {}", paperId, e.getMessage());
        }
    }

    private static BufferedImage toRgb(BufferedImage src) {
        if (src == null) return null;
        if (src.getType() == BufferedImage.TYPE_INT_RGB) return src;
        BufferedImage out = new BufferedImage(src.getWidth(), src.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, src.getWidth(), src.getHeight());
            g.drawImage(src, 0, 0, null);
        } finally {
            g.dispose();
        }
        return out;
    }

    private static BufferedImage scaleDown(BufferedImage src, int maxSide) {
        double scale = (double) maxSide / Math.max(src.getWidth(), src.getHeight());
        int w = Math.max(1, (int) Math.round(src.getWidth() * scale));
        int h = Math.max(1, (int) Math.round(src.getHeight() * scale));
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, w, h);
            g.drawImage(src, 0, 0, w, h, null);
        } finally {
            g.dispose();
        }
        return out;
    }

    private static void writeJpeg(BufferedImage img, Path out, float quality) throws Exception {
        Path parent = out.getParent();
        if (parent != null) Files.createDirectories(parent);
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        ImageWriteParam param = writer.getDefaultWriteParam();
        if (param.canWriteCompressed()) {
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(quality);
        }
        try (ImageOutputStream ios = ImageIO.createImageOutputStream(out.toFile())) {
            writer.setOutput(ios);
            writer.write(null, new IIOImage(img, null, null), param);
        } finally {
            writer.dispose();
        }
    }

    /** 校验并规范化大题配置：题型来自题型字典，小题数量/分数合法，自动汇总总分 */
    private List<Map<String, Object>> normalizeCustomSections(List<CustomSheetRequest.Section> sections) {
        if (sections == null || sections.isEmpty()) {
            throw new BizException("请至少添加一个大题");
        }
        if (sections.size() > 30) {
            throw new BizException("大题数量不能超过 30 个");
        }
        List<Map<String, Object>> out = new ArrayList<>();
        int totalCount = 0;
        for (int i = 0; i < sections.size(); i++) {
            CustomSheetRequest.Section s = sections.get(i);
            if (s == null) {
                continue;
            }
            String qType = s.getQType() == null ? "" : s.getQType().trim();
            if (qType.isEmpty() || qType.length() > 40) {
                throw new BizException("第 " + (i + 1) + " 个大题的题型未选择");
            }
            int count = s.getCount() == null ? 0 : s.getCount();
            if (count < 1 || count > 300) {
                throw new BizException("第 " + (i + 1) + " 个大题的小题数量需在 1~300 之间");
            }
            BigDecimal score = s.getScore();
            if (score == null || score.compareTo(BigDecimal.ZERO) <= 0) {
                throw new BizException("第 " + (i + 1) + " 个大题的每题分数必须大于 0");
            }
            if (score.compareTo(BigDecimal.valueOf(1000)) > 0) {
                throw new BizException("第 " + (i + 1) + " 个大题的每题分数过大");
            }
            score = score.stripTrailingZeros();
            if (score.scale() < 0) score = score.setScale(0);
            totalCount += count;
            if (totalCount > 3000) {
                throw new BizException("小题总数不能超过 3000");
            }
            String name = s.getSectionName() == null ? "" : s.getSectionName().trim();
            if (name.isEmpty()) {
                name = defaultSectionName(qType);
            }
            if (name.length() > 100) name = name.substring(0, 100);
            boolean customSize = Boolean.TRUE.equals(s.getCustomSize());
            Integer size = null;
            if (customSize) {
                int raw = s.getSize() == null ? 0 : s.getSize();
                boolean bubble = "CHOICE".equals(qType) || "JUDGE".equals(qType);
                int max = bubble ? ("JUDGE".equals(qType) ? 10 : 8) : 40;
                if (raw < 1) raw = 1;
                if (raw > max) raw = max;
                size = raw;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("sectionName", name);
            m.put("qType", qType);
            m.put("count", count);
            m.put("score", score);
            m.put("customSize", customSize);
            m.put("size", size);
            Map<String, Object> region = normalizePaperRegion(s.getPaperRegion(),
                    "第 " + (i + 1) + " 个大题");
            if (region != null) {
                m.put("paperRegion", region);
            }
            // 逐小题配置：分值可逐题不同（无试卷同样支持），原卷区域可逐题框选，缺省沿用大题设置
            if (s.getSubItems() != null && !s.getSubItems().isEmpty()) {
                List<CustomSheetRequest.SubItem> rawSubs = s.getSubItems();
                if (rawSubs.size() > count) {
                    throw new BizException("第 " + (i + 1) + " 个大题的逐小题配置数量不能超过小题数量");
                }
                List<Map<String, Object>> subs = new ArrayList<>();
                for (int j = 0; j < count; j++) {
                    CustomSheetRequest.SubItem sub = j < rawSubs.size() ? rawSubs.get(j) : null;
                    BigDecimal subScore = sub == null || sub.getScore() == null ? score : sub.getScore();
                    if (subScore.compareTo(BigDecimal.ZERO) <= 0
                            || subScore.compareTo(BigDecimal.valueOf(1000)) > 0) {
                        throw new BizException("第 " + (i + 1) + " 大题第 " + (j + 1) + " 小题的分值需在 0~1000 之间");
                    }
                    subScore = subScore.stripTrailingZeros();
                    if (subScore.scale() < 0) subScore = subScore.setScale(0);
                    Map<String, Object> sm = new LinkedHashMap<>();
                    sm.put("score", subScore);
                    Map<String, Object> sr = normalizePaperRegion(
                            sub == null ? null : sub.getPaperRegion(),
                            "第 " + (i + 1) + " 大题第 " + (j + 1) + " 小题");
                    if (sr != null) {
                        sm.put("paperRegion", sr);
                    }
                    subs.add(sm);
                }
                m.put("subItems", subs);
            }
            out.add(m);
        }
        if (out.isEmpty()) {
            throw new BizException("请至少添加一个大题");
        }
        return out;
    }

    /** 校验并规范化一个原卷框选区域（归一化坐标 0~1），无有效图片时返回 null */
    private static Map<String, Object> normalizePaperRegion(CustomSheetRequest.PaperRegion pr, String label) {
        if (pr == null || pr.getImage() == null || pr.getImage().isBlank()) {
            return null;
        }
        String img = pr.getImage().trim();
        if (!img.matches("[a-f0-9]{16,64}")) {
            throw new BizException(label + "的原卷图片标识无效，请重新上传试卷图片");
        }
        double x = clamp01(pr.getX()), y = clamp01(pr.getY());
        double w = clamp01(pr.getW()), h = clamp01(pr.getH());
        if (x + w > 1) w = 1 - x;
        if (y + h > 1) h = 1 - y;
        if (w < 0.01 || h < 0.01) {
            throw new BizException(label + "的原卷框选区域过小，请重新框选");
        }
        Map<String, Object> region = new LinkedHashMap<>();
        region.put("image", img);
        region.put("x", round5(x));
        region.put("y", round5(y));
        region.put("w", round5(w));
        region.put("h", round5(h));
        return region;
    }

    private static String defaultSectionName(String qType) {
        return switch (qType) {
            case "FILL" -> "填空题";
            case "JUDGE" -> "判断题";
            case "CHOICE" -> "选择题";
            case "ANSWER" -> "解答题";
            case "EXPERIMENT" -> "实验探究题";
            case "DRAW" -> "作图题";
            case "CALC" -> "计算题";
            default -> "其他";
        };
    }

    /** 取第 idx（0 起）小题的分值：逐小题配置优先，否则沿用大题每题分 */
    private static BigDecimal subItemScoreAt(Map<String, Object> sec, int idx) {
        if (sec.get("subItems") instanceof List<?> subs && idx < subs.size()
                && subs.get(idx) instanceof Map<?, ?> sub && sub.get("score") != null) {
            return asScore(sub.get("score"));
        }
        return asScore(sec.get("score"));
    }

    private void applyPaperTotals(Paper paper, List<Map<String, Object>> cfg) {
        BigDecimal total = BigDecimal.ZERO;
        int count = 0;
        for (Map<String, Object> s : cfg) {
            int c = asInt(s.get("count"), 0);
            for (int j = 0; j < c; j++) {
                total = total.add(subItemScoreAt(s, j));
            }
            count += c;
        }
        paper.setTotalScore(total);
        paper.setQuestionCount(count);
    }

    private void saveCustomSections(Long paperId, List<Map<String, Object>> cfg) {
        sectionMapper.delete(new LambdaQueryWrapper<PaperSection>().eq(PaperSection::getPaperId, paperId));
        int no = 0;
        for (Map<String, Object> s : cfg) {
            no++;
            PaperSection ps = new PaperSection();
            ps.setPaperId(paperId);
            ps.setSectionNo(no);
            ps.setSectionName(String.valueOf(s.get("sectionName")));
            ps.setQType(String.valueOf(s.get("qType")));
            sectionMapper.insert(ps);
        }
    }

    /** 为自定义答题卡写入占位小题明细：question_id=0 不关联题库，标准答案保存在布局中 */
    private void saveCustomItems(Long paperId, List<Map<String, Object>> cfg, Map<String, PaperItem> reuse) {
        if (reuse == null) reuse = new HashMap<>();
        Set<Long> kept = new HashSet<>();
        int sectionNo = 0;
        for (Map<String, Object> s : cfg) {
            sectionNo++;
            int count = asInt(s.get("count"), 0);
            String name = String.valueOf(s.get("sectionName"));
            String qType = String.valueOf(s.get("qType"));
            for (int i = 1; i <= count; i++) {
                PaperItem it = reuse.get(sectionNo + "|" + i);
                boolean isNew = it == null;
                if (isNew) {
                    it = new PaperItem();
                    it.setPaperId(paperId);
                }
                it.setQuestionId(0L);
                it.setSectionNo(sectionNo);
                it.setSectionName(name);
                it.setQType(qType);
                it.setSortNo(i);
                it.setScore(subItemScoreAt(s, i - 1));
                if (isNew) {
                    itemMapper.insert(it);
                } else {
                    itemMapper.updateById(it);
                    if (it.getOptionOrder() != null) {
                        itemMapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<PaperItem>()
                                .eq(PaperItem::getId, it.getId())
                                .set(PaperItem::getOptionOrder, null));
                    }
                }
                kept.add(it.getId());
            }
        }
        List<PaperItem> olds = itemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                .eq(PaperItem::getPaperId, paperId));
        for (PaperItem old : olds) {
            if (old.getId() != null && !kept.contains(old.getId())) {
                itemMapper.deleteById(old.getId());
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> customSectionsOf(Map<String, Object> layout, Long paperId) {
        Object raw = layout.get("config");
        List<Map<String, Object>> out = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) {
                    out.add(new LinkedHashMap<>((Map<String, Object>) m));
                }
            }
        }
        return out;
    }

    private static Map<String, String> answersBySectionCell(Map<String, Object> layout) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Map<String, Object> c : collectCells(layout)) {
            Object ans = c.get("answer");
            if (ans == null || String.valueOf(ans).isBlank()) {
                continue;
            }
            out.put(cellAnswerKey(c), String.valueOf(ans));
        }
        return out;
    }

    /** 当前布局中已设置的全部答案（paperItemId -> 答案），用于同步已有阅卷记录的参考答案 */
    private static Map<Long, String> allAnswersOfLayout(Map<String, Object> layout) {
        Map<Long, String> out = new LinkedHashMap<>();
        for (Map<String, Object> c : collectCells(layout)) {
            Long pid = asLong(c.get("paperItemId"));
            Object ans = c.get("answer");
            if (pid != null && ans != null && !String.valueOf(ans).isBlank()) {
                out.put(pid, String.valueOf(ans));
            }
        }
        return out;
    }

    private static String cellAnswerKey(Map<String, Object> c) {
        return String.valueOf(c.get("sectionName")) + "#" + String.valueOf(c.get("qNo"));
    }

    private static void applyPreservedAnswers(Map<String, Object> layout, Map<String, String> answers) {
        if (answers == null || answers.isEmpty()) {
            return;
        }
        for (Map<String, Object> c : collectCells(layout)) {
            String ans = answers.get(cellAnswerKey(c));
            if (ans != null && !ans.isBlank()) {
                c.put("answer", ans);
            }
        }
    }

    private static boolean isCustomLayout(Map<String, Object> layout) {
        return layout != null && Boolean.TRUE.equals(layout.get("custom"));
    }

    private static int asInt(Object o, int def) {
        if (o instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(String.valueOf(o));
        } catch (Exception e) {
            return def;
        }
    }

    private static double clamp01(Double v) {
        double d = v == null ? 0 : v;
        if (Double.isNaN(d)) return 0;
        return Math.max(0, Math.min(1, d));
    }

    private static double round5(double v) {
        return Math.round(v * 100000d) / 100000d;
    }

    private static BigDecimal asScore(Object o) {
        if (o == null) return BigDecimal.ZERO;
        if (o instanceof BigDecimal bd) return bd;
        try {
            return new BigDecimal(String.valueOf(o));
        } catch (Exception e) {
            return BigDecimal.ZERO;
        }
    }

    /** 删除自定义答题卡时一并清理其背后隐藏试卷及占位明细 */
    private void deleteCustomBackingPaper(AnswerSheet sheet) {
        if (sheet == null || sheet.getPaperId() == null) {
            return;
        }
        try {
            Map<String, Object> layout = readLayout(sheet.getLayoutJson());
            if (!isCustomLayout(layout)) {
                return;
            }
            Paper paper = paperMapper.selectById(sheet.getPaperId());
            if (paper == null || !CUSTOM_PAPER_TYPE.equals(paper.getPaperType())) {
                return;
            }
            paperMapper.deleteById(paper.getId());
            itemMapper.delete(new LambdaQueryWrapper<PaperItem>().eq(PaperItem::getPaperId, paper.getId()));
            sectionMapper.delete(new LambdaQueryWrapper<PaperSection>().eq(PaperSection::getPaperId, paper.getId()));
            cleanupPaperFiles(paper.getId(), layout);
        } catch (Exception e) {
            log.warn("清理自定义答题卡关联试卷失败 sheetId={}: {}", sheet.getId(), e.getMessage());
        }
    }

    /**
     * 排版大题内容（可变密度）。
     *
     * @param dense false=舒适密度；true=紧凑密度（间距更小、判断题每行 6 题、答题框行数减一），
     *              用于把「只剩一点点内容的末页」省掉
     * @return cells / sectionHeaders / objective / subjective / pageCount / lastPageUsed(0~1)
     */
    private Map<String, Object> buildBody(Map<Integer, List<PaperItem>> bySection,
                                          Map<Long, String> noInSection,
                                          Map<Long, Integer> seqOfItem,
                                          boolean dense,
                                          Map<Integer, Map<String, Object>> styles) {
        List<Map<String, Object>> allCells = new ArrayList<>();
        List<Map<String, Object>> objCells = new ArrayList<>();
        List<Map<String, Object>> subjCells = new ArrayList<>();
        List<Map<String, Object>> heads = new ArrayList<>();

        // 排版度量：dense 时收紧行距/列数。
        // 正文起点统一下移到涂卡区（y 330~743）下方，两档一致，避免与大涂点区重叠
        int startY = INFO_Y + 470;
        int headBlock = dense ? 74 : 90;       // 大题标题占位高
        int colCount = 5;                      // 选择题每行列数
        int judgeCols = dense ? 6 : colCount;  // 判断题只需 √/× 两个涂点，可放更多列
        int cellH = dense ? 126 : 150;         // 涂卡格高
        int optionGap = 62;                    // 涂点略放大后同步拉开横向间距，避免字母拥挤
        int bubbleR = 22;                      // A/B/C/D 涂色框 40px→44px（约 3.7mm），更好涂写
        int bubbleCy = dense ? 90 : 100;       // 涂点相对格顶的 y
        int boxShrink = dense ? 12 : 20;       // 格框内收
        int gapBubble = dense ? 16 : 30;       // 涂卡大题后的间距
        int fillLineGap = dense ? 90 : 120;    // 填空横线行距（舒适档约 10.2mm）
        int gapFill = dense ? 16 : 20;         // 填空行间距
        int ansHeaderH = dense ? 62 : 72;      // 解答题题头高
        int ansLineGap = dense ? 104 : 160;    // 解答题横线行距（舒适档约 13.5mm，紧凑档约 8.8mm）
        int gapAns = dense ? 20 : 36;          // 解答题框间距
        int gapSection = dense ? 10 : 20;      // 大题之间间距
        // 续页正文起点：与首页一致，都在每页信息区+涂卡区下方
        int pageStartOff = INFO_Y + 470;
        String[] cnNums = {"一", "二", "三", "四", "五", "六", "七", "八", "九", "十"};

        int y = startY;
        int secIdx = 0;
        int page = 0;

        for (Map.Entry<Integer, List<PaperItem>> e : bySection.entrySet()) {
            List<PaperItem> group = e.getValue();
            String secName = group.get(0).getSectionName() == null
                    ? "第 " + e.getKey() + " 部分" : group.get(0).getSectionName();
            // 换页：当前页放不下「标题 + 至少一道题」时开新页（每页自带定位标记）
            if (y % PAGE_H > 0 && (y % PAGE_H) + 120 > PAGE_H - MARGIN - MARKER_SIZE && !allCells.isEmpty()) {
                page++;
                y = page * PAGE_H + pageStartOff;
            }
            Map<String, Object> head = new LinkedHashMap<>();
            head.put("sectionNo", e.getKey());
            head.put("name", (secIdx < cnNums.length ? cnNums[secIdx] : String.valueOf(secIdx + 1))
                    + "、" + secName + "（共 " + group.size() + " 小题）");
            head.put("x", MARGIN + 40);
            head.put("y", y + 50);
            head.put("page", page);
            heads.add(head);
            secIdx++;
            y += headBlock;

            String qTypeOfSection = group.get(0).getQType();
            boolean bubbleSection = "CHOICE".equals(qTypeOfSection) || "JUDGE".equals(qTypeOfSection);
            boolean fillSection = "FILL".equals(qTypeOfSection);
            Map<String, Object> style = styles == null ? null : styles.get(e.getKey());
            boolean customSize = style != null && Boolean.TRUE.equals(style.get("customSize"));
            int customSizeVal = customSize ? asInt(style.get("size"), 0) : 0;

            if (bubbleSection) {
                int cols = "JUDGE".equals(qTypeOfSection) ? judgeCols : colCount;
                if (customSizeVal > 0) {
                    int maxCols = "JUDGE".equals(qTypeOfSection) ? 10 : 8;
                    cols = Math.max(1, Math.min(maxCols, customSizeVal));
                }
                int cw = (PAGE_W - 2 * MARGIN - 80) / cols;
                for (int i = 0; i < group.size(); i++) {
                    PaperItem it = group.get(i);
                    int row = i / cols;
                    int col = i % cols;
                    int cx0 = MARGIN + 40 + col * cw;
                    int cy0 = y + row * cellH;
                    Map<String, Object> cell = new LinkedHashMap<>();
                    cell.put("paperItemId", it.getId());
                    cell.put("questionId", it.getQuestionId());
                    cell.put("qNo", noInSection.getOrDefault(it.getId(), String.valueOf(i + 1)));
                    cell.put("seq", seqOfItem.getOrDefault(it.getId(), i + 1));
                    cell.put("sectionNo", e.getKey());
                    cell.put("sectionName", secName);
                    cell.put("qType", qTypeOfSection);
                    cell.put("renderType", "bubble");
                    cell.put("score", it.getScore());
                    cell.put("box", box(cx0, cy0, cw - 20, cellH - boxShrink));
                    int optCount = "JUDGE".equals(qTypeOfSection) ? 2 : 4;
                    List<Map<String, Object>> bubbles = new ArrayList<>();
                    for (int k = 0; k < optCount; k++) {
                        String key = String.valueOf((char) ('A' + k));
                        Map<String, Object> b = new LinkedHashMap<>();
                        b.put("key", key);
                        b.put("cx", cx0 + 30 + k * optionGap);
                        b.put("cy", cy0 + bubbleCy);
                        b.put("r", bubbleR);
                        bubbles.add(b);
                    }
                    cell.put("bubbles", bubbles);
                    cell.put("page", page);
                    allCells.add(cell);
                    objCells.add(cell);
                }
                int rows = (group.size() + cols - 1) / cols;
                y += rows * cellH + gapBubble;

            } else if (fillSection) {
                // 填空题：左右两列排布 + 单/双行横线，节省版面；裁剪框按 cell 坐标走不受影响
                int fillCols = 2;
                int fillGap = 40;
                int fillCellW = (PAGE_W - 2 * MARGIN - 80 - fillGap) / fillCols;
                for (int r = 0; r < group.size(); r += fillCols) {
                    int rowH = 0;
                    for (int c = 0; c < fillCols && r + c < group.size(); c++) {
                        int lc = customSizeVal > 0 ? customSizeVal : fillLineCount(group.get(r + c).getScore());
                        rowH = Math.max(rowH, fillCellHeight(group.get(r + c).getScore(), fillLineGap, lc));
                    }
                    if ((y % PAGE_H) + rowH > PAGE_H - MARGIN - MARKER_SIZE) {
                        page++;
                        y = page * PAGE_H + pageStartOff;
                        heads.add(contHead(e.getKey(), secName, y, page));
                        y += headBlock;
                    }
                    for (int c = 0; c < fillCols && r + c < group.size(); c++) {
                        PaperItem it = group.get(r + c);
                        int cx = MARGIN + 40 + c * (fillCellW + fillGap);
                        int lines = customSizeVal > 0 ? customSizeVal : fillLineCount(it.getScore());
                        int ch = fillCellHeight(it.getScore(), fillLineGap, lines);
                        Map<String, Object> cell = new LinkedHashMap<>();
                        cell.put("paperItemId", it.getId());
                        cell.put("questionId", it.getQuestionId());
                        cell.put("qNo", noInSection.getOrDefault(it.getId(), String.valueOf(r + c + 1)));
                        cell.put("seq", seqOfItem.getOrDefault(it.getId(), 0));
                        cell.put("sectionNo", e.getKey());
                        cell.put("sectionName", secName);
                        cell.put("qType", qTypeOfSection);
                        cell.put("renderType", "fill");
                        cell.put("score", it.getScore());
                        cell.put("box", box(cx, y, fillCellW, ch));
                        cell.put("lineStartY", y + fillLineGap);
                        cell.put("lineCount", lines);
                        cell.put("lineGap", fillLineGap);
                        cell.put("page", page);
                        allCells.add(cell);
                        subjCells.add(cell);
                    }
                    y += rowH + gapFill;
                }

            } else {
                // 解答/计算/实验：整宽横线，行数随分值且不少于 4 条；作图题保留空白绘图框
                boolean drawType = "DRAW".equals(qTypeOfSection);
                int boxW = PAGE_W - 2 * MARGIN - 80;
                for (int i = 0; i < group.size(); i++) {
                    PaperItem it = group.get(i);
                    // 扣减紧凑档行数后仍然兜底到 4 条，保证任何大题的书写空间都够用
                    int lines = drawType ? 0
                            : (customSizeVal > 0 ? customSizeVal
                            : Math.max(MIN_ANSWER_LINES,
                                    answerLineCount(qTypeOfSection, it.getScore()) - (dense ? 2 : 1)));
                    int boxH = drawType
                            ? (customSizeVal > 0 ? customSizeVal * 40 : (dense ? 480 : 560))
                            : ansHeaderH + lines * ansLineGap + 16;
                    if ((y % PAGE_H) + boxH > PAGE_H - MARGIN - MARKER_SIZE) {
                        page++;
                        y = page * PAGE_H + pageStartOff;
                        heads.add(contHead(e.getKey(), secName, y, page));
                        y += headBlock;
                    }
                    Map<String, Object> cell = new LinkedHashMap<>();
                    cell.put("paperItemId", it.getId());
                    cell.put("questionId", it.getQuestionId());
                    cell.put("qNo", noInSection.getOrDefault(it.getId(), ""));
                    cell.put("seq", seqOfItem.getOrDefault(it.getId(), 0));
                    cell.put("sectionNo", e.getKey());
                    cell.put("sectionName", secName);
                    cell.put("qType", qTypeOfSection);
                    cell.put("renderType", "answer");
                    cell.put("score", it.getScore());
                    cell.put("box", box(MARGIN + 40, y, boxW, boxH));
                    cell.put("scoreBox", box(PAGE_W - MARGIN - 180, y + 8, 110, 52));
                    if (!drawType) {
                        cell.put("lineStartY", y + ansHeaderH + ansLineGap);
                        cell.put("lineCount", lines);
                        cell.put("lineGap", ansLineGap);
                        cell.put("page", page);
                    }
                    allCells.add(cell);
                    subjCells.add(cell);
                    y += boxH + gapAns;
                }
            }
            y += gapSection;
        }

        // 客观题区固定在第 1 页（仅阅卷端使用，顺序仍为 sectionNo 升序）
        Map<String, Object> objBlock = new LinkedHashMap<>();
        objBlock.put("cells", objCells);
        objBlock.put("sectionHeaders", heads);
        objBlock.put("startY", startY);

        // 主观题区（仅阅卷端使用，顺序仍为 sectionNo 升序）
        Map<String, Object> subjBlock = new LinkedHashMap<>();
        subjBlock.put("cells", subjCells);
        subjBlock.put("sectionHeaders", heads);
        subjBlock.put("startY", startY);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cells", allCells);
        out.put("sectionHeaders", heads);
        out.put("objective", objBlock);
        out.put("subjective", subjBlock);
        out.put("pageCount", page + 1);
        // 末页使用率：末页内容底部到页首的可用高度占比
        double usable = PAGE_H - MARGIN - MARKER_SIZE - pageStartOff;
        out.put("lastPageUsed", Math.max(0, (y - page * PAGE_H - pageStartOff)) / usable);
        return out;
    }

    /** 填空题横线条数：每题固定 1 条（书写空间集中在单条线上方） */
    private static int fillLineCount(BigDecimal score) {
        return 1;
    }

    /** 填空题单元高度：每条横线按 lineGap 间距，额外留出题头与底边余量 */
    private static int fillCellHeight(BigDecimal score, int lineGap, int lines) {
        int n = Math.max(1, lines);
        return n * lineGap + 40;
    }

    /** 解答/计算/实验的横线条数：4 行起步，高分题适当加到 5~6 行 */
    private static int answerLineCount(String qType, BigDecimal score) {
        double s = score == null ? 6 : score.doubleValue();
        int lines;
        if ("CALC".equals(qType)) {
            lines = s <= 4 ? 4 : (s <= 8 ? 5 : 6);
        } else if ("EXPERIMENT".equals(qType)) {
            lines = s <= 6 ? 4 : (s <= 10 ? 5 : 6);
        } else {
            lines = s <= 4 ? 4 : (s <= 8 ? 5 : 6);
        }
        return Math.max(MIN_ANSWER_LINES, Math.min(6, lines));
    }

    /** 续页的大题标题（保持题号与分值信息连续） */
    private static Map<String, Object> contHead(int sectionNo, String secName, int y, int page) {
        Map<String, Object> cont = new LinkedHashMap<>();
        cont.put("sectionNo", sectionNo);
        cont.put("name", "（续）" + secName);
        cont.put("x", MARGIN + 40);
        cont.put("y", y + 50);
        cont.put("page", page);
        return cont;
    }

    private static Map<String, Object> box(int x, int y, int w, int h) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("x", x);
        m.put("y", y);
        m.put("w", w);
        m.put("h", h);
        return m;
    }

    private static Map<String, Object> marker(int x, int y) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("x", x);
        m.put("y", y);
        m.put("size", MARKER_SIZE);
        return m;
    }

    /** 已生成答题卡的试卷 ID 列表（轻量查询，供移动端筛选试卷下拉） */
    public List<Long> paperIds() {
        return sheetMapper.selectDistinctPaperIds();
    }

    /** 某试卷最新答题卡页数（轻量查询，供移动端扫描合并判断） */
    public int pageCountOfPaper(Long paperId) {
        Integer c = paperId == null ? null : sheetMapper.selectLatestPageCount(paperId);
        return c == null ? 1 : Math.max(1, c);
    }

    public Page<AnswerSheet> list(int page, int size, String title, Long paperId,
                                  String startTime, String endTime) {
        LambdaQueryWrapper<AnswerSheet> w = new LambdaQueryWrapper<>();
        if (title != null && !title.isBlank()) {
            w.like(AnswerSheet::getTitle, title.trim());
        }
        if (paperId != null) {
            w.eq(AnswerSheet::getPaperId, paperId);
        }
        if (startTime != null && !startTime.isBlank()) {
            w.ge(AnswerSheet::getCreateTime, LocalDateTime.parse(startTime.trim() + "T00:00:00"));
        }
        if (endTime != null && !endTime.isBlank()) {
            w.le(AnswerSheet::getCreateTime, LocalDateTime.parse(endTime.trim() + "T23:59:59"));
        }
        w.orderByDesc(AnswerSheet::getId);
        Page<AnswerSheet> p = sheetMapper.selectPage(new Page<>(page, size), w);
        for (AnswerSheet s : p.getRecords()) {
            fillCustomFlag(s);
        }
        return p;
    }

    private void fillCustomFlag(AnswerSheet s) {
        if (s == null) return;
        try {
            s.setCustom(isCustomLayout(readLayout(s.getLayoutJson())));
        } catch (Exception e) {
            s.setCustom(false);
        }
    }

    public AnswerSheet get(Long id) {
        AnswerSheet s = sheetMapper.selectById(id);
        if (s == null) {
            throw new BizException("答题卡不存在");
        }
        fillCustomFlag(s);
        return s;
    }

    @Transactional(rollbackFor = Exception.class)
    public void delete(Long id) {
        gradingService.deleteBySheetIds(List.of(id));
        AnswerSheet sheet = sheetMapper.selectById(id);
        sheetMapper.deleteById(id);
        deleteCustomBackingPaper(sheet);
    }

    /**
     * 批量删除答题卡（逻辑删除，可从备份恢复），返回实际删除条数。
     * 与单个删除一致：一并删除关联阅卷记录，答题卡模板图片文件保留。
     */
    @Transactional(rollbackFor = Exception.class)
    public int batchDelete(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            throw new BizException("请先勾选要删除的答题卡");
        }
        List<Long> distinct = ids.stream().filter(Objects::nonNull).distinct().toList();
        if (distinct.isEmpty()) {
            throw new BizException("请先勾选要删除的答题卡");
        }
        gradingService.deleteBySheetIds(distinct);
        List<AnswerSheet> sheets = sheetMapper.selectBatchIds(distinct);
        int n = sheetMapper.deleteByIds(distinct);
        for (AnswerSheet s : sheets) {
            deleteCustomBackingPaper(s);
        }
        log.info("批量删除答题卡: 请求 {} 张，实际删除 {} 张，ids={}", distinct.size(), n, distinct);
        return n;
    }

    /** 统计待删除答题卡关联的阅卷记录数（删除前警告用） */
    public int countGrades(List<Long> ids) {
        return gradingService.countBySheetIds(ids);
    }

    /** 答题卡答案清单：按卷内顺序返回题目与题库当前答案，供快速设置 */
    public Map<String, Object> answerList(Long sheetId) {
        AnswerSheet sheet = get(sheetId);
        Map<String, Object> layout = readLayout(sheet.getLayoutJson());
        List<Map<String, Object>> cells = collectCells(layout);
        cells.sort(Comparator.comparingLong(c -> {
            Long s = asLong(c.get("seq"));
            return s == null ? 0L : s;
        }));

        // 自定义答题卡没有题库题目：题目来自布局 cell，标准答案保存在 cell.answer
        if (isCustomLayout(layout)) {
            Map<Long, PaperItem> itemById = itemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                    .eq(PaperItem::getPaperId, sheet.getPaperId())).stream()
                    .collect(Collectors.toMap(PaperItem::getId, i -> i, (a, b) -> a));
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Map<String, Object> c : cells) {
                Long pid = asLong(c.get("paperItemId"));
                PaperItem pi = pid == null ? null : itemById.get(pid);
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("paperItemId", c.get("paperItemId"));
                r.put("questionId", null);
                r.put("qNo", c.get("qNo"));
                r.put("seq", c.get("seq"));
                r.put("sectionNo", c.get("sectionNo"));
                r.put("sectionName", c.get("sectionName"));
                r.put("qType", c.get("qType"));
                r.put("score", pi != null ? pi.getScore() : c.get("score"));
                r.put("stem", "");
                r.put("options", "");
                Object ans = c.get("answer");
                r.put("answer", ans == null ? "" : String.valueOf(ans));
                rows.add(r);
            }
            Map<String, Object> customOut = new LinkedHashMap<>();
            customOut.put("sheetId", sheet.getId());
            customOut.put("paperId", sheet.getPaperId());
            customOut.put("title", sheet.getTitle());
            customOut.put("custom", true);
            customOut.put("items", rows);
            return customOut;
        }

        // 试卷题目的选项重排映射：答题卡页必须与试卷卷面同一顺序，
        // 否则老师按答题卡顺序更正的答案与试卷/判分口径错位
        Map<Long, PaperItem> itemById = itemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                .eq(PaperItem::getPaperId, sheet.getPaperId())).stream()
                .collect(Collectors.toMap(PaperItem::getId, i -> i, (a, b) -> a));

        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> c : cells) {
            Long qid = asLong(c.get("questionId"));
            if (qid == null) {
                continue;
            }
            Question q = questionMapper.selectById(qid);
            PaperItem it = asLong(c.get("paperItemId")) == null ? null : itemById.get(asLong(c.get("paperItemId")));
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("paperItemId", c.get("paperItemId"));
            r.put("questionId", qid);
            r.put("qNo", c.get("qNo"));
            r.put("seq", c.get("seq"));
            r.put("sectionNo", c.get("sectionNo"));
            r.put("sectionName", c.get("sectionName"));
            r.put("qType", c.get("qType"));
            r.put("score", c.get("score"));
            r.put("stem", q == null || q.getStem() == null ? "" : q.getStem());
            // 选择题按试卷卷面顺序返回选项，答案同步映射到答题卡字母
            r.put("options", q == null ? "" : sheetOrderedOptions(q, it));
            r.put("answer", q == null || q.getAnswer() == null ? "" : mapAnswerToSheet(q.getAnswer(), it, q.getQType()));
            rows.add(r);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sheetId", sheet.getId());
        out.put("paperId", sheet.getPaperId());
        out.put("title", sheet.getTitle());
        out.put("items", rows);
        return out;
    }

    /**
     * 批量保存标准答案：
     *  - 写入题库 question.answer，机器阅卷与「导出含答案」都以它为准
     *  - 同步答题卡布局里的答案快照，便于再次打开时核对
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> saveAnswers(Long sheetId, AnswerSetRequest req) {
        if (req == null || req.getItems() == null || req.getItems().isEmpty()) {
            throw new BizException("没有需要保存的答案");
        }
        AnswerSheet sheet = get(sheetId);
        Map<String, Object> layout = readLayout(sheet.getLayoutJson());
        if (isCustomLayout(layout)) {
            Map<Long, Map<String, Object>> cellByItem = new HashMap<>();
            for (Map<String, Object> c : collectCells(layout)) {
                Long pid = asLong(c.get("paperItemId"));
                if (pid != null) cellByItem.put(pid, c);
            }
            Map<Long, String> saved = new LinkedHashMap<>();
            for (AnswerSetRequest.Item it : req.getItems()) {
                Long pid = it.getPaperItemId() != null ? it.getPaperItemId() : it.getQuestionId();
                Map<String, Object> cell = pid == null ? null : cellByItem.get(pid);
                if (cell == null) {
                    continue;
                }
                String qType = String.valueOf(cell.get("qType"));
                String ans = normalizeAnswer(qType, it.getAnswer());
                syncCellAnswerByItem(layout, pid, ans);
                syncCellAnswerByItem(layout.get("objective"), pid, ans);
                syncCellAnswerByItem(layout.get("subjective"), pid, ans);
                saved.put(pid, ans);
            }
            if (saved.isEmpty()) {
                throw new BizException("没有可保存的题目");
            }
            try {
                sheet.setLayoutJson(json.writeValueAsString(layout));
            } catch (Exception e) {
                throw new BizException("答题卡布局保存失败");
            }
            sheetMapper.updateById(sheet);
            try {
                // 全量同步已有阅卷记录的参考答案（含主观题），并重判客观题
                gradingService.regradeCustomAnswers(sheet.getPaperId(), allAnswersOfLayout(layout));
            } catch (Exception e) {
                log.warn("自定义答题卡答案变更后重判失败: {}", e.getMessage());
            }
            Map<String, Object> customOut = new LinkedHashMap<>();
            customOut.put("sheetId", sheetId);
            customOut.put("updated", saved.size());
            return customOut;
        }
        // 试卷题目的选项重排映射：老师按答题卡（卷面）顺序输入答案，
        // 存题库前必须逆映射回原始选项字母——判分时 remapStandardAnswer
        // 会再把原始答案正向映射回涂点字母，闭环才一致
        Map<Long, PaperItem> itemByQ = itemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                .eq(PaperItem::getPaperId, sheet.getPaperId())).stream()
                .collect(Collectors.toMap(PaperItem::getQuestionId, i -> i, (a, b) -> a));

        Map<Long, String> answers = new LinkedHashMap<>();
        for (AnswerSetRequest.Item it : req.getItems()) {
            if (it.getQuestionId() == null) {
                continue;
            }
            Question q = questionMapper.selectById(it.getQuestionId());
            if (q == null) {
                continue;
            }
            PaperItem pi = itemByQ.get(it.getQuestionId());
            String sheetAns = normalizeAnswer(q.getQType(), it.getAnswer());
            boolean changed = !Objects.equals(
                    mapAnswerToSheet(q.getAnswer() == null ? "" : q.getAnswer(), pi, q.getQType()),
                    sheetAns);
            String bankAns = mapSheetAnswerToBank(sheetAns, pi, q.getQType());
            Question upd = new Question();
            upd.setId(q.getId());
            upd.setAnswer(bankAns);
            questionMapper.updateById(upd);
            answers.put(q.getId(), sheetAns);
            if (changed) {
                gradingService.regradeQuestion(q.getId());
            }
        }
        if (answers.isEmpty()) {
            throw new BizException("没有可保存的题目");
        }

        answers.forEach((qid, ans) -> {
            syncCellAnswer(layout, qid, ans);
            syncCellAnswer(layout.get("objective"), qid, ans);
            syncCellAnswer(layout.get("subjective"), qid, ans);
        });
        try {
            sheet.setLayoutJson(json.writeValueAsString(layout));
        } catch (Exception e) {
            throw new BizException("答题卡布局保存失败");
        }
        sheetMapper.updateById(sheet);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sheetId", sheetId);
        out.put("updated", answers.size());
        return out;
    }

    /** 按题型规范化答案：选择题统一大写，判断题统一为 √ / ×（与答题卡涂点 A/B 对应） */
    private static String normalizeAnswer(String qType, String raw) {
        String a = raw == null ? "" : raw.trim();
        if (a.isEmpty()) {
            return "";
        }
        if ("CHOICE".equals(qType)) {
            return a.replaceAll("\\s+", "").toUpperCase(Locale.ROOT);
        }
        if ("JUDGE".equals(qType)) {
            String s = a.toUpperCase(Locale.ROOT);
            if (s.equals("×") || s.equals("X") || s.contains("错") || s.contains("不正确")
                    || s.equals("F") || s.equals("FALSE") || s.equals("B")) {
                return "×";
            }
            if (s.equals("√") || s.contains("对") || s.contains("正确")
                    || s.equals("T") || s.equals("TRUE") || s.equals("A")) {
                return "√";
            }
            return a;
        }
        return a;
    }

    /** 解析 optionOrder "[2,0,3,1]"；非法/空返回 null */
    private static int[] parseOptionOrder(String s) {
        if (s == null || s.isBlank() || !s.trim().startsWith("[")) {
            return null;
        }
        try {
            String t = s.trim().substring(1, s.trim().length() - 1);
            if (t.isBlank()) {
                return null;
            }
            String[] parts = t.split(",");
            int[] order = new int[parts.length];
            for (int i = 0; i < parts.length; i++) {
                order[i] = Integer.parseInt(parts[i].trim());
                if (order[i] < 0) {
                    return null;
                }
            }
            return order;
        } catch (Exception e) {
            return null;
        }
    }

    private static int orderIndexOf(int[] order, int idx) {
        for (int i = 0; i < order.length; i++) {
            if (order[i] == idx) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 按试卷卷面顺序返回选择题选项（optionOrder[i] = 新位置 i 显示的原选项下标），
     * 字母重编为 A/B/C/D——与试卷 Word 导出（PaperExportService.orderedOptions）完全一致，
     * 保证「答题卡页看到的顺序 = 试卷卷面顺序」。解析失败原样返回。
     */
    public String sheetOrderedOptions(Question q, PaperItem it) {
        String raw = q == null ? "" : q.getOptions();
        int[] order = it == null ? null : parseOptionOrder(it.getOptionOrder());
        if (order == null || raw == null || raw.isBlank()) {
            return raw == null ? "" : raw;
        }
        try {
            List<Map<String, String>> opts = json.readValue(raw,
                    new TypeReference<List<Map<String, String>>>() {
                    });
            if (opts.isEmpty()) {
                return raw;
            }
            List<Map<String, String>> out = new ArrayList<>();
            for (int i = 0; i < order.length && i < opts.size(); i++) {
                if (order[i] >= opts.size()) {
                    return raw;
                }
                Map<String, String> m = new LinkedHashMap<>(opts.get(order[i]));
                m.put("key", String.valueOf((char) ('A' + i)));
                out.add(m);
            }
            return json.writeValueAsString(out);
        } catch (Exception e) {
            return raw;
        }
    }

    /** 题库原始答案字母 → 答题卡（卷面顺序）字母，与判分 remapStandardAnswer 同规则 */
    public static String mapAnswerToSheet(String bankAns, PaperItem it, String qType) {
        int[] order = it == null ? null : parseOptionOrder(it.getOptionOrder());
        String ans = bankAns == null ? "" : bankAns.trim();
        if (order == null || ans.isEmpty() || !"CHOICE".equals(qType)) {
            return ans;
        }
        StringBuilder sb = new StringBuilder();
        for (char c : ans.toUpperCase(Locale.ROOT).toCharArray()) {
            int idx = c - 'A';
            if (idx >= 0 && idx < order.length) {
                int p = orderIndexOf(order, idx);
                sb.append(p >= 0 ? (char) ('A' + p) : c);
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** 答题卡（卷面顺序）答案字母 → 题库原始字母（mapAnswerToSheet 的逆运算） */
    public static String mapSheetAnswerToBank(String sheetAns, PaperItem it, String qType) {
        int[] order = it == null ? null : parseOptionOrder(it.getOptionOrder());
        String ans = sheetAns == null ? "" : sheetAns.trim();
        if (order == null || ans.isEmpty() || !"CHOICE".equals(qType)) {
            return ans;
        }
        StringBuilder sb = new StringBuilder();
        for (char c : ans.toUpperCase(Locale.ROOT).toCharArray()) {
            int p = c - 'A';
            if (p >= 0 && p < order.length) {
                sb.append((char) ('A' + order[p]));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private Map<String, Object> readLayout(String layoutJson) {
        try {
            return json.readValue(layoutJson, new TypeReference<LinkedHashMap<String, Object>>() {
            });
        } catch (Exception e) {
            throw new BizException("答题卡布局解析失败");
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> collectCells(Map<String, Object> layout) {
        List<Map<String, Object>> out = new ArrayList<>();
        Object all = layout.get("cells");
        if (all instanceof List<?> list && !list.isEmpty()) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) {
                    out.add((Map<String, Object>) m);
                }
            }
            return out;
        }
        for (String key : List.of("objective", "subjective")) {
            Object block = layout.get(key);
            if (block instanceof Map<?, ?> bm && bm.get("cells") instanceof List<?> list) {
                for (Object o : list) {
                    if (o instanceof Map<?, ?> m) {
                        out.add((Map<String, Object>) m);
                    }
                }
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static void syncCellAnswer(Object block, Long questionId, String answer) {
        if (!(block instanceof Map<?, ?> bm) || !(bm.get("cells") instanceof List<?> list)) {
            return;
        }
        for (Object o : list) {
            if (o instanceof Map<?, ?> c && questionId.equals(asLong(c.get("questionId")))) {
                ((Map<String, Object>) c).put("answer", answer);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void syncCellAnswerByItem(Object block, Long paperItemId, String answer) {
        if (paperItemId == null) return;
        List<?> list = null;
        if (block instanceof Map<?, ?> bm && bm.get("cells") instanceof List<?> l) {
            list = l;
        } else if (block instanceof List<?> l) {
            list = l;
        }
        if (list == null) {
            return;
        }
        for (Object o : list) {
            if (o instanceof Map<?, ?> c && paperItemId.equals(asLong(c.get("paperItemId")))) {
                ((Map<String, Object>) c).put("answer", answer);
            }
        }
    }

    private static Long asLong(Object o) {
        if (o == null) {
            return null;
        }
        if (o instanceof Number n) {
            return n.longValue();
        }
        try {
            return Long.parseLong(String.valueOf(o));
        } catch (Exception e) {
            return null;
        }
    }

    /** 当前小题明细的分值表（paperItemId -> 分值），用于同步已有阅卷记录的满分 */
    private static Map<Long, BigDecimal> scoresByItems(List<PaperItem> items) {
        Map<Long, BigDecimal> out = new LinkedHashMap<>();
        if (items != null) {
            for (PaperItem it : items) {
                if (it.getId() != null && it.getScore() != null) {
                    out.put(it.getId(), it.getScore());
                }
            }
        }
        return out;
    }

    /**
     * 在内存中绘制答题卡预览图（PNG），供前端直接展示/打印
     */
    /** 在每页顶部中央绘制机器可读页码（二进制方块，1-based 页码），供阅卷自动判定页码 */
    private void drawPageCode(Graphics2D g, Map<?, ?> layout, int page, int oy) {
        Map<?, ?> pc = (Map<?, ?>) layout.get("pageCode");
        if (pc == null) {
            return;
        }
        int bits = ((Number) pc.get("bits")).intValue();
        int size = ((Number) pc.get("size")).intValue();
        int gap = ((Number) pc.get("gap")).intValue();
        int x0 = ((Number) pc.get("x")).intValue();
        int y0 = ((Number) pc.get("y")).intValue() + oy;
        int value = page + 1;
        for (int i = 0; i < bits; i++) {
            int x = x0 + i * (size + gap);
            boolean on = ((value >> (bits - 1 - i)) & 1) == 1;
            if (on) {
                g.setColor(Color.BLACK);
                g.fillRect(x, y0, size, size);
            } else {
                g.setColor(new Color(190, 190, 190));
                g.drawRect(x, y0, size - 1, size - 1);
            }
        }
        g.setColor(Color.BLACK);
    }

    public BufferedImage renderPreview(AnswerSheet sheet, int scale) {
        // 主观题放不下时会续页，先把页数读出来才能确定画布高度
        int pageCount = 1;
        Map<?, ?> pre = null;
        try {
            pre = json.readValue(sheet.getLayoutJson(), Map.class);
            pageCount = Math.max(1, num(pre.get("pageCount")));
        } catch (Exception ignore) {
            // 解析失败时按单页绘制
        }
        int totalH = PAGE_H * pageCount;

        BufferedImage img = new BufferedImage(PAGE_W / scale, totalH / scale, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, img.getWidth(), img.getHeight());
        g.scale(1.0 / scale, 1.0 / scale);

        try {
            Map<?, ?> layout = pre;

            // 定位标记 / 页码 / 信息区：每页都绘制（含首页），多页扫描时逐页都能归并为同一考生
            Map<?, ?> info = (Map<?, ?>) layout.get("info");
            List<?> markers = (List<?>) layout.get("markers");
            g.setColor(Color.BLACK);
            for (int p = 0; p < pageCount; p++) {
                int oy = p * PAGE_H;
                if (markers != null) {
                    for (Object o : markers) {
                        Map<?, ?> m = (Map<?, ?>) o;
                        g.fillRect(num(m.get("x")), num(m.get("y")) + oy,
                                num(m.get("size")), num(m.get("size")));
                    }
                }
                if (pageCount > 1) {
                    g.setFont(cjkFont(Font.PLAIN, 28));
                    g.drawString("第 " + (p + 1) + " / " + pageCount + " 页",
                            PAGE_W - MARGIN - 220, PAGE_H - MARGIN - 40 + oy);
                    g.setColor(Color.BLACK);
                }
                // 机器可读页码标识：二进制方块编码 1-based 页码，位于每页顶部中央
                drawPageCode(g, layout, p, oy);

                // 信息区：姓名 / 班级 / 手写考号格（旧版布局兼容涂卡区），每页复刻，
                // 多页答题卡的任何一页扫描后都能识别考生
                if (info != null) {
                    g.setFont(cjkFont(Font.PLAIN, 34));
                    Map<?, ?> nb = (Map<?, ?>) info.get("nameBox");
                    Map<?, ?> cb = (Map<?, ?>) info.get("classBox");
                    Map<?, ?> hb = (Map<?, ?>) info.get("idHandBox");
                    int digits = num(info.get("idDigits"));
                    if (nb != null) {
                        g.drawString("姓名：________________", num(nb.get("x")), num(nb.get("y")) + 60 + oy);
                    }
                    if (cb != null) {
                        g.drawString("班级：____________", num(cb.get("x")), num(cb.get("y")) + 60 + oy);
                    }

                    // 考号涂卡区：每位一列 0-9，共 4 位（紧凑尺寸，识别以涂卡区为准）
                    if (info.get("idBubbleStartX") != null) {
                        int startY = num(info.get("idStartY"));
                        int bx0 = num(info.get("idBubbleStartX"));
                        int gx = num(info.get("idBubbleGapX"));
                        int gy = num(info.get("idBubbleGapY"));
                        int r = num(info.get("idBubbleR"));
                        Map<?, ?> db = (Map<?, ?>) info.get("idDigitBox");
                        g.setFont(cjkFont(Font.PLAIN, 26));
                        // 标题画在最高一行涂点的上方，留出与涂点的间距，避免文字与圆重叠
                        g.drawString("考号涂卡", num(db.get("x")), num(db.get("y")) - r - 16 + oy);
                        for (int d = 0; d < digits; d++) {
                            for (int n = 0; n < 10; n++) {
                                int cy = startY + n * gy + oy;
                                g.drawRect(bx0 + d * gx - r, cy - r, r * 2, r * 2);
                                g.setFont(cjkFont(Font.PLAIN, 22));
                                g.drawString(String.valueOf(n), bx0 + d * gx - 6, cy + 8);
                            }
                        }
                    }

                    // 考号手写格：一排方框供手写考号，OCR 识别 + 人工核对都以它为准
                    if (hb != null) {
                        int hx = num(hb.get("x"));
                        int hy = num(hb.get("y"));
                        g.setFont(cjkFont(Font.PLAIN, 28));
                        g.drawString("考号", hx, hy + 40 + oy);
                        for (int d = 0; d < digits; d++) {
                            int sqx = hx + 90 + d * 80;
                            g.drawRect(sqx, hy + oy, 64, 64);
                        }
                    }
                    g.setColor(Color.BLACK);
                }
            }

            // 标题
            g.setFont(cjkFont(Font.BOLD, 64));
            String title = sheet.getTitle();
            int tw = g.getFontMetrics().stringWidth(title);
            g.drawString(title, (PAGE_W - tw) / 2, MARGIN + 100);
            // 统一按 sectionNo 升序渲染所有大题（新布局用 layout.cells；
            // 旧布局没有该字段时回退到「先客观后主观」的两段式，保证兼容）
            List<?> renderCells;
            Object cellsField = layout.get("cells");
            if (cellsField instanceof List<?>) {
                renderCells = (List<?>) cellsField;
                drawSectionHeaders(g, layout.get("sectionHeaders"));
            } else {
                List<Object> merged = new ArrayList<>();
                Map<?, ?> obj = (Map<?, ?>) layout.get("objective");
                Map<?, ?> subj = (Map<?, ?>) layout.get("subjective");
                if (obj != null) {
                    drawSectionHeaders(g, obj.get("sectionHeaders"));
                    if (obj.get("cells") instanceof List<?>) {
                        merged.addAll((List<?>) obj.get("cells"));
                    }
                }
                if (subj != null) {
                    drawSectionHeaders(g, subj.get("sectionHeaders"));
                    if (subj.get("cells") instanceof List<?>) {
                        merged.addAll((List<?>) subj.get("cells"));
                    }
                }
                renderCells = merged;
            }

            for (Object o : renderCells) {
                if (!(o instanceof Map<?, ?> c)) {
                    continue;
                }
                Map<?, ?> box = (Map<?, ?>) c.get("box");
                if (box == null) {
                    continue;
                }
                // 渲染类型：新布局直接用 renderType 字段；旧布局按题型推断
                Object rt = c.get("renderType");
                String renderType = rt == null
                        ? ("CHOICE".equals(String.valueOf(c.get("qType")))
                                || "JUDGE".equals(String.valueOf(c.get("qType"))) ? "bubble" : "answer")
                        : String.valueOf(rt);
                boolean bubble = "bubble".equals(renderType);
                if (bubble) {
                    // 涂卡格
                    g.setColor(new Color(0xDD, 0xDD, 0xDD));
                    g.drawRect(num(box.get("x")), num(box.get("y")), num(box.get("w")), num(box.get("h")));
                    g.setColor(Color.BLACK);
                    g.setFont(cjkFont(Font.BOLD, 34));
                    g.drawString(c.get("qNo") + ".", num(box.get("x")) + 15, num(box.get("y")) + 62);
                    List<?> bubbles = (List<?>) c.get("bubbles");
                    if (bubbles != null) {
                        boolean judge = "JUDGE".equals(String.valueOf(c.get("qType")));
                        for (Object bo : bubbles) {
                            Map<?, ?> b = (Map<?, ?>) bo;
                            int cx = num(b.get("cx")), cy = num(b.get("cy")), rr = num(b.get("r"));
                            g.drawRect(cx - rr, cy - rr, rr * 2, rr * 2);
                            String label = judge
                                    ? ("A".equals(String.valueOf(b.get("key"))) ? "√" : "×")
                                    : String.valueOf(b.get("key"));
                            g.setFont(cjkFont(Font.PLAIN, 24));
                            g.drawString(label, cx - 8, cy + 9);
                        }
                    }
                } else {
                    // 主观题：填空用两列横线；解答/计算/实验用整宽横线；旧布局无横线时回退为空白框
                    int bx = num(box.get("x"));
                    int by = num(box.get("y"));
                    int bw = num(box.get("w"));
                    int bh = num(box.get("h"));
                    boolean fill = "fill".equals(renderType);
                    int lines = c.get("lineCount") == null ? 0 : num(c.get("lineCount"));
                    int gap = c.get("lineGap") == null ? 100 : num(c.get("lineGap"));
                    int lineStart = c.get("lineStartY") == null ? by + 72 : num(c.get("lineStartY"));

                    g.setColor(new Color(0xDD, 0xDD, 0xDD));
                    g.drawRect(bx, by, bw, bh);

                    g.setColor(Color.BLACK);
                    g.setFont(cjkFont(Font.BOLD, fill ? 32 : 34));
                    Object score = c.get("score");
                    String scoreStr = fill || score == null ? ""
                            : ("（" + new BigDecimal(score.toString()).stripTrailingZeros().toPlainString() + "分）");
                    g.drawString(c.get("qNo") + "." + scoreStr, bx + 18, by + 46);

                    // 作答横线：浅灰细线，不干扰扫描与二值化
                    if (lines > 0) {
                        g.setColor(new Color(0xBB, 0xBB, 0xBB));
                        g.setStroke(new BasicStroke(2f));
                        int x1 = fill ? bx + 62 : bx + 16;
                        int x2 = bx + bw - 16;
                        for (int k = 0; k < lines; k++) {
                            int ly = lineStart + k * gap;
                            g.drawLine(x1, ly, x2, ly);
                        }
                        g.setStroke(new BasicStroke(1f));
                        g.setColor(Color.BLACK);
                    }

                    if (!fill) {
                        Map<?, ?> sb = (Map<?, ?>) c.get("scoreBox");
                        if (sb != null) {
                            g.setColor(new Color(0xDD, 0xDD, 0xDD));
                            g.drawRect(num(sb.get("x")), num(sb.get("y")), num(sb.get("w")), num(sb.get("h")));
                            g.setColor(Color.GRAY);
                            g.setFont(cjkFont(Font.PLAIN, 24));
                            g.drawString("得分", num(sb.get("x")) + 8, num(sb.get("y")) + 36);
                            g.setColor(Color.BLACK);
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.error("绘制答题卡失败", e);
        }
        g.dispose();
        return img;
    }

    /** 只渲染指定页（0 起），供浏览器按 A4 逐页打印 */
    public BufferedImage renderPage(AnswerSheet sheet, int pageIndex, int scale) {
        BufferedImage all = renderPreview(sheet, scale);
        int pageH = PAGE_H / scale;
        int y = pageIndex * pageH;
        if (pageIndex < 0 || y >= all.getHeight()) {
            return null;
        }
        int h = Math.min(pageH, all.getHeight() - y);
        return all.getSubimage(0, y, all.getWidth(), h);
    }

    /**
     * 生成按 A4 分页的多页 PDF：每页答题卡对应一张 A4 页，直接交给打印机即可逐页输出，
     * 避免把整张长图压进一页导致换行错位。
     */
    public byte[] renderPdf(AnswerSheet sheet) {
        int pageCount = 1;
        try {
            Map<?, ?> pre = json.readValue(sheet.getLayoutJson(), Map.class);
            pageCount = Math.max(1, num(pre.get("pageCount")));
        } catch (Exception ignore) {
            // 解析失败时按单页处理
        }
        try (PDDocument doc = new PDDocument()) {
            for (int i = 0; i < pageCount; i++) {
                BufferedImage pageImg = renderPage(sheet, i, 1);
                if (pageImg == null) {
                    continue;
                }
                PDPage page = new PDPage(PDRectangle.A4);
                doc.addPage(page);
                PDImageXObject img = LosslessFactory.createFromImage(doc, pageImg);
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                    PDRectangle box = page.getMediaBox();
                    cs.drawImage(img, 0, 0, box.getWidth(), box.getHeight());
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            return out.toByteArray();
        } catch (Exception e) {
            throw new BizException("答题卡 PDF 生成失败：" + e.getMessage());
        }
    }

    /** 画出各分区标题（一、选择题 等），让答题卡与试卷的大题结构一一对应 */
    private static void drawSectionHeaders(Graphics2D g, Object headers) {
        if (!(headers instanceof List<?> list)) {
            return;
        }
        g.setColor(Color.BLACK);
        g.setFont(cjkFont(Font.BOLD, 36));
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) {
                continue;
            }
            g.drawString(String.valueOf(m.get("name")), num(m.get("x")), num(m.get("y")));
        }
    }

    /**
     * 选择系统里可用的中文字体。
     *
     * 此前答题卡中文写死 "Microsoft YaHei"（微软雅黑），
     * 没有安装该字体的 Linux 服务器会回退到无中文字形映射的逻辑字体，
     * 预览/导出的答题卡整片中文显示不出来（本地 Windows 正常、云上空白的原因）。
     * 这里按候选列表挑一个系统真实存在的中文字体；都没有时退回 SansSerif。
     */
    private static volatile Font cjkBase;

    private static Font cjkFont(int style, int size) {
        if (cjkBase == null) {
            synchronized (AnswerSheetService.class) {
                if (cjkBase == null) {
                    String[] candidates = {
                            "Microsoft YaHei", "微软雅黑", "SimHei", "黑体",
                            "WenQuanYi Micro Hei", "WenQuanYi Zen Hei",
                            "Noto Sans CJK SC", "Source Han Sans SC",
                            "PingFang SC", "Arial Unicode MS"
                    };
                    Font picked = null;
                    try {
                        Set<String> names = new HashSet<>(Arrays.asList(
                                GraphicsEnvironment.getLocalGraphicsEnvironment()
                                        .getAvailableFontFamilyNames()));
                        for (String c : candidates) {
                            if (names.contains(c)) {
                                picked = new Font(c, Font.PLAIN, 100);
                                break;
                            }
                        }
                    } catch (Exception e) {
                        log.warn("枚举系统字体失败，使用默认字体: {}", e.getMessage());
                    }
                    cjkBase = picked != null ? picked : new Font(Font.SANS_SERIF, Font.PLAIN, 100);
                }
            }
        }
        return cjkBase.deriveFont(style, (float) size);
    }

    private static int num(Object o) {
        return o == null ? 0 : ((Number) o).intValue();
    }
}
