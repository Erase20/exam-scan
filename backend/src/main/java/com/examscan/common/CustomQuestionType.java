package com.examscan.common;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 用户自定义题型：内置题型由 QuestionType 枚举定义，本表只存新增题型 */
@Data
@TableName("question_type")
public class CustomQuestionType {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String code;
    private String name;
    private Integer displayOrder;
    private LocalDateTime createTime;
}
