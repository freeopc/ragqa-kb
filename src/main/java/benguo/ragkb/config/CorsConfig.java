package benguo.ragkb.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * CORS 配置：允许前端开发服务器（5173）跨域访问后端接口。
 * 流式问答（SSE）会绕开 vite 代理直连后端 8080，需放开跨域。
 */
@Configuration
public class CorsConfig implements WebMvcConfigurer {

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/api/**")
                // 允许任意来源：生产经 httpd/haproxy 同源反向代理（/ragqa 前缀），
                // 本无跨域；开发 5173 或直连后端调试时也不限定 Origin。未启用 credentials，放开是安全的。
                .allowedOriginPatterns("*")
                .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                .allowedHeaders("*")
                .maxAge(3600);
    }
}