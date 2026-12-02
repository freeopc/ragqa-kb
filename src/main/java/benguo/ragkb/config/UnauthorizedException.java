package benguo.ragkb.config;

/**
 * 未登录 / 登录过期导致的认证失败（HTTP 401）。
 * 由 {@link GlobalExceptionHandler} 统一映射为 JSON，前端据此弹出登录对话框。
 */
public class UnauthorizedException extends RuntimeException {

    public UnauthorizedException(String message) {
        super(message);
    }
}