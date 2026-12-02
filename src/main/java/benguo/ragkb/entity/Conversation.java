package benguo.ragkb.entity;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 会话实体：与 conversation 表对应（PostgreSQL / SQLite 均适用）。
 * 一个会话对应左侧「最近对话列表」中的一条，按用户隔离，可自动生成/手动改标题。
 */
@Data
@Entity
@Table(name = "conversation")
public class Conversation {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 对外会话 ID（UUID），用于对话记忆与问答接口 */
    @Column(name = "conversation_id", nullable = false, unique = true, length = 64)
    private String conversationId;

    /** 会话标题（首次提问 LLM 自动生成，后期可改名） */
    @Column(name = "title", length = 255)
    private String title;

    /** 归属用户（按用户隔离） */
    @Column(name = "username", length = 128)
    private String username;

    /** 来源 IP */
    @Column(name = "ip", length = 64)
    private String ip;

    /** 创建时间 */
    @Column(name = "created_at")
    private LocalDateTime createdAt;

    /** 最后活动时间（列表按此倒序） */
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    /** 标题是否仍在后台生成中（持久化；创建时置 true，后台命名完成/手动改名后置 false，
     *  列表查询据此驱动前端轮询并展示「生成中…」）。
     *  用包装类型 Boolean 而非 boolean：该列是后加列，库里旧行可能为 NULL，
     *  原始类型会把 NULL 映射报错，包装类型容 NULL 并按 false 处理。 */
    @Column(name = "title_pending")
    private Boolean titlePending;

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