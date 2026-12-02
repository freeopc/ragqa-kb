package benguo.ragkb.controller;

import benguo.ragkb.config.Messages;
import benguo.ragkb.config.RequireAdmin;
import benguo.ragkb.config.UnauthorizedException;
import benguo.ragkb.service.AdminAuthService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 管理用户登录 / 登出 / 会话校验 REST 接口。
 * 登录成功签发不透明令牌（Bearer），前端存入 localStorage 并随管理接口请求头携带。
 */
@RestController
@RequestMapping("/api/rag/auth")
@RequiredArgsConstructor
public class AdminAuthController {

    private static final String HEADER = "Authorization";
    private static final String PREFIX = "Bearer ";

    private final AdminAuthService authService;
    private final Messages messages;

    /** 登录：{username, password} → {token, username, displayName, expireAt}；失败 401。 */
    @PostMapping("/login")
    public Map<String, Object> login(@RequestBody(required = false) Map<String, String> body) {
        String username = body == null ? null : body.get("username");
        String password = body == null ? null : body.get("password");
        Map<String, Object> result = authService.login(username, password);
        if (result == null) {
            throw new UnauthorizedException(messages.get("auth.login.failed"));
        }
        return result;
    }

    /** 登出：使当前令牌失效。 */
    @PostMapping("/logout")
    public Map<String, Object> logout(@RequestHeader(value = HEADER, required = false) String authorization) {
        String token = authorization != null && authorization.startsWith(PREFIX)
                ? authorization.substring(PREFIX.length()).trim() : null;
        authService.logout(token);
        return Map.of("ok", true);
    }

    /** 会话校验：令牌有效返回 {username, displayName}，无效抛 401。 */
    @GetMapping("/me")
    public Map<String, Object> me(@RequestHeader(value = HEADER, required = false) String authorization) {
        String token = authorization != null && authorization.startsWith(PREFIX)
                ? authorization.substring(PREFIX.length()).trim() : null;
        String username = authService.authenticate(token);
        if (username == null) {
            throw new UnauthorizedException(messages.get("auth.session.expired"));
        }
        return Map.of("username", username);
    }

    /**
     * 修改当前管理员的密码：{oldPassword, newPassword}，需携带有效令牌。
     * 管理员身份由拦截器校验令牌后写入 request attribute「adminUser」。
     */
    @RequireAdmin
    @PostMapping("/change-password")
    public Map<String, Object> changePassword(HttpServletRequest request,
                                              @RequestBody(required = false) Map<String, String> body) {
        String username = (String) request.getAttribute("adminUser");
        if (username == null) {
            throw new UnauthorizedException(messages.get("auth.login.required"));
        }
        String oldPassword = body == null ? null : body.get("oldPassword");
        String newPassword = body == null ? null : body.get("newPassword");
        authService.changePassword(username, oldPassword, newPassword);
        return Map.of("ok", true);
    }
}