package benguo.ragkb.entity;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 知识库实体：与 knowledge_base 表对应（PostgreSQL / SQLite 均适用）。
 * 一个知识库对应一组向量块（通过向量元数据中的 kbId 归属）与一组上传文件记录。
 */
@Data
@Entity
@Table(name = "knowledge_base")
public class KnowledgeBase {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 知识库名称（唯一） */
    @Column(name = "name", nullable = false, unique = true, length = 128)
    private String name;

    /** 知识库描述 */
    @Column(name = "description", length = 512)
    private String description;

    /** 创建时间 */
    @Column(name = "created_at")
    private LocalDateTime createdAt;

    /** 最后修改时间 */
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