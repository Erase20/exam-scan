package com.examscan;

import com.examscan.modules.answer.entity.AnswerSheet;
import com.examscan.modules.answer.mapper.AnswerSheetMapper;
import com.examscan.modules.grading.entity.GradeSheet;
import com.examscan.modules.grading.mapper.GradeSheetMapper;
import com.examscan.modules.grading.service.GradeStatsService;
import com.examscan.modules.grading.service.GradingService;
import com.examscan.modules.paper.entity.Paper;
import com.examscan.modules.paper.entity.PaperItem;
import com.examscan.modules.paper.mapper.PaperItemMapper;
import com.examscan.modules.paper.mapper.PaperMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
@Transactional
class GradingServiceTest {

    @Autowired
    private GradingService gradingService;
    @Autowired
    private GradeStatsService statsService;
    @Autowired
    private PaperMapper paperMapper;
    @Autowired
    private PaperItemMapper itemMapper;
    @Autowired
    private AnswerSheetMapper sheetMapper;
    @Autowired
    private GradeSheetMapper gradeSheetMapper;

    private final ObjectMapper om = new ObjectMapper();

    private static final class Fixture {
        Paper paper;
        PaperItem choice;
        PaperItem answer;
        AnswerSheet sheet;
        GradeSheet grade;
    }

    private Fixture fixture(String tag) throws Exception {
        Fixture f = new Fixture();
        Paper p = new Paper();
        p.setTitle("测试试卷-" + tag);
        p.setSubject("科学");
        p.setGrade("六年级");
        p.setTotalScore(new BigDecimal("20.0"));
        p.setDuration(60);
        p.setQuestionCount(2);
        p.setPaperType("CUSTOM");
        p.setStatus("CUSTOM");
        p.setDeleted(0);
        paperMapper.insert(p);
        f.paper = p;

        PaperItem c = new PaperItem();
        c.setPaperId(p.getId());
        c.setQuestionId(0L);
        c.setSectionNo(1);
        c.setSectionName("选择题");
        c.setQType("CHOICE");
        c.setSortNo(1);
        c.setScore(new BigDecimal("10.0"));
        itemMapper.insert(c);
        f.choice = c;

        PaperItem a = new PaperItem();
        a.setPaperId(p.getId());
        a.setQuestionId(0L);
        a.setSectionNo(2);
        a.setSectionName("解答题");
        a.setQType("ANSWER");
        a.setSortNo(1);
        a.setScore(new BigDecimal("10.0"));
        itemMapper.insert(a);
        f.answer = a;

        AnswerSheet s = new AnswerSheet();
        s.setPaperId(p.getId());
        s.setTitle("测试答题卡-" + tag);
        s.setLayoutJson("{}");
        s.setPageCount(1);
        s.setMarkerCount(4);
        s.setDeleted(0);
        sheetMapper.insert(s);
        f.sheet = s;

        List<Map<String, Object>> details = new ArrayList<>();
        Map<String, Object> d1 = new LinkedHashMap<>();
        d1.put("paperItemId", c.getId());
        d1.put("questionId", 0L);
        d1.put("page", 0);
        d1.put("qNo", "1");
        d1.put("sectionName", "选择题");
        d1.put("qType", "CHOICE");
        d1.put("standardAnswer", "A");
        d1.put("studentAnswer", "A");
        d1.put("verdict", "CORRECT");
        d1.put("score", new BigDecimal("10.0"));
        d1.put("gotScore", new BigDecimal("10.0"));
        details.add(d1);
        Map<String, Object> d2 = new LinkedHashMap<>();
        d2.put("paperItemId", a.getId());
        d2.put("questionId", 0L);
        d2.put("page", 0);
        d2.put("qNo", "1");
        d2.put("sectionName", "解答题");
        d2.put("qType", "ANSWER");
        d2.put("standardAnswer", "略");
        d2.put("studentAnswer", "");
        d2.put("verdict", "MANUAL");
        d2.put("score", new BigDecimal("10.0"));
        d2.put("gotScore", BigDecimal.ZERO);
        details.add(d2);

        GradeSheet g = new GradeSheet();
        g.setSheetId(s.getId());
        g.setPaperId(p.getId());
        g.setStudentNo("99009901");
        g.setStudentName("回归测试生");
        g.setClassName("回归测试班");
        g.setObjectiveScore(new BigDecimal("10.0"));
        g.setSubjectiveScore(BigDecimal.ZERO);
        g.setTotalScore(new BigDecimal("10.0"));
        g.setFullScore(new BigDecimal("20.0"));
        g.setStatus("AUTO");
        g.setMode("fast");
        g.setDetailJson(om.writeValueAsString(details));
        g.setDeleted(0);
        gradeSheetMapper.insert(g);
        f.grade = g;
        return f;
    }

    @Test
    void listOmitsDetailJsonAndReturnsPageInfo() throws Exception {
        Fixture f = fixture("list");
        List<GradeSheet> list = gradingService.list(f.paper.getId());
        assertThat(list).hasSize(1);
        GradeSheet row = list.get(0);
        assertThat(row.getId()).isEqualTo(f.grade.getId());
        assertThat(row.getDetailJson()).isNull();
        assertThat(row.getStudentNo()).isEqualTo("99009901");
        assertThat(row.getTotalScore()).isEqualByComparingTo("10.0");
        assertThat(row.getPageCount()).isEqualTo(1);
        assertThat(row.getPages()).isNotNull();
    }

    @Test
    void recheckAndAdjustRecalculateScores() throws Exception {
        Fixture f = fixture("adjust");

        Map<String, Object> fixAns = new HashMap<>();
        fixAns.put("paperItemId", f.choice.getId());
        fixAns.put("studentAnswer", "B");
        GradeSheet afterRecheck = gradingService.recheck(f.grade.getId(), List.of(fixAns));
        assertThat(afterRecheck.getObjectiveScore()).isEqualByComparingTo("0.0");
        assertThat(afterRecheck.getTotalScore()).isEqualByComparingTo("0.0");

        Map<String, Object> score = new HashMap<>();
        score.put("paperItemId", f.answer.getId());
        score.put("score", new BigDecimal("8"));
        GradeSheet afterAdjust = gradingService.adjust(f.grade.getId(), List.of(score));
        assertThat(afterAdjust.getSubjectiveScore()).isEqualByComparingTo("8.0");
        assertThat(afterAdjust.getTotalScore()).isEqualByComparingTo("8.0");
        assertThat(afterAdjust.getStatus()).isEqualTo("CONFIRMED");

        Map<String, Object> detail = gradingService.detail(f.grade.getId());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> details = (List<Map<String, Object>>) detail.get("details");
        assertThat(details).hasSize(2);
        Map<String, Object> ansDetail = details.stream()
                .filter(d -> String.valueOf(f.answer.getId()).equals(String.valueOf(d.get("paperItemId"))))
                .findFirst().orElseThrow();
        assertThat(new BigDecimal(String.valueOf(ansDetail.get("gotScore")))).isEqualByComparingTo("8");
        assertThat(ansDetail.get("verdict")).isEqualTo("MANUAL");
        assertThat(detail.get("pageCount")).isEqualTo(1);
    }

    @Test
    void incrementalListAndDetailOmitHeavyFields() throws Exception {
        Fixture f = fixture("incremental");
        List<GradeSheet> all = gradingService.list(f.paper.getId());
        assertThat(all).hasSize(1);
        assertThat(gradingService.list(f.paper.getId(), f.grade.getId() - 1)).hasSize(1);
        assertThat(gradingService.list(f.paper.getId(), f.grade.getId())).isEmpty();

        Map<String, Object> detail = gradingService.detail(f.grade.getId());
        GradeSheet grade = (GradeSheet) detail.get("grade");
        assertThat(grade.getDetailJson()).isNull();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> details = (List<Map<String, Object>>) detail.get("details");
        assertThat(details).hasSize(2);
        assertThat(details).allSatisfy(d -> assertThat(d).doesNotContainKey("cellData"));
    }

    @Test
    void statsAndWrongQuestionsAggregateCorrectly() throws Exception {
        Fixture f = fixture("stats");
        Map<String, Object> score = new HashMap<>();
        score.put("paperItemId", f.answer.getId());
        score.put("score", new BigDecimal("8"));
        gradingService.adjust(f.grade.getId(), List.of(score));

        Map<String, Object> stats = statsService.stats(f.paper.getId(), null, null, null);
        assertThat(((Number) stats.get("count")).intValue()).isEqualTo(1);
        assertThat(new BigDecimal(String.valueOf(stats.get("sumScore")))).isEqualByComparingTo("18.0");
        assertThat(new BigDecimal(String.valueOf(stats.get("avgScore")))).isEqualByComparingTo("18.0");
        assertThat(new BigDecimal(String.valueOf(stats.get("fullScore")))).isEqualByComparingTo("20.0");

        List<Map<String, Object>> wrong = gradingService.wrongQuestions(f.paper.getId());
        assertThat(wrong).hasSize(2);
        Map<String, Object> answerQ = wrong.stream()
                .filter(m -> String.valueOf(f.answer.getId()).equals(String.valueOf(m.get("paperItemId"))))
                .findFirst().orElseThrow();
        assertThat(((Number) answerQ.get("wrongCount")).intValue()).isEqualTo(1);
        Map<String, Object> choiceQ = wrong.stream()
                .filter(m -> String.valueOf(f.choice.getId()).equals(String.valueOf(m.get("paperItemId"))))
                .findFirst().orElseThrow();
        assertThat(((Number) choiceQ.get("wrongCount")).intValue()).isZero();
    }
}
