package com.examscan;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
class AnswerSheetFlowTest {

    @Autowired
    private MockMvc mvc;
    @Autowired
    private ObjectMapper om;

    private String login() throws Exception {
        MvcResult r = mvc.perform(post("/api/auth/login")
                        .header("X-Forwarded-For", "10.0.0.21")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"test-pass-123\"}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode root = om.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8));
        return root.path("data").path("token").asText();
    }

    @Test
    void customAnswerSheetCreateSaveAnswersAndRender() throws Exception {
        String tok = login();
        String title = "自动化测试答题卡-" + System.nanoTime();
        String body = "{\"title\":\"" + title + "\",\"pageCount\":1,\"sections\":["
                + "{\"sectionName\":\"选择题\",\"qType\":\"CHOICE\",\"count\":2,\"score\":10,\"customSize\":false},"
                + "{\"sectionName\":\"解答题\",\"qType\":\"ANSWER\",\"count\":1,\"score\":10,\"customSize\":false}]}";
        MvcResult cr = mvc.perform(post("/api/answer-sheet/custom")
                        .cookie(new jakarta.servlet.http.Cookie("EXAM_TOKEN", tok))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
        JsonNode data = om.readTree(cr.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
        long sheetId = Long.parseLong(data.path("id").asText());
        long paperId = Long.parseLong(data.path("paperId").asText());
        JsonNode layout = om.readTree(data.path("layoutJson").asText());
        JsonNode cells = layout.path("cells");
        assertThat(cells.size()).isEqualTo(3);
        long[] itemIds = new long[3];
        for (int i = 0; i < 3; i++) {
            itemIds[i] = cells.get(i).path("paperItemId").asLong();
        }

        String answers = "{\"items\":[{\"paperItemId\":" + itemIds[0] + ",\"answer\":\"A\"},"
                + "{\"paperItemId\":" + itemIds[1] + ",\"answer\":\"B\"},"
                + "{\"paperItemId\":" + itemIds[2] + ",\"answer\":\"略\"}]}";
        mvc.perform(post("/api/answer-sheet/" + sheetId + "/answers")
                        .cookie(new jakarta.servlet.http.Cookie("EXAM_TOKEN", tok))
                        .contentType(MediaType.APPLICATION_JSON).content(answers))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        mvc.perform(get("/api/answer-sheet/" + sheetId + "/answers")
                        .cookie(new jakarta.servlet.http.Cookie("EXAM_TOKEN", tok)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        MvcResult img = mvc.perform(get("/api/answer-sheet/" + sheetId + "/page/0/image?scale=1")
                        .cookie(new jakarta.servlet.http.Cookie("EXAM_TOKEN", tok)))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(img.getResponse().getContentType()).contains("image/png");
        assertThat(img.getResponse().getContentAsByteArray().length).isGreaterThan(5000);

        // 未登录访问渲染图应被拦截
        mvc.perform(get("/api/answer-sheet/" + sheetId + "/page/0/image?scale=1"))
                .andExpect(status().isUnauthorized());

        MvcResult paper = mvc.perform(get("/api/paper/" + paperId)
                        .cookie(new jakarta.servlet.http.Cookie("EXAM_TOKEN", tok)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
        assertThat(paper.getResponse().getContentAsString(StandardCharsets.UTF_8)).contains(title);
    }
}
