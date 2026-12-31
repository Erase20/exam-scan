package com.examscan;

import com.examscan.modules.answer.entity.AnswerSheet;
import com.examscan.modules.answer.mapper.AnswerSheetMapper;
import com.examscan.modules.grading.entity.GradeSheet;
import com.examscan.modules.grading.mapper.GradeSheetMapper;
import com.examscan.modules.paper.entity.Paper;
import com.examscan.modules.paper.entity.PaperItem;
import com.examscan.modules.paper.mapper.PaperItemMapper;
import com.examscan.modules.paper.mapper.PaperMapper;
import com.examscan.modules.student.entity.Student;
import com.examscan.modules.student.mapper.StudentMapper;
import com.examscan.modules.student.service.StudentService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
@Transactional
class StudentServiceTest {

    @Autowired
    private StudentService studentService;
    @Autowired
    private StudentMapper studentMapper;
    @Autowired
    private PaperMapper paperMapper;
    @Autowired
    private PaperItemMapper itemMapper;
    @Autowired
    private AnswerSheetMapper sheetMapper;
    @Autowired
    private GradeSheetMapper gradeSheetMapper;

    @Test
    @SuppressWarnings("unchecked")
    void listIncludesWrongQuestionsAndExportProducesXlsx() throws Exception {
        Paper p = new Paper();
        p.setTitle("考生汇总测试卷");
        p.setTotalScore(new BigDecimal("10.0"));
        p.setDuration(30);
        p.setQuestionCount(1);
        p.setPaperType("CUSTOM");
        p.setStatus("CUSTOM");
        p.setDeleted(0);
        paperMapper.insert(p);

        PaperItem item = new PaperItem();
        item.setPaperId(p.getId());
        item.setQuestionId(0L);
        item.setSectionNo(1);
        item.setSectionName("选择题");
        item.setQType("CHOICE");
        item.setSortNo(1);
        item.setScore(new BigDecimal("10.0"));
        itemMapper.insert(item);

        AnswerSheet sheet = new AnswerSheet();
        sheet.setPaperId(p.getId());
        sheet.setTitle("考生汇总答题卡");
        sheet.setLayoutJson("{}");
        sheet.setPageCount(1);
        sheet.setMarkerCount(4);
        sheet.setDeleted(0);
        sheetMapper.insert(sheet);

        Student stu = new Student();
        stu.setStudentNo("99009901");
        stu.setName("回归测试生");
        stu.setClassName("回归测试班");
        stu.setGrade("六年级");
        stu.setGender("男");
        studentMapper.insert(stu);

        String detail = "[{\"paperItemId\":" + item.getId() + ",\"questionId\":0,\"page\":0,\"qNo\":\"1\","
                + "\"sectionName\":\"选择题\",\"qType\":\"CHOICE\",\"standardAnswer\":\"A\","
                + "\"studentAnswer\":\"B\",\"verdict\":\"WRONG\",\"score\":10,\"gotScore\":0}]";
        GradeSheet g = new GradeSheet();
        g.setSheetId(sheet.getId());
        g.setPaperId(p.getId());
        g.setStudentNo("99009901");
        g.setStudentName("回归测试生");
        g.setClassName("回归测试班");
        g.setObjectiveScore(BigDecimal.ZERO);
        g.setSubjectiveScore(BigDecimal.ZERO);
        g.setTotalScore(BigDecimal.ZERO);
        g.setFullScore(new BigDecimal("10.0"));
        g.setStatus("AUTO");
        g.setMode("fast");
        g.setDetailJson(detail);
        g.setDeleted(0);
        gradeSheetMapper.insert(g);

        List<Map<String, Object>> rows = studentService.list(null, null, p.getId());
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).get("studentNo")).isEqualTo("99009901");
        List<Map<String, Object>> exams = (List<Map<String, Object>>) rows.get(0).get("exams");
        assertThat(exams).hasSize(1);
        List<Map<String, Object>> wrongQnos = (List<Map<String, Object>>) exams.get(0).get("wrongQnos");
        assertThat(wrongQnos).hasSize(1);
        assertThat(String.valueOf(wrongQnos.get(0).get("paperItemId"))).isEqualTo(String.valueOf(item.getId()));
        assertThat(wrongQnos.get(0).get("qno")).isEqualTo("1");

        byte[] xlsx = studentService.exportGrades(p.getId(), null);
        assertThat(xlsx.length).isGreaterThan(1000);
        boolean hasWorkbook = false;
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(xlsx))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                if ("xl/workbook.xml".equals(e.getName())) {
                    hasWorkbook = true;
                }
            }
        }
        assertThat(hasWorkbook).isTrue();
    }
}
