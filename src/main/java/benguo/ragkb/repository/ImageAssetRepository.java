package benguo.ragkb.repository;

import benguo.ragkb.entity.ImageAssetRecord;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * 图片资产访问仓库。
 */
@Repository
public interface ImageAssetRepository extends JpaRepository<ImageAssetRecord, Long> {

    /** 某来源文档已抽出的图片（重建时先删后插） */
    List<ImageAssetRecord> findBySourceRef(String sourceRef);

    /** 某知识库的全部图片资产（删除文件/知识库时连带清理） */
    List<ImageAssetRecord> findByKbId(Long kbId);

    /**
     * 画廊分页查询：kbId / 来源文档 / 关键字（来源名、图片名或 OCR 文本）均可为空。
     * 关键字按空格拆成最多 4 个词，每个词都要命中（AND），这样「Trend Display」这类
     * 多词查询不会被 OCR 文本里的换行/空格差异卡住。
     * 按抽取时间倒序，保证新文档的图片先出现。
     */
    @Query("select a from ImageAssetRecord a where "
            + "(:kbId is null or a.kbId = :kbId) and "
            + "(:sourceRef is null or a.sourceRef = :sourceRef) and "
            + "(:k1 is null or lower(cast(a.sourceName as string)) like lower(concat('%', cast(:k1 as string), '%')) "
            + "or lower(cast(a.fileName as string)) like lower(concat('%', cast(:k1 as string), '%')) "
            + "or lower(cast(a.ocrText as string)) like lower(concat('%', cast(:k1 as string), '%'))) and "
            + "(:k2 is null or lower(cast(a.sourceName as string)) like lower(concat('%', cast(:k2 as string), '%')) "
            + "or lower(cast(a.fileName as string)) like lower(concat('%', cast(:k2 as string), '%')) "
            + "or lower(cast(a.ocrText as string)) like lower(concat('%', cast(:k2 as string), '%'))) and "
            + "(:k3 is null or lower(cast(a.sourceName as string)) like lower(concat('%', cast(:k3 as string), '%')) "
            + "or lower(cast(a.fileName as string)) like lower(concat('%', cast(:k3 as string), '%')) "
            + "or lower(cast(a.ocrText as string)) like lower(concat('%', cast(:k3 as string), '%'))) and "
            + "(:k4 is null or lower(cast(a.sourceName as string)) like lower(concat('%', cast(:k4 as string), '%')) "
            + "or lower(cast(a.fileName as string)) like lower(concat('%', cast(:k4 as string), '%')) "
            + "or lower(cast(a.ocrText as string)) like lower(concat('%', cast(:k4 as string), '%'))) "
            + "order by a.createdAt desc, a.id desc")
    Page<ImageAssetRecord> search(@Param("kbId") Long kbId,
                                 @Param("sourceRef") String sourceRef,
                                 @Param("k1") String k1,
                                 @Param("k2") String k2,
                                 @Param("k3") String k3,
                                 @Param("k4") String k4,
                                 Pageable pageable);

    /** 尚未 OCR 的图片 id 列表（一次取全，失败的不会在任务内被反复重试） */
    @Query("select a.id from ImageAssetRecord a where a.ocrText is null order by a.id")
    List<Long> findPendingIds();

    /** 已识别出文字的图片：重建图片索引时只需要这些（空文本入库没有检索价值） */
    List<ImageAssetRecord> findByOcrTextIsNotNull();

    /** 尚未 OCR 的图片数量 */
    long countByOcrTextIsNull();

    /**
     * 来源文档聚合（画廊的来源筛选下拉）：返回 [sourceRef, sourceName, count]，
     * kbId 为空时统计全部知识库。
     */
    @Query("select a.sourceRef, max(a.sourceName), count(a) from ImageAssetRecord a "
            + "where (:kbId is null or a.kbId = :kbId) "
            + "group by a.sourceRef order by max(a.sourceName)")
    List<Object[]> sources(@Param("kbId") Long kbId);
}
