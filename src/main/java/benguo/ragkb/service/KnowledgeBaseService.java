package benguo.ragkb.service;

import benguo.ragkb.config.Messages;
import benguo.ragkb.config.SqliteVecProperties;
import benguo.ragkb.entity.KnowledgeBase;
import benguo.ragkb.entity.ImageAssetRecord;
import benguo.ragkb.entity.UploadFileRecord;
import benguo.ragkb.graph.GraphStore;
import benguo.ragkb.repository.ImageAssetRepository;
import benguo.ragkb.repository.KnowledgeBaseRepository;
import benguo.ragkb.repository.UploadFileRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 知识库管理服务：多知识库的增删改查、级联清理，以及存量数据向默认知识库的一次性归集。
 *
 * <p>归属机制：向量块通过元数据 {@code kbId}（字符串形式）归属某个知识库；检索时把
 * {@code Filter.Expression(EQ, kbId, 值)} 作为请求上下文参数交给
 * {@code VectorStoreDocumentRetriever}，由向量库按元数据过滤，实现「问答时选一个库」。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeBaseService implements ApplicationRunner {

    /** 向量元数据中知识库标识的键名（值统一用字符串，兼容 pgvector 的 JSON Path 字符串比较） */
    public static final String KB_ID_KEY = "kbId";

    /** 向量元数据中上传原文件存储键的键名（一个文件的全部文本块共用） */
    private static final String STORAGE_REF_KEY = "storageRef";

    /** 存量数据归集用的默认知识库名称 */
    private static final String DEFAULT_NAME = "默认知识库";

    private final KnowledgeBaseRepository knowledgeBaseRepository;
    private final UploadFileRepository uploadFileRepository;
    private final ImageAssetRepository imageAssetRepository;
    private final VectorStore vectorStore;
    private final DataSource dataSource;
    private final SqliteVecProperties sqliteVecProperties;
    private final GraphStore graphStore;
    private final FileStorageService fileStorage;
    /** 面向用户的提示文案（按请求语言本地化） */
    private final Messages messages;

    /** 向量库后端类型：sqlitevec | pgvector，决定存量归集的 SQL 写法 */
    @Value("${rag.vectorstore.type:pgvector}")
    private String vectorStoreType;

    /** 知识库删除开关：平时关闭（前端隐藏删除按钮、后端拒绝请求），需删除时由配置开启 */
    @Value("${rag.kb.delete-enabled:false}")
    private boolean deleteEnabled;

    /** 构造「按知识库过滤」的表达式：kbId = 字符串值。 */
    public static Filter.Expression kbFilter(Long kbId) {
        return new Filter.Expression(Filter.ExpressionType.EQ,
                new Filter.Key(KB_ID_KEY), new Filter.Value(String.valueOf(kbId)));
    }

    /**
     * 构造「某知识库内某个上传文件」的向量过滤表达式：kbId + storageRef。
     * 同时按库过滤，避免同一文件导入多个库时误删其他库的向量块。
     */
    public static Filter.Expression fileFilter(Long kbId, String storageRef) {
        Filter.Expression byRef = new Filter.Expression(Filter.ExpressionType.EQ,
                new Filter.Key(STORAGE_REF_KEY), new Filter.Value(storageRef));
        return kbId == null ? byRef
                : new Filter.Expression(Filter.ExpressionType.AND, kbFilter(kbId), byRef);
    }

    /** 全部知识库（按创建顺序）。 */
    public List<KnowledgeBase> list() {
        return knowledgeBaseRepository.findAllByOrderByIdAsc();
    }

    /** 新建知识库。 */
    public KnowledgeBase create(String name, String description) {
        String n = name == null ? "" : name.trim();
        if (n.isEmpty()) {
            throw new IllegalArgumentException(messages.get("kb.name.empty"));
        }
        if (knowledgeBaseRepository.existsByName(n)) {
            throw new IllegalArgumentException(messages.get("kb.name.exists", n));
        }
        KnowledgeBase kb = new KnowledgeBase();
        kb.setName(n);
        kb.setDescription(description);
        return knowledgeBaseRepository.save(kb);
    }

    /** 修改知识库名称/描述（名称/描述为空则保持原值）。 */
    public KnowledgeBase update(Long id, String name, String description) {
        KnowledgeBase kb = knowledgeBaseRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException(messages.get("kb.not-found", id)));
        if (name != null && !name.isBlank()) {
            String n = name.trim();
            if (!n.equals(kb.getName())) {
                if (knowledgeBaseRepository.existsByName(n)) {
                    throw new IllegalArgumentException(messages.get("kb.name.exists", n));
                }
                kb.setName(n);
            }
        }
        if (description != null) {
            kb.setDescription(description);
        }
        return knowledgeBaseRepository.save(kb);
    }

    /** 知识库功能配置（供前端控制删除按钮显隐）。 */
    public Map<String, Object> settings() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("deleteEnabled", deleteEnabled);
        return m;
    }

    /**
     * 删除知识库，并连带清除该库的向量块与上传文件记录。
     * 不包事务：向量库（JdbcTemplate）与元信息库（JPA）各自提交，
     * 避免在 JpaTransactionManager 下两者落到不同连接导致行为不一致。
     * 该操作受开关 rag.kb.delete-enabled 控制，关闭时直接拒绝。
     *
     * @return 删除结果：kbId、清理的向量块数与上传记录数
     */
    public Map<String, Object> delete(Long id) {
        if (!deleteEnabled) {
            throw new IllegalStateException(messages.get("kb.delete.disabled"));
        }
        KnowledgeBase kb = knowledgeBaseRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException(messages.get("kb.not-found", id)));
        int chunks = countChunks(id);
        vectorStore.delete(kbFilter(id));
        // 图谱与该库同生共死：清掉其文本块节点与失去引用的实体（未启用图谱时为空操作）
        Map<String, Object> graphResult = graphStore.clear(id);
        List<UploadFileRecord> files = uploadFileRepository.findByKbId(id);
        uploadFileRepository.deleteAll(files);
        // 原文件一并清理，避免删除知识库后磁盘/MinIO 上残留无主文件
        files.forEach(f -> fileStorage.delete(f.getStorageRef()));
        knowledgeBaseRepository.delete(kb);
        log.info("已删除知识库 {}（清理向量块 {} 个，上传记录 {} 条，图谱 {}）",
                id, chunks, files.size(), graphResult.get("status"));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "deleted");
        result.put("kbId", id);
        result.put("chunks", chunks);
        result.put("files", files.size());
        return result;
    }

    /**
     * 删除单个上传文件，并连带清除它生成的全部派生内容：
     * 向量块、图谱节点（及失去引用的实体）、上传记录、原文件。
     * 与删除知识库同样受开关 rag.kb.delete-enabled 控制。
     *
     * @return 删除结果：fileId、文件名、清理的向量块数、原文件是否删除、图谱清理状态
     */
    public Map<String, Object> deleteUploadFile(Long fileId) {
        if (!deleteEnabled) {
            throw new IllegalStateException(messages.get("kb.file-delete.disabled"));
        }
        UploadFileRecord record = uploadFileRepository.findById(fileId)
                .orElseThrow(() -> new IllegalArgumentException("上传记录不存在：" + fileId));
        Long kbId = record.getKbId();
        String storageRef = record.getStorageRef();
        int chunks = StringUtils.hasText(storageRef) ? countChunks(kbId, storageRef) : 0;
        if (StringUtils.hasText(storageRef)) {
            vectorStore.delete(fileFilter(kbId, storageRef));
        }
        Map<String, Object> graphResult = graphStore.clearStorageRef(kbId, storageRef);
        // 连带清理该来源抽出的图片资产：图片文件单独存了一份，不删会变成孤儿文件
        int images = clearImageAssets(storageRef);
        uploadFileRepository.delete(record);
        boolean fileDeleted = fileStorage.delete(storageRef);
        log.info("已删除上传文件 {}（id={}，清理向量块 {} 个，图谱 {}，图片 {} 张，原文件 {}）",
                record.getFileName(), fileId, chunks, graphResult.get("status"), images,
                fileDeleted ? "已删除" : "未删除/不存在");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "deleted");
        result.put("fileId", fileId);
        result.put("fileName", record.getFileName());
        result.put("kbId", kbId);
        result.put("chunks", chunks);
        result.put("images", images);
        result.put("fileDeleted", fileDeleted);
        result.put("graph", graphResult.get("status"));
        return result;
    }

    /** 删除某来源文档的图片资产与图片文件，返回清理条数。 */
    private int clearImageAssets(String storageRef) {
        if (!StringUtils.hasText(storageRef)) {
            return 0;
        }
        // 图片 OCR 文本也入过向量库（docType=image）：按来源引用一起清掉，否则会留下无效来源
        try {
            vectorStore.delete(ImageIndexService.imageSourceFilter(storageRef));
        } catch (Exception e) {
            log.warn("清理图片向量块失败 {}: {}", storageRef, e.getMessage());
        }
        List<ImageAssetRecord> assets = imageAssetRepository.findBySourceRef(storageRef);
        for (ImageAssetRecord a : assets) {
            if (!storageRef.equals(a.getStorageRef())) {
                fileStorage.delete(a.getStorageRef());
            }
        }
        if (!assets.isEmpty()) {
            imageAssetRepository.deleteAll(assets);
        }
        return assets.size();
    }

    /** 默认知识库 ID：优先「默认知识库」，否则取最早创建的一个；都没有则返回 null。 */
    public Long resolveDefaultKbId() {
        return knowledgeBaseRepository.findByName(DEFAULT_NAME)
                .map(KnowledgeBase::getId)
                .orElseGet(() -> knowledgeBaseRepository.findAllByOrderByIdAsc().stream()
                        .findFirst().map(KnowledgeBase::getId).orElse(null));
    }

    /** 启动时执行：确保默认知识库存在，并把无归属的存量数据归入其中（幂等）。 */
    @Override
    public void run(ApplicationArguments args) {
        try {
            ensureDefaultAndBackfill();
        } catch (Exception e) {
            log.warn("初始化默认知识库/存量归集失败（不影响启动）: {}", e.getMessage());
        }
    }

    /**
     * 确保默认知识库存在；随后把 kbId 缺失的上传记录与向量块归入该库。
     * 已归集过的数据不会被重复处理（WHERE kb_id IS NULL），可安全重复执行。
     *
     * <p>注意：只按名称「默认知识库」查找，不走 resolveDefaultKbId() 的「取最早创建的库」
     * 回退——否则全新库首次启动时（诊断专用库先被创建为最早记录）会把诊断库误当默认库，
     * 真正的默认知识库永不创建，上传数据还会错误归入隐藏的诊断库。</p>
     */
    public void ensureDefaultAndBackfill() {
        Long kbId = knowledgeBaseRepository.findByName(DEFAULT_NAME)
                .map(KnowledgeBase::getId).orElse(null);
        if (kbId == null) {
            kbId = create(DEFAULT_NAME, "系统默认知识库，升级前的存量数据自动归入此处").getId();
            log.info("已创建默认知识库 id={}", kbId);
        }
        int files = backfillUploadFiles(kbId);
        int chunks = backfillVectors(kbId);
        if (files > 0 || chunks > 0) {
            log.info("存量数据归入默认知识库 {}：上传记录 {} 条，向量块 {} 个", kbId, files, chunks);
        }
    }

    /** 把 kb_id 为空的上传记录归入指定知识库，返回更新行数。 */
    private int backfillUploadFiles(Long kbId) {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "UPDATE rag_upload_file SET kb_id = ? WHERE kb_id IS NULL")) {
            ps.setLong(1, kbId);
            return ps.executeUpdate();
        } catch (Exception e) {
            log.warn("上传记录归集到知识库 {} 失败: {}", kbId, e.getMessage());
            return 0;
        }
    }

    /** 统计某知识库的向量块数量（按后端类型分流查询）。 */
    private int countChunks(Long kbId) {
        return countChunks(kbId, null);
    }

    /** 统计向量块数量：可按知识库与存储键（storageRef）叠加过滤，供删除前反馈清理量。 */
    private int countChunks(Long kbId, String storageRef) {
        boolean byKb = kbId != null;
        boolean byRef = StringUtils.hasText(storageRef);
        try {
            if ("sqlitevec".equalsIgnoreCase(vectorStoreType)) {
                String sql = "SELECT count(*) FROM doc_chunks WHERE 1 = 1"
                        + (byKb ? " AND json_extract(metadata, '$.kbId') = ?" : "")
                        + (byRef ? " AND json_extract(metadata, '$.storageRef') = ?" : "");
                String dbPath = sqliteVecProperties.expand(sqliteVecProperties.getDbPath());
                try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
                     PreparedStatement ps = conn.prepareStatement(sql)) {
                    bindCountParams(ps, kbId, storageRef);
                    try (ResultSet rs = ps.executeQuery()) {
                        return rs.next() ? rs.getInt(1) : 0;
                    }
                }
            }
            if ("mariadb".equalsIgnoreCase(vectorStoreType)) {
                String sql = "SELECT count(*) FROM doc_chunks WHERE 1 = 1"
                        + (byKb ? " AND json_unquote(json_extract(metadata, '$.kbId')) = ?" : "")
                        + (byRef ? " AND json_unquote(json_extract(metadata, '$.storageRef')) = ?" : "");
                try (Connection conn = dataSource.getConnection();
                     PreparedStatement ps = conn.prepareStatement(sql)) {
                    bindCountParams(ps, kbId, storageRef);
                    try (ResultSet rs = ps.executeQuery()) {
                        return rs.next() ? rs.getInt(1) : 0;
                    }
                }
            }
            String sql = "SELECT count(*) FROM vector_store WHERE 1 = 1"
                    + (byKb ? " AND metadata->>'kbId' = ?" : "")
                    + (byRef ? " AND metadata->>'storageRef' = ?" : "");
            try (Connection conn = dataSource.getConnection();
                 PreparedStatement ps = conn.prepareStatement(sql)) {
                bindCountParams(ps, kbId, storageRef);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getInt(1) : 0;
                }
            }
        } catch (Exception e) {
            log.warn("统计向量块失败（kbId={}, storageRef={}）: {}", kbId, storageRef, e.getMessage());
            return 0;
        }
    }

    /** 按 countChunks 的拼接顺序绑定参数：先 kbId 后 storageRef，为空的条件跳过。 */
    private void bindCountParams(PreparedStatement ps, Long kbId, String storageRef) throws Exception {
        int i = 1;
        if (kbId != null) {
            ps.setString(i++, String.valueOf(kbId));
        }
        if (StringUtils.hasText(storageRef)) {
            ps.setString(i, storageRef);
        }
    }

    /** 把 metadata 中没有 kbId 的向量块归入指定知识库，返回更新行数。 */
    private int backfillVectors(Long kbId) {
        try {
            if ("sqlitevec".equalsIgnoreCase(vectorStoreType)) {
                String dbPath = sqliteVecProperties.expand(sqliteVecProperties.getDbPath());
                try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
                     PreparedStatement ps = conn.prepareStatement(
                             "UPDATE doc_chunks SET metadata = json_set(coalesce(metadata, '{}'), '$.kbId', ?) "
                                     + "WHERE json_extract(metadata, '$.kbId') IS NULL")) {
                    ps.setString(1, String.valueOf(kbId));
                    return ps.executeUpdate();
                }
            }
            if ("mariadb".equalsIgnoreCase(vectorStoreType)) {
                try (Connection conn = dataSource.getConnection();
                     PreparedStatement ps = conn.prepareStatement(
                             "UPDATE doc_chunks SET metadata = json_set(coalesce(metadata, '{}'), '$.kbId', ?) "
                                     + "WHERE json_extract(metadata, '$.kbId') IS NULL")) {
                    ps.setString(1, String.valueOf(kbId));
                    return ps.executeUpdate();
                }
            }
            try (Connection conn = dataSource.getConnection()) {
                String metadataType = pgMetadataType(conn);
                String sql = "UPDATE vector_store SET metadata = (coalesce(metadata::jsonb, '{}'::jsonb) "
                        + "|| jsonb_build_object('kbId', ?::text))::" + metadataType
                        + " WHERE metadata->>'kbId' IS NULL";
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    ps.setString(1, String.valueOf(kbId));
                    return ps.executeUpdate();
                }
            }
        } catch (Exception e) {
            log.warn("向量块归集到知识库 {} 失败: {}", kbId, e.getMessage());
            return 0;
        }
    }

    /** 读取 pgvector 表 metadata 列的实际类型（json / jsonb），用于 UPDATE 时回写正确的类型。 */
    private String pgMetadataType(Connection conn) throws Exception {
        String sql = "SELECT data_type FROM information_schema.columns"
                + " WHERE table_name = 'vector_store' AND column_name = 'metadata'";
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : "json";
        }
    }
}