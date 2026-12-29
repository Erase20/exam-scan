package com.examscan.modules.question.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.examscan.common.BizException;
import com.examscan.common.CustomQuestionType;
import com.examscan.common.QuestionType;
import com.examscan.common.QuestionTypeRegistry;
import com.examscan.modules.question.mapper.CustomQuestionTypeMapper;
import com.examscan.modules.paper.entity.PaperItem;
import com.examscan.modules.paper.mapper.PaperItemMapper;
import com.examscan.modules.question.entity.Question;
import com.examscan.modules.question.mapper.QuestionMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;

/**
 * 自定义题型管理：增删改为用户自定义题型，内置题型只读、不受影响。
 */
@Service
@RequiredArgsConstructor
public class QuestionTypeService {

    private static final String CODE_PREFIX = "CUSTOM_";

    private final CustomQuestionTypeMapper customMapper;
    private final QuestionTypeRegistry registry;
    private final QuestionMapper questionMapper;
    private final PaperItemMapper paperItemMapper;

    /** 全部题型（内置 + 自定义），供前端下拉与题型管理页使用 */
    public List<Map<String, Object>> list() {
        return registry.optionMaps();
    }

    /** 新增自定义题型；返回新建的题型选项 */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> create(String rawName) {
        String name = normalizeName(rawName);
        checkNameAvailable(name, null);
        String code = nextCode();
        int order = registry.list().stream()
                .filter(o -> !o.builtin())
                .mapToInt(o -> o.displayOrder())
                .max().orElse(QuestionType.values().length) + 1;

        CustomQuestionType ct = new CustomQuestionType();
        ct.setCode(code);
        ct.setName(name);
        ct.setDisplayOrder(order);
        customMapper.insert(ct);
        registry.reload();
        return registry.list().stream()
                .filter(o -> code.equals(o.code()))
                .findFirst().map(o -> o.toMap()).orElse(Map.of());
    }

    /** 重命名自定义题型（内置题型不可修改） */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> rename(Long id, String rawName) {
        CustomQuestionType ct = requireCustom(id);
        String name = normalizeName(rawName);
        checkNameAvailable(name, id);
        ct.setName(name);
        customMapper.updateById(ct);
        registry.reload();
        return registry.list().stream()
                .filter(o -> ct.getCode().equals(o.code()))
                .findFirst().map(o -> o.toMap()).orElse(Map.of());
    }

    /** 删除自定义题型：仍有题目或试卷明细引用时拒绝删除，避免产生孤儿题型 */
    @Transactional(rollbackFor = Exception.class)
    public void delete(Long id) {
        CustomQuestionType ct = requireCustom(id);
        Long qCount = questionMapper.selectCount(new LambdaQueryWrapper<Question>()
                .eq(Question::getQType, ct.getCode()));
        Long itemCount = paperItemMapper.selectCount(new LambdaQueryWrapper<PaperItem>()
                .eq(PaperItem::getQType, ct.getCode()));
        long used = (qCount == null ? 0 : qCount) + (itemCount == null ? 0 : itemCount);
        if (used > 0) {
            throw new BizException("题型「" + ct.getName() + "」仍被 " + used
                    + " 处题目/试卷题目使用，请先改换题型后再删除");
        }
        customMapper.deleteById(id);
        registry.reload();
    }

    private CustomQuestionType requireCustom(Long id) {
        if (id == null) throw new BizException("题型不存在");
        CustomQuestionType ct = customMapper.selectById(id);
        if (ct == null) throw new BizException("题型不存在");
        if (!registry.isCustom(ct.getCode())) {
            throw new BizException("内置题型不可修改或删除");
        }
        return ct;
    }

    private static String normalizeName(String raw) {
        String name = raw == null ? "" : raw.trim();
        if (name.isEmpty()) throw new BizException("题型名称不能为空");
        if (name.length() > 30) throw new BizException("题型名称不能超过 30 字");
        return name;
    }

    private void checkNameAvailable(String name, Long excludeId) {
        for (QuestionType t : QuestionType.values()) {
            if (t.getLabel().equals(name) || t.name().equalsIgnoreCase(name)) {
                throw new BizException("「" + name + "」与内置题型重名");
            }
        }
        LambdaQueryWrapper<CustomQuestionType> w = new LambdaQueryWrapper<CustomQuestionType>()
                .eq(CustomQuestionType::getName, name);
        if (excludeId != null) w.ne(CustomQuestionType::getId, excludeId);
        if (customMapper.selectCount(w) > 0) {
            throw new BizException("题型「" + name + "」已存在");
        }
    }

    /** 生成不与内置题型及历史数据冲突的编码：CUSTOM_1, CUSTOM_2 ...（只增不复用） */
    private String nextCode() {
        int max = 0;
        max = Math.max(max, maxSuffix(customMapper.selectObjs(
                new LambdaQueryWrapper<CustomQuestionType>()
                        .select(CustomQuestionType::getCode)
                        .likeRight(CustomQuestionType::getCode, CODE_PREFIX))));
        max = Math.max(max, maxSuffix(questionMapper.selectObjs(
                new LambdaQueryWrapper<Question>()
                        .select(Question::getQType)
                        .likeRight(Question::getQType, CODE_PREFIX))));
        max = Math.max(max, maxSuffix(paperItemMapper.selectObjs(
                new LambdaQueryWrapper<PaperItem>()
                        .select(PaperItem::getQType)
                        .likeRight(PaperItem::getQType, CODE_PREFIX))));
        return CODE_PREFIX + (max + 1);
    }

    private static int maxSuffix(List<Object> codes) {
        if (codes == null) return 0;
        int max = 0;
        for (Object o : codes) {
            String s = o == null ? "" : String.valueOf(o);
            if (!s.startsWith(CODE_PREFIX)) continue;
            String tail = s.substring(CODE_PREFIX.length());
            if (tail.matches("\\d+")) {
                try {
                    max = Math.max(max, Integer.parseInt(tail));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return max;
    }
}
