package benguo.ragkb.entity;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 用户问答记录实体：与 question_record 表对应（PostgreSQL / SQLite 均适用）。
 * 记录每次问答的问题、回答、来源 IP、用户与时间。
 */
@Data
@Entity
@Table(name = "question_record")
public class QuestionRecord {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 用户提问内容。TEXT 而非 varchar(8000)：MariaDB/MySQL InnoDB 行大小上限 65535 字节，两个 8000 长度 utf8mb4 列即超限（PG/SQLite 无此限制）。 */
    @Column(name = "question", nullable = false, columnDefinition = "TEXT")
    private String question;

    /** 系统回答内容 */
    @Column(name = "answer", columnDefinition = "TEXT")
    private String answer;

    /** 来源 IP */
    @Column(name = "ip")
    private String ip;

    /** 提问用户 */
    @Column(name = "username")
    private String username;

    /** 提问时间 */
    @Column(name = "created_at")
    private LocalDateTime createdAt;

    /** 所属会话 ID（UUID），用于把问答记录关联到某个会话 */
    @Column(name = "conversation_id", length = 64)
    private String conversationId;

    /** 是否已作为优质问答写入知识库（入库后置 true，用于查重防止重复沉淀） */
    @Column(name = "knowledge_added")
    private Boolean knowledgeAdded;

    /** 持久化前补齐提问时间（跨库通用，不依赖数据库默认值）。 */
    @PrePersist
    public void prePersist() {
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
    }
}