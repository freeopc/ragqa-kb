package benguo.ragkb.entity;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 图片资产：文档解析时抽取出来的图片（或用户直接上传的图片文件），
 * 供「图片长廊」集中浏览，并能回溯到来源文档与页码。
 */
@Data
@Entity
@Table(name = "rag_image_asset",
        uniqueConstraints = @UniqueConstraint(name = "uk_image_asset_src_name",
                columnNames = {"source_ref", "file_name"}),
        indexes = {
                @Index(name = "idx_image_asset_kb", columnList = "kb_id"),
                @Index(name = "idx_image_asset_source", columnList = "source_ref")
        })
public class ImageAssetRecord {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 归属知识库 ID */
    @Column(name = "kb_id")
    private Long kbId;

    /** 来源文档的存储键（PDF / Word / CHM 等原文件） */
    @Column(name = "source_ref", nullable = false, length = 255)
    private String sourceRef;

    /** 来源文档展示名 */
    @Column(name = "source_name")
    private String sourceName;

    /** 图片自身的存储键（直接上传的图片文件与 sourceRef 相同） */
    @Column(name = "storage_ref", nullable = false)
    private String storageRef;

    /** 图片在来源文档内的标识（如 images/fig1.png、word/media/image1.png） */
    @Column(name = "file_name", nullable = false)
    private String fileName;

    /** MIME 类型 */
    @Column(name = "content_type")
    private String contentType;

    /** 所在页码（PDF 按页抽取时有值，其他格式为 0） */
    @Column(name = "page_number")
    private Integer pageNumber;

    /** 像素宽（无法解码时为 null） */
    @Column(name = "width")
    private Integer width;

    /** 像素高（无法解码时为 null） */
    @Column(name = "height")
    private Integer height;

    /** 图片字节数 */
    @Column(name = "file_size")
    private Long fileSize;

    /**
     * OCR 识别出的文字：null 表示尚未识别，空串表示已识别但没有文字。
     * 长廊搜索会同时匹配这里，从而支持「按截图里的按钮/参数名找图」。
     */
    @Lob
    @Column(name = "ocr_text", columnDefinition = "MEDIUMTEXT")
    private String ocrText;

    /** 抽取时间 */
    @Column(name = "created_at")
    private LocalDateTime createdAt;

    @PrePersist
    public void prePersist() {
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
        if (pageNumber == null) {
            pageNumber = 0;
        }
    }
}
