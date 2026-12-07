package com.examscan.modules.question.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.examscan.common.BizException;
import com.examscan.modules.paper.entity.PaperItem;
import com.examscan.modules.paper.mapper.PaperItemMapper;
import com.examscan.modules.question.entity.Question;
import com.examscan.modules.question.mapper.QuestionMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 题库去重：按「规范化题干 + 选项内容」分组，答案不同也视为同一道题的重复录入。
 * 删除重复题时把试卷引用重定向到保留题，避免试卷丢题；
 * 同一试卷里已同时引用两题时直接删掉重复引用，避免同卷出现两道一样的题。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class QuestionDedupService {

    private final QuestionMapper questionMapper;
    private final PaperItemMapper paperItemMapper;
    private final ObjectMapper json = new ObjectMapper();

    private static final Pattern NON_WORD = Pattern.compile("[^\\p{L}\\p{N}]+");

    /** 归一化文本：去空白与标点、全角转半角、小写——打印/OCR 的标点差异不影响判重 */
    private static String norm(String s) {
        if (s == null) {
            return "";
        }
        String t = s.replace('Ａ', 'A').replace('Ｂ', 'B').replace('Ｃ', 'C').replace('Ｄ', 'D')
                .replace('Ｅ', 'E').replace('（', '(').replace('）', ')')
                .replace('，', ',').replace('。', '.').replace('：', ':').replace('；', ';')
                .replace('？', '?').replace('！', '!').replace('－', '-').replace('＿', '_')
                .replace('“', '"').replace('”', '"').replace('‘', '\'');
        return NON_WORD.matcher(t).replaceAll("").toLowerCase(java.util.Locale.ROOT);
    }

    /** 选项指纹：只取内容、按内容排序，忽略选项字母（随机重排不影响判重） */
    private String optionFingerprint(String options) {
        if (options == null || options.isBlank()) {
            return "";
        }
        try {
            List<Map<String, Object>> opts = json.readValue(options, new TypeReference<List<Map<String, Object>>>() {
            });
            return opts.stream()
                    .map(o -> norm(String.valueOf(o.get("content") == null ? "" : o.get("content"))))
                    .filter(s -> !s.isEmpty())
                    .sorted()
                    .collect(Collectors.joining("|"));
        } catch (Exception e) {
            return norm(options);
        }
    }

    private String fingerprint(Question q) {
        return norm(q.getStem()) + "#" + optionFingerprint(q.getOptions());
    }

    /** 重复组：{fingerprint, count, keepId, questions:[{id, stem, answer, source, qType, refs}]} */
    public Map<String, Object> preview() {
        List<Question> all = questionMapper.selectList(new LambdaQueryWrapper<Question>()
                .select(Question::getId, Question::getStem, Question::getOptions, Question::getAnswer,
                        Question::getQType, Question::getSource, Question::getCourseNo, Question::getSeq));
        Map<String, List<Question>> byFp = new LinkedHashMap<>();
        for (Question q : all) {
            String stem = norm(q.getStem());
            if (stem.isEmpty()) {
                continue;
            }
            byFp.computeIfAbsent(fingerprint(q), k -> new ArrayList<>()).add(q);
        }
        List<Map<String, Object>> groups = new ArrayList<>();
        int dupCount = 0;
        for (Map.Entry<String, List<Question>> e : byFp.entrySet()) {
            List<Question> qs = e.getValue();
            if (qs.size() < 2) {
                continue;
            }
            Map<Long, Integer> refs = refCount(qs.stream().map(Question::getId).toList());
            List<Question> sorted = new ArrayList<>(qs);
            // 保留优先级：被试卷引用多 > 手动/导入题 > id 小（最早入库）
            sorted.sort((a, b) -> {
                int c = Integer.compare(refs.getOrDefault(b.getId(), 0), refs.getOrDefault(a.getId(), 0));
                if (c != 0) {
                    return c;
                }
                c = Boolean.compare(!"SCAN".equals(b.getSource()), !"SCAN".equals(a.getSource()));
                if (c != 0) {
                    return c;
                }
                return Long.compare(a.getId(), b.getId());
            });
            List<Map<String, Object>> items = new ArrayList<>();
            for (Question q : sorted) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", q.getId());
                m.put("stem", trimStem(q.getStem()));
                m.put("answer", q.getAnswer() == null ? "" : q.getAnswer());
                m.put("qType", q.getQType());
                m.put("source", q.getSource());
                m.put("courseNo", q.getCourseNo());
                m.put("refs", refs.getOrDefault(q.getId(), 0));
                m.put("keep", q.getId().equals(sorted.get(0).getId()));
                items.add(m);
            }
            Map<String, Object> g = new LinkedHashMap<>();
            g.put("fingerprint", e.getKey());
            g.put("count", qs.size());
            g.put("keepId", sorted.get(0).getId());
            g.put("questions", items);
            groups.add(g);
            dupCount += qs.size() - 1;
        }
        groups.sort((a, b) -> Integer.compare((int) b.get("count"), (int) a.get("count")));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("totalQuestions", all.size());
        out.put("groups", groups);
        out.put("groupCount", groups.size());
        out.put("dupCount", dupCount);
        return out;
    }

    private Map<Long, Integer> refCount(List<Long> qids) {
        Map<Long, Integer> m = new HashMap<>();
        if (qids.isEmpty()) {
            return m;
        }
        List<PaperItem> items = paperItemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                .in(PaperItem::getQuestionId, qids));
        for (PaperItem it : items) {
            m.merge(it.getQuestionId(), 1, Integer::sum);
        }
        return m;
    }

    private static String trimStem(String s) {
        String t = s == null ? "" : s.replaceAll("\\s+", " ").trim();
        return t.length() <= 120 ? t : t.substring(0, 120) + "…";
    }

    /** 执行去重：只处理仍存在的重复组（重新扫描，防止预览后数据变化） */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> dedupe(Set<Long> keepIds) {
        Map<String, Object> preview = preview();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> groups = (List<Map<String, Object>>) preview.get("groups");
        int deleted = 0, redirected = 0, removedRefs = 0;
        for (Map<String, Object> g : groups) {
            long keepId = ((Number) g.get("keepId")).longValue();
            if (keepIds != null && !keepIds.isEmpty() && !keepIds.contains(keepId)) {
                continue;
            }
            Set<Long> paperIdsWithKeep = paperItemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                    .eq(PaperItem::getQuestionId, keepId)).stream()
                    .map(PaperItem::getPaperId).filter(Objects::nonNull).collect(Collectors.toSet());
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> qs = (List<Map<String, Object>>) g.get("questions");
            for (Map<String, Object> q : qs) {
                long dupId = ((Number) q.get("id")).longValue();
                if (dupId == keepId) {
                    continue;
                }
                List<PaperItem> refs = paperItemMapper.selectList(new LambdaQueryWrapper<PaperItem>()
                        .eq(PaperItem::getQuestionId, dupId));
                for (PaperItem ref : refs) {
                    if (paperIdsWithKeep.contains(ref.getPaperId())) {
                        paperItemMapper.deleteById(ref.getId());
                        removedRefs++;
                    } else {
                        ref.setQuestionId(keepId);
                        paperItemMapper.updateById(ref);
                        paperIdsWithKeep.add(ref.getPaperId());
                        redirected++;
                    }
                }
                questionMapper.deleteById(dupId);
                deleted++;
            }
        }
        log.info("题库去重完成：删除 {} 道重复题，重定向 {} 条引用，移除同卷重复引用 {} 条", deleted, redirected, removedRefs);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deleted", deleted);
        out.put("redirected", redirected);
        out.put("removedRefs", removedRefs);
        return out;
    }
}
