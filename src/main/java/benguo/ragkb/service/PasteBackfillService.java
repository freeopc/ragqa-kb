package benguo.ragkb.service;

import benguo.ragkb.config.SqliteVecProperties;
import benguo.ragkb.entity.UploadFileRecord;
import benguo.ragkb.repository.UploadFileRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一次性回填：把历史「粘贴文本」向量块补建成可管理的上传记录。
 *
 * <p>改造前的粘贴文本只写向量库，元数据里既没有 {@code storageRef} 也没有 {@code source}，
 * 因此在上传记录页看不到、也无法删除。这里逐条补做三件事：把正文写成 .txt 原文件、
 * 生成一条 {@code rag_upload_file} 记录、回写向量块的 storageRef/source 元数据。
 * 回写后即可像普通上传文件一样预览、下载、删除（删除走同一套级联清理）。</p>
 *
 * <p>幂等：查询条件本身排除了已带 storageRef 的块，重复执行不会重复建档。
 * 诊断专用库不参与回填，避免日志知识块混入上传记录。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PasteBackfillService {

    private final DataSource dataSource;
    private final SqliteVecProperties sqliteVecProperties;
    private final FileStorageService fileStorage;
    private final UploadFileRepository uploadFileRepository;
    private final KnowledgeBaseService knowledgeBaseService;

    /** 向量库后端类型：sqlitevec | mariadb | pgvector */
    @Value("${rag.vectorstore.type:pgvector}")
    private String vectorStoreType;

    /**
     * 执行回填（可重复调用）。
     *
     * @return created=新生成的记录数，linked=复用已有记录的条数，chunks=回写的向量块数，skipped=跳过的条数
     */
    public Map<String, Object> backfill() {
        List<LegacyChunk> chunks = loadCandidates();
        int created = 0;
        int linked = 0;
        int updated = 0;
        int skipped = 0;
        for (LegacyChunk chunk : chunks) {
            if (!StringUtils.hasText(chunk.content())) {
                skipped++;
                continue;
            }
            byte[] bytes = chunk.content().getBytes(StandardCharsets.UTF_8);
            String hash = sha256(bytes);
            Long kbId = parseLong(chunk.kbId());
            // 同一知识库内已有相同内容的上传记录时复用其原文件，只给历史块补元数据，避免重复建档
            var reusable = kbId == null
                    ? uploadFileRepository.findFirstByFileHashAndStorageRefIsNotNullAndKbIdIsNull(hash)
                    : uploadFileRepository.findFirstByFileHashAndStorageRefIsNotNullAndKbId(hash, kbId);
            if (reusable.isPresent()) {
                UploadFileRecord exist = reusable.get();
                if (markChunk(chunk, exist.getFileName(), exist.getStorageRef())) {
                    linked++;
                    updated++;
                } else {
                    skipped++;
                    log.warn("回写向量块 {} 的 storageRef 失败", chunk.id());
                }
                continue;
            }
            String filename = "粘贴文本-历史回填-" + chunk.id() + ".txt";
            String storageRef = fileStorage.store(filename, bytes);
            UploadFileRecord record = new UploadFileRecord();
            record.setFileName(filename);
            record.setFileSize((long) bytes.length);
            record.setContentType("text/plain");
            record.setStorageRef(storageRef);
            record.setFileHash(hash);
            record.setKbId(kbId);
            record.setUploadIp("system-backfill");
            record.setUsername("system-backfill");
            record = uploadFileRepository.save(record);
            // 元数据回写失败时回滚记录与文件，避免出现「有记录但向量块不可删」的半成品
            if (markChunk(chunk, filename, storageRef)) {
                created++;
                updated++;
            } else {
                uploadFileRepository.delete(record);
                fileStorage.delete(storageRef);
                skipped++;
                log.warn("回写向量块 {} 的 storageRef 失败，已回滚该条记录", chunk.id());
            }
        }
        log.info("历史粘贴文本回填完成：生成记录 {} 条，复用已有记录 {} 条，回写向量块 {} 个，跳过 {} 个",
                created, linked, updated, skipped);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("created", created);
        result.put("linked", linked);
        result.put("chunks", updated);
        result.put("skipped", skipped);
        return result;
    }

    /** 查询既无 storageRef 也无 source 的历史向量块。 */
    private List<LegacyChunk> loadCandidates() {
        List<LegacyChunk> list = new ArrayList<>();
        try {
            if ("sqlitevec".equalsIgnoreCase(vectorStoreType)) {
                String dbPath = sqliteVecProperties.expand(sqliteVecProperties.getDbPath());
                String sql = "SELECT id, content, json_extract(metadata, '$.kbId') AS kb FROM doc_chunks"
                        + " WHERE json_extract(metadata, '$.storageRef') IS NULL"
                        + " AND json_extract(metadata, '$.source') IS NULL ORDER BY id";
                try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
                     PreparedStatement ps = conn.prepareStatement(sql);
                     ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        list.add(new LegacyChunk(String.valueOf(rs.getLong("id")), rs.getString("content"),
                                rs.getString("kb")));
                    }
                }
                return list;
            }
            if ("mariadb".equalsIgnoreCase(vectorStoreType)) {
                String sql = "SELECT id, content, json_unquote(json_extract(metadata, '$.kbId')) AS kb FROM doc_chunks"
                        + " WHERE json_extract(metadata, '$.storageRef') IS NULL"
                        + " AND json_extract(metadata, '$.source') IS NULL ORDER BY id";
                try (Connection conn = dataSource.getConnection();
                     PreparedStatement ps = conn.prepareStatement(sql);
                     ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        list.add(new LegacyChunk(String.valueOf(rs.getLong("id")), rs.getString("content"),
                                rs.getString("kb")));
                    }
                }
                return list;
            }
            String sql = "SELECT id::text AS id, content, metadata->>'kbId' AS kb FROM vector_store"
                    + " WHERE metadata->>'storageRef' IS NULL"
                    + " AND metadata->>'source' IS NULL ORDER BY id::text";
            try (Connection conn = dataSource.getConnection();
                 PreparedStatement ps = conn.prepareStatement(sql);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(new LegacyChunk(rs.getString("id"), rs.getString("content"), rs.getString("kb")));
                }
            }
            return list;
        } catch (Exception e) {
            throw new IllegalStateException("查询历史粘贴文本失败: " + e.getMessage(), e);
        }
    }

    /** 把 storageRef/source 写回指定向量块的元数据，成功返回 true（按后端分流）。 */
    private boolean markChunk(LegacyChunk chunk, String filename, String storageRef) {
        try {
            if ("sqlitevec".equalsIgnoreCase(vectorStoreType)) {
                String dbPath = sqliteVecProperties.expand(sqliteVecProperties.getDbPath());
                try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
                     PreparedStatement ps = conn.prepareStatement(
                             "UPDATE doc_chunks SET metadata = json_set(coalesce(metadata, '{}'), "
                                     + "'$.storageRef', ?, '$.source', ?) WHERE id = ?")) {
                    ps.setString(1, storageRef);
                    ps.setString(2, filename);
                    ps.setLong(3, Long.parseLong(chunk.id()));
                    return ps.executeUpdate() > 0;
                }
            }
            if ("mariadb".equalsIgnoreCase(vectorStoreType)) {
                try (Connection conn = dataSource.getConnection();
                     PreparedStatement ps = conn.prepareStatement(
                             "UPDATE doc_chunks SET metadata = json_set(coalesce(metadata, '{}'), "
                                     + "'$.storageRef', ?, '$.source', ?) WHERE id = ?")) {
                    ps.setString(1, storageRef);
                    ps.setString(2, filename);
                    ps.setLong(3, Long.parseLong(chunk.id()));
                    return ps.executeUpdate() > 0;
                }
            }
            try (Connection conn = dataSource.getConnection()) {
                String metadataType = pgMetadataType(conn);
                String sql = "UPDATE vector_store SET metadata = (coalesce(metadata::jsonb, '{}'::jsonb) "
                        + "|| jsonb_build_object('storageRef', ?, 'source', ?))::" + metadataType
                        + " WHERE id::text = ?";
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    ps.setString(1, storageRef);
                    ps.setString(2, filename);
                    ps.setString(3, chunk.id());
                    return ps.executeUpdate() > 0;
                }
            }
        } catch (Exception e) {
            log.warn("回写向量块 {} 元数据失败: {}", chunk.id(), e.getMessage());
            return false;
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

    private Long parseLong(String s) {
        try {
            return StringUtils.hasText(s) ? Long.valueOf(s.trim()) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 内容指纹：与文件上传保持一致，使用 SHA-256 十六进制小写。 */
    private String sha256(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (Exception e) {
            throw new IllegalStateException("计算内容指纹失败", e);
        }
    }

    /** 一条待回填的历史向量块。 */
    private record LegacyChunk(String id, String content, String kbId) {
    }
}
