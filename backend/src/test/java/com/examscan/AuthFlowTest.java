package com.examscan;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AuthFlowTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper om;

    private MvcResult login(String username, String password, String ip) throws Exception {
        String body = om.writeValueAsString(java.util.Map.of("username", username, "password", password));
        return mvc.perform(post("/api/auth/login")
                        .header("X-Forwarded-For", ip == null ? "10.0.0.1" : ip)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
    }

    private String token(String username, String password) throws Exception {
        MvcResult r = login(username, password, "10.0.0.2");
        JsonNode root = om.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8));
        return root.path("data").path("token").asText();
    }

    @Test
    void protectedApiRequiresLogin() throws Exception {
        mvc.perform(get("/api/question-types/list"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));
        mvc.perform(get("/api/auth/me"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void staticStorageFilesRequireLogin() throws Exception {
        mvc.perform(get("/files/not-exist.jpg"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void wrongPasswordIsRejected() throws Exception {
        MvcResult r = login("admin", "wrong-password", "10.0.0.3");
        JsonNode root = om.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(root.path("code").asInt()).isNotZero();
        assertThat(root.path("message").asText()).contains("用户名或密码错误");
        assertThat(r.getResponse().getHeader("Set-Cookie")).isNull();
    }

    @Test
    void loginSetsCookieAndCookieOrBearerAuthenticates() throws Exception {
        MvcResult r = login("admin", "test-pass-123", "10.0.0.4");
        JsonNode root = om.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(root.path("code").asInt()).isZero();
        assertThat(root.path("data").path("username").asText()).isEqualTo("admin");
        String tok = root.path("data").path("token").asText();
        assertThat(tok).contains(".");
        String setCookie = r.getResponse().getHeader("Set-Cookie");
        assertThat(setCookie).isNotNull().contains("EXAM_TOKEN=").contains("HttpOnly").contains("SameSite=Lax");

        // Cookie 鉴权（浏览器图片/下载直连 URL 依赖）
        mvc.perform(get("/api/auth/me").cookie(new Cookie("EXAM_TOKEN", tok)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.username").value("admin"));
        mvc.perform(get("/api/question-types/list").cookie(new Cookie("EXAM_TOKEN", tok)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        // Bearer 鉴权（脚本/接口调用）
        mvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + tok))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.username").value("admin"));

        // 篡改 token 拒绝
        String tampered = tok.substring(0, tok.length() - 1) + (tok.endsWith("A") ? "B" : "A");
        mvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + tampered))
                .andExpect(status().isUnauthorized());

        // 退出清除 Cookie
        mvc.perform(post("/api/auth/logout").cookie(new Cookie("EXAM_TOKEN", tok)))
                .andExpect(status().isOk())
                .andExpect(header().string("Set-Cookie", org.hamcrest.Matchers.containsString("Max-Age=0")));
    }

    @Test
    void loginFailuresAreRateLimitedPerIp() throws Exception {
        String ip = "203.0.113.77";
        for (int i = 0; i < 5; i++) {
            login("admin", "bad-" + i, ip);
        }
        MvcResult r = login("admin", "test-pass-123", ip);
        JsonNode root = om.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(root.path("message").asText()).contains("登录失败次数过多");
    }
}
