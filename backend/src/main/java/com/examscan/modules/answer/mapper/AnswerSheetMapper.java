package com.examscan.modules.answer.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.examscan.modules.answer.entity.AnswerSheet;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface AnswerSheetMapper extends BaseMapper<AnswerSheet> {

    /** 含已逻辑删除的答题卡模板：旧阅卷记录关联的模板被替换/删除后，仍需按原布局叠加标记 */
    @Select("SELECT * FROM answer_sheet WHERE id = #{id}")
    AnswerSheet selectAnyById(@Param("id") Long id);

    /** 该试卷最新模板（含已删除的），用于旧记录关联模板彻底缺失时的兜底 */
    @Select("SELECT * FROM answer_sheet WHERE paper_id = #{paperId} ORDER BY id DESC LIMIT 1")
    AnswerSheet selectLatestAnyByPaper(@Param("paperId") Long paperId);
}
