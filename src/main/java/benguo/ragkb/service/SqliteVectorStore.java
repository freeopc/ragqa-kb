package benguo.ragkb.service;

import benguo.ragkb.config.SqliteVecProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.stream.Collectors;

/**
 * 基于 SQLite + sqlite-vec(vec0) 的向量库实现。
 *
 * <p>用于替代 pgvector，实现完全本地单机运行。含原始文本与元数据的存储表，
 * 以及用于最近邻检索的 vec0 虚表。通过 rag.vectorstore.type=sqlitevec 切换启用。</p>
 */
@Slf4j
public class SqliteVectorStore implements VectorStore {

    private final EmbeddingModel embeddingModel;
    private final SqliteVecProperties props;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /** 文本/元数据表：rowid 与 vec0 虚表一一对应 */
    private static final String META_TABLE = "doc_chunks";
    private final String vecTable;

    private volatile Connection connection;

    public SqliteVectorStore(EmbeddingModel embeddingModel, SqliteVecProperties props) {
        this.embeddingModel = embeddingModel;
        this.props = props;
        this.vecTable = props.getTableName();
    }

    /** 惰性初始化：建目录、加载 vec0 扩展、建表。 */
    private synchronized Connection conn() throws IOException {
        if (connection != null) {
            return connection;
        }
        String dbPath = props.expand(props.getDbPath());
        String dllPath = prepareDll();
        Path parent = Paths.get(dbPath).toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try {
            Properties cfg = new Properties();
            cfg.setProperty("enable_load_extension", "true");
            Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath, cfg);
            try (Statement st = conn.createStatement()) {
                st.execute("SELECT load_extension('" + dllPath.replace("\\", "/") + "')");
            }
            initSchema(conn);
            this.connection = conn;
            log.info("SqliteVectorStore 已初始化：db={}, dll={}", dbPath, dllPath);
            return connection;
        } catch (Exception e) {
            throw new IOException("初始化 sqlite-vec 失败: " + e.getMessage(), e);
        }
    }

    /** 把 vec0 原生扩展就位：优先用配置路径，否则从类路径按平台导出一份。 */
    private String prepareDll() throws IOException {
        String ext = nativeExtension();
        Path p = resolveNativePath(ext);
        if (Files.exists(p)) {
            return p.toString();
        }
        Path dir = p.getParent();
        if (dir != null) {
            Files.createDirectories(dir);
        }
        String resource = "/native/vec0." + ext;
        try (InputStream in = getClass().getResourceAsStream(resource)) {
            if (in == null) {
                throw new IOException("类路径中未找到 " + resource + "，且配置的扩展路径也不存在: " + p
                        + "。请为当前平台(" + System.getProperty("os.name") + "/" + osArch() + ")放入对应的 vec0 扩展");
            }
            Files.copy(in, p, StandardCopyOption.REPLACE_EXISTING);
        }
        // SQLite 的 load_extension 在 Linux/macOS 上要求扩展文件具备可执行权限，
        // Windows 上无需（同时 setExecutable 在 Windows 上会被忽略）。
        try {
            p.toFile().setExecutable(true, false);
        } catch (Exception ignored) {
            // 仅尽力而为，chmod 失败不阻断后续加载
        }
        return p.toString();
    }

    /** 当前平台的 vec0 扩展文件后缀：windows=dll，mac=dylib，linux/其他=so。 */
    private String nativeExtension() {
        String os = System.getProperty("os.name", "").toLowerCase();
        if (os.contains("win")) {
            return "dll";
        }
        if (os.contains("mac") || os.contains("darwin")) {
            return "dylib";
        }
        return "so";
    }

    private String osArch() {
        return System.getProperty("os.arch", "unknown");
    }

    /**
     * 解析扩展文件的落盘路径：优先沿用配置的 dllPath；若其扩展名与当前平台不符
     * （例如 Linux 上仍配了 vec0.dll），则在同目录下按平台扩展名生成 vec0.so。
     */
    private Path resolveNativePath(String ext) throws IOException {
        String configured = props.expand(props.getDllPath());
        Path p = Paths.get(configured).toAbsolutePath();
        String fileName = p.getFileName() == null ? "" : p.getFileName().toString();
        if (fileName.endsWith("." + ext)) {
            return p;
        }
        Path parent = p.getParent();
        if (parent == null) {
            return p.resolveSibling("vec0." + ext);
        }
        // 补充一个平台/架构可执行性校验：当前只随包分发 windows-x64 与 linux-x86_64 的预编译扩展
        if (!("dll".equals(ext)) && !osArch().toLowerCase().matches("(amd64|x86_64|x64)")) {
            throw new IOException("当前平台架构 " + osArch() + " 无预编译 vec0 扩展，请自行编译后放入配置的 dllPath");
        }
        return parent.resolve("vec0." + ext);
    }

    private void initSchema(Connection conn) throws Exception {
        String metricClause = "";
        String m = props.getMetric() == null ? "" : props.getMetric().toLowerCase();
        if ("cosine".equals(m)) {
            metricClause = " distance_metric=cosine";
        } else if ("ip".equals(m)) {
            metricClause = " distance_metric=ip";
        }
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS " + META_TABLE + " ("
                    + "rowid INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "doc_id TEXT, content TEXT, metadata TEXT)");
            st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_doc_chunks_doc_id ON " + META_TABLE + " (doc_id)");
            st.execute("CREATE VIRTUAL TABLE IF NOT EXISTS " + vecTable
                    + " USING vec0(embedding float[" + props.getDimensions() + "]" + metricClause + ")");
        }
    }

    @Override
    public void add(List<Document> documents) {
        if (documents == null || documents.isEmpty()) {
            return;
        }
        try {
            Connection conn = conn();
            for (Document doc : documents) {
                float[] vector = embeddingModel.embed(doc.getText());
                String metaJson = objectMapper.writeValueAsString(doc.getMetadata() == null ? Map.of() : doc.getMetadata());
                long rowid;
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO " + META_TABLE + "(doc_id, content, metadata) VALUES (?,?,?)",
                        Statement.RETURN_GENERATED_KEYS)) {
                    ps.setString(1, doc.getId());
                    ps.setString(2, doc.getText());
                    ps.setString(3, metaJson);
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        keys.next();
                        rowid = keys.getLong(1);
                    }
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO " + vecTable + "(rowid, embedding) VALUES (?,?)")) {
                    ps.setLong(1, rowid);
                    ps.setString(2, objectMapper.writeValueAsString(vector));
                    ps.executeUpdate();
                }
            }
            log.info("已写入 {} 个向量块到 sqlite-vec", documents.size());
        } catch (Exception e) {
            throw new RuntimeException("sqlite-vec 写入失败: " + e.getMessage(), e);
        }
    }

    @Override
    public List<Document> similaritySearch(SearchRequest request) {
        try {
            Connection conn = conn();
            float[] queryVector = embeddingModel.embed(request.getQuery());
            String qJson = objectMapper.writeValueAsString(queryVector);
            int topK = request.getTopK();
            Filter.Expression filter = request.getFilterExpression();
            int k = topK;
            if (filter != null) {
                // sqlite-vec 的 KNN 检索不支持元数据过滤，这里把候选集扩大为全量，
                // 再在内存中按过滤表达式筛选，保证过滤后仍能取满 topK。
                // 本地库体量有限，代价可接受。
                long total = countChunks(conn);
                k = (int) Math.min(Math.max(total, topK), 100000);
            }
            // AND k=N 语法要求 SQLite 3.41+（sqlite-jdbc 内置 3.53，满足）
            String sql = "SELECT rowid, distance FROM " + vecTable
                    + " WHERE embedding MATCH ? AND k = ? ORDER BY distance";
            List<Long> rowids = new ArrayList<>();
            List<Float> distances = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, qJson);
                ps.setInt(2, k);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        rowids.add(rs.getLong(1));
                        distances.add(rs.getFloat(2));
                    }
                }
            }
            List<Document> result = new ArrayList<>();
            double threshold = request.getSimilarityThreshold();
            String metric = props.getMetric() == null ? "" : props.getMetric().toLowerCase();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT doc_id, content, metadata FROM " + META_TABLE + " WHERE rowid = ?")) {
                for (int i = 0; i < rowids.size(); i++) {
                    if (result.size() >= topK) {
                        break;
                    }
                    float distance = distances.get(i);
                    if (threshold > 0) {
                        if ("cosine".equals(metric)) {
                            if (distance > 1 - threshold) {
                                continue;
                            }
                        } else if (distance > threshold) {
                            continue;
                        }
                    }
                    ps.setLong(1, rowids.get(i));
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            String docId = rs.getString(1);
                            String content = rs.getString(2);
                            String metaJson = rs.getString(3);
                            Map<String, Object> meta = metaJson == null ? Map.of()
                                    : objectMapper.readValue(metaJson, Map.class);
                            if (!matches(filter, meta)) {
                                continue;
                            }
                            result.add(new Document(docId, content, meta));
                        }
                    }
                }
            }
            return result;
        } catch (Exception e) {
            throw new RuntimeException("sqlite-vec 检索失败: " + e.getMessage(), e);
        }
    }

    /** 文本/元数据表的总行数（用于带过滤条件时扩大 KNN 候选集）。 */
    private long countChunks(Connection conn) throws Exception {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT count(*) FROM " + META_TABLE)) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    @Override
    public void delete(List<String> idList) {
        if (idList == null || idList.isEmpty()) {
            return;
        }
        try {
            Connection conn = conn();
            String placeholders = idList.stream().map(ignored -> "?").collect(Collectors.joining(", "));
            List<Long> rowids = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT rowid FROM " + META_TABLE + " WHERE doc_id IN (" + placeholders + ")")) {
                for (int i = 0; i < idList.size(); i++) {
                    ps.setString(i + 1, idList.get(i));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        rowids.add(rs.getLong(1));
                    }
                }
            }
            if (rowids.isEmpty()) {
                return;
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM " + META_TABLE + " WHERE doc_id IN (" + placeholders + ")")) {
                for (int i = 0; i < idList.size(); i++) {
                    ps.setString(i + 1, idList.get(i));
                }
                ps.executeUpdate();
            }
            String riderPlaces = rowids.stream().map(ignored -> "?").collect(Collectors.joining(", "));
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM " + vecTable + " WHERE rowid IN (" + riderPlaces + ")")) {
                for (int i = 0; i < rowids.size(); i++) {
                    ps.setLong(i + 1, rowids.get(i));
                }
                ps.executeUpdate();
            }
        } catch (Exception e) {
            throw new RuntimeException("sqlite-vec 删除失败: " + e.getMessage(), e);
        }
    }

    @Override
    public void delete(Filter.Expression filterExpression) {
        if (filterExpression == null) {
            return;
        }
        try {
            Connection conn = conn();
            List<Long> rowids = new ArrayList<>();
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT rowid, metadata FROM " + META_TABLE)) {
                while (rs.next()) {
                    long rowid = rs.getLong(1);
                    String metaJson = rs.getString(2);
                    Map<String, Object> meta = metaJson == null ? Map.of()
                            : objectMapper.readValue(metaJson, Map.class);
                    if (matches(filterExpression, meta)) {
                        rowids.add(rowid);
                    }
                }
            }
            if (rowids.isEmpty()) {
                return;
            }
            String places = rowids.stream().map(ignored -> "?").collect(Collectors.joining(", "));
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM " + META_TABLE + " WHERE rowid IN (" + places + ")")) {
                for (int i = 0; i < rowids.size(); i++) {
                    ps.setLong(i + 1, rowids.get(i));
                }
                ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM " + vecTable + " WHERE rowid IN (" + places + ")")) {
                for (int i = 0; i < rowids.size(); i++) {
                    ps.setLong(i + 1, rowids.get(i));
                }
                ps.executeUpdate();
            }
            log.info("sqlite-vec 已按过滤条件删除 {} 个向量块", rowids.size());
        } catch (Exception e) {
            throw new RuntimeException("sqlite-vec 按条件删除失败: " + e.getMessage(), e);
        }
    }

    /**
     * 在内存中判断一条元数据是否满足过滤表达式。
     * sqlite-vec 的 vec0 虚表不参与 SQL 过滤，故按表达式自行求值。
     * 支持 EQ/NE/IN/NIN/AND/OR/NOT，其余运算符一律视为不匹配。
     */
    private static boolean matches(Filter.Expression expr, Map<String, Object> meta) {
        if (expr == null) {
            return true;
        }
        return switch (expr.type()) {
            case AND -> matches(asExpression(expr.left()), meta) && matches(asExpression(expr.right()), meta);
            case OR -> matches(asExpression(expr.left()), meta) || matches(asExpression(expr.right()), meta);
            case NOT -> !matches(asExpression(expr.right()), meta);
            case EQ -> compareEquals(expr, meta);
            case NE -> !compareEquals(expr, meta);
            case IN, NIN -> {
                if (!(expr.right() instanceof Filter.Value v) || !(v.value() instanceof List<?> list)) {
                    yield false;
                }
                Object raw = meta.get(keyOf(expr));
                String actual = raw == null ? null : String.valueOf(raw);
                boolean hit = actual != null && list.stream()
                        .anyMatch(item -> item != null && String.valueOf(item).equals(actual));
                yield expr.type() == Filter.ExpressionType.IN ? hit : !hit;
            }
            default -> false;
        };
    }

    private static boolean compareEquals(Filter.Expression expr, Map<String, Object> meta) {
        if (!(expr.right() instanceof Filter.Value v)) {
            return false;
        }
        Object raw = meta.get(keyOf(expr));
        return raw != null && String.valueOf(v.value()).equals(String.valueOf(raw));
    }

    private static String keyOf(Filter.Expression expr) {
        return expr.left() instanceof Filter.Key k ? k.key() : "";
    }

    private static Filter.Expression asExpression(Filter.Operand operand) {
        return operand instanceof Filter.Expression e ? e : null;
    }
}