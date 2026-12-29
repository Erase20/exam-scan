package com.examscan.modules.paper.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 试卷大题定义：按试卷保存大题名称与题型，允许存在没有小题的空大题 */
@Data
@TableName("paper_section")
public class PaperSection {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long paperId;
    private Integer sectionNo;
    private String sectionName;
    private String qType;
    private LocalDateTime createTime;
}
