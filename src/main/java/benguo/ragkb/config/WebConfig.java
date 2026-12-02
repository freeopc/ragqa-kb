package benguo.ragkb.config;

import benguo.ragkb.service.AdminAuthService;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Web MVC 配置：注册管理功能鉴权拦截器。
 * 拦截器只对标注 {@link RequireAdmin} 的处理器生效，其余接口不受影响。
 */
@Configuration
@RequiredArgsConstructor
public class WebConfig implements WebMvcConfigurer {

    private final AdminAuthService adminAuthService;
    private final Messages messages;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        // 覆盖知识库管理等管理相关路径；未标注 @RequireAdmin 的接口（问答、预览等只读接口）直接放行
        registry.addInterceptor(new AdminAuthInterceptor(adminAuthService, messages))
                .addPathPatterns("/api/rag/kbs/**", "/api/rag/uploads/**", "/api/rag/maintenance/**",
                        "/api/rag/auth/**", "/api/rag/graph/**");
    }
}