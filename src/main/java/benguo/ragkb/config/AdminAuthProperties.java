package benguo.ragkb.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 内置管理用户系统的配置：默认管理员账号与会话参数。
 * 启动时若 admin_user 表无账号，自动用 rag.admin.username / rag.admin.password 创建默认管理员。
 */
@Data
@ConfigurationProperties(prefix = "rag.admin")
public class AdminAuthProperties {

    /** 默认管理员登录名（无可用账号时首次启动自动创建） */
    private String username = "admin";

    /** 默认管理员初始密码（建议首次登录后尽快修改） */
    private String password = "admin123";

    /** 登录令牌有效期（毫秒） */
    private long tokenTtlMs = 8L * 60 * 60 * 1000;
}