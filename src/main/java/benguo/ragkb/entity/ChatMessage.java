package benguo.ragkb.entity;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 会话消息实体：与 chat_message 表对应，持久化每条对话消息，
 * 使对话记忆在应用重启后仍可恢复。type 取值 user/assistant/system，
 * 对应 Spring AI {@code org.springframework.ai.chat.messages.Message} 类型。
 */
@Data
@Entity
@Table(name = "chat_message")
public class ChatMessage {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 所属会话 ID（UUID） */
    @Column(name = "conversation_id", nullable = false, length = 64)
    private String conversationId;

    /** 消息类型：user / assistant / system */
    @Column(name = "type", nullable = false, length = 16)
    private String type;

    /** 消息文本内容 */
    @Column(name = "content", nullable = false, columnDefinition = "TEXT")
    private String content;

    /** 回答引用的来源文章（JSON 数组，仅 assistant 消息有值），用于历史会话回显「参考来源」 */
    @Column(name = "sources", columnDefinition = "TEXT")
    private String sources;

    /** 写入时间 */
    @Column(name = "created_at")
    private LocalDateTime createdAt;

    @PrePersist
    public void prePersist() {
        if (createdAt == null) createdAt = LocalDateTime.now();
    }
}