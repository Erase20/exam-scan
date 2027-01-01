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
    /** 导入的原卷试卷图片（上传接口返回的 token），用于框选原题区域与保存切图 */
    private List<PaperImage> paperImages;
    private List<Section> sections;

    @Data
    public static class PaperImage {
        /** 上传接口返回的图片 token */
        private String token;
    }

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
        /** 原卷试卷图片上的框选区域（可选，仅自定义答题卡）；保存后该区域切图用于阅卷分析展示原题 */
        private PaperRegion paperRegion;
        /** 逐小题配置（可选）：按大题内小题序号 1..count 一一对应，可分别设置分值与原卷区域 */
        private List<SubItem> subItems;
    }

    /** 逐小题配置：分值覆盖大题每题分，原卷区域覆盖大题区域 */
    @Data
    public static class SubItem {
        /** 该小题分值（为空时沿用大题每题分 score） */
        private BigDecimal score;
        /** 该小题在原卷图片上的框选区域（为空时沿用大题 paperRegion） */
        private PaperRegion paperRegion;
    }

    /** 原卷切图区域：图片 token + 归一化坐标（0~1，相对图片左上角） */
    @Data
    public static class PaperRegion {
        private String image;
        private Double x;
        private Double y;
        private Double w;
        private Double h;
    }
}
