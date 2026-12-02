package benguo.ragkb.config;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 标注在需要管理用户登录才能访问的 Controller 方法或类上。
 * 拦截器据此校验请求头 Authorization: Bearer <token> 是否为有效管理员会话；
 * 校验失败抛 {@link benguo.ragkb.config.UnauthorizedException}（前端弹出登录对话框）。
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.TYPE})
public @interface RequireAdmin {
}