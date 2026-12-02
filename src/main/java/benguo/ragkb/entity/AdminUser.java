package benguo.ragkb.entity;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 管理用户实体：与 admin_user 表对应（PostgreSQL / SQLite 均适用）。
 * 用于保护日志诊断建库、诊断知识条目修改、知识库管理等管理功能。
 */
@Data
@Entity
@Table(name = "admin_user")
public class AdminUser {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 登录名（唯一） */
    @Column(name = "username", nullable = false, unique = true, length = 64)
    private String username;

    /** 密码散列：salt:sha256hex（登录密码不落明文） */
    @Column(name = "password_hash", nullable = false, length = 128)
    private String passwordHash;

    /** 显示名称 */
    @Column(name = "display_name", length = 64)
    private String displayName;

    @Column(name = "created_at")
    private LocalDateTime createdAt;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    @PrePersist
    public void prePersist() {
        LocalDateTime now = LocalDateTime.now();
        if (createdAt == null) createdAt = now;
        if (updatedAt == null) updatedAt = now;
    }

    @PreUpdate
    public void preUpdate() {
        updatedAt = LocalDateTime.now();
    }
}
