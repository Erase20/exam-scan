package com.examscan;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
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

    @Test
    void customAnswerSheetPaperImageRegionCrops() throws Exception {
        String tok = login();
        jakarta.servlet.http.Cookie cookie = new jakarta.servlet.http.Cookie("EXAM_TOKEN", tok);

        // 生成一张模拟原卷图片并上传
        BufferedImage img = new BufferedImage(800, 1200, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, 800, 1200);
        g.setColor(Color.BLUE);
        g.fillRect(50, 100, 300, 200);
        g.dispose();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        ImageIO.write(img, "png", bos);

        MvcResult up = mvc.perform(multipart("/api/answer-sheet/paper-image")
                        .file(new MockMultipartFile("file", "paper.png", "image/png", bos.toByteArray()))
                        .cookie(cookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
        JsonNode upData = om.readTree(up.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
        String token = upData.path("token").asText();
        assertThat(token).hasSizeGreaterThanOrEqualTo(16);
        assertThat(upData.path("width").asInt()).isEqualTo(800);

        mvc.perform(get("/api/answer-sheet/paper-image/" + token).cookie(cookie))
                .andExpect(status().isOk());
        mvc.perform(get("/api/answer-sheet/paper-image/" + token))
                .andExpect(status().isUnauthorized());

        // 新建自定义答题卡：第 1 大题框选原卷区域，第 2 大题不框选
        String body = "{\"title\":\"原卷切图测试卡\",\"pageCount\":1,"
                + "\"paperImages\":[{\"token\":\"" + token + "\"}],"
                + "\"sections\":["
                + "{\"sectionName\":\"选择题\",\"qType\":\"CHOICE\",\"count\":2,\"score\":5,\"customSize\":false,"
                + "\"paperRegion\":{\"image\":\"" + token + "\",\"x\":0.1,\"y\":0.1,\"w\":0.5,\"h\":0.3}},"
                + "{\"sectionName\":\"解答题\",\"qType\":\"ANSWER\",\"count\":1,\"score\":10,\"customSize\":false}]}";
        MvcResult cr = mvc.perform(post("/api/answer-sheet/custom").cookie(cookie)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
        JsonNode data = om.readTree(cr.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
        long sheetId = data.path("id").asLong();
        long paperId = data.path("paperId").asLong();
        JsonNode layout = om.readTree(data.path("layoutJson").asText());
        assertThat(layout.path("paperImages").size()).isEqualTo(1);
        assertThat(layout.path("config").get(0).path("paperCrop").asText())
                .contains("/api/answer-sheet/paper-region/" + paperId + "/1");
        assertThat(layout.path("config").get(1).has("paperCrop")).isFalse();

        MvcResult crop = mvc.perform(get("/api/answer-sheet/paper-region/" + paperId + "/1").cookie(cookie))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(crop.getResponse().getContentType()).contains("image/jpeg");
        assertThat(crop.getResponse().getContentAsByteArray().length).isGreaterThan(200);
        mvc.perform(get("/api/answer-sheet/paper-region/" + paperId + "/2").cookie(cookie))
                .andExpect(status().isNotFound());

        // 编辑回填：含原卷图片列表与区域坐标
        MvcResult cfgR = mvc.perform(get("/api/answer-sheet/" + sheetId + "/custom").cookie(cookie))
                .andExpect(status().isOk()).andReturn();
        JsonNode cfgData = om.readTree(cfgR.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
        assertThat(cfgData.path("paperImages").size()).isEqualTo(1);
        assertThat(cfgData.path("sections").get(0).path("paperRegion").path("image").asText()).isEqualTo(token);

        // 试卷详情：只有第 1 大题明细带原卷切图地址
        MvcResult pr = mvc.perform(get("/api/paper/" + paperId).cookie(cookie))
                .andExpect(status().isOk()).andReturn();
        JsonNode paperData = om.readTree(pr.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
        boolean sawCrop = false, sawOther = false;
        for (JsonNode row : paperData.path("items")) {
            int sec = row.path("item").path("sectionNo").asInt();
            if (sec == 1) {
                assertThat(row.path("paperCrop").asText()).contains("/api/answer-sheet/paper-region/" + paperId + "/1");
                sawCrop = true;
            } else if (sec == 2) {
                assertThat(row.has("paperCrop")).isFalse();
                sawOther = true;
            }
        }
        assertThat(sawCrop).isTrue();
        assertThat(sawOther).isTrue();

        // 编辑去掉原卷区域：旧切图与旧上传图片清理，详情不再带 paperCrop
        String body2 = "{\"title\":\"原卷切图测试卡\",\"pageCount\":1,\"paperImages\":[],\"sections\":["
                + "{\"sectionName\":\"选择题\",\"qType\":\"CHOICE\",\"count\":2,\"score\":5,\"customSize\":false},"
                + "{\"sectionName\":\"解答题\",\"qType\":\"ANSWER\",\"count\":1,\"score\":10,\"customSize\":false}]}";
        mvc.perform(put("/api/answer-sheet/" + sheetId + "/custom").cookie(cookie)
                        .contentType(MediaType.APPLICATION_JSON).content(body2))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
        mvc.perform(get("/api/answer-sheet/paper-region/" + paperId + "/1").cookie(cookie))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/answer-sheet/paper-image/" + token).cookie(cookie))
                .andExpect(status().isNotFound());
        MvcResult pr2 = mvc.perform(get("/api/paper/" + paperId).cookie(cookie))
                .andExpect(status().isOk()).andReturn();
        JsonNode paperData2 = om.readTree(pr2.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
        for (JsonNode row : paperData2.path("items")) {
            assertThat(row.has("paperCrop")).isFalse();
        }
    }
}
