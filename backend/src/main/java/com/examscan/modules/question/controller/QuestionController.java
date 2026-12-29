package com.examscan.modules.question.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.examscan.common.BizException;
import com.examscan.common.R;
import com.examscan.modules.grading.service.GradingService;
import com.examscan.modules.paper.service.PaperService;
import com.examscan.modules.paper.entity.PaperItem;
import com.examscan.modules.paper.mapper.PaperItemMapper;
import com.examscan.modules.question.dto.QuestionQuery;
import com.examscan.modules.question.service.QuestionDedupService;
import com.examscan.modules.question.entity.Question;
import com.examscan.modules.question.mapper.QuestionMapper;
import com.examscan.modules.question.service.QuestionExportService;
import com.examscan.modules.question.service.QuestionSearchService;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.BeanUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

@RestController
@RequestMapping("/api/question")
@RequiredArgsConstructor
public class QuestionController {

    private final QuestionSearchService searchService;
    private final QuestionExportService exportService;
    private final QuestionMapper questionMapper;
    private final PaperItemMapper paperItemMapper;
    private final PaperService paperService;
    private final GradingService gradingService;
    private final QuestionDedupService dedupService;

    /** 搜题：条件 + 关键词分页 */
    @PostMapping("/search")
    public R<Page<Question>> search(@RequestBody QuestionQuery q) {
        return R.ok(searchService.search(q));
    }

    /** 相似题推荐 */
    @GetMapping("/{id}/similar")
    public R<List<Map<String, Object>>> similar(@PathVariable Long id,
                                                @RequestParam(defaultValue = "5") int topK) {
        return R.ok(searchService.similar(id, topK));
    }

    /** 按文本片段搜相似题（粘贴题干即可） */
    @PostMapping("/similar-by-text")
    public R<List<Map<String, Object>>> similarByText(@RequestBody Map<String, String> body) {
        String text = body.getOrDefault("text", "");
        return R.ok(searchService.similarByText(text, 10));
    }

    @GetMapping("/stats")
    public R<Map<String, Object>> stats() {
        return R.ok(searchService.stats());
    }

    /** 题库中已设置的课号去重列表（升序），供筛选下拉框使用 */
    @GetMapping("/course-nos")
    public R<List<String>> courseNos() {
        return R.ok(searchService.distinctCourseNos());
    }

    /**
     * 导出题库为 Excel。
     *
     * 列结构与导入模板一致，便于「导出 → 编辑 → 再导入」。
     * 传入 ids 时只导出指定的题目；否则按当前筛选条件导出（最多 10 万道）。
     */
    @PostMapping("/export")
    public ResponseEntity<?> export(@RequestBody(required = false) QuestionQuery q) {
        try {
            QuestionQuery query = q == null ? new QuestionQuery() : q;
            byte[] data = exportService.export(query, query.getIds());
            String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmm"));
            String fn = URLEncoder.encode("题库导出_" + stamp + ".xlsx", StandardCharsets.UTF_8)
                    .replace("+", "%20");
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + fn)
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .body(data);
        } catch (Exception e) {
            return ResponseEntity.status(500).contentType(MediaType.APPLICATION_JSON)
                    .body(R.fail("导出失败: " + e.getMessage()));
        }
    }

    @GetMapping("/{id}")
    public R<Question> get(@PathVariable Long id) {
        return R.ok(questionMapper.selectById(id));
    }

    /**
     * 新增 / 编辑题目。
     *
     * id 为空 = 手动新增一道题（source 记为 MANUAL，补齐各字段默认值）；
     * id 非空 = 校正已有题目（OCR 识别结果或历史数据）。
     * 编辑时若标准答案发生变化，自动对该题目关联的所有阅卷记录重判——
     * 答题详情/错题统计读的是判分快照，不重判就会与新答案不一致。
     */
    @PostMapping
    public R<Question> save(@RequestBody Question q,
                            @RequestParam(required = false, defaultValue = "false") boolean keepPaperPosition) {
        if (q.getId() == null) {
            if (q.getStem() == null || q.getStem().isBlank()) {
                throw new BizException("题干不能为空");
            }
            q.setSource(q.getSource() == null || q.getSource().isBlank() ? "MANUAL" : q.getSource());
            q.setStatus(q.getStatus() == null || q.getStatus().isBlank() ? "NORMAL" : q.getStatus());
            q.setQType(q.getQType() == null || q.getQType().isBlank() ? "OTHER" : q.getQType());
            q.setDifficulty(q.getDifficulty() == null ? 3 : Math.max(1, Math.min(5, q.getDifficulty())));
            q.setSeq(q.getSeq() == null ? 0 : q.getSeq());
            q.setSectionOrder(q.getSectionOrder() == null ? 0 : q.getSectionOrder());
            q.setHasImage(q.getHasImage() == null ? 0 : q.getHasImage());
            q.setDeleted(0);
            questionMapper.insert(q);
        } else {
            Question old = questionMapper.selectById(q.getId());
            questionMapper.updateById(q);
            String oldType = old == null || old.getQType() == null ? null : old.getQType().trim();
            String newType = q.getQType() == null ? null : q.getQType().trim();
            // 题型变更时同步已组试卷归类；从已组试卷内编辑小题时保持其原有位置不归类
            if (newType != null && !newType.isEmpty() && !newType.equals(oldType) && !keepPaperPosition) {
                paperService.reclassifyQuestion(q.getId(), newType);
            }
            boolean answerChanged = old != null && !java.util.Objects.equals(
                    old.getAnswer() == null ? "" : old.getAnswer().trim(),
                    q.getAnswer() == null ? "" : q.getAnswer().trim());
            if (answerChanged) {
                gradingService.regradeQuestion(q.getId());
            }
        }
        return R.ok(q);
    }

    @DeleteMapping("/{id}")
    public R<Void> delete(@PathVariable Long id) {
        questionMapper.deleteById(id);
        return R.ok();
    }

    /** 批量删除 */
    @PostMapping("/batch-delete")
    public R<Void> batchDelete(@RequestBody List<Long> ids) {
        if (ids != null && !ids.isEmpty()) {
            questionMapper.deleteByIds(ids);
        }
        return R.ok();
    }

    /** 合并多道题：保留第一道，其他题内容并入并把试卷引用重定向到保留题 */
    @PostMapping("/merge")
    @Transactional(rollbackFor = Exception.class)
    public R<Map<String, Object>> merge(@RequestBody Map<String, Object> body) {
        List<Long> ids = parseIds(body.get("ids"));
        if (ids.size() < 2) {
            throw new BizException("请至少选择两道题进行合并");
        }
        List<Question> qs = questionMapper.selectBatchIds(ids);
        if (qs.size() != ids.size()) {
            throw new BizException("部分题目不存在，无法合并");
        }
        Map<Long, Question> byId = new LinkedHashMap<>();
        for (Question q : qs) byId.put(q.getId(), q);
        Question keep = byId.get(ids.get(0));
        String oldAnswer = keep.getAnswer();

        keep.setStem(joinText(qs, Question::getStem, "\n"));
        keep.setOptions(mergeOptions(qs));
        keep.setAnswer(joinText(qs, Question::getAnswer, "；"));
        keep.setAnalysis(joinText(qs, Question::getAnalysis, "\n"));
        keep.setKnowledge(joinText(qs, Question::getKnowledge, "，"));
        keep.setImagePath(mergeImages(qs));
        keep.setHasImage(keep.getImagePath() == null || keep.getImagePath().isBlank() ? 0 : 1);
        BigDecimal score = BigDecimal.ZERO;
        for (Question q : qs) score = score.add(q.getScore() == null ? BigDecimal.ZERO : q.getScore());
        keep.setScore(score);
        questionMapper.updateById(keep);

        int redirected = 0, removedRefs = 0;
        for (int i = 1; i < ids.size(); i++) {
            Long sid = ids.get(i);
            List<PaperItem> refs = paperItemMapper.selectList(
                    new LambdaQueryWrapper<PaperItem>().eq(PaperItem::getQuestionId, sid));
            for (PaperItem ref : refs) {
                Long exists = paperItemMapper.selectCount(new LambdaQueryWrapper<PaperItem>()
                        .eq(PaperItem::getPaperId, ref.getPaperId())
                        .eq(PaperItem::getQuestionId, keep.getId()));
                if (exists != null && exists > 0) {
                    paperItemMapper.deleteById(ref.getId());
                    removedRefs++;
                } else {
                    ref.setQuestionId(keep.getId());
                    paperItemMapper.updateById(ref);
                    redirected++;
                }
            }
            questionMapper.deleteById(sid);
        }
        if (!Objects.equals(oldAnswer, keep.getAnswer())) {
            gradingService.regradeQuestion(keep.getId());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("keepId", keep.getId());
        out.put("merged", ids.size() - 1);
        out.put("redirected", redirected);
        out.put("removedRefs", removedRefs);
        return R.ok(out);
    }

    /** 拆分一道题：第一段更新原题保留试卷引用，其余段生成新题 */
    @PostMapping("/split")
    @Transactional(rollbackFor = Exception.class)
    public R<Map<String, Object>> split(@RequestBody Map<String, Object> body) {
        List<Long> ids = parseIds(body.containsKey("id") ? List.of(body.get("id")) : body.get("ids"));
        if (ids.size() != 1) throw new BizException("请选择一道题进行拆分");
        Question origin = questionMapper.selectById(ids.get(0));
        if (origin == null) throw new BizException("题目不存在");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> parts = (List<Map<String, Object>>) body.get("parts");
        if (parts == null || parts.size() < 2) throw new BizException("请至少拆成两段");

        BigDecimal total = origin.getScore() == null ? BigDecimal.ZERO : origin.getScore();
        int n = parts.size();
        BigDecimal each = total.divide(BigDecimal.valueOf(n), 1, RoundingMode.HALF_UP);
        BigDecimal used = BigDecimal.ZERO;
        String oldAnswer = origin.getAnswer();
        List<Long> outIds = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Map<String, Object> part = parts.get(i);
            Question q = origin;
            if (i > 0) {
                q = new Question();
                BeanUtils.copyProperties(origin, q);
                q.setId(null);
                q.setCreateTime(null);
                q.setUpdateTime(null);
                q.setDeleted(0);
            }
            q.setStem(str(part.get("stem")));
            q.setOptions(optionsOf(part.get("options")));
            q.setAnswer(str(part.get("answer")));
            q.setAnalysis(str(part.get("analysis")));
            if (part.containsKey("courseNo")) q.setCourseNo(str(part.get("courseNo")));
            if (part.containsKey("knowledge")) q.setKnowledge(str(part.get("knowledge")));
            BigDecimal score = part.containsKey("score") && part.get("score") != null
                    ? new BigDecimal(String.valueOf(part.get("score")))
                    : (i == n - 1 ? total.subtract(used) : each);
            q.setScore(score);
            used = used.add(score);
            String images = part.containsKey("imagePath") ? str(part.get("imagePath"))
                    : (i == 0 ? origin.getImagePath() : "");
            q.setImagePath(images);
            q.setHasImage(images == null || images.isBlank() ? 0 : 1);
            q.setQNo(origin.getQNo() == null ? null : origin.getQNo() + "-" + (i + 1));
            if (i == 0) {
                questionMapper.updateById(q);
                outIds.add(origin.getId());
            } else {
                questionMapper.insert(q);
                outIds.add(q.getId());
            }
        }
        if (!Objects.equals(oldAnswer, origin.getAnswer())) {
            gradingService.regradeQuestion(origin.getId());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ids", outIds);
        out.put("count", outIds.size());
        return R.ok(out);
    }

    /**
     * 批量设置课号（仅更新 course_no，不改动题目其他字段）。
     * courseNo 传空字符串表示批量清空课号。
     */
    @PostMapping("/batch-update-course-no")
    public R<Map<String, Object>> batchUpdateCourseNo(@RequestBody Map<String, Object> body) {
        String courseNo = body.get("courseNo") == null ? "" : String.valueOf(body.get("courseNo")).trim();
        if (courseNo.length() > 64) {
            throw new BizException("课号不能超过 64 个字符");
        }
        LinkedHashSet<Long> ids = new LinkedHashSet<>();
        Object rawIds = body.get("ids");
        if (rawIds instanceof Iterable<?>) {
            for (Object item : (Iterable<?>) rawIds) {
                if (item == null) continue;
                try {
                    ids.add(item instanceof Number
                            ? ((Number) item).longValue()
                            : Long.valueOf(String.valueOf(item).trim()));
                } catch (NumberFormatException ignored) {
                    // 忽略非法 id
                }
            }
        }
        if (ids.isEmpty()) {
            throw new BizException("请先选择要设置的题目");
        }
        int updated = 0;
        for (Long id : ids) {
            Question patch = new Question();
            patch.setId(id);
            patch.setCourseNo(courseNo);
            updated += questionMapper.updateById(patch);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("updated", updated);
        return R.ok(result);
    }

    /** 题库去重预览：按题干+选项分组，返回重复组及保留建议（不改动数据） */
    @GetMapping("/dedup-preview")
    public R<Map<String, Object>> dedupPreview() {
        return R.ok(dedupService.preview());
    }

    /** 执行去重：可只传要处理的组的 keepId 集合；空集合表示全部重复组 */
    @PostMapping("/dedupe")
    public R<Map<String, Object>> dedupe(@RequestBody(required = false) Set<Long> keepIds) {
        return R.ok(dedupService.dedupe(keepIds));
    }

    /** 清空确认页：预览将被删除的数据量 */
    @GetMapping("/clear-preview")
    public R<Map<String, Object>> clearPreview() {
        Map<String, Object> cnt = questionMapper.countBySource();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", num(cnt, "TOTAL", "total"));
        m.put("scanCount", num(cnt, "SCANCOUNT", "scanCount"));
        m.put("otherCount", num(cnt, "OTHERCOUNT", "otherCount"));
        m.put("paperItemCount", questionMapper.countPaperItems());
        return R.ok(m);
    }

    /**
     * 清空题库（物理删除，不可恢复）
     *
     * @param scope   all=全部题目；scan=仅扫描识别入库的题
     * @param confirm 必须为 CLEAR，作为二次确认，防止误调用
     */
    @DeleteMapping("/clear")
    public R<Map<String, Object>> clear(@RequestParam(defaultValue = "all") String scope,
                                        @RequestParam(defaultValue = "") String confirm) {
        if (!"CLEAR".equalsIgnoreCase(confirm)) {
            throw new BizException("确认字串不正确，已取消清空操作");
        }
        boolean onlyScan = "scan".equalsIgnoreCase(scope);
        int n = onlyScan ? questionMapper.deleteBySource("SCAN") : questionMapper.deleteAll();
        int items = questionMapper.deleteOrphanPaperItems();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("scope", onlyScan ? "scan" : "all");
        m.put("deletedQuestions", n);
        m.put("deletedPaperItems", items);
        return R.ok(m);
    }

    private static List<Long> parseIds(Object raw) {
        LinkedHashSet<Long> ids = new LinkedHashSet<>();
        if (raw instanceof Iterable<?> it) {
            for (Object o : it) {
                if (o == null) continue;
                try {
                    ids.add(o instanceof Number n ? n.longValue() : Long.valueOf(String.valueOf(o).trim()));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return new ArrayList<>(ids);
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private static String joinText(List<Question> qs, Function<Question, String> getter, String sep) {
        List<String> parts = new ArrayList<>();
        for (Question q : qs) {
            String v = getter.apply(q);
            if (v != null && !v.isBlank()) parts.add(v.trim());
        }
        return String.join(sep, parts);
    }

    private static String mergeImages(List<Question> qs) {
        LinkedHashSet<String> urls = new LinkedHashSet<>();
        for (Question q : qs) {
            if (q.getImagePath() == null) continue;
            for (String u : q.getImagePath().split(",")) {
                if (!u.isBlank()) urls.add(u.trim());
            }
        }
        return String.join(",", urls);
    }

    private String mergeOptions(List<Question> qs) {
        ObjectMapper om = new ObjectMapper();
        List<Object> out = new ArrayList<>();
        for (Question q : qs) {
            String s = q.getOptions();
            if (s == null || s.isBlank()) continue;
            try {
                List<?> arr = om.readValue(s, List.class);
                out.addAll(arr);
            } catch (Exception e) {
                for (String line : s.split("\n")) if (!line.isBlank()) out.add(line.trim());
            }
        }
        try {
            return om.writeValueAsString(out);
        } catch (Exception e) {
            return "";
        }
    }

    private String optionsOf(Object o) {
        if (o instanceof List<?> list) {
            try {
                return new ObjectMapper().writeValueAsString(list);
            } catch (Exception e) {
                return "";
            }
        }
        return str(o);
    }

    private static Object num(Map<String, Object> m, String... keys) {
        if (m == null) {
            return 0;
        }
        for (String k : keys) {
            for (Map.Entry<String, Object> e : m.entrySet()) {
                if (e.getKey() != null && e.getKey().equalsIgnoreCase(k)) {
                    return e.getValue() == null ? 0 : e.getValue();
                }
            }
        }
        return 0;
    }
}
