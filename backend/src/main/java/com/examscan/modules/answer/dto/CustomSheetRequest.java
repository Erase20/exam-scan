package com.examscan.modules.answer.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/**
 * 新建/编辑自定义答题卡请求：A4 固定尺寸，大题类型来自题型字典，
 * 每个大题可设置小题数量、每题分数、是否自定义版面大小。
 */
@Data
public class CustomSheetRequest {
    private String title;
    /** 最少页数（内容自动排版超过时以实际页数为准） */
    private Integer pageCount;
    private List<Section> sections;

    @Data
    public static class Section {
        private String sectionName;
        /** 题型编码（内置/自定义题型，来自 /api/question-types/list） */
        @JsonProperty("qType")
        private String qType;
        /** 小题数量 */
        private Integer count;
        /** 每题分数 */
        private BigDecimal score;
        /** 是否自定义大小（默认样式 false） */
        private Boolean customSize;
        /** 自定义大小：客观题为每行列数，主观题为每题作答行数/框高单位 */
        private Integer size;
    }
}
