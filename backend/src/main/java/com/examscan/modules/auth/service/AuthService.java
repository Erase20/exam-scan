package com.examscan.modules.auth.service;

import com.examscan.common.BizException;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 单账号登录鉴权：账号密码通过环境变量配置，登录后签发 HMAC-SHA256 签名 token。
 * 密码或密钥变更后旧 token 自动失效（签名密钥由 secret + password 派生）。
 */
@Slf4j
@Service
public class AuthService {

    @Value("${exam-scan.auth.username:admin}")
    private String username;

    @Value("${exam-scan.auth.password:}")
    private String password;

    @Value("${exam-scan.auth.secret:}")
    private String configuredSecret;

    @Value("${exam-scan.auth.token-days:30}")
    private long tokenDays;

    /** 登录失败限流：同一来源 5 次失败后锁定 5 分钟 */
    private static final int MAX_FAILURES = 5;
    private static final long WINDOW_MS = 5 * 60_000L;
    private static final long BLOCK_MS = 5 * 60_000L;

    private static final class Attempt {
        int failures;
        long firstFailAt;
        long blockedUntil;
    }

    private final Map<String, Attempt> attempts = new ConcurrentHashMap<>();
    private byte[] signingKey;

    @PostConstruct
    public void init() {
        if (username == null || username.isBlank()) {
            throw new IllegalStateException("未配置登录账号：请设置环境变量 EXAM_AUTH_USERNAME");
        }
        if (password == null || password.isBlank()) {
            throw new IllegalStateException("未配置登录密码：请设置环境变量 EXAM_AUTH_PASSWORD（建议写入 /etc/exam-scan/auth.env）");
        }
        username = username.trim();
        byte[] base;
        if (configuredSecret != null && !configuredSecret.isBlank()) {
            base = configuredSecret.getBytes(StandardCharsets.UTF_8);
        } else {
            base = new byte[32];
            new SecureRandom().nextBytes(base);
            log.warn("未配置 EXAM_AUTH_SECRET，已生成临时签名密钥（服务重启后需要重新登录）");
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(base);
            digest.update((byte) 0);
            digest.update(password.getBytes(StandardCharsets.UTF_8));
            signingKey = digest.digest();
        } catch (Exception e) {
            throw new IllegalStateException("初始化登录签名密钥失败", e);
        }
        if (password.length() < 6) {
            log.warn("登录密码长度不足 6 位，建议在生产环境使用强密码");
        }
        log.info("登录鉴权已启用，账号={}，token 有效期={} 天", username, tokenDays);
    }

    public String getUsername() {
        return username;
    }

    public long getTokenDays() {
        return tokenDays;
    }

    /** 校验账号密码，成功后返回 {username, token, expiresIn} */
    public Map<String, Object> login(String user, String pass, String clientIp) {
        String ip = clientIp == null || clientIp.isBlank() ? "unknown" : clientIp;
        long now = System.currentTimeMillis();
        Attempt a = attempts.computeIfAbsent(ip, k -> new Attempt());
        synchronized (a) {
            if (a.blockedUntil > now) {
                long left = Math.max(1, (a.blockedUntil - now) / 1000);
                throw new BizException("登录失败次数过多，请 " + left + " 秒后再试");
            }
            if (a.firstFailAt > 0 && now - a.firstFailAt > WINDOW_MS) {
                a.failures = 0;
                a.firstFailAt = 0;
            }
        }
        String u = user == null ? "" : user.trim();
        String p = pass == null ? "" : pass;
        boolean userOk = constantTimeEquals(u, username);
        boolean passOk = constantTimeEquals(p, password);
        if (!(userOk && passOk)) {
            synchronized (a) {
                if (a.failures == 0) {
                    a.firstFailAt = now;
                }
                a.failures++;
                if (a.failures >= MAX_FAILURES) {
                    a.blockedUntil = now + BLOCK_MS;
                    a.failures = 0;
                    a.firstFailAt = 0;
                }
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            throw new BizException("用户名或密码错误");
        }
        attempts.remove(ip);
        String token = issueToken(username);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("username", username);
        out.put("token", token);
        out.put("expiresIn", tokenDays * 86400L);
        return out;
    }

    public String issueToken(String user) {
        long exp = Instant.now().getEpochSecond() + tokenDays * 86400L;
        String payload = user + "|" + exp;
        String body = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        return body + "." + sign(body);
    }

    /** 校验 token，成功返回用户名，失败/过期返回 null */
    public String verifyToken(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        String t = token.trim();
        int dot = t.indexOf('.');
        if (dot <= 0 || dot != t.lastIndexOf('.') || dot == t.length() - 1) {
            return null;
        }
        String body = t.substring(0, dot);
        String sig = t.substring(dot + 1);
        String expected = sign(body);
        if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                sig.getBytes(StandardCharsets.US_ASCII))) {
            return null;
        }
        try {
            String payload = new String(Base64.getUrlDecoder().decode(body), StandardCharsets.UTF_8);
            int sep = payload.lastIndexOf('|');
            if (sep <= 0) {
                return null;
            }
            String user = payload.substring(0, sep);
            long exp = Long.parseLong(payload.substring(sep + 1));
            if (exp < Instant.now().getEpochSecond()) {
                return null;
            }
            return user.equals(username) ? user : null;
        } catch (Exception e) {
            return null;
        }
    }

    private String sign(String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(signingKey, "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("token 签名失败", e);
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }
}
