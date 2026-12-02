package benguo.ragkb.entity;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 上传文件元信息实体：与 rag_upload_file 表对应（PostgreSQL / SQLite 均适用）。
 */
@Data
@Entity
@Table(name = "rag_upload_file")
public class UploadFileRecord {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 原始文件名 */
    @Column(name = "file_name", nullable = false)
    private String fileName;

    /** 文件大小（字节） */
    @Column(name = "file_size", nullable = false)
    private Long fileSize;

    /** MIME 类型 */
    @Column(name = "content_type")
    private String contentType;

    /** 存储键（本地/MinIO 取回原文件用） */
    @Column(name = "storage_ref")
    private String storageRef;

    /** 文件内容 SHA-256 指纹，用于查重 */
    @Column(name = "file_hash")
    private String fileHash;

    /** 归属知识库 ID（多知识库模式下文件按库隔离，同一文件可分别导入不同库） */
    @Column(name = "kb_id")
    private Long kbId;

    /** 上传来源 IP */
    @Column(name = "upload_ip")
    private String uploadIp;

    /** 上传用户 */
    @Column(name = "username")
    private String username;

    /** 上传时间 */
    @Column(name = "created_at")
    private LocalDateTime createdAt;

    /** 持久化前补齐上传时间（跨库通用，不依赖数据库默认值）。 */
    @PrePersist
    public void prePersist() {
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
    }
}