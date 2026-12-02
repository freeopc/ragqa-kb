package benguo.ragkb.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;

/**
 * 统一异常处理：将异常以 JSON 返回，便于前端展示明确的错误信息。
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    /** 管理功能未登录 / 登录过期：统一返回 401，前端据此弹出登录对话框。 */
    @ExceptionHandler(UnauthorizedException.class)
    public ResponseEntity<Map<String, Object>> handleUnauthorized(UnauthorizedException e) {
        return ResponseEntity.status(401).body(Map.of("error", e.getMessage()));
    }

    /** 业务校验失败（如原密码错误、新密码不合规）：统一返回 400，避免误触发前端重登流程。 */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> handleBadRequest(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handle(Exception e, HttpServletResponse response) {
        log.error("接口异常: {}", e.getMessage());
        // SSE 响应的 Content-Type 已固定为 text/event-stream，无法再写 JSON 错误体，
        // 否则会因 No converter 抛 HttpMessageNotWritableException 把原始异常掩盖成 500。
        // 流式接口的业务异常由 RagController 在流内下传，这里只要不写 body 即可。
        if (isEventStream(response)) {
            return ResponseEntity.status(500).build();
        }
        String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        return ResponseEntity.status(500).body(Map.of("error", msg));
    }

    private static boolean isEventStream(HttpServletResponse response) {
        String contentType = response == null ? null : response.getContentType();
        return contentType != null && contentType.startsWith(MediaType.TEXT_EVENT_STREAM_VALUE);
    }
}