package com.examscan.modules.auth.controller;

import com.examscan.common.R;
import com.examscan.modules.auth.AuthInterceptor;
import com.examscan.modules.auth.service.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.util.Map;

@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

    public static final String COOKIE_NAME = "EXAM_TOKEN";

    private final AuthService authService;

    @PostMapping("/login")
    public R<Map<String, Object>> login(@RequestBody(required = false) Map<String, String> body,
                                        HttpServletRequest req, HttpServletResponse resp) {
        String u = body == null ? null : body.get("username");
        String p = body == null ? null : body.get("password");
        Map<String, Object> out = authService.login(u, p, clientIp(req));
        String token = String.valueOf(out.get("token"));
        ResponseCookie cookie = ResponseCookie.from(COOKIE_NAME, token)
                .httpOnly(true)
                .path("/")
                .maxAge(Duration.ofDays(authService.getTokenDays()))
                .sameSite("Lax")
                .secure(req.isSecure())
                .build();
        resp.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
        return R.ok(out);
    }

    @GetMapping("/me")
    public R<Map<String, Object>> me(HttpServletRequest req) {
        Object user = req.getAttribute(AuthInterceptor.ATTR_USER);
        return R.ok(Map.of("username", user == null ? "" : String.valueOf(user)));
    }

    @PostMapping("/logout")
    public R<Void> logout(HttpServletRequest req, HttpServletResponse resp) {
        ResponseCookie cookie = ResponseCookie.from(COOKIE_NAME, "")
                .httpOnly(true)
                .path("/")
                .maxAge(0)
                .sameSite("Lax")
                .secure(req.isSecure())
                .build();
        resp.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
        return R.ok();
    }

    private static String clientIp(HttpServletRequest req) {
        String xff = req.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            return xff.split(",")[0].trim();
        }
        String real = req.getHeader("X-Real-IP");
        if (real != null && !real.isBlank()) {
            return real.trim();
        }
        return req.getRemoteAddr();
    }
}
