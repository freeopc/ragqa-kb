package benguo.ragkb.config;

import benguo.ragkb.service.AdminAuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import java.lang.reflect.Method;

/**
 * 管理功能鉴权拦截器：仅对标注了 {@link RequireAdmin} 的处理器校验登录态。
 * 未携带有效令牌放行（后续由注解定位的接口 + 本拦截器拒绝并抛 401）；携带令牌但无效则拒绝。
 */
@RequiredArgsConstructor
public class AdminAuthInterceptor implements HandlerInterceptor {

    private static final String HEADER = "Authorization";
    private static final String PREFIX = "Bearer ";

    private final AdminAuthService authService;
    private final Messages messages;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!(handler instanceof HandlerMethod hm)) {
            return true;
        }
        if (!requiresAdmin(hm.getBeanType(), hm.getMethod())) {
            return true;
        }
        String auth = request.getHeader(HEADER);
        String username = null;
        if (auth != null && auth.startsWith(PREFIX)) {
            username = authService.authenticate(auth.substring(PREFIX.length()).trim());
        }
        if (username == null) {
            throw new UnauthorizedException(messages.get("auth.admin.required"));
        }
        // 将管理员用户名透传，供业务层记录操作人（当前未使用，保留扩展）。
        request.setAttribute("adminUser", username);
        return true;
    }

    /** 类或方法上任一指定本注解即视为需要鉴权（方法级优先，类级作为兜底）。 */
    private boolean requiresAdmin(Class<?> clazz, Method method) {
        // 先查方法级注解，若该方法没有再去它所属类上查（等同 Spring 语义的层级查找）
        return AnnotatedElementUtils.hasAnnotation(method, RequireAdmin.class)
                || AnnotatedElementUtils.hasAnnotation(clazz, RequireAdmin.class);
    }
}