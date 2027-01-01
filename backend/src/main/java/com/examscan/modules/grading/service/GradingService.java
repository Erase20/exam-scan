package com.examscan.modules.grading.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.examscan.common.BizException;
import com.examscan.modules.answer.entity.AnswerSheet;
import com.examscan.modules.answer.mapper.AnswerSheetMapper;
import com.examscan.modules.grading.entity.GradeSheet;
import com.examscan.modules.grading.mapper.GradeSheetMapper;
import com.examscan.modules.paper.entity.Paper;
import com.examscan.modules.paper.entity.PaperItem;
import com.examscan.modules.paper.mapper.PaperItemMapper;
import com.examscan.modules.paper.mapper.PaperMapper;
import com.examscan.modules.question.entity.Question;
import com.examscan.modules.question.mapper.QuestionMapper;
import com.examscan.modules.scan.service.OcrClient;
import com.examscan.modules.student.entity.Student;
import com.examscan.modules.student.service.StudentService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.stream.Collectors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 答题卡阅卷服务
 *
 * 流程：
 *  1. 扫描件 -> 依据四角定位标记做透视变换，把图像"拉正"回标准 A4 坐标系
 *  2. 在客观题区域，对每个涂点计算"填充率"（暗像素占比）
 *  3. 取填充率最高的涂点作为作答；若多个涂点都超过阈值 -> 判为多涂，记 0 分并标记异常
 *  4. 与标准答案比对，按每题分值得分
 *  5. 主观题按答题框裁剪出图片，交给人工/后续 OCR 复核，先给 0 分占位
 *  6. 汇总得分，输出逐题判分明细
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GradingService {

    private final GradeSheetMapper gradeSheetMapper;
    private final AnswerSheetMapper sheetMapper;
    private final PaperMapper paperMapper;
    private final PaperItemMapper itemMapper;
    private final QuestionMapper questionMapper;
    private final ObjectMapper json = new ObjectMapper();
    private final OcrClient ocrClient;
    private final StudentService studentService;

    /**
     * OCR 并行调用线程池（daemon 线程）：手机阅卷时信息区 3 个字段、每道主观题的 OCR
     * 原先串行执行，一张卡要发 5~15 次顺序 HTTP 请求，耗时 10 秒以上；
     * 并发 4 路调用后单卡识别可控制在 3~5 秒。
     */
    private final ExecutorService ocrPool = Executors.newFixedThreadPool(6, r -> {
        Thread t = new Thread(r, "ocr-call");
        t.setDaemon(true);
        return t;
    });

    @Value("${exam-scan.storage.root:./data/storage}")
    private String storageRoot;

    /** 涂点判定阈值：暗像素占比（未涂点因印刷字母约 0.2~0.45，涂黑约 0.8+；铅笔轻涂手机拍照后偏浅，阈值放宽） */
    private static final double FILL_THRESHOLD = 0.45;
    /** 多涂判定：第二高涂点 ≥50% 且 ≥ 最高涂点的 60% 才算多涂，否则视为误碰 */
    private static final double MULTI_THRESHOLD = 0.5;
    /** 相对判定兜底：某涂点比同题其他涂点平均灰度暗 ≥40，且自身平均灰度 ≤190（排除脏污背景），认定为轻涂 */
    private static final int REL_GRAY_DIFF = 40;
    private static final int REL_MAX_MEAN = 190;

    /** 兼容旧调用：默认全部 OCR 模式 */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> grade(byte[] imageBytes, Long paperId, Long sheetId) {
        return grade(imageBytes, paperId, sheetId, "ocr", null, null);
    }

    /**
     * @param mode "ocr"=全部 OCR（客观题涂点 + 主观题手写 OCR + 信息区 OCR）；
     *             "fast"=快速截图模式（主观题作答区不做 OCR，只保留截图人工判分）。
     *             两种模式都会对姓名/班级/考号三字段做 OCR，考生信息识别与模式无关。
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> grade(byte[] imageBytes, Long paperId, Long sheetId, String mode,
                                  Integer pageIndexParam, Long mergeInto) {
        boolean useOcr = !"fast".equalsIgnoreCase(mode);
        long t0 = System.currentTimeMillis();
        Paper paper = paperMapper.selectById(paperId);
        if (paper == null) {
            throw new BizException("试卷不存在");
        }
        AnswerSheet sheet;
        if (sheetId != null) {
            sheet = sheetMapper.selectById(sheetId);
        } else {
            List<AnswerSheet> list = sheetMapper.selectList(new LambdaQueryWrapper<AnswerSheet>()
                    .eq(AnswerSheet::getPaperId, paperId).orderByDesc(AnswerSheet::getId).last("limit 1"));
            sheet = list.isEmpty() ? null : list.get(0);
        }
        if (sheet == null) {
            throw new BizException("该试卷还没有答题卡模板，请先生成答题卡");
        }

        BufferedImage img;
        try {
            // 走 EXIF 修正读取：手机竖拍照片横向存储，不转正则四角方位全错、判分错位
            img = ExifImageReader.read(imageBytes);
        } catch (Exception e) {
            throw new BizException("图片读取失败: " + e.getMessage());
        }
        if (img == null) {
            throw new BizException("无法解析答题卡图片");
        }

        Map<?, ?> layout;
        try {
            layout = json.readValue(sheet.getLayoutJson(), Map.class);
        } catch (Exception e) {
            throw new BizException("答题卡布局解析失败");
        }

        int pageW = num(layout.get("pageWidth"), 2480);
        int pageH = num(layout.get("pageHeight"), 3508);

        // 1. 透视校正到标准尺寸
        BufferedImage norm = PerspectiveCorrector.normalize(img, pageW, pageH, layout);
        long tCorrect = System.currentTimeMillis();
        log.info("阅卷计时 paperId={} 模式={} 图片{}x{} 透视校正 {}ms", paperId, mode, img.getWidth(), img.getHeight(), tCorrect - t0);

        // 2. 逐题识别涂点
        List<PaperItem> items = itemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                .eq(PaperItem::getPaperId, paperId).orderByAsc(PaperItem::getSortNo));
        Map<Long, Question> qMap = new HashMap<>();
        List<Long> qIds = items.stream().map(PaperItem::getQuestionId).filter(Objects::nonNull).distinct().toList();
        if (!qIds.isEmpty()) {
            for (Question q : questionMapper.selectList(new LambdaQueryWrapper<Question>().in(Question::getId, qIds))) {
                qMap.put(q.getId(), q);
            }
        }

        // 判定当前扫描图是第几页，从而选用对应页的答题卡模板（cells）识别：
        // 1) 显式传入优先（前端「继续扫描下一页」会按待扫页序传入）；
        // 2) 合并到已有记录的后续页：按「尚未扫描的下一页」模板识别，
        //    避免页码标识拍照识别失败时一直沿用第一页模板；
        // 3) 其余读取每页顶部机器可读页码标识。
        int pageCount = sheetPageCount(sheet);
        // 归并目标有效性校验：只有「多页答题卡」且目标为同试卷同答题卡、仍有未扫描页时才允许合并；
        // 单页答题卡每张都必须新建记录，避免下一位学生的答题卡被追加到上一位学生记录里。
        boolean askedMerge = mergeInto != null;
        Integer effectivePageParam = pageIndexParam;
        GradeSheet mergeTarget = null;
        if (mergeInto != null) {
            mergeTarget = gradeSheetMapper.selectById(mergeInto);
            boolean invalid = mergeTarget == null
                    || !Objects.equals(mergeTarget.getPaperId(), paperId)
                    || (mergeTarget.getSheetId() != null && !Objects.equals(mergeTarget.getSheetId(), sheet.getId()))
                    || pageCount <= 1
                    || scannedPageIndices(mergeTarget.getId()).size() >= pageCount;
            if (invalid) {
                log.info("忽略无效归并目标 mergeInto={}（不存在/不匹配/单页/已收齐），按新记录处理", mergeInto);
                mergeInto = null;
                mergeTarget = null;
                if (askedMerge) effectivePageParam = null;
            }
        }
        int expectedNext = mergeInto != null ? nextUnscannedPage(mergeInto, pageCount) : -1;
        int detectedPage = -1;
        int pageIndex;
        if (effectivePageParam != null) {
            pageIndex = effectivePageParam;
        } else if (mergeInto != null) {
            // 合并到已有记录时，先用图上机器页码标识核对拍的是哪一页：
            // 若拍到的是已扫过的页（例如误拍下一位学生首页），不能当成「下一页」合并；
            // 页码标识读不出时才按待扫下一页模板兜底。
            detectedPage = PerspectiveCorrector.detectPage(norm, layout);
            pageIndex = (detectedPage >= 0 && detectedPage < pageCount) ? detectedPage : expectedNext;
        } else {
            pageIndex = PerspectiveCorrector.detectPage(norm, layout);
        }
        if (pageIndex < 0) pageIndex = 0;
        if (pageIndex >= pageCount) pageIndex = pageCount - 1;
        // 合并页重复检查：该页题目若已存在于目标记录（重复扫描/误传归并），不合并，改为新建记录
        if (mergeInto != null && mergeTarget != null && mergeTarget.getDetailJson() != null) {
            Set<Long> pageItemIds = new HashSet<>();
            for (Object o : pageCellsOf(layout, pageIndex, pageH)) {
                if (o instanceof Map<?, ?> c && c.get("paperItemId") instanceof Number n) {
                    pageItemIds.add(n.longValue());
                }
            }
            if (detailContainsAny(mergeTarget.getDetailJson(), pageItemIds)) {
                boolean keepDetected = effectivePageParam != null || (detectedPage >= 0 && detectedPage < pageCount);
                log.info("归并目标 {} 已包含第 {} 页题目，按新记录处理（保留页号={}）", mergeInto, pageIndex + 1, keepDetected);
                mergeInto = null;
                mergeTarget = null;
                if (!keepDetected) pageIndex = 0;
            }
        }
        log.info("阅卷页模板 paperId={} sheetId={} 第 {}/{} 页（显式={}，归并目标={}，期望下一页={}）",
                paperId, sheet.getId(), pageIndex + 1, pageCount, pageIndexParam, mergeInto, expectedNext);
        // 只处理属于当前页的题，并把全局 y 坐标减去 pageIndex*pageH，
        // 使涂点/作答框落在校正后的单页图范围内（否则第二页及以后的题会判到图外）
        List<?> cells = pageCellsOf(layout, pageIndex, pageH);
        Map<String, Object> pageLayout = new LinkedHashMap<>();
        pageLayout.put("cells", cells);

        // 信息区（姓名/班级/手写考号）每页都绘制：先识别本页考生信息，
        // 用于「根据姓名/班级/考号识别考生」与多页答题卡的自动归并。
        // 信息区布局坐标是首页坐标系，当前页要按页号平移
        boolean ocrReady = ocrClient.isAvailable();
        int infoYOff = pageIndex * pageH;
        // 显式合并到已有记录的后续页：考生信息已在首页识别并人工核对过，
        // 跳过本页信息区 OCR（2~3 次模型推理），多页扫描明显提速且不损信息
        long tInfoStart = System.currentTimeMillis();
        String[] pageStudent;
        // 涂卡考号（4 位涂点，纯像素统计毫秒级）先用起来：
        // 命中 4~8 位完整考号时无需再花 3~23 秒跑手写 OCR，直接省掉整个 OCR 阶段；
        // 未命中才回退到手写 OCR（姓名/班级恒为空串，由考号查考生库回填）。
        String bubbleNo = layoutStudentNo(layout, norm);
        if (bubbleNo != null && bubbleNo.matches("\\d{4,8}")) {
            pageStudent = new String[]{bubbleNo, "", ""};
        } else {
            pageStudent = mergeInto != null
                    ? new String[]{"", "", ""}
                    : ocrStudentInfo(layout, norm, ocrReady, infoYOff);
        }
        log.info("阅卷计时 paperId={} 考生识别 {}ms（涂卡{}）", paperId,
                System.currentTimeMillis() - tInfoStart, bubbleNo != null ? bubbleNo : "未命中");

        // 未显式指定合并目标时，只有多页答题卡才按考号/姓名自动归并：
        // 同一考生已有多页阅卷记录且尚未包含本页题目时，把本页明细合并进去；
        // 单页答题卡一律每张新建一条记录。
        if (mergeInto == null && pageCount > 1) {
            Long autoTarget = findAutoMergeTarget(sheet.getId(), pageStudent, cells);
            if (autoTarget != null) {
                log.info("第 {} 页自动归并到阅卷记录 {}：考号={}，姓名={}",
                        pageIndex + 1, autoTarget, pageStudent[0], pageStudent[1]);
                mergeInto = autoTarget;
            }
        }

        List<Map<String, Object>> details = new ArrayList<>();
        BigDecimal objectiveScore = BigDecimal.ZERO;
        BigDecimal fullScore = BigDecimal.ZERO;
        int correctCount = 0;
        int wrongCount = 0;
        int blankCount = 0;
        int multiCount = 0;

        for (PaperItem it : items) {
            fullScore = fullScore.add(it.getScore() == null ? BigDecimal.ZERO : it.getScore());
        }

        for (Object o : cells) {
            Map<?, ?> cell = (Map<?, ?>) o;
            if (!isChoiceOrJudge(cell)) {
                continue;
            }
            long paperItemId = num(cell.get("paperItemId"), 0);
            PaperItem it = items.stream().filter(i -> i.getId().longValue() == paperItemId).findFirst().orElse(null);
            if (it == null) {
                continue;
            }
            Question q = qMap.get(it.getQuestionId());

            // 计算每个涂点的暗像素占比与平均灰度（铅笔涂色经手机拍照灰度偏高，需辅助相对比较）
            List<?> bubbles = (List<?>) cell.get("bubbles");
            Map<String, Double> fills = new LinkedHashMap<>();
            Map<String, double[]> stats = new LinkedHashMap<>();
            if (bubbles != null) {
                for (Object bo : bubbles) {
                    Map<?, ?> b = (Map<?, ?>) bo;
                    double[] st = bubbleStat(norm, num(b.get("cx"), 0), num(b.get("cy"), 0), num(b.get("r"), 20));
                    stats.put(String.valueOf(b.get("key")), st);
                    fills.put(String.valueOf(b.get("key")), Math.round(st[0] * 1000) / 1000.0);
                }
            }

            // 按填充率降序，取最高的两个涂点
            List<Map.Entry<String, Double>> sorted = new ArrayList<>(fills.entrySet());
            sorted.sort(Map.Entry.<String, Double>comparingByValue().reversed());
            double topFill = sorted.isEmpty() ? 0 : sorted.get(0).getValue();
            double secondFill = sorted.size() > 1 ? sorted.get(1).getValue() : 0;

            // 认定涂了：绝对填充率达标且「显著高于次高涂点」（防阴影/脏污把未涂点抬过阈值）；
            // 或相对兜底——整题都涂得浅时，取平均灰度明显比其余更暗的那个涂点
            String pickKey = sorted.isEmpty() ? null : sorted.get(0).getKey();
            boolean marked = pickKey != null && topFill >= FILL_THRESHOLD
                    && (topFill >= 0.6 || topFill - secondFill >= 0.18);
            if (!marked && stats.size() >= 2) {
                double sumMean = 0;
                String minKey = null;
                double minMean = Double.MAX_VALUE;
                for (Map.Entry<String, double[]> en : stats.entrySet()) {
                    sumMean += en.getValue()[1];
                    if (en.getValue()[1] < minMean) {
                        minMean = en.getValue()[1];
                        minKey = en.getKey();
                    }
                }
                double avgOthers = (sumMean - minMean) / (stats.size() - 1);
                if (avgOthers - minMean >= REL_GRAY_DIFF && minMean <= REL_MAX_MEAN) {
                    marked = true;
                    pickKey = minKey;   // 轻涂时暗像素占比可能为 0，按灰度最暗的涂点为准
                }
            }

            String studentAns = "";
            // 自定义答题卡没有题库题目（q 为空），标准答案取自布局 cell.answer
            String rawStandard = q != null && q.getAnswer() != null ? q.getAnswer()
                    : (cell.get("answer") == null ? "" : String.valueOf(cell.get("answer")));
            String standard = normalizeAnswer(rawStandard);
            // 判断题标准答案 √/× 映射为涂点 A/B
            if ("JUDGE".equals(it.getQType())) {
                if (standard.contains("√") || standard.contains("对") || standard.contains("正确")) {
                    standard = "A";
                } else if (standard.contains("×") || standard.contains("错")) {
                    standard = "B";
                }
            }
            // 选择题选项随机重排后，标准答案同步映射到新的涂点字母
            standard = remapStandardAnswer(standard, it.getOptionOrder());
            String verdict;
            BigDecimal got;

            if (!marked) {
                verdict = "BLANK";
                got = BigDecimal.ZERO;
                blankCount++;
            } else {
                // 一律以认定的涂点（正常=填充率最高，轻涂=灰度最暗）作为学生答案。
                // 多涂/少涂不影响计分：答案对即计分；多涂仅在 multi 计数中提示，供教师留意
                studentAns = pickKey;
                boolean ok = standard.equals(studentAns) || standard.contains(studentAns);
                verdict = ok ? "CORRECT" : "WRONG";
                got = ok ? it.getScore() : BigDecimal.ZERO;
                if (ok) {
                    correctCount++;
                } else {
                    wrongCount++;
                }
                if (secondFill >= MULTI_THRESHOLD && secondFill >= topFill * 0.6) {
                    multiCount++;   // 仅提示，不扣分
                }
            }
            objectiveScore = objectiveScore.add(got);

            Map<String, Object> d = new LinkedHashMap<>();
            d.put("paperItemId", it.getId());
            d.put("questionId", it.getQuestionId());
            d.put("page", pageIndex);
            // 题号取答题卡布局里算好的（大题内序号，与试卷一致），旧布局没有该字段时退回原卷题号
            d.put("qNo", cellNo(cell, q));
            d.put("sectionName", it.getSectionName() == null ? "" : it.getSectionName());
            d.put("qType", it.getQType());
            d.put("standardAnswer", standard);
            d.put("studentAnswer", studentAns);
            d.put("fills", fills);
            d.put("verdict", verdict);
            d.put("score", it.getScore());
            d.put("gotScore", got);
            details.add(d);
        }

        // 3. 主观题占位（待人工/OCR 复核）
        Map<?, ?> subj = (Map<?, ?>) layout.get("subjective");
        List<?> subjCells = cells;
        BigDecimal subjectiveFull = BigDecimal.ZERO;
        for (Object o : subjCells) {
            Map<?, ?> cell = (Map<?, ?>) o;
            if (isChoiceOrJudge(cell)) {
                continue;
            }
            long paperItemId = num(cell.get("paperItemId"), 0);
            PaperItem it = items.stream().filter(i -> i.getId().longValue() == paperItemId).findFirst().orElse(null);
            if (it == null) {
                continue;
            }
            Question q = qMap.get(it.getQuestionId());
            subjectiveFull = subjectiveFull.add(it.getScore() == null ? BigDecimal.ZERO : it.getScore());
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("paperItemId", it.getId());
            d.put("questionId", it.getQuestionId());
            d.put("page", pageIndex);
            d.put("qNo", cellNo(cell, q));
            d.put("sectionName", it.getSectionName() == null ? "" : it.getSectionName());
            d.put("qType", it.getQType());
            d.put("standardAnswer", q != null ? (q.getAnswer() == null ? "" : q.getAnswer())
                    : (cell.get("answer") == null ? "" : String.valueOf(cell.get("answer"))));
            d.put("studentAnswer", "");
            d.put("verdict", "MANUAL");
            d.put("score", it.getScore());
            d.put("gotScore", BigDecimal.ZERO);
            details.add(d);
        }

        BigDecimal total = objectiveScore.setScale(1, RoundingMode.HALF_UP);
        log.info("阅卷计时 paperId={} 涂点判定 {}ms", paperId, System.currentTimeMillis() - tCorrect);

        // 多页答题卡：后续页逐页上传后合并到同一条阅卷记录（mergeInto=已建阅卷记录 id）
        if (mergeInto != null) {
            GradeSheet existing = gradeSheetMapper.selectById(mergeInto);
            if (existing != null) {
                List<Map<String, Object>> prev = new ArrayList<>();
                try {
                    List<?> raw = json.readValue(
                            existing.getDetailJson() == null ? "[]" : existing.getDetailJson(),
                            List.class);
                    for (Object o : raw) {
                        prev.add((Map<String, Object>) o);
                    }
                    prev.addAll(details);
                    sortDetailsByPaperOrder(prev, existing.getPaperId());
                    existing.setDetailJson(json.writeValueAsString(prev));
                    BigDecimal objSum = BigDecimal.ZERO, subjSum = BigDecimal.ZERO;
                    for (Map<String, Object> d : prev) {
                        BigDecimal got = toBigDecimal(d.get("gotScore"));
                        if ("MANUAL".equals(String.valueOf(d.get("verdict")))) {
                            subjSum = subjSum.add(got);
                        } else {
                            objSum = objSum.add(got);
                        }
                    }
                    existing.setObjectiveScore(objSum.setScale(1, RoundingMode.HALF_UP));
                    existing.setSubjectiveScore(subjSum.setScale(1, RoundingMode.HALF_UP));
                    existing.setTotalScore(objSum.add(subjSum).setScale(1, RoundingMode.HALF_UP));
                    gradeSheetMapper.updateById(existing);
                } catch (Exception e) {
                    throw new BizException("合并阅卷结果失败：" + e.getMessage());
                }
                try {
                    // 传入合并后的全部明细：cropAnswerCells 会把 cellCrop/OCR 结果写回 detailJson，
                    // 只传本页明细会覆盖掉之前页的明细（多页合并必须保存 prev）
                    cropAnswerCells(pageLayout, norm, existing, prev, useOcr);
                } catch (Exception ignored) {
                }
                // 姓名/班级/学号信息区每页都有：首页保存选区截图；
                // 合并页缺失的考生信息字段用本页识别结果补全（不覆盖人工确认过的内容）
                if (pageIndex == 0) {
                    try {
                        applyStudentInfo(layout, norm, existing, ocrReady, pageStudent, true, 0);
                    } catch (Exception ignored) {
                    }
                }
                fillMissingStudentInfo(existing, pageStudent);
                matchStudentLibrary(existing);
                gradeSheetMapper.updateById(existing);
                savePageImages(existing, imageBytes, norm, pageIndex);
                return gradeOut(existing, prev, useOcr, true, sheet, pageIndex);
            }
        }

        GradeSheet gs = new GradeSheet();
        gs.setSheetId(sheet.getId());
        gs.setPaperId(paperId);
        // 考生识别：以考号涂卡区为准（4 位涂点，完整数字才采用），否则以手写 OCR 为准；
        // 涂卡/OCR 结果均会与考生库核对，命中即以库内姓名/班级为准
        gs.setStudentNo(bubbleNo != null && bubbleNo.matches("\\d{4,8}") ? bubbleNo
                : (pageStudent[0] == null ? "" : pageStudent[0]));
        gs.setStudentName(pageStudent[1] == null || pageStudent[1].isBlank() ? "待确认" : pageStudent[1]);
        gs.setClassName(pageStudent[2] == null ? "" : pageStudent[2]);
        // 与考生库核对：考号能对上的直接采用库内姓名/班级（手写识别不准时以考生库为准）
        boolean inLibrary = matchStudentLibrary(gs);
        gs.setObjectiveScore(objectiveScore);
        gs.setSubjectiveScore(BigDecimal.ZERO);
        gs.setTotalScore(total);
        gs.setFullScore(fullScore);
        gs.setStatus("AUTO");
        gs.setDeleted(0);
        gs.setMode(useOcr ? "ocr" : "fast");
        try {
            gs.setDetailJson(json.writeValueAsString(details));
        } catch (Exception ignored) {
        }
        gradeSheetMapper.insert(gs);
        // 考生管理规则：考生必须预先在考生管理中导入/录入；
        // 阅卷不再自动登记新考生，未命中考生库的记录标记 inLibrary=false，由前端提示并允许人工修正

        // 保存本页原图与透视校正图（多页时按页号分别留存，供阅卷记录逐页回看）
        savePageImages(gs, imageBytes, norm, pageIndex);

        // 姓名/班级/学号：保存选区截图供人工辨认（识别结果已由每页信息区 OCR 得出）
        try {
            applyStudentInfo(layout, norm, gs, ocrReady, pageStudent, false, infoYOff);
        } catch (Exception e) {
            log.warn("姓名/班级识别失败: {}", e.getMessage());
        }

        // 每题作答区截图（客观题涂点位置 / 主观题答题框），供人工核对与打分
        long tInfo = System.currentTimeMillis();
        try {
            cropAnswerCells(pageLayout, norm, gs, details, useOcr);
        } catch (Exception e) {
            log.warn("作答区截图失败: {}", e.getMessage());
        }
        log.info("阅卷计时 paperId={} 作答区截图+OCR {}ms 总计 {}ms", paperId,
                System.currentTimeMillis() - tInfo, System.currentTimeMillis() - t0);

        return gradeOut(gs, details, useOcr, inLibrary, sheet, pageIndex);
    }

    /** 保存某页原图与校正图；首页同时写旧文件名，兼容历史接口 */
    private void savePageImages(GradeSheet gs, byte[] imageBytes, BufferedImage norm, int pageIndex) {
        try {
            Path dir = Paths.get(storageRoot, "grade");
            Files.createDirectories(dir);
            if (imageBytes != null && imageBytes.length > 0) {
                Files.write(dir.resolve(gs.getId() + "-p" + pageIndex + ".jpg"), imageBytes);
                if (pageIndex == 0) {
                    Path imgPath = dir.resolve(gs.getId() + ".jpg");
                    Files.write(imgPath, imageBytes);
                    gs.setImagePath(imgPath.toString());
                    gradeSheetMapper.updateById(gs);
                } else if (gs.getImagePath() == null || gs.getImagePath().isBlank()) {
                    Path imgPath = dir.resolve(gs.getId() + "-p0.jpg");
                    if (Files.exists(imgPath)) {
                        gs.setImagePath(imgPath.toString());
                        gradeSheetMapper.updateById(gs);
                    }
                }
            }
            if (norm != null) {
                ImageIO.write(norm, "jpg", dir.resolve(gs.getId() + "-norm-p" + pageIndex + ".jpg").toFile());
                if (pageIndex == 0) {
                    ImageIO.write(norm, "jpg", dir.resolve(gs.getId() + "-norm.jpg").toFile());
                }
            }
        } catch (Exception e) {
            log.warn("保存第 {} 页答题卡图片失败: {}", pageIndex + 1, e.getMessage());
        }
    }

    /** 答题卡总页数（布局优先，其次模板字段） */
    private int sheetPageCount(AnswerSheet sheet) {
        if (sheet != null) {
            try {
                Map<?, ?> layout = json.readValue(sheet.getLayoutJson(), Map.class);
                int n = num(layout.get("pageCount"), 0);
                if (n > 0) return n;
            } catch (Exception ignored) {
            }
            if (sheet.getPageCount() != null && sheet.getPageCount() > 0) return sheet.getPageCount();
        }
        return 1;
    }

    /** 读取已保存的各页 0-based 页码（升序） */
    private List<Integer> scannedPageIndices(Long gradeId) {
        List<Integer> pages = new ArrayList<>();
        try {
            Path dir = Paths.get(storageRoot, "grade");
            if (!Files.isDirectory(dir)) return pages;
            try (var stream = Files.list(dir)) {
                stream.map(p -> p.getFileName().toString())
                        .filter(n -> n.startsWith(gradeId + "-p") && n.endsWith(".jpg"))
                        .forEach(n -> {
                            String mid = n.substring((gradeId + "-p").length(), n.length() - 4);
                            if (mid.matches("\\d+")) pages.add(Integer.parseInt(mid));
                        });
            }
            Collections.sort(pages);
        } catch (Exception e) {
            log.warn("读取多页答题卡页码失败: {}", e.getMessage());
        }
        return pages;
    }

    /** 一次性扫描存储目录，建立 gradeId -> 已保存页码列表（供列表接口避免逐条扫目录） */
    private Map<Long, List<Integer>> scannedPagesBatch() {
        Map<Long, List<Integer>> map = new HashMap<>();
        try {
            Path dir = Paths.get(storageRoot, "grade");
            if (!Files.isDirectory(dir)) return map;
            try (var stream = Files.list(dir)) {
                stream.map(p -> p.getFileName().toString())
                        .filter(n -> n.endsWith(".jpg") && n.contains("-p"))
                        .forEach(n -> {
                            int idx = n.lastIndexOf("-p");
                            String idPart = n.substring(0, idx);
                            String mid = n.substring(idx + 2, n.length() - 4);
                            if (!idPart.matches("\\d+") || !mid.matches("\\d+")) return;
                            map.computeIfAbsent(Long.parseLong(idPart), k -> new ArrayList<>())
                                    .add(Integer.parseInt(mid));
                        });
            }
            map.values().forEach(Collections::sort);
        } catch (Exception e) {
            log.warn("批量读取答题卡页码失败: {}", e.getMessage());
        }
        return map;
    }

    /** 合并后续页时，返回该生尚未扫描的最小页码；全部扫完时返回 pageCount-1 */
    private int nextUnscannedPage(Long gradeId, int pageCount) {
        Set<Integer> scanned = new HashSet<>(scannedPageIndices(gradeId));
        for (int i = 0; i < pageCount; i++) {
            if (!scanned.contains(i)) return i;
        }
        return Math.max(0, pageCount - 1);
    }

    /** 已保存的各页信息（含每页各大题得分） */
    private List<Map<String, Object>> pageInfos(GradeSheet gs, List<Map<String, Object>> details) {
        return pageInfosFromIndices(gs.getId(), scannedPageIndices(gs.getId()), details);
    }

    private List<Map<String, Object>> pageInfosFromIndices(Long gradeId, List<Integer> indices,
                                                           List<Map<String, Object>> details) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (int p : indices) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("pageIndex", p);
            m.put("image", "/api/grading/" + gradeId + "/page/" + p + "/thumb");
            m.put("normImage", "/api/grading/" + gradeId + "/page/" + p + "/norm");
            m.put("sectionScores", sectionScoresOf(details, p));
            out.add(m);
        }
        return out;
    }

    /** 按大题汇总得分（可限定某一页） */
    private List<Map<String, Object>> sectionScoresOf(List<Map<String, Object>> details, Integer pageIndex) {
        Map<String, Map<String, Object>> groups = new LinkedHashMap<>();
        for (Map<String, Object> d : details) {
            Object pg = d.get("page");
            int p = pg instanceof Number n ? n.intValue() : 0;
            if (pageIndex != null && p != pageIndex) continue;
            String sec = d.get("sectionName") == null ? "" : String.valueOf(d.get("sectionName"));
            if (sec.isBlank()) sec = "其他";
            Map<String, Object> g = groups.computeIfAbsent(sec, k -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("sectionName", k);
                m.put("score", BigDecimal.ZERO);
                m.put("gotScore", BigDecimal.ZERO);
                m.put("count", 0);
                return m;
            });
            g.put("score", ((BigDecimal) g.get("score")).add(toBigDecimal(d.get("score"))));
            g.put("gotScore", ((BigDecimal) g.get("gotScore")).add(toBigDecimal(d.get("gotScore"))));
            g.put("count", (Integer) g.get("count") + 1);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> g : groups.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("sectionName", g.get("sectionName"));
            m.put("score", ((BigDecimal) g.get("score")).setScale(1, RoundingMode.HALF_UP).doubleValue());
            m.put("gotScore", ((BigDecimal) g.get("gotScore")).setScale(1, RoundingMode.HALF_UP).doubleValue());
            m.put("count", g.get("count"));
            out.add(m);
        }
        return out;
    }

    /** 按试卷大题/卷内顺序（sectionNo、sortNo）排序明细，保证多页合并后结果仍按试卷顺序展示 */
    private void sortDetailsByPaperOrder(List<Map<String, Object>> details, Long paperId) {
        if (details == null || details.size() < 2 || paperId == null) return;
        List<PaperItem> items = itemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                .eq(PaperItem::getPaperId, paperId)
                .orderByAsc(PaperItem::getSectionNo)
                .orderByAsc(PaperItem::getSortNo));
        Map<Long, Integer> rank = new HashMap<>();
        for (int i = 0; i < items.size(); i++) rank.put(items.get(i).getId(), i);
        details.sort(Comparator.comparingInt(d -> {
            Object pid = d.get("paperItemId");
            Long id = pid instanceof Number n ? n.longValue()
                    : (pid == null ? null : Long.valueOf(String.valueOf(pid)));
            return rank.getOrDefault(id, Integer.MAX_VALUE);
        }));
    }

    private Map<String, Object> gradeOut(GradeSheet gs, List<Map<String, Object>> details, boolean useOcr,
                                         boolean inLibrary, AnswerSheet sheet, int pageIndex) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("gradeId", gs.getId());
        out.put("mode", useOcr ? "ocr" : "fast");
        out.put("paperId", gs.getPaperId());
        out.put("inLibrary", inLibrary);
        out.put("studentNo", gs.getStudentNo());
        out.put("studentName", gs.getStudentName());
        out.put("className", gs.getClassName());
        out.put("nameCrop", cropExists(gs.getId(), "name") ? "/api/grading/" + gs.getId() + "/crop/name" : null);
        out.put("classCrop", cropExists(gs.getId(), "class") ? "/api/grading/" + gs.getId() + "/crop/class" : null);
        out.put("idCrop", cropExists(gs.getId(), "id") ? "/api/grading/" + gs.getId() + "/crop/id" : null);
        out.put("infoCrop", cropExists(gs.getId(), "info") ? "/api/grading/" + gs.getId() + "/crop/info" : null);
        out.put("objectiveScore", gs.getObjectiveScore());
        out.put("totalScore", gs.getTotalScore());
        out.put("fullScore", gs.getFullScore());
        sortDetailsByPaperOrder(details, gs.getPaperId());
        out.put("details", details);

        List<Map<String, Object>> pages = pageInfos(gs, details);
        int pageCount = sheetPageCount(sheet);
        Set<Integer> scanned = new LinkedHashSet<>();
        for (Map<String, Object> p : pages) scanned.add((Integer) p.get("pageIndex"));
        Integer nextPage = null;
        for (int i = 0; i < pageCount; i++) {
            if (!scanned.contains(i)) { nextPage = i; break; }
        }
        out.put("pageCount", pageCount);
        out.put("pageIndex", pageIndex);
        out.put("pages", pages);
        out.put("scannedPages", new ArrayList<>(scanned));
        out.put("nextPageIndex", nextPage);
        out.put("needNextPage", pageCount > 1 && nextPage != null);
        out.put("sectionScores", sectionScoresOf(details, null));
        return out;
    }

    private static boolean isChoiceOrJudge(Map<?, ?> cell) {
        Object qt = cell.get("qType");
        return "CHOICE".equals(String.valueOf(qt)) || "JUDGE".equals(String.valueOf(qt));
    }

    /** JSON 反序列化后的数值可能是 Integer/Double/BigDecimal，统一转 BigDecimal */
    private static BigDecimal toBigDecimal(Object o) {
        if (o == null) {
            return BigDecimal.ZERO;
        }
        if (o instanceof BigDecimal bd) {
            return bd;
        }
        if (o instanceof Number n) {
            return BigDecimal.valueOf(n.doubleValue());
        }
        try {
            return new BigDecimal(o.toString());
        } catch (Exception e) {
            return BigDecimal.ZERO;
        }
    }

    /** 取指定页的 cell，并把全局 y 坐标减去 pageIndex*pageH，便于在单页校正图上识别 */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> pageCellsOf(Map<?, ?> layout, int pageIndex, int pageH) {
        List<Map<String, Object>> out = new ArrayList<>();
        Object cells = layout.get("cells");
        if (!(cells instanceof List<?> list)) {
            return out;
        }
        int dy = -pageIndex * pageH;
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) {
                continue;
            }
            int pg = m.get("page") instanceof Number n ? n.intValue() : 0;
            if (pg != pageIndex) {
                continue;
            }
            Map<String, Object> c = new LinkedHashMap<>((Map<String, Object>) m);
            shiftY(c, dy);
            out.add(c);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static void shiftY(Map<String, Object> c, int dy) {
        shiftBoxY(c, "box", dy);
        shiftBoxY(c, "scoreBox", dy);
        if (c.get("lineStartY") instanceof Number n) {
            c.put("lineStartY", n.intValue() + dy);
        }
        Object b = c.get("bubbles");
        if (b instanceof List<?> list) {
            List<Map<String, Object>> nb = new ArrayList<>();
            for (Object bo : list) {
                if (bo instanceof Map<?, ?> bm) {
                    Map<String, Object> mm = new LinkedHashMap<>((Map<String, Object>) bm);
                    if (mm.get("cy") instanceof Number n) {
                        mm.put("cy", n.intValue() + dy);
                    }
                    nb.add(mm);
                }
            }
            c.put("bubbles", nb);
        }
    }

    private static void shiftBoxY(Map<String, Object> c, String key, int dy) {
        Object b = c.get(key);
        if (b instanceof Map<?, ?> m) {
            Map<String, Object> mm = new LinkedHashMap<>((Map<String, Object>) m);
            if (mm.get("y") instanceof Number n) {
                mm.put("y", n.intValue() + dy);
            }
            c.put(key, mm);
        }
    }

    /** 涂点统计：[0]=暗像素占比（灰度<150），[1]=平均灰度。采样圆内接于正方形涂点 */
    private double[] bubbleStat(BufferedImage img, int cx, int cy, int r) {
        int x1 = Math.max(0, cx - r), y1 = Math.max(0, cy - r);
        int x2 = Math.min(img.getWidth() - 1, cx + r), y2 = Math.min(img.getHeight() - 1, cy + r);
        if (x2 <= x1 || y2 <= y1) {
            return new double[]{0, 255};
        }
        int dark = 0, total = 0;
        long sum = 0;
        for (int y = y1; y <= y2; y++) {
            for (int x = x1; x <= x2; x++) {
                double dx = x - cx, dy = y - cy;
                if (dx * dx + dy * dy > r * r) {
                    continue;
                }
                total++;
                int rgb = img.getRGB(x, y);
                int gray = ((rgb >> 16 & 0xFF) * 299 + (rgb >> 8 & 0xFF) * 587 + (rgb & 0xFF) * 114) / 1000;
                sum += gray;
                if (gray < 150) {
                    dark++;
                }
            }
        }
        return total == 0 ? new double[]{0, 255} : new double[]{(double) dark / total, (double) sum / total};
    }

    private String normalizeAnswer(String ans) {
        if (ans == null) {
            return "";
        }
        return ans.replaceAll("[\\s,，、;；]", "").replace("（", "").replace("）", "").toUpperCase();
    }

    /**
     * 选项随机重排后的标准答案映射。optionOrder[i] = 新位置 i 显示的原选项下标：
     * 学生涂新字母 p 等价于选择了原选项 order[p]，故原字母 L（下标 L-'A'）对应的新涂点是
     * 'A' + order 中原下标出现的位置。多选逐字母映射；判断题（√/× 或空映射）原样返回。
     */
    private static String remapStandardAnswer(String standard, String optionOrder) {
        if (standard == null || standard.isBlank() || optionOrder == null || optionOrder.isBlank()) {
            return standard;
        }
        int[] order = parseOrder(optionOrder);
        if (order == null) {
            return standard;
        }
        StringBuilder sb = new StringBuilder();
        for (char c : standard.toCharArray()) {
            int idx = c - 'A';
            if (idx >= 0 && idx < order.length) {
                int newPos = indexOf(order, idx);
                sb.append(newPos >= 0 ? (char) ('A' + newPos) : c);
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** 解析 "[2,0,3,1]" 形式的映射数组；非法返回 null */
    private static int[] parseOrder(String s) {
        try {
            String t = s.trim();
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

    private String layoutStudentNo(Map<?, ?> layout, BufferedImage norm) {
        // 考号涂卡区识别：对每位数字取填充率最高的位置。
        // 新版答题卡不再生成涂卡区（info 里没有 idBubbleStartX），考号以手写 OCR 为准
        try {
            Map<?, ?> info = (Map<?, ?>) layout.get("info");
            if (info == null || info.get("idBubbleStartX") == null) {
                return "";
            }
            int digits = num(info.get("idDigits"), 8);
            int startY = num(info.get("idStartY"), 0);
            int bx0 = num(info.get("idBubbleStartX"), 0);
            int gx = num(info.get("idBubbleGapX"), 76);
            int gy = num(info.get("idBubbleGapY"), 48);
            int r = num(info.get("idBubbleR"), 15);
            StringBuilder sb = new StringBuilder();
            for (int d = 0; d < digits; d++) {
                int x = bx0 + d * gx;
                int best = -1;
                double bestFill = 0;
                for (int n = 0; n < 10; n++) {
                    double f = bubbleStat(norm, x, startY + n * gy, r)[0];
                    if (f > bestFill) {
                        bestFill = f;
                        best = n;
                    }
                }
                sb.append(bestFill >= FILL_THRESHOLD ? String.valueOf(best) : "_");
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    public List<GradeSheet> list(Long paperId) {
        return list(paperId, null);
    }

    /**
     * 阅卷记录列表（不含 detailJson）；afterId 非空时只返回 id 大于它的新记录，供前端轮询增量刷新。
     */
    public List<GradeSheet> list(Long paperId, Long afterId) {
        LambdaQueryWrapper<GradeSheet> w = new LambdaQueryWrapper<>();
        if (paperId != null) {
            w.eq(GradeSheet::getPaperId, paperId);
        }
        if (afterId != null) {
            w.gt(GradeSheet::getId, afterId);
        }
        // 列表不需要逐题明细（detailJson 体积占比最大），仅取列表字段
        w.select(GradeSheet::getId, GradeSheet::getSheetId, GradeSheet::getPaperId,
                GradeSheet::getStudentNo, GradeSheet::getClassName, GradeSheet::getStudentName,
                GradeSheet::getImagePath, GradeSheet::getObjectiveScore, GradeSheet::getSubjectiveScore,
                GradeSheet::getTotalScore, GradeSheet::getFullScore, GradeSheet::getStatus,
                GradeSheet::getMode, GradeSheet::getCreateTime, GradeSheet::getDeleted);
        w.orderByDesc(GradeSheet::getId);
        List<GradeSheet> list = gradeSheetMapper.selectList(w);
        if (list.isEmpty()) {
            return list;
        }
        Map<Long, List<Integer>> pageMap = scannedPagesBatch();
        for (GradeSheet gs : list) {
            List<Integer> idx = pageMap.getOrDefault(gs.getId(), List.of());
            List<Map<String, Object>> pages = pageInfosFromIndices(gs.getId(), idx, List.of());
            gs.setPages(pages);
            gs.setPageCount(Math.max(1, pages.size()));
        }
        return list;
    }

    /** 阅卷结果详情（含逐题明细，切图按 URL 按需加载，不再内联 base64） */
    public Map<String, Object> detail(Long gradeId) {
        return detail(gradeId, false);
    }

    /**
     * 阅卷详情；默认不内联每题作答区切图（前端用 cellCrop URL 按需加载），
     * withCellData=true 仅用于兼容旧调用方；响应中不回传 detailJson 原始字符串。
     */
    public Map<String, Object> detail(Long gradeId, boolean withCellData) {
        GradeSheet gs = gradeSheetMapper.selectById(gradeId);
        if (gs == null) {
            throw new BizException("阅卷记录不存在");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("grade", gs);
        // 该记录考生是否在考生库中（按考号核对），供前端提示「非考生库考生」
        boolean inLib = false;
        String no = gs.getStudentNo();
        if (no != null && no.matches("\\d{4,8}")) {
            try {
                inLib = studentService.matchByNo(no.trim()) != null;
            } catch (Exception ignored) {
            }
        }
        out.put("inLibrary", inLib);
        // 原图对错标记：校正整图 URL + 每题在整卡上的位置（与校正图同坐标系）
        if (normImageExists(gs.getId())) {
            out.put("normImage", "/api/grading/" + gs.getId() + "/norm");
            Map<String, Object> marks = layoutMarks(gs.getSheetId(), gs.getPaperId());
            out.put("pageWidth", marks.get("pageWidth"));
            out.put("pageHeight", marks.get("pageHeight"));
            out.put("cells", marks.get("cells"));
        }
        List<Map<String, Object>> details = List.of();
        try {
            details = json.readValue(
                    gs.getDetailJson() == null ? "[]" : gs.getDetailJson(), List.class);
            // 兜底：自定义答题卡旧阅卷记录缺参考答案时，按当前答题卡布局回填并保存
            if (fillCustomStandardAnswers(gs, details)) {
                try {
                    gs.setDetailJson(json.writeValueAsString(details));
                    gradeSheetMapper.updateById(gs);
                } catch (Exception ignored) {
                }
            }
            // 切图随详情一起返回 data URL：回车跳题时提示条无需再发图片请求，避免偶发空白
            // 原图弹窗不需要切图，跳过以大幅减小响应体积、加快出图
            if (withCellData) {
                for (Map<String, Object> d : details) {
                    if (d.get("paperItemId") instanceof Number n) {
                        byte[] crop = loadCellCrop(gs.getId(), n.longValue());
                        if (crop != null) {
                            d.put("cellData", "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(crop));
                        }
                    }
                }
            }
            sortDetailsByPaperOrder(details, gs.getPaperId());
            out.put("details", details);
        } catch (Exception e) {
            out.put("details", List.of());
        }
        // detailJson 原始字符串不再随详情下发（前端只用解析后的 details），显著减小响应体积
        gs.setDetailJson(null);
        // 多页答题卡：逐页原图/校正图与各大题得分，供阅卷记录导航查看
        AnswerSheet sheet = sheetMapper.selectAnyById(gs.getSheetId());
        if (sheet == null && gs.getPaperId() != null) {
            sheet = sheetMapper.selectLatestAnyByPaper(gs.getPaperId());
        }
        List<Map<String, Object>> pages = pageInfos(gs, details);
        int pageCount = Math.max(sheetPageCount(sheet), pages.isEmpty() ? 1 : pages.size());
        Set<Integer> scanned = new LinkedHashSet<>();
        for (Map<String, Object> p : pages) scanned.add((Integer) p.get("pageIndex"));
        Integer nextPage = null;
        for (int i = 0; i < pageCount; i++) {
            if (!scanned.contains(i)) { nextPage = i; break; }
        }
        gs.setPageCount(pageCount);
        gs.setPages(pages);
        out.put("pageCount", pageCount);
        out.put("pages", pages);
        out.put("scannedPages", new ArrayList<>(scanned));
        out.put("nextPageIndex", nextPage);
        out.put("needNextPage", pageCount > 1 && nextPage != null);
        out.put("sectionScores", sectionScoresOf(details, null));
        // 姓名/班级/学号选区截图 + 完整信息区整图（存在才返回）
        out.put("nameCrop", cropExists(gs.getId(), "name") ? "/api/grading/" + gs.getId() + "/crop/name" : null);
        out.put("classCrop", cropExists(gs.getId(), "class") ? "/api/grading/" + gs.getId() + "/crop/class" : null);
        out.put("idCrop", cropExists(gs.getId(), "id") ? "/api/grading/" + gs.getId() + "/crop/id" : null);
        out.put("infoCrop", cropExists(gs.getId(), "info") ? "/api/grading/" + gs.getId() + "/crop/info" : null);
        return out;
    }

    private boolean cropExists(Long id, String type) {
        try {
            return Files.exists(Paths.get(storageRoot, "grade", id + "-" + type + ".jpg"));
        } catch (Exception e) {
            return false;
        }
    }

    /** 读取姓名/班级选区截图字节；不存在返回 null */
    public byte[] loadCrop(Long id, String type) {
        try {
            Path p = Paths.get(storageRoot, "grade", id + "-" + type + ".jpg");
            return Files.exists(p) ? Files.readAllBytes(p) : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 人工修改得分（可改任意题：客观题改判、主观题给分），按明细重算客观/主观/总分 */
    @Transactional(rollbackFor = Exception.class)
    public GradeSheet adjust(Long gradeId, List<Map<String, Object>> manualScores) {
        GradeSheet gs = gradeSheetMapper.selectById(gradeId);
        if (gs == null) {
            throw new BizException("阅卷记录不存在");
        }
        try {
            List<Map<String, Object>> details = json.readValue(
                    gs.getDetailJson() == null ? "[]" : gs.getDetailJson(), List.class);
            Map<Long, BigDecimal> fix = new HashMap<>();
            for (Map<String, Object> m : manualScores) {
                fix.put(((Number) m.get("paperItemId")).longValue(),
                        new BigDecimal(m.get("score").toString()));
            }
            BigDecimal objSum = BigDecimal.ZERO;
            BigDecimal subjSum = BigDecimal.ZERO;
            for (Map<String, Object> d : details) {
                long pid = ((Number) d.get("paperItemId")).longValue();
                BigDecimal s = fix.containsKey(pid) ? fix.get(pid)
                        : new BigDecimal(d.get("gotScore") == null ? "0" : d.get("gotScore").toString());
                d.put("gotScore", s);
                if (fix.containsKey(pid)) {
                    d.put("verdict", "MANUAL");
                }
                if (isSubjective((String) d.get("qType"))) {
                    subjSum = subjSum.add(s);
                } else {
                    objSum = objSum.add(s);
                }
            }
            gs.setObjectiveScore(objSum.setScale(1, RoundingMode.HALF_UP));
            gs.setSubjectiveScore(subjSum.setScale(1, RoundingMode.HALF_UP));
            gs.setTotalScore(objSum.add(subjSum).setScale(1, RoundingMode.HALF_UP));
            gs.setStatus("CONFIRMED");
            gs.setDetailJson(json.writeValueAsString(details));
            gradeSheetMapper.updateById(gs);
            return gs;
        } catch (Exception e) {
            throw new BizException("调整失败: " + e.getMessage());
        }
    }

    /** 调整识别答案并重新判分：只更新提交的题目，其他题与确认状态保持不变 */
    @Transactional(rollbackFor = Exception.class)
    public GradeSheet recheck(Long gradeId, List<Map<String, Object>> items) {
        GradeSheet gs = gradeSheetMapper.selectById(gradeId);
        if (gs == null) throw new BizException("阅卷记录不存在");
        if (items == null || items.isEmpty()) throw new BizException("请选择需要重新识别的题目");
        try {
            List<Map<String, Object>> details = json.readValue(
                    gs.getDetailJson() == null ? "[]" : gs.getDetailJson(), List.class);
            Map<Long, Map<String, Object>> byId = new HashMap<>();
            for (Map<String, Object> d : details) {
                if (d.get("paperItemId") != null) {
                    byId.put(((Number) d.get("paperItemId")).longValue(), d);
                }
            }
            int changed = 0;
            for (Map<String, Object> m : items) {
                if (m.get("paperItemId") == null || !m.containsKey("studentAnswer")) continue;
                long pid = ((Number) m.get("paperItemId")).longValue();
                Map<String, Object> d = byId.get(pid);
                if (d == null) continue;
                String raw = m.get("studentAnswer") == null ? "" : String.valueOf(m.get("studentAnswer")).trim();
                if (m.get("ocrAnswer") != null) {
                    d.put("ocrAnswer", String.valueOf(m.get("ocrAnswer")).trim());
                }
                String qType = String.valueOf(d.get("qType"));
                if ("CHOICE".equals(qType) || "JUDGE".equals(qType)) {
                    String std = normalizeAnswer(d.get("standardAnswer") == null ? "" : String.valueOf(d.get("standardAnswer")));
                    String ans = normalizeAnswer(raw);
                    d.put("studentAnswer", ans);
                    BigDecimal full = toBigDecimal(d.get("score"));
                    boolean blank = ans.isEmpty();
                    boolean ok = !blank && (std.equals(ans) || std.contains(ans));
                    d.put("verdict", blank ? "BLANK" : (ok ? "CORRECT" : "WRONG"));
                    d.put("gotScore", blank ? BigDecimal.ZERO : (ok ? full : BigDecimal.ZERO));
                } else {
                    d.put("studentAnswer", raw);
                    if (d.get("verdict") == null) d.put("verdict", "MANUAL");
                }
                changed++;
            }
            if (changed == 0) throw new BizException("没有可保存的题目");
            BigDecimal objSum = BigDecimal.ZERO;
            BigDecimal subjSum = BigDecimal.ZERO;
            for (Map<String, Object> d : details) {
                BigDecimal s = toBigDecimal(d.get("gotScore"));
                if (isSubjective(String.valueOf(d.get("qType")))) {
                    subjSum = subjSum.add(s);
                } else {
                    objSum = objSum.add(s);
                }
            }
            gs.setObjectiveScore(objSum.setScale(1, RoundingMode.HALF_UP));
            gs.setSubjectiveScore(subjSum.setScale(1, RoundingMode.HALF_UP));
            gs.setTotalScore(objSum.add(subjSum).setScale(1, RoundingMode.HALF_UP));
            gs.setDetailJson(json.writeValueAsString(details));
            gradeSheetMapper.updateById(gs);
            return gs;
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            throw new BizException("重新识别保存失败: " + e.getMessage());
        }
    }

    /** 单题重识别涂卡：复用作答区截图重算 fills/答案/判定/得分，并写回该条记录 */
    @SuppressWarnings("unchecked")
    public Map<String, Object> redetectBubble(Long gradeId, Long paperItemId) {
        GradeSheet gs = gradeSheetMapper.selectById(gradeId);
        if (gs == null) throw new BizException("阅卷记录不存在");
        try {
            List<Map<String, Object>> details = json.readValue(
                    gs.getDetailJson() == null ? "[]" : gs.getDetailJson(), List.class);
            Map<String, Object> detail = null;
            for (Map<String, Object> d : details) {
                if (d.get("paperItemId") instanceof Number n && n.longValue() == paperItemId) {
                    detail = d;
                    break;
                }
            }
            if (detail == null) throw new BizException("该题不在本条阅卷记录中");
            String qType = String.valueOf(detail.get("qType"));
            if (!"CHOICE".equals(qType) && !"JUDGE".equals(qType)) {
                throw new BizException("该题不是涂卡题");
            }

            AnswerSheet sheet = null;
            if (gs.getSheetId() != null) sheet = sheetMapper.selectAnyById(gs.getSheetId());
            if (sheet == null && gs.getPaperId() != null) sheet = sheetMapper.selectLatestAnyByPaper(gs.getPaperId());
            if (sheet == null || sheet.getLayoutJson() == null) throw new BizException("答题卡模板布局缺失");
            Map<String, Object> layout = json.readValue(sheet.getLayoutJson(), Map.class);
            int pageH = num(layout.get("pageHeight"), 3508);
            Map<String, Object> cell = null;
            Object cells = layout.get("cells");
            if (cells instanceof List<?> list) {
                for (Object o : list) {
                    if (!(o instanceof Map<?, ?> m)) continue;
                    if (num(m.get("paperItemId"), 0) == paperItemId) {
                        cell = (Map<String, Object>) m;
                        break;
                    }
                }
            }
            if (cell == null || !(cell.get("bubbles") instanceof List<?> bubbles)) {
                throw new BizException("答题卡模板中找不到该题涂点");
            }

            // 优先用该题已保存的作答区截图：坐标相对 cell.box，多页记录也不受影响。
            // 老记录缺截图时退回校正整图，按页高平移到单页坐标。
            BufferedImage img = null;
            boolean useCrop = false;
            byte[] crop = loadCellCrop(gs.getId(), paperItemId);
            if (crop != null) {
                img = ImageIO.read(new ByteArrayInputStream(crop));
                useCrop = img != null;
            }
            if (img == null) {
                byte[] norm = loadNormImage(gs.getId());
                if (norm != null) img = ImageIO.read(new ByteArrayInputStream(norm));
            }
            if (img == null) throw new BizException("找不到该题作答区截图或校正图，无法重识别");

            Map<?, ?> box = cell.get("box") instanceof Map ? (Map<?, ?>) cell.get("box") : Map.of();
            int bx = useCrop ? num(box.get("x"), 0) : 0;
            int by = useCrop ? num(box.get("y"), 0) : num(cell.get("page"), 0) * pageH;
            Map<String, Double> fills = new LinkedHashMap<>();
            Map<String, double[]> stats = new LinkedHashMap<>();
            for (Object bo : bubbles) {
                if (!(bo instanceof Map<?, ?> b)) continue;
                String key = String.valueOf(b.get("key"));
                double[] st = bubbleStat(img, num(b.get("cx"), 0) - bx, num(b.get("cy"), 0) - by,
                        num(b.get("r"), 20));
                stats.put(key, st);
                fills.put(key, Math.round(st[0] * 1000) / 1000.0);
            }
            List<Map.Entry<String, Double>> sorted = new ArrayList<>(fills.entrySet());
            sorted.sort(Map.Entry.<String, Double>comparingByValue().reversed());
            double topFill = sorted.isEmpty() ? 0 : sorted.get(0).getValue();
            double secondFill = sorted.size() > 1 ? sorted.get(1).getValue() : 0;
            String pickKey = sorted.isEmpty() ? null : sorted.get(0).getKey();
            boolean marked = pickKey != null && topFill >= FILL_THRESHOLD
                    && (topFill >= 0.6 || topFill - secondFill >= 0.18);
            if (!marked && stats.size() >= 2) {
                double sumMean = 0, minMean = Double.MAX_VALUE;
                String minKey = null;
                for (Map.Entry<String, double[]> en : stats.entrySet()) {
                    sumMean += en.getValue()[1];
                    if (en.getValue()[1] < minMean) {
                        minMean = en.getValue()[1];
                        minKey = en.getKey();
                    }
                }
                double avgOthers = (sumMean - minMean) / (stats.size() - 1);
                if (avgOthers - minMean >= REL_GRAY_DIFF && minMean <= REL_MAX_MEAN) {
                    marked = true;
                    pickKey = minKey;
                }
            }
            String studentAns = marked ? pickKey : "";
            String std = normalizeAnswer(String.valueOf(detail.get("standardAnswer") == null ? "" : detail.get("standardAnswer")));
            boolean ok = marked && (std.equals(studentAns) || std.contains(studentAns));
            BigDecimal full = toBigDecimal(detail.get("score"));
            detail.put("fills", fills);
            detail.put("studentAnswer", studentAns);
            detail.put("verdict", !marked ? "BLANK" : (ok ? "CORRECT" : "WRONG"));
            detail.put("gotScore", ok ? full : BigDecimal.ZERO);

            BigDecimal objSum = BigDecimal.ZERO, subjSum = BigDecimal.ZERO;
            for (Map<String, Object> d : details) {
                BigDecimal s = toBigDecimal(d.get("gotScore"));
                if (isSubjective(String.valueOf(d.get("qType")))) subjSum = subjSum.add(s);
                else objSum = objSum.add(s);
            }
            gs.setObjectiveScore(objSum.setScale(1, RoundingMode.HALF_UP));
            gs.setSubjectiveScore(subjSum.setScale(1, RoundingMode.HALF_UP));
            gs.setTotalScore(objSum.add(subjSum).setScale(1, RoundingMode.HALF_UP));
            gs.setDetailJson(json.writeValueAsString(details));
            gradeSheetMapper.updateById(gs);

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("studentAnswer", studentAns);
            out.put("verdict", detail.get("verdict"));
            out.put("gotScore", detail.get("gotScore"));
            out.put("fills", fills);
            out.put("objectiveScore", gs.getObjectiveScore());
            out.put("totalScore", gs.getTotalScore());
            return out;
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            throw new BizException("涂卡题重识别失败: " + e.getMessage());
        }
    }

    /** 主观题题型（给分计入主观题得分；其余为客观题自动判分） */
    private static final Set<String> SUBJECTIVE_TYPES = Set.of("FILL", "CALC", "ANSWER", "EXPERIMENT", "DRAW", "OTHER");

    private static boolean isSubjective(String qType) {
        return qType != null && SUBJECTIVE_TYPES.contains(qType);
    }

    /**
     * 信息区处理：保存姓名 / 班级 / 手写考号选区截图（单字段图 + 整块信息区图）供人工辨认；
     * 考生字段写入调用方预识别的 ocrText。
     *
     * @param fillMissing true=只补缺失字段（多页合并时，不覆盖人工确认/已识别内容）；
     *                    false=直接写入识别结果（新建记录）
     * @param ocrAvailable OCR 服务是否可用；不可用时仅保存截图
     */
    private void applyStudentInfo(Map<?, ?> layout, BufferedImage norm, GradeSheet gs,
                                  boolean ocrAvailable, String[] ocrText, boolean fillMissing, int yOff) {
        Map<?, ?> info = infoShifted((Map<?, ?>) layout.get("info"), yOff);
        if (info == null) {
            return;
        }
        try {
            Path dir = Paths.get(storageRoot, "grade");
            Files.createDirectories(dir);
            String[] t = ocrText == null ? new String[]{"", "", ""} : ocrText;
            boolean changed = false;
            Map<?, ?> nb = (Map<?, ?>) info.get("nameBox");
            Map<?, ?> cb = (Map<?, ?>) info.get("classBox");
            Map<?, ?> hb = (Map<?, ?>) info.get("idHandBox");
            if (nb != null && cropRegion(norm, nb, dir.resolve(gs.getId() + "-name.jpg"), 24)
                    && !blank(t[1])
                    && (!fillMissing || blank(gs.getStudentName()) || "待确认".equals(gs.getStudentName()))) {
                gs.setStudentName(t[1]);
                changed = true;
            }
            if (cb != null && cropRegion(norm, cb, dir.resolve(gs.getId() + "-class.jpg"), 24)
                    && !blank(t[2])
                    && (!fillMissing || blank(gs.getClassName()))) {
                gs.setClassName(t[2]);
                changed = true;
            }
            if (hb != null && cropRegion(norm, hb, dir.resolve(gs.getId() + "-id.jpg"), 24)
                    && !blank(t[0])
                    // 涂点考号已完整识别（4 位全数字）时保留，否则用手写 OCR 结果补全
                    && (gs.getStudentNo() == null || !gs.getStudentNo().matches("\\d{4,8}"))) {
                gs.setStudentNo(t[0]);
                changed = true;
            }
            // 整块信息区截图：姓名、班级、考号手写格完整包含，人工一次看全
            Map<String, Object> whole = unionInfoBox(info);
            if (whole != null) {
                cropRegion(norm, whole, dir.resolve(gs.getId() + "-info.jpg"), 24);
            }
            if (changed) {
                gradeSheetMapper.updateById(gs);
            }
        } catch (Exception e) {
            log.warn("姓名/班级/学号选区处理失败: {}", e.getMessage());
        }
    }

    /** 合并页：已有记录缺失的考生信息字段用本页识别结果补全（不覆盖人工确认/已识别内容） */
    private void fillMissingStudentInfo(GradeSheet gs, String[] pinfo) {
        if (gs == null || pinfo == null) {
            return;
        }
        boolean changed = false;
        if (blank(gs.getStudentNo()) && !blank(pinfo[0])) {
            gs.setStudentNo(pinfo[0]);
            changed = true;
        }
        if ((blank(gs.getStudentName()) || "待确认".equals(gs.getStudentName())) && !blank(pinfo[1])) {
            gs.setStudentName(pinfo[1]);
            changed = true;
        }
        if (blank(gs.getClassName()) && !blank(pinfo[2])) {
            gs.setClassName(pinfo[2]);
            changed = true;
        }
        if (changed) {
            gradeSheetMapper.updateById(gs);
        }
    }

    /**
     * 每页信息区识别：只识别手写考号（返回 {考号, 姓名, 班级}，姓名/班级恒为空串）。
     * 姓名/班级一律由考号查询考生库得出，不再做 OCR——省掉 2~3 次识别请求，单卡提速明显且不损正确率。
     */
    private String[] ocrStudentInfo(Map<?, ?> layout, BufferedImage norm, boolean ocrAvailable, int yOff) {
        String[] out = {"", "", ""};
        Map<?, ?> info = infoShifted((Map<?, ?>) layout.get("info"), yOff);
        if (info == null || !ocrAvailable) {
            return out;
        }
        try {
            boolean allowWholeFallback = true;
            if (info.get("idHandBox") instanceof Map<?, ?> hb) {
                byte[] b = cropBytes(norm, hb, 24);
                if (b != null) {
                    IdOcr r = ocrIdRegion(b);
                    out[0] = r.digits;
                    // 考号区仅印刷标签/空白时不再做整区兜底；识别到真实笔迹但未读出数字时才兜底
                    allowWholeFallback = r.hasContent;
                }
            }
            // 考号分块识别不出时，整块信息区 OCR 只补考号
            if (blank(out[0]) && allowWholeFallback) {
                Map<String, String> w = ocrInfoWhole(cropBytes(norm, unionInfoBox(info), 24));
                if (w.get("no") != null) {
                    out[0] = w.get("no");
                }
            }
        } catch (Exception e) {
            log.warn("考生信息区识别失败: {}", e.getMessage());
        }
        return out;
    }

    /** 等待并行 OCR 任务结果（异常按失败处理返回空串） */
    private String awaitOcr(Future<String> f) {
        if (f == null) {
            return "";
        }
        try {
            return f.get();
        } catch (Exception e) {
            return "";
        }
    }

    /** 从校正后的答题卡图裁剪选区并返回字节（裁剪失败返回 null） */
    private byte[] cropBytes(BufferedImage norm, Map<?, ?> box, int pad) {
        try {
            int x = Math.max(0, num(box.get("x"), 0) - pad);
            int y = Math.max(0, num(box.get("y"), 0) - pad);
            int w = Math.min(num(box.get("w"), 0) + 2 * pad, norm.getWidth() - x);
            int h = Math.min(num(box.get("h"), 0) + 2 * pad, norm.getHeight() - y);
            if (w <= 10 || h <= 10) {
                return null;
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            ImageIO.write(norm.getSubimage(x, y, w, h), "jpg", bos);
            return bos.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 发送 OCR 前把图片缩放到指定宽度内（等比、双线性插值）。
     * 300dpi 校正图单块区域宽约 2000+px，缩到 1200px 后 OCR 推理量减半以上，识别率不受影响；
     * 图片本身不大或缩放失败时返回原图字节。
     */
    private byte[] scaleForOcr(byte[] src, int maxWidth) {
        try {
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(src));
            if (img == null || img.getWidth() <= maxWidth) {
                return src;
            }
            int w = maxWidth;
            int h = Math.max(1, (int) Math.round(img.getHeight() * (double) maxWidth / img.getWidth()));
            BufferedImage small = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = small.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(img, 0, 0, w, h, null);
            g.dispose();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            ImageIO.write(small, "jpg", bos);
            return bos.toByteArray();
        } catch (Exception e) {
            return src;
        }
    }

    /** 考号区识别结果：digits=识别出的考号；hasContent=区域内是否有真实笔迹内容（非印刷占位文字） */
    private static final class IdOcr {
        final String digits;
        final boolean hasContent;

        IdOcr(String digits, boolean hasContent) {
            this.digits = digits;
            this.hasContent = hasContent;
        }
    }

    /** 去除印刷标签、下划线、标点后是否已无实际内容（空白考号区常识别出「考号」「____」等） */
    private static boolean infoContentEmpty(String raw) {
        if (raw == null) {
            return true;
        }
        String s = raw.replaceAll("[\\s_\\-—－:：,，.。、|/\\\\]", "")
                .replace("准考证号", "").replace("准考证", "")
                .replace("考号", "").replace("涂卡", "")
                .replace("姓名", "").replace("班级", "")
                .replace("学校", "").replace("年级", "").replace("学号", "");
        return s.isEmpty();
    }

    /** 考号手写 OCR：1~8 位数字都采纳（短学号也能识别）；普通识别无有效结果时再用增强识别兜底 */
    private IdOcr ocrIdRegion(byte[] img) {
        if (img == null || !ocrClient.isAvailable()) {
            return new IdOcr("", false);
        }
        byte[] scaled = scaleForOcr(img, 1200);
        try {
            String raw = flat(String.join("", ocrClient.recognizeText(scaled)));
            String text = digitsOnly(raw);
            if (text.matches("\\d{1,8}")) {
                return new IdOcr(text, true);
            }
            // 普通识别只识别出印刷标签/下划线等占位内容：该区域基本为空白，跳过增强与整区兜底
            if (!raw.trim().isEmpty() && infoContentEmpty(raw)) {
                return new IdOcr("", false);
            }
            String enhancedRaw = flat(ocrClient.recognizeTextEnhanced(scaled));
            String enhancedDigits = digitsOnly(enhancedRaw);
            if (enhancedDigits.matches("\\d{1,8}")) {
                return new IdOcr(enhancedDigits, true);
            }
            boolean hasContent = (!raw.trim().isEmpty() && !infoContentEmpty(raw))
                    || (!enhancedRaw.trim().isEmpty() && !infoContentEmpty(enhancedRaw));
            return new IdOcr("", hasContent);
        } catch (Exception e) {
            return new IdOcr("", false);
        }
    }

    /** 姓名/班级 OCR：剔除标签、冒号与印刷下划线；普通 OCR 识别不出时用增强识别再试一次（手写小字识别率更高） */
    private String ocrInfoRegion(byte[] img, String label) {
        if (img == null || !ocrClient.isAvailable()) {
            return "";
        }
        byte[] scaled = scaleForOcr(img, 1200);
        try {
            String text = cleanInfoText(String.join("", ocrClient.recognizeText(scaled)), label);
            if (validInfoText(text)) {
                return text;
            }
            text = cleanInfoText(flat(ocrClient.recognizeTextBest(scaled)), label);
            return validInfoText(text) ? text : "";
        } catch (Exception e) {
            return "";
        }
    }

    private static String flat(String s) {
        return s == null ? "" : String.join("", s.split("\\n"));
    }

    private static String digitsOnly(String s) {
        return s == null ? "" : s.replaceAll("[^0-9]", "");
    }

    private static String cleanInfoText(String raw, String label) {
        return (raw == null ? "" : raw).replace(label, "")
                .replaceAll("[：:\\s_\\-—－]", "").trim();
    }

    /** 中文需 2 字以上（防印刷下划线被误认成「一」），含字母/数字的混合短文本（六1、6A、三(2)班）也可 */
    private static boolean validInfoText(String text) {
        return !text.isEmpty() && text.length() <= 16
                && text.matches("[\\u4e00-\\u9fa5A-Za-z0-9()（）·]+")
                && (text.matches(".*[A-Za-z0-9].*") || text.length() >= 2);
    }

    /** 该字段尚未识别出可靠值（空、占位词），可被 OCR/人工更正覆盖 */
    private static boolean unrecognized(String v) {
        return v == null || v.isBlank() || "待确认".equals(v) || "未识别".equals(v);
    }

    /** 整块信息区 OCR：一次性识别姓名/班级/考号，作为分块 OCR 的兜底补全，最大限度保证记录内容完整 */
    private Map<String, String> ocrInfoWhole(byte[] img) {
        Map<String, String> m = new LinkedHashMap<>();
        try {
            if (img == null || !ocrClient.isAvailable()) {
                return m;
            }
            String text = String.join("", ocrClient.recognizeText(scaleForOcr(img, 1200)))
                    .replaceAll("\\s+", "");
            Matcher mn = Pattern.compile(
                    "(?:姓名|娃名|姓|名)\\s*[：:]?\\s*([\\u4e00-\\u9fa5A-Za-z·]{1,16}?)\\s*(?=班级|考号|$)").matcher(text);
            if (mn.find()) {
                String v = cleanInfo(mn.group(1));
                if (v != null) {
                    m.put("name", v);
                }
            }
            Matcher mc = Pattern.compile(
                    "(?:班级|班|级)\\s*[：:]?\\s*([\\u4e00-\\u9fa5A-Za-z0-9()（）·]{1,20}?)\\s*(?=考号|$)").matcher(text);
            if (mc.find()) {
                String v = cleanInfo(mc.group(1));
                if (v != null) {
                    m.put("class", v);
                }
            }
            Matcher mi = Pattern.compile("(?:考号|考|号)\\s*[：:]?\\s*(\\d{1,12})").matcher(text);
            String no = null;
            if (mi.find()) {
                String cand = mi.group(1);
                if (cand.length() >= 6 && cand.length() <= 8) {
                    no = cand;
                }
            }
            // 兜底：整块信息区内最长的 4~8 位连续数字串即为考号（年级「五1班」的 1 位、分数等短数字不会误命中）
            if (no == null) {
                Matcher dig = Pattern.compile("\\d{4,8}").matcher(text);
                String best = null;
                while (dig.find()) {
                    String s = dig.group();
                    if (best == null || s.length() > best.length()) {
                        best = s;
                    }
                }
                no = best;
            }
            if (no != null) {
                m.put("no", no);
            }
        } catch (Exception ignored) {
        }
        return m;
    }

    /** 清理 OCR 文本中的残留标点 / 标签符号 */
    private static String cleanInfo(String s) {
        if (s == null) {
            return null;
        }
        String t = s.replaceAll("[：:，,。.、\\-—－_/\\\\\\s]", "").trim();
        return t.isEmpty() ? null : t;
    }

    /**
     * 多页答题卡自动归并目标：在同一答题卡模板的已有阅卷记录里，
     * 找「考号相同（或姓名相同）且尚未包含本页任何题目」的记录。
     * 找不到返回 null（新建记录）；本页题目与记录重复说明是重复扫描，不归并。
     */
    private Long findAutoMergeTarget(Long sheetId, String[] student, List<?> cells) {
        Set<Long> pageItems = new HashSet<>();
        for (Object o : cells) {
            if (o instanceof Map<?, ?> c && c.get("paperItemId") instanceof Number n) {
                pageItems.add(n.longValue());
            }
        }
        if (pageItems.isEmpty() || student == null) {
            return null;
        }
        String no = blank(student[0]) ? "" : student[0].trim();
        String name = blank(student[1]) || "待确认".equals(student[1]) ? "" : student[1].trim();
        if (no.isBlank() && name.isBlank()) {
            return null;
        }
        List<GradeSheet> candidates = gradeSheetMapper.selectList(new LambdaQueryWrapper<GradeSheet>()
                .eq(GradeSheet::getSheetId, sheetId)
                .orderByDesc(GradeSheet::getId));
        for (GradeSheet g : candidates) {
            boolean match = (!no.isBlank() && no.equals(trimToEmpty(g.getStudentNo())))
                    || (!name.isBlank() && name.equals(trimToEmpty(g.getStudentName())));
            if (!match) {
                continue;
            }
            if (!detailContainsAny(g.getDetailJson(), pageItems)) {
                return g.getId();
            }
        }
        return null;
    }

    /** 明细里是否已包含给定题目（判断该页是否已合并过 / 是否重复扫描） */
    private boolean detailContainsAny(String detailJson, Set<Long> itemIds) {
        try {
            List<?> raw = json.readValue(detailJson == null ? "[]" : detailJson, List.class);
            for (Object o : raw) {
                if (o instanceof Map<?, ?> d && d.get("paperItemId") instanceof Number n
                        && itemIds.contains(n.longValue())) {
                    return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    /**
     * 把信息区各选区的 y 坐标平移到指定页（多页答题卡的信息区每页都绘制，
     * 布局 JSON 里的坐标是首页坐标系，识别第 2 页及以后要按页号平移）。
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> infoShifted(Map<?, ?> info, int yOff) {
        if (info == null || yOff == 0) {
            return info == null ? null : new LinkedHashMap<>((Map<String, Object>) info);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : info.entrySet()) {
            Object v = e.getValue();
            if (v instanceof Map<?, ?> b) {
                Map<String, Object> nb = new LinkedHashMap<>((Map<String, Object>) b);
                if (nb.get("y") instanceof Number n) {
                    nb.put("y", n.intValue() + yOff);
                }
                out.put(String.valueOf(e.getKey()), nb);
            } else {
                out.put(String.valueOf(e.getKey()), v);
            }
        }
        return out;
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static String trimToEmpty(String s) {
        return s == null ? "" : s.trim();
    }

    /** 合并信息区各选区（旧布局含考号涂点区）为一块完整矩形 */
    private Map<String, Object> unionInfoBox(Map<?, ?> info) {
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, maxX = 0, maxY = 0;
        for (String k : new String[]{"nameBox", "classBox", "idDigitBox", "idHandBox"}) {
            if (info.get(k) instanceof Map<?, ?> b) {
                int x = num(b.get("x"), 0), y = num(b.get("y"), 0);
                minX = Math.min(minX, x);
                minY = Math.min(minY, y);
                maxX = Math.max(maxX, x + num(b.get("w"), 0));
                maxY = Math.max(maxY, y + num(b.get("h"), 0));
            }
        }
        // 旧版布局才有涂卡区几何参数，有才纳入合并范围
        if (info.get("idBubbleStartX") != null) {
            int digits = num(info.get("idDigits"), 8);
            int bx0 = num(info.get("idBubbleStartX"), 0);
            int gx = num(info.get("idBubbleGapX"), 76);
            int gy = num(info.get("idBubbleGapY"), 56);
            int r = num(info.get("idBubbleR"), 20);
            int startY = num(info.get("idStartY"), 0);
            minX = Math.min(minX, bx0 - r);
            minY = Math.min(minY, startY - r - 40);
            maxX = Math.max(maxX, bx0 + (digits - 1) * gx + r);
            maxY = Math.max(maxY, startY + 9 * gy + r);
        }
        if (minX >= maxX || minY >= maxY) {
            return null;
        }
        Map<String, Object> box = new LinkedHashMap<>();
        box.put("x", minX);
        box.put("y", minY);
        box.put("w", maxX - minX);
        box.put("h", maxY - minY);
        return box;
    }

    /** 按布局坐标从校正后的答题卡图上裁剪选区 */
    private boolean cropRegion(BufferedImage norm, Map<?, ?> box, Path out) {
        return cropRegion(norm, box, out, 0);
    }

    /** pad 为四周留白，保证标签、填写内容与手写边框完整不被裁切 */
    private boolean cropRegion(BufferedImage norm, Map<?, ?> box, Path out, int pad) {
        try {
            int x = Math.max(0, num(box.get("x"), 0) - pad);
            int y = Math.max(0, num(box.get("y"), 0) - pad);
            int w = Math.min(num(box.get("w"), 0) + 2 * pad, norm.getWidth() - x);
            int h = Math.min(num(box.get("h"), 0) + 2 * pad, norm.getHeight() - y);
            if (w <= 10 || h <= 10) {
                return false;
            }
            ImageIO.write(norm.getSubimage(x, y, w, h), "jpg", out.toFile());
            return true;
        } catch (Exception e) {
            log.warn("选区截取失败: {}", e.getMessage());
            return false;
        }
    }

    /**
     * 按题查错：某道题失分（得分 < 满分）的考生列表。
     * 从每条阅卷记录的逐题明细（detailJson）里取该题得分与卷面满分比较。
     */
    public List<Map<String, Object>> wrongStudents(Long paperId, Long paperItemId) {
        PaperItem item = itemMapper.selectById(paperItemId);
        if (item == null) {
            throw new BizException("题目明细不存在");
        }
        BigDecimal full = item.getScore() == null ? BigDecimal.ZERO : item.getScore();
        List<GradeSheet> sheets = gradeSheetMapper.selectList(new LambdaQueryWrapper<GradeSheet>()
                .eq(GradeSheet::getPaperId, paperId)
                .orderByAsc(GradeSheet::getId));
        List<Map<String, Object>> out = new ArrayList<>();
        for (GradeSheet gs : sheets) {
            BigDecimal got = null;
            if (gs.getDetailJson() != null && !gs.getDetailJson().isBlank()) {
                try {
                    for (Map<String, Object> d : json.readValue(gs.getDetailJson(),
                            new TypeReference<List<Map<String, Object>>>() {
                            })) {
                        if (d.get("paperItemId") != null
                                && String.valueOf(d.get("paperItemId")).equals(String.valueOf(paperItemId))) {
                            got = toScore(d.get("gotScore"));
                            break;
                        }
                    }
                } catch (Exception e) {
                    log.warn("按题查错解析明细失败 gradeId={}: {}", gs.getId(), e.getMessage());
                }
            }
            // 没有该题明细的记录（旧数据/截图模式）按 0 分视为出错
            if (got == null) {
                got = BigDecimal.ZERO;
            }
            if (got.compareTo(full) < 0) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("gradeId", gs.getId());
                m.put("studentNo", gs.getStudentNo());
                m.put("studentName", gs.getStudentName());
                m.put("className", gs.getClassName());
                m.put("gotScore", got);
                m.put("fullScore", full);
                m.put("createTime", gs.getCreateTime());
                out.add(m);
            }
        }
        return out;
    }

    private static BigDecimal toScore(Object o) {
        if (o == null) {
            return null;
        }
        try {
            return new BigDecimal(String.valueOf(o));
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 标准答案变更后的自动重判：该题目可能被多张试卷引用，对这些试卷的全部阅卷记录，
     * 按当前标准答案重新比对已识别的学生作答（detailJson 快照），重算客观题判定与得分，
     * 并同步重算总分。答题详情与错题统计读的就是这份明细，重判后即自动一致。
     * 主观题（MANUAL）与空白作答（BLANK）不随标准答案变化，保持原样。
     *
     * @return {updatedSheets 重判记录数, changedSheets 判定发生变化的记录数}
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> regradeQuestion(Long questionId) {
        List<PaperItem> items = itemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                .eq(PaperItem::getQuestionId, questionId));
        Question q = questionMapper.selectById(questionId);
        if (items.isEmpty() || q == null) {
            return Map.of("updatedSheets", 0, "changedSheets", 0);
        }
        Map<Long, PaperItem> itemMap = items.stream()
                .collect(Collectors.toMap(PaperItem::getId, i -> i, (a, b) -> a));
        int updated = 0;
        List<Long> paperIds = items.stream().map(PaperItem::getPaperId).distinct().toList();
        for (Long paperId : paperIds) {
            List<GradeSheet> sheets = gradeSheetMapper.selectList(new LambdaQueryWrapper<GradeSheet>()
                    .eq(GradeSheet::getPaperId, paperId).orderByAsc(GradeSheet::getId));
            for (GradeSheet gs : sheets) {
                if (gs.getDetailJson() == null || gs.getDetailJson().isBlank()) {
                    continue;
                }
                List<Map<String, Object>> details;
                try {
                    details = json.readValue(gs.getDetailJson(),
                            new TypeReference<List<Map<String, Object>>>() {
                            });
                } catch (Exception e) {
                    log.warn("重判解析明细失败 gradeId={}: {}", gs.getId(), e.getMessage());
                    continue;
                }
                boolean anyChange = false;
                BigDecimal objSum = BigDecimal.ZERO, subjSum = BigDecimal.ZERO;
                for (Map<String, Object> d : details) {
                    Long itemId = toLong(d.get("paperItemId"));
                    PaperItem it = itemId == null ? null : itemMap.get(itemId);
                    // 非本题目的明细保持原样，但计入总分汇总
                    if (it != null && !"MANUAL".equals(String.valueOf(d.get("verdict")))) {
                        String sa = d.get("studentAnswer") == null ? "" : String.valueOf(d.get("studentAnswer")).trim();
                        if (!sa.isBlank()) {
                            // 与判分时一致的答案映射：判断题 √/× → A/B，选择题随机重排映射
                            String standard = q.getAnswer() == null ? "" : q.getAnswer().trim();
                            if ("JUDGE".equals(it.getQType())) {
                                if (standard.contains("√") || standard.contains("对") || standard.contains("正确")) {
                                    standard = "A";
                                } else if (standard.contains("×") || standard.contains("错")) {
                                    standard = "B";
                                }
                            }
                            standard = remapStandardAnswer(standard, it.getOptionOrder());
                            boolean ok = standard.equals(sa) || standard.contains(sa);
                            BigDecimal newGot = ok
                                    ? (it.getScore() == null ? BigDecimal.ZERO : it.getScore())
                                    : BigDecimal.ZERO;
                            BigDecimal oldGot = toScore(d.get("gotScore"));
                            if (oldGot == null) {
                                oldGot = BigDecimal.ZERO;
                            }
                            String oldVerdict = String.valueOf(d.get("verdict"));
                            if (newGot.compareTo(oldGot) != 0 || !oldVerdict.equals(ok ? "CORRECT" : "WRONG")) {
                                anyChange = true;
                            }
                            d.put("standardAnswer", standard);
                            d.put("verdict", ok ? "CORRECT" : "WRONG");
                            d.put("score", it.getScore() == null ? d.get("score") : it.getScore());
                            d.put("gotScore", newGot);
                        }
                    }
                    BigDecimal got = toScore(d.get("gotScore"));
                    if (got == null) {
                        got = BigDecimal.ZERO;
                    }
                    if ("MANUAL".equals(String.valueOf(d.get("verdict")))) {
                        subjSum = subjSum.add(got);
                    } else {
                        objSum = objSum.add(got);
                    }
                }
                if (!anyChange) {
                    continue;
                }
                try {
                    gs.setDetailJson(json.writeValueAsString(details));
                    gs.setObjectiveScore(objSum.setScale(1, RoundingMode.HALF_UP));
                    gs.setSubjectiveScore(subjSum.setScale(1, RoundingMode.HALF_UP));
                    gs.setTotalScore(objSum.add(subjSum).setScale(1, RoundingMode.HALF_UP));
                    gradeSheetMapper.updateById(gs);
                    updated++;
                } catch (Exception e) {
                    log.warn("重判写回失败 gradeId={}: {}", gs.getId(), e.getMessage());
                }
            }
        }
        if (updated > 0) {
            log.info("标准答案变更重判 questionId={} paperIds={} 更新 {} 条阅卷记录", questionId, paperIds, updated);
        }
        return Map.of("updatedSheets", updated, "changedSheets", updated);
    }

    /**
     * 自定义答题卡修改标准答案后的自动重判：标准答案保存在答题卡布局中，
     * 这里按题目明细 id（paperItemId）更新该答题卡全部阅卷记录的客观题判定与得分。
     * 主观题（MANUAL）与空白作答保持原样。
     */
    @Transactional(rollbackFor = Exception.class)
    public int regradeCustomAnswers(Long paperId, Map<Long, String> answersByItem) {
        if (paperId == null || answersByItem == null || answersByItem.isEmpty()) {
            return 0;
        }
        List<GradeSheet> sheets = gradeSheetMapper.selectList(new LambdaQueryWrapper<GradeSheet>()
                .eq(GradeSheet::getPaperId, paperId));
        int updated = 0;
        for (GradeSheet gs : sheets) {
            if (gs.getDetailJson() == null || gs.getDetailJson().isBlank()) {
                continue;
            }
            List<Map<String, Object>> details;
            try {
                details = json.readValue(gs.getDetailJson(), new TypeReference<List<Map<String, Object>>>() {
                });
            } catch (Exception e) {
                log.warn("自定义答题卡重判解析明细失败 gradeId={}: {}", gs.getId(), e.getMessage());
                continue;
            }
            boolean any = false;
            BigDecimal objSum = BigDecimal.ZERO, subjSum = BigDecimal.ZERO;
            for (Map<String, Object> d : details) {
                Long pid = toLong(d.get("paperItemId"));
                String verdict = String.valueOf(d.get("verdict"));
                if (pid != null && answersByItem.containsKey(pid)) {
                    String rawAns = answersByItem.get(pid) == null ? "" : String.valueOf(answersByItem.get(pid)).trim();
                    if ("MANUAL".equals(verdict)) {
                        // 主观题只同步参考答案文本，不改判定与得分
                        String oldStd = d.get("standardAnswer") == null ? "" : String.valueOf(d.get("standardAnswer"));
                        if (!rawAns.equals(oldStd)) {
                            d.put("standardAnswer", rawAns);
                            any = true;
                        }
                    } else {
                        String qType = String.valueOf(d.get("qType"));
                        String std = normalizeAnswer(rawAns);
                        if ("JUDGE".equals(qType)) {
                            if (std.contains("√") || std.contains("对") || std.contains("正确")) {
                                std = "A";
                            } else if (std.contains("×") || std.contains("错")) {
                                std = "B";
                            }
                        }
                        String sa = d.get("studentAnswer") == null ? "" : String.valueOf(d.get("studentAnswer")).trim();
                        boolean blank = sa.isEmpty();
                        boolean ok = !blank && (std.equals(sa) || std.contains(sa));
                        BigDecimal full = toBigDecimal(d.get("score"));
                        d.put("standardAnswer", std);
                        d.put("verdict", blank ? "BLANK" : (ok ? "CORRECT" : "WRONG"));
                        d.put("gotScore", blank ? BigDecimal.ZERO : (ok ? full : BigDecimal.ZERO));
                        any = true;
                    }
                }
                BigDecimal got = toBigDecimal(d.get("gotScore"));
                if ("MANUAL".equals(String.valueOf(d.get("verdict")))) {
                    subjSum = subjSum.add(got);
                } else {
                    objSum = objSum.add(got);
                }
            }
            if (!any) {
                continue;
            }
            try {
                gs.setDetailJson(json.writeValueAsString(details));
                gs.setObjectiveScore(objSum.setScale(1, RoundingMode.HALF_UP));
                gs.setSubjectiveScore(subjSum.setScale(1, RoundingMode.HALF_UP));
                gs.setTotalScore(objSum.add(subjSum).setScale(1, RoundingMode.HALF_UP));
                gradeSheetMapper.updateById(gs);
                updated++;
            } catch (Exception e) {
                log.warn("自定义答题卡重判写回失败 gradeId={}: {}", gs.getId(), e.getMessage());
            }
        }
        return updated;
    }

    /**
     * 自定义答题卡修改逐小题分值后，同步已有阅卷记录的满分、得分上限与总分。
     * 客观题答对时得分跟随新满分；主观题仅同步满分并把已给分限制在新满分以内，不覆盖教师已给分。
     */
    @Transactional(rollbackFor = Exception.class)
    public int syncCustomScores(Long paperId, Map<Long, BigDecimal> scoresByItem) {
        if (paperId == null || scoresByItem == null || scoresByItem.isEmpty()) {
            return 0;
        }
        List<GradeSheet> sheets = gradeSheetMapper.selectList(new LambdaQueryWrapper<GradeSheet>()
                .eq(GradeSheet::getPaperId, paperId));
        int updated = 0;
        for (GradeSheet gs : sheets) {
            if (gs.getDetailJson() == null || gs.getDetailJson().isBlank()) {
                continue;
            }
            List<Map<String, Object>> details;
            try {
                details = json.readValue(gs.getDetailJson(), new TypeReference<List<Map<String, Object>>>() {
                });
            } catch (Exception e) {
                log.warn("自定义答题卡分值同步解析明细失败 gradeId={}: {}", gs.getId(), e.getMessage());
                continue;
            }
            boolean any = false;
            BigDecimal objSum = BigDecimal.ZERO, subjSum = BigDecimal.ZERO;
            for (Map<String, Object> d : details) {
                Long pid = toLong(d.get("paperItemId"));
                BigDecimal newScore = pid == null ? null : scoresByItem.get(pid);
                if (newScore != null) {
                    BigDecimal oldScore = toBigDecimal(d.get("score"));
                    if (newScore.compareTo(oldScore) != 0) {
                        d.put("score", newScore);
                        any = true;
                    }
                    BigDecimal got = toBigDecimal(d.get("gotScore"));
                    if ("CORRECT".equals(String.valueOf(d.get("verdict")))) {
                        if (got.compareTo(newScore) != 0) {
                            d.put("gotScore", newScore);
                            any = true;
                        }
                    } else if ("MANUAL".equals(String.valueOf(d.get("verdict")))
                            && got.compareTo(newScore) > 0) {
                        d.put("gotScore", newScore);
                        any = true;
                    }
                }
                BigDecimal got = toBigDecimal(d.get("gotScore"));
                if ("MANUAL".equals(String.valueOf(d.get("verdict")))) {
                    subjSum = subjSum.add(got);
                } else {
                    objSum = objSum.add(got);
                }
            }
            if (!any) {
                continue;
            }
            try {
                gs.setDetailJson(json.writeValueAsString(details));
                gs.setObjectiveScore(objSum.setScale(1, RoundingMode.HALF_UP));
                gs.setSubjectiveScore(subjSum.setScale(1, RoundingMode.HALF_UP));
                gs.setTotalScore(objSum.add(subjSum).setScale(1, RoundingMode.HALF_UP));
                gradeSheetMapper.updateById(gs);
                updated++;
            } catch (Exception e) {
                log.warn("自定义答题卡分值同步写回失败 gradeId={}: {}", gs.getId(), e.getMessage());
            }
        }
        return updated;
    }

    /**
     * 自定义答题卡旧阅卷记录缺少参考答案时，从当前答题卡布局按题目明细 id 回填，
     * 仅补空值、不覆盖已有答案（答案变更由 regradeCustomAnswers 处理）。
     */
    private boolean fillCustomStandardAnswers(GradeSheet gs, List<Map<String, Object>> details) {
        if (gs == null || details == null || details.isEmpty()) {
            return false;
        }
        AnswerSheet sheet = gs.getSheetId() == null ? null : sheetMapper.selectAnyById(gs.getSheetId());
        if (sheet == null && gs.getPaperId() != null) {
            sheet = sheetMapper.selectLatestAnyByPaper(gs.getPaperId());
        }
        if (sheet == null || sheet.getLayoutJson() == null) {
            return false;
        }
        Map<?, ?> layout;
        try {
            layout = json.readValue(sheet.getLayoutJson(), Map.class);
        } catch (Exception e) {
            return false;
        }
        if (!Boolean.TRUE.equals(layout.get("custom"))) {
            return false;
        }
        Object rawCells = layout.get("cells");
        if (!(rawCells instanceof List<?> list)) {
            return false;
        }
        Map<Long, String> ansByItem = new HashMap<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> c)) continue;
            Long pid = toLong(c.get("paperItemId"));
            Object ans = c.get("answer");
            if (pid != null && ans != null && !String.valueOf(ans).isBlank()) {
                ansByItem.put(pid, String.valueOf(ans));
            }
        }
        if (ansByItem.isEmpty()) {
            return false;
        }
        boolean changed = false;
        for (Map<String, Object> d : details) {
            Long pid = toLong(d.get("paperItemId"));
            if (pid == null) continue;
            String cur = d.get("standardAnswer") == null ? "" : String.valueOf(d.get("standardAnswer"));
            if (!cur.isBlank()) continue;
            String a = ansByItem.get(pid);
            if (a != null) {
                d.put("standardAnswer", a);
                changed = true;
            }
        }
        return changed;
    }

    /**
     * 错题统计：聚合该试卷全部阅卷记录的逐题明细，按题统计失分人数与出错率，
     * 按出错率由高到低返回；每题附失分考生名单（含判分与作答），供错题重新组卷。
     * 同一考生（考号+班级+姓名一致）的多条记录只计最高分那条，与阅卷统计口径一致。
     */
    public List<Map<String, Object>> wrongQuestions(Long paperId) {
        Paper paper = paperMapper.selectById(paperId);
        if (paper == null) {
            throw new BizException("试卷不存在");
        }
        List<PaperItem> items = itemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                .eq(PaperItem::getPaperId, paperId)
                .orderByAsc(PaperItem::getId));
        if (items.isEmpty()) {
            throw new BizException("该试卷没有题目");
        }
        List<GradeSheet> sheets = gradeSheetMapper.selectList(new LambdaQueryWrapper<GradeSheet>()
                .eq(GradeSheet::getPaperId, paperId)
                .orderByAsc(GradeSheet::getId));
        // 同一考生多条记录只保留总分最高的一条
        Map<String, GradeSheet> merged = new LinkedHashMap<>();
        int unknown = 0;
        for (GradeSheet gs : sheets) {
            String key = identityKey(gs);
            if (key == null) {
                key = "__raw__" + (gs.getId() == null ? unknown++ : gs.getId());
            }
            GradeSheet cur = merged.get(key);
            if (cur == null || total(gs).compareTo(total(cur)) > 0) {
                merged.put(key, gs);
            }
        }

        Map<Long, Integer> answered = new HashMap<>();
        Map<Long, List<Map<String, Object>>> wrongStudents = new HashMap<>();
        Map<Long, String> qNos = new HashMap<>();
        Set<Long> itemIds = items.stream().map(PaperItem::getId).collect(Collectors.toSet());
        for (GradeSheet gs : merged.values()) {
            List<Map<String, Object>> details = null;
            if (gs.getDetailJson() != null && !gs.getDetailJson().isBlank()) {
                try {
                    details = json.readValue(gs.getDetailJson(), new TypeReference<List<Map<String, Object>>>() {
                    });
                } catch (Exception e) {
                    log.warn("错题统计解析明细失败 gradeId={}: {}", gs.getId(), e.getMessage());
                }
            }
            // 没有明细的记录（旧数据/截图模式）不参与逐题统计，只影响总人数
            if (details == null) {
                continue;
            }
            for (Map<String, Object> d : details) {
                Long itemId = toLong(d.get("paperItemId"));
                if (itemId == null || !itemIds.contains(itemId)) {
                    continue;
                }
                Object qNo = d.get("qNo");
                if (qNo != null) {
                    qNos.putIfAbsent(itemId, String.valueOf(qNo));
                }
                BigDecimal got = toScore(d.get("gotScore"));
                if (got == null) {
                    got = BigDecimal.ZERO;
                }
                BigDecimal full = toScore(d.get("score"));
                if (full == null || full.compareTo(BigDecimal.ZERO) <= 0) {
                    continue;
                }
                answered.merge(itemId, 1, Integer::sum);
                if (got.compareTo(full) < 0) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("gradeId", gs.getId());
                    m.put("studentNo", gs.getStudentNo());
                    m.put("studentName", gs.getStudentName());
                    m.put("className", gs.getClassName());
                    m.put("qNo", d.get("qNo"));
                    m.put("verdict", d.get("verdict"));
                    m.put("studentAnswer", d.get("studentAnswer"));
                    m.put("gotScore", got);
                    m.put("fullScore", full);
                    wrongStudents.computeIfAbsent(itemId, k -> new ArrayList<>()).add(m);
                }
            }
        }

        List<Map<String, Object>> out = new ArrayList<>();
        for (PaperItem it : items) {
            int answeredCnt = answered.getOrDefault(it.getId(), 0);
            List<Map<String, Object>> wrong = wrongStudents.getOrDefault(it.getId(), List.of());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("paperItemId", it.getId());
            m.put("questionId", it.getQuestionId());
            // qNo 存于明细中（PaperItem 无此字段），无明细时退化为卷内顺序号
            m.put("qNo", qNos.getOrDefault(it.getId(), String.valueOf(it.getSortNo() == null ? "" : it.getSortNo())));
            m.put("sectionName", it.getSectionName());
            m.put("qType", it.getQType());
            m.put("score", it.getScore());
            m.put("answered", answeredCnt);
            m.put("wrongCount", wrong.size());
            m.put("wrongRate", answeredCnt == 0 ? 0
                    : (int) Math.round(wrong.size() * 100.0 / answeredCnt));
            m.put("wrongStudents", wrong);
            out.add(m);
        }
        // 出错率高在前；相同时失分人数多在前
        out.sort((a, b) -> {
            int r = Integer.compare((int) b.get("wrongRate"), (int) a.get("wrongRate"));
            return r != 0 ? r : Integer.compare((int) b.get("wrongCount"), (int) a.get("wrongCount"));
        });
        return out;
    }

    /** 考生身份合并键（考号+班级+姓名，三者齐全才算同一考生） */
    private static String identityKey(GradeSheet gs) {
        String s = norm(gs.getStudentNo());
        String c = norm(gs.getClassName());
        String n = norm(gs.getStudentName());
        if (s == null || c == null || n == null || "未识别".equals(s) || "待确认".equals(n) || "待确认".equals(c)) {
            return null;
        }
        return s + "|" + c + "|" + n;
    }

    private static String norm(String v) {
        if (v == null) {
            return null;
        }
        String t = v.trim();
        return t.isEmpty() ? null : t;
    }

    private static BigDecimal total(GradeSheet gs) {
        return gs.getTotalScore() == null ? BigDecimal.ZERO : gs.getTotalScore();
    }

    private static Long toLong(Object o) {
        if (o == null) {
            return null;
        }
        try {
            return Long.parseLong(String.valueOf(o));
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 与考生库核对，以考生库为准：
     *  1. 考号（涂卡/手写 OCR）能在库中精确匹配 → 姓名、班级一律采用库内信息（手写识别不准也无妨）；
     *  2. 考号没对上但识别出的姓名在库中唯一 → 用库内记录回填考号与班级（手写考号识别错位的兜底）；
     *  3. 都对不上 → 保持识别结果并标记「不在考生库」，由人工修正（不再自动登记新考生）。
     * @return 是否命中考生库
     */
    private boolean matchStudentLibrary(GradeSheet gs) {
        if (gs == null) {
            return false;
        }
        try {
            String no = gs.getStudentNo() == null ? "" : gs.getStudentNo().trim();
            // 规则：姓名/班级只由考号查询考生库得出，不再按 OCR 姓名反猜考号（避免张冠李戴）
            if (no.matches("\\d{4,8}")) {
                Student s = studentService.matchByNo(no);
                if (s != null) {
                    if (!no.equals(s.getStudentNo())) {
                        log.info("考号 {} 以考生库为准更正为 {}", no, s.getStudentNo());
                    }
                    gs.setStudentNo(s.getStudentNo());
                    gs.setStudentName(s.getName());
                    if (s.getClassName() != null) {
                        gs.setClassName(s.getClassName());
                    }
                    return true;
                }
            }
        } catch (Exception e) {
            log.warn("考生库核对失败（不影响阅卷）: {}", e.getMessage());
        }
        return false;
    }

    /** 修改阅卷记录的学号/班级/姓名：三者允许人工更正，更正后三者一致的记录在阅卷统计时会被合并为一条成绩 */
    @Transactional(rollbackFor = Exception.class)
    public GradeSheet updateInfo(Long id, String studentNo, String className, String studentName) {
        GradeSheet gs = gradeSheetMapper.selectById(id);
        if (gs == null) {
            throw new BizException("阅卷记录不存在");
        }
        // 规则：姓名/班级一律由考号决定（不再采用 OCR 识别值）——
        // 考号在考生表 → 回填考生库登记的姓名/班级；考号为空/未识别/不在考生表 → 清空姓名与班级。
        if (studentNo != null) {
            String v = studentNo.trim();
            gs.setStudentNo(v.isEmpty() ? "未识别" : v);
            String no = gs.getStudentNo();
            Student s = no.matches("\\d{4,8}") ? studentService.matchByNo(no) : null;
            if (s != null) {
                gs.setStudentName(s.getName() == null ? "" : s.getName());
                gs.setClassName(s.getClassName() == null ? "" : s.getClassName());
            } else {
                gs.setStudentName("");
                gs.setClassName("");
            }
        } else {
            // 未带考号时允许显式修改姓名/班级（占位词视为清空）
            if (className != null) {
                String v = className.trim();
                gs.setClassName("待确认".equals(v) || v.isEmpty() ? "" : v);
            }
            if (studentName != null) {
                String v = studentName.trim();
                gs.setStudentName("待确认".equals(v) || v.isEmpty() ? "" : v);
            }
        }
        gradeSheetMapper.updateById(gs);
        return gs;
    }

    /** 读取答题卡原图字节；不存在返回 null */
    public byte[] loadImage(Long id) {
        GradeSheet gs = gradeSheetMapper.selectById(id);
        if (gs == null || gs.getImagePath() == null || gs.getImagePath().isBlank()) {
            return null;
        }
        try {
            Path p = Paths.get(gs.getImagePath());
            return Files.exists(p) ? Files.readAllBytes(p) : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 读取透视校正整图字节（原图对错标记用）；不存在返回 null */
    public byte[] loadNormImage(Long id) {
        try {
            Path p = Paths.get(storageRoot, "grade", id + "-norm.jpg");
            return Files.exists(p) ? Files.readAllBytes(p) : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 读取多页答题卡指定页的图片（norm=true 读校正图）；首页回退旧文件名 */
    public byte[] loadPageImage(Long id, int pageIndex, boolean norm) {
        try {
            Path dir = Paths.get(storageRoot, "grade");
            Path p = dir.resolve(id + (norm ? "-norm-p" : "-p") + pageIndex + ".jpg");
            if (!Files.exists(p) && pageIndex == 0) {
                p = dir.resolve(id + (norm ? "-norm" : "") + ".jpg");
            }
            return Files.exists(p) ? Files.readAllBytes(p) : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 供列表缩略图展示的小图：宽度限制 240px、质量 0.78，首次生成后缓存到磁盘 */
    public byte[] loadThumbPreview(Long id, int pageIndex) {
        try {
            Path dir = Paths.get(storageRoot, "grade");
            Path src = dir.resolve(id + "-p" + pageIndex + ".jpg");
            if (!Files.exists(src) && pageIndex == 0) {
                src = dir.resolve(id + ".jpg");
            }
            if (!Files.exists(src)) return null;
            Path cached = dir.resolve(id + "-p" + pageIndex + "-thumb.jpg");
            if (Files.exists(cached) && Files.getLastModifiedTime(cached).compareTo(Files.getLastModifiedTime(src)) >= 0) {
                return Files.readAllBytes(cached);
            }
            BufferedImage img = ImageIO.read(src.toFile());
            if (img == null) return Files.readAllBytes(src);
            final int maxW = 240;
            int w = img.getWidth(), h = img.getHeight();
            BufferedImage out = img;
            if (w > maxW) {
                int nh = Math.max(1, Math.round(h * maxW / (float) w));
                out = new BufferedImage(maxW, nh, BufferedImage.TYPE_INT_RGB);
                Graphics2D g = out.createGraphics();
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g.drawImage(img, 0, 0, maxW, nh, null);
                g.dispose();
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            ImageIO.write(out, "jpg", bos);
            byte[] bytes = bos.toByteArray();
            Files.write(cached, bytes);
            return bytes;
        } catch (Exception e) {
            return loadPageImage(id, pageIndex, false);
        }
    }

    /** 供原图弹窗展示的缩放版校正图：宽度限制 1400px、质量 0.82，首次生成后缓存到磁盘，之后直接读缓存 */
    public byte[] loadNormPreview(Long id, int pageIndex) {
        try {
            Path dir = Paths.get(storageRoot, "grade");
            Path src = dir.resolve(id + "-norm-p" + pageIndex + ".jpg");
            if (!Files.exists(src) && pageIndex == 0) {
                src = dir.resolve(id + "-norm.jpg");
            }
            if (!Files.exists(src)) return null;
            Path cached = dir.resolve(id + "-norm-p" + pageIndex + "-sm.jpg");
            // 原图更新后重新生成缩略图
            if (Files.exists(cached) && Files.getLastModifiedTime(cached).compareTo(Files.getLastModifiedTime(src)) >= 0) {
                return Files.readAllBytes(cached);
            }
            BufferedImage img = ImageIO.read(src.toFile());
            if (img == null) return Files.readAllBytes(src);
            final int maxW = 1400;
            int w = img.getWidth(), h = img.getHeight();
            BufferedImage out = img;
            if (w > maxW) {
                int nh = Math.max(1, Math.round(h * maxW / (float) w));
                out = new BufferedImage(maxW, nh, BufferedImage.TYPE_INT_RGB);
                Graphics2D g = out.createGraphics();
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g.drawImage(img, 0, 0, maxW, nh, null);
                g.dispose();
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            ImageIO.write(out, "jpg", bos);
            byte[] bytes = bos.toByteArray();
            Files.write(cached, bytes);
            return bytes;
        } catch (Exception e) {
            return loadPageImage(id, pageIndex, true);
        }
    }

    /**
     * 为历史记录补生成透视校正整图（原图对错标记用）：
     * 读原图 → 按答题卡布局做透视校正 → 存 grade/{id}-norm.jpg。已有则直接返回成功。
     */
    public boolean regenNorm(Long id) {
        GradeSheet gs = gradeSheetMapper.selectById(id);
        if (gs == null) {
            throw new BizException("阅卷记录不存在");
        }
        if (normImageExists(id)) {
            return true;
        }
        byte[] bytes = loadImage(id);
        if (bytes == null) {
            throw new BizException("该记录没有保存原图，无法生成校正图");
        }
        if (gs.getSheetId() == null) {
            throw new BizException("该记录没有关联答题卡模板，无法生成校正图");
        }
        try {
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(bytes));
            if (img == null) {
                throw new BizException("原图读取失败");
            }
            AnswerSheet sheet = sheetMapper.selectAnyById(gs.getSheetId());
            if (sheet == null && gs.getPaperId() != null) {
                sheet = sheetMapper.selectLatestAnyByPaper(gs.getPaperId());
            }
            if (sheet == null || sheet.getLayoutJson() == null) {
                throw new BizException("答题卡模板布局缺失，无法生成校正图");
            }
            Map<?, ?> layout = json.readValue(sheet.getLayoutJson(), Map.class);
            int pageW = num(layout.get("pageWidth"), 2480);
            int pageH = num(layout.get("pageHeight"), 3508);
            BufferedImage norm = PerspectiveCorrector.normalize(img, pageW, pageH, layout);
            Path dir = Paths.get(storageRoot, "grade");
            Files.createDirectories(dir);
            ImageIO.write(norm, "jpg", dir.resolve(id + "-norm.jpg").toFile());
            log.info("记录 {} 已补生成校正图", id);
            return true;
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            log.warn("补生成校正图失败 {}: {}", id, e.getMessage());
            throw new BizException("生成校正图失败，请重试");
        }
    }

    private boolean normImageExists(Long id) {
        try {
            Path dir = Paths.get(storageRoot, "grade");
            if (Files.exists(dir.resolve(id + "-norm.jpg"))) return true;
            try (var stream = Files.list(dir)) {
                return stream.anyMatch(p -> p.getFileName().toString().startsWith(id + "-norm-p"));
            }
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 从答题卡布局中提取每题作答区在整卡上的位置（300dpi 像素坐标），
     * 供前端把对错标记按比例叠加到校正整图上。
     */
    private Map<String, Object> layoutMarks(Long sheetId, Long paperId) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("pageWidth", 2480);
        out.put("pageHeight", 3508);
        out.put("pageCount", 1);
        List<Map<String, Object>> cells = new ArrayList<>();
        if (sheetId != null) {
            try {
                // 旧阅卷记录关联的答题卡常被"重新生成"逻辑删除；selectById 会被
                // 逻辑删除过滤掉，导致 cells 为空、原图上一个标记都不显示。
                // 这里用含已删除记录的查询，拿原模板布局；彻底缺失时回退同试卷最新模板。
                AnswerSheet sheet = sheetMapper.selectAnyById(sheetId);
                if (sheet == null && paperId != null) {
                    sheet = sheetMapper.selectLatestAnyByPaper(paperId);
                }
                if (sheet != null && sheet.getLayoutJson() != null) {
                    Map<?, ?> layout = json.readValue(sheet.getLayoutJson(), Map.class);
                    out.put("pageWidth", num(layout.get("pageWidth"), 2480));
                    out.put("pageHeight", num(layout.get("pageHeight"), 3508));
                    out.put("pageCount", num(layout.get("pageCount"), 1));
                    Object rawCells = layout.get("cells");
                    if (rawCells instanceof List<?> list) {
                        for (Object o : list) {
                            if (o instanceof Map<?, ?> c) {
                                Map<String, Object> m = new LinkedHashMap<>();
                                Object pid = c.get("paperItemId");
                                if (pid == null || !(c.get("box") instanceof Map<?, ?> bx)) {
                                    continue;
                                }
                                m.put("paperItemId", pid);
                                m.put("qNo", c.get("qNo"));
                                m.put("page", num(c.get("page"), 0));
                                m.put("box", bx);
                                cells.add(m);
                            }
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("答题卡布局解析失败（不返回标记）: {}", e.getMessage());
                cells.clear();
            }
        }
        out.put("cells", cells);
        return out;
    }

    /** 删除阅卷记录（逻辑删除），并清理原图与姓名/班级选区截图 */
    @Transactional(rollbackFor = Exception.class)
    public int deleteRecords(List<Long> ids) {
        int n = 0;
        for (Long id : ids) {
            if (id == null) {
                continue;
            }
            GradeSheet gs = gradeSheetMapper.selectById(id);
            if (gs == null) {
                continue;
            }
            gradeSheetMapper.deleteById(id);
            n++;
            cleanupImages(gs);
        }
        return n;
    }

    /** 按答题卡 id 统计关联阅卷记录数（供删除前警告） */
    public int countBySheetIds(List<Long> sheetIds) {
        if (sheetIds == null || sheetIds.isEmpty()) return 0;
        List<Long> distinct = sheetIds.stream().filter(Objects::nonNull).distinct().toList();
        if (distinct.isEmpty()) return 0;
        Long cnt = gradeSheetMapper.selectCount(new LambdaQueryWrapper<GradeSheet>()
                .in(GradeSheet::getSheetId, distinct));
        return cnt == null ? 0 : cnt.intValue();
    }

    /** 删除答题卡时一并删除所有关联阅卷记录（含图片文件） */
    @Transactional(rollbackFor = Exception.class)
    public int deleteBySheetIds(List<Long> sheetIds) {
        if (sheetIds == null || sheetIds.isEmpty()) return 0;
        List<Long> distinct = sheetIds.stream().filter(Objects::nonNull).distinct().toList();
        if (distinct.isEmpty()) return 0;
        List<GradeSheet> sheets = gradeSheetMapper.selectList(new LambdaQueryWrapper<GradeSheet>()
                .in(GradeSheet::getSheetId, distinct));
        List<Long> ids = sheets.stream().map(GradeSheet::getId).toList();
        return ids.isEmpty() ? 0 : deleteRecords(ids);
    }

    /** 删除记录对应的所有图片文件：原图 + 各类选区/作答区截图（{id}-*.jpg） */
    private void cleanupImages(GradeSheet gs) {
        try {
            if (gs.getImagePath() != null && !gs.getImagePath().isBlank()) {
                Files.deleteIfExists(Paths.get(gs.getImagePath()));
            }
            Path dir = Paths.get(storageRoot, "grade");
            if (Files.isDirectory(dir)) {
                try (var stream = Files.list(dir)) {
                    stream.filter(p -> p.getFileName().toString().startsWith(gs.getId() + "-"))
                            .forEach(p -> {
                                try {
                                    Files.deleteIfExists(p);
                                } catch (Exception ignored) {
                                }
                            });
                }
            }
        } catch (Exception e) {
            log.warn("删除阅卷图片失败: {}", e.getMessage());
        }
    }

    /** 单题作答区 OCR：识别不出返回空串，人工仍可看完整截图 */
    public String ocrCellCrop(Long id, Long itemId) {
        byte[] b = loadCellCrop(id, itemId);
        if (b == null || !ocrClient.isAvailable()) {
            return "";
        }
        return ocrClient.recognizeTextBest(scaleForOcr(b, 1200));
    }

    /** 读取单题作答区截图；不存在返回 null */
    public byte[] loadCellCrop(Long id, Long itemId) {
        try {
            Path p = Paths.get(storageRoot, "grade", id + "-cell-" + itemId + ".jpg");
            return Files.exists(p) ? Files.readAllBytes(p) : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 逐题裁剪作答区到 grade/{id}-cell-{paperItemId}.jpg：
     * 客观题为涂点格（含题号与涂点），主观题为答题框；并在明细里补 cellCrop 地址。
     */
    private void cropAnswerCells(Map<?, ?> layout, BufferedImage norm, GradeSheet gs,
                                 List<Map<String, Object>> details, boolean useOcr) throws Exception {
        Path dir = Paths.get(storageRoot, "grade");
        Files.createDirectories(dir);
        Map<Long, String> urlByItem = new HashMap<>();
        Map<Long, String> ocrByItem = new HashMap<>();
        boolean ocrReady = useOcr && ocrClient.isAvailable();
        List<?> cells = (List<?>) layout.get("cells");
        List<Future<Map.Entry<Long, String>>> ocrTasks = new ArrayList<>();
        if (cells != null) {
            for (Object o : cells) {
                Map<?, ?> cell = (Map<?, ?>) o;
                long pid = num(cell.get("paperItemId"), 0);
                if (pid <= 0 || !(cell.get("box") instanceof Map<?, ?> bx)) {
                    continue;
                }
                Path out = dir.resolve(gs.getId() + "-cell-" + pid + ".jpg");
                if (cropRegion(norm, bx, out)) {
                    urlByItem.put(pid, "/api/grading/" + gs.getId() + "/cell/" + pid);
                    // 主观题（填空/解答）自动 OCR 学生手写答案；客观题用涂点判定结果，无需 OCR。
                    // 多道主观题并发识别（ocrAnswerArea 内部会先做空白框跳过判断）
                    if (ocrReady && !"bubble".equals(String.valueOf(cell.get("renderType")))) {
                        String qNo = String.valueOf(cell.get("qNo"));
                        ocrTasks.add(ocrPool.submit(() -> Map.entry(pid, ocrAnswerArea(norm, bx, out, qNo))));
                    }
                }
            }
        }
        for (Future<Map.Entry<Long, String>> f : ocrTasks) {
            try {
                Map.Entry<Long, String> e = f.get();
                if (e.getValue() != null && !e.getValue().isBlank()) {
                    ocrByItem.put(e.getKey(), e.getValue());
                }
            } catch (Exception ignored) {
            }
        }
        boolean changed = false;
        for (Map<String, Object> d : details) {
            if (d.get("paperItemId") instanceof Number n) {
                long pid = n.longValue();
                if (urlByItem.containsKey(pid)) {
                    d.put("cellCrop", urlByItem.get(pid));
                    changed = true;
                }
                String t = ocrByItem.get(pid);
                if (t != null) {
                    d.put("ocrAnswer", t);
                    // 主观题原本 studentAnswer 为空，填入 OCR 结果供人工判分参考；不自动给分
                    if (d.get("studentAnswer") == null || String.valueOf(d.get("studentAnswer")).isBlank()) {
                        d.put("studentAnswer", t);
                    }
                    changed = true;
                }
            }
        }
        if (changed) {
            try {
                gs.setDetailJson(json.writeValueAsString(details));
                gradeSheetMapper.updateById(gs);
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * 主观题作答区 OCR：用去题头区域判断是否有手写墨迹（空白框不调 OCR，避免拖慢阅卷），
     * 识别时用完整作答区截图（含题头/横线，短文本 OCR 检测率明显更高）。
     */
    private String ocrAnswerArea(BufferedImage norm, Map<?, ?> box, Path fullCrop, String qNo) {
        try {
            int x = num(box.get("x"), 0), y = num(box.get("y"), 0);
            int w = num(box.get("w"), 0), h = num(box.get("h"), 0);
            int pad = 6;
            int header = Math.min(70, h / 3);   // 矮填空框也留出足够的作答区高度
            int rx = Math.max(0, x + pad), ry = Math.max(0, y + header);
            int rw = Math.min(w - 2 * pad, norm.getWidth() - rx);
            int rh = Math.min(h - header - pad, norm.getHeight() - ry);
            if (rw <= 30 || rh <= 20 || !hasInk(norm, rx, ry, rw, rh)) {
                return "";
            }
            String text = ocrClient.recognizeTextBest(scaleForOcr(Files.readAllBytes(fullCrop), 1200));
            // 增强识别会合并重复行；同时剔除印刷的「得分」与题号前缀，只保留学生手写内容
            String[] lines = text.split("\\n");
            StringBuilder sb = new StringBuilder();
            String prev = "";
            for (String line : lines) {
                String s = line.trim();
                if (s.isEmpty() || "得分".equals(s) || s.equals(prev)) {
                    continue;
                }
                if (qNo != null && qNo.matches("\\d{1,2}")) {
                    s = s.replaceFirst("^\\s*" + qNo + "\\s*[.、．:：]\\s*", "");
                }
                if (s.isEmpty()) {
                    continue;
                }
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(s);
                prev = line.trim();
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /** 判断作答区内是否有手写墨迹：整行连续的暗像素视为印刷横线排除掉 */
    private boolean hasInk(BufferedImage img, int x, int y, int w, int h) {
        int dark = 0, total = 0;
        for (int yy = y; yy < y + h; yy += 2) {
            int rowDark = 0, rowTotal = 0;
            for (int xx = x; xx < x + w; xx += 2) {
                int rgb = img.getRGB(xx, yy);
                int gray = ((rgb >> 16 & 0xFF) * 299 + (rgb >> 8 & 0xFF) * 587 + (rgb & 0xFF) * 114) / 1000;
                rowTotal++;
                if (gray < 130) {
                    rowDark++;
                }
            }
            total += rowTotal;
            if (rowDark < rowTotal * 0.3) {
                dark += rowDark;   // 非整行横线，计入手写墨迹
            }
        }
        // 用绝对墨迹量：大答题框里一行手写占整框比例很低，用比例会漏判
        return dark >= 100;
    }

    /**
     * 题号：优先用答题卡布局里算好的「大题内序号」（与试卷一致），
     * 旧版布局没有该字段时退回题库里的原卷题号
     */
    private static String cellNo(Map<?, ?> cell, Question q) {
        Object v = cell == null ? null : cell.get("qNo");
        if (v != null && !String.valueOf(v).isBlank()) {
            return String.valueOf(v);
        }
        return q == null || q.getQNo() == null ? "" : q.getQNo();
    }

    private static int num(Object o, int def) {
        if (o == null) {
            return def;
        }
        return o instanceof Number n ? n.intValue() : def;
    }
}
