package benguo.ragkb.repository;

import benguo.ragkb.entity.UploadFileRecord;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

/**
 * 上传文件元信息访问仓库。
 */
@Repository
public interface UploadFileRepository extends JpaRepository<UploadFileRecord, Long> {

    /** 按上传时间倒序查询全部记录，用于前端展示/排障 */
    java.util.List<UploadFileRecord> findAllByOrderByCreatedAtDesc();

    /**
     * 关键字分页查询：按文件名 / 用户名 / 上传 IP 模糊匹配（kw 为空则查全部），英文不区分大小写；
     * kbId 非空时只查该知识库下的记录。
     */
    @Query("select r from UploadFileRecord r where "
            + "(:kbId is null or r.kbId = :kbId) and "
            + "(:k is null or lower(cast(r.fileName as string)) like lower(concat('%', cast(:k as string), '%')) "
            + "or lower(cast(r.username as string)) like lower(concat('%', cast(:k as string), '%')) "
            + "or lower(cast(r.uploadIp as string)) like lower(concat('%', cast(:k as string), '%'))) "
            + "order by r.createdAt desc")
    Page<UploadFileRecord> search(@Param("k") String kw, @Param("kbId") Long kbId, Pageable pageable);

    /** 判断某内容指纹在指定知识库内是否已导入过（多知识库下查重按库隔离） */
    boolean existsByFileHashAndKbId(String fileHash, Long kbId);

    /** 查询某知识库下的全部上传记录（删除知识库时连带清理） */
    java.util.List<UploadFileRecord> findByKbId(Long kbId);

    /** 按内容指纹找该知识库下已有原文件的记录（回填历史文本时复用，避免重复建档） */
    java.util.Optional<UploadFileRecord> findFirstByFileHashAndStorageRefIsNotNullAndKbId(String fileHash, Long kbId);

    /** 同上，用于未归属知识库（kbId 为空）的历史记录 */
    java.util.Optional<UploadFileRecord> findFirstByFileHashAndStorageRefIsNotNullAndKbIdIsNull(String fileHash);
}