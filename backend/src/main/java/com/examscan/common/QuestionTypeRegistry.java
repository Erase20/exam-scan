package com.examscan.common;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.examscan.modules.question.mapper.CustomQuestionTypeMapper;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.*;

/**
 * 全系统题型解析中心：内置题型（QuestionType 枚举）+ 用户自定义题型（question_type 表）。
 *
 * 内置题型的 code、中文名、标准大题顺序完全由枚举决定，不受自定义题型影响；
 * 自定义题型一律排在内置题型之后，按创建顺序递增（displayOrder 从 9 起）。
 * 自定义题型增删改后调用 {@link #reload()} 刷新缓存。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class QuestionTypeRegistry {

    private final CustomQuestionTypeMapper customMapper;

    /** 选项：code / label / builtin / displayOrder / id（仅自定义题型有 id） */
    public record Option(String code, String label, boolean builtin, int displayOrder, Long id) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("code", code);
            m.put("label", label);
            m.put("builtin", builtin);
            m.put("displayOrder", displayOrder);
            if (id != null) m.put("id", id);
            return m;
        }
    }

    private volatile List<Option> options = List.of();
    private volatile Map<String, Option> byCode = Map.of();

    @PostConstruct
    public synchronized void reload() {
        List<Option> list = new ArrayList<>();
        for (QuestionType t : QuestionType.values()) {
            list.add(new Option(t.name(), t.getLabel(), true, t.getDisplayOrder(), null));
        }
        try {
            List<CustomQuestionType> customs = customMapper.selectList(
                    new LambdaQueryWrapper<CustomQuestionType>()
                            .orderByAsc(CustomQuestionType::getDisplayOrder)
                            .orderByAsc(CustomQuestionType::getId));
            int order = QuestionType.values().length;
            for (CustomQuestionType c : customs) {
                if (c.getCode() == null || c.getName() == null) continue;
                list.add(new Option(c.getCode(), c.getName(), false,
                        c.getDisplayOrder() == null ? ++order : c.getDisplayOrder(), c.getId()));
            }
        } catch (Exception e) {
            // 表尚未创建（例如旧库未执行升级脚本）时退化为仅内置题型，不影响系统启动
            log.warn("加载自定义题型失败，暂只使用内置题型: {}", e.getMessage());
        }
        Map<String, Option> map = new LinkedHashMap<>();
        for (Option o : list) {
            map.put(o.code(), o);
        }
        byCode = Map.copyOf(map);
        options = List.copyOf(list);
    }

    /** 全部题型（内置在前，自定义在后） */
    public List<Option> list() {
        return options;
    }

    /** 供前端下拉使用的选项列表 */
    public List<Map<String, Object>> optionMaps() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Option o : options) {
            out.add(o.toMap());
        }
        return out;
    }

    /** 中文名称；内置题型返回枚举名，自定义题型返回用户名称，未知编码兜底「其他」 */
    public String labelOf(String code) {
        Option o = byCode.get(code);
        return o == null ? QuestionType.OTHER.getLabel() : o.label();
    }

    /** 标准大题顺序：内置 1..8，自定义 9..，未知编码排最后 */
    public int displayOrderOf(String code) {
        Option o = byCode.get(code);
        return o == null ? 1000 : o.displayOrder();
    }

    /** 编码是否为已注册的题型（内置或自定义） */
    public boolean isValid(String code) {
        return code != null && byCode.containsKey(code);
    }

    /** 是否为自定义题型 */
    public boolean isCustom(String code) {
        Option o = byCode.get(code);
        return o != null && !o.builtin();
    }

    /** 默认分值：内置沿用原有规则，自定义题型 5 分 */
    public BigDecimal defaultScore(String code) {
        if (code == null) return BigDecimal.valueOf(5);
        return switch (code) {
            case "CHOICE" -> BigDecimal.valueOf(3);
            case "FILL" -> BigDecimal.valueOf(2);
            case "JUDGE" -> BigDecimal.valueOf(2);
            case "CALC" -> BigDecimal.valueOf(6);
            case "ANSWER" -> BigDecimal.valueOf(8);
            case "DRAW" -> BigDecimal.valueOf(4);
            case "EXPERIMENT" -> BigDecimal.valueOf(6);
            default -> BigDecimal.valueOf(5);
        };
    }
}
