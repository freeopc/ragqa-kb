package benguo.ragkb.service;

import benguo.ragkb.config.MariaDbVecProperties;
import benguo.ragkb.graph.GraphChunkSource;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.cjk.CJKAnalyzer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.StringField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.apache.lucene.store.Directory;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;

import javax.sql.DataSource;
import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 基于 MariaDB 13 原生 VECTOR 类型 + MHNSW 向量索引的向量库实现。
 *
 * <p>用于替代 pgvector/sqlite-vec。MariaDB 13 的 VECTOR 列以二进制存储（IEEE float
 * 小端），文本格式为 JSON 数字数组，通过 VEC_FromText / VEC_ToText 互转；最近邻检索
 * 用 VEC_DISTANCE_COSINE + ORDER BY ... LIMIT。通过 rag.vectorstore.type=mariadb 切换。</p>
 *
 * <p>要点（实测验证）：</p>
 * <ul>
 *   <li>MHNSW 索引的距离类型在创建时由系统变量 mhnsw_default_distance 决定（默认 euclidean）。
 *       余弦查询只有命中「余弦索引」才会走索引，因此建索引前必须先 SET SESSION
 *       mhnsw_default_distance='cosine'。</li>
 *   <li>VECTOR 列建索引要求 NOT NULL；维度上限 16383，当前用满 Qwen3-Embedding-4B 的 2560 维。</li>
 * </ul>
 */
@Slf4j
public class MariaDbVectorStore implements VectorStore, GraphChunkSource, KeywordSearcher, ChunkNeighborSource {

    private final EmbeddingModel embeddingModel;
    private final DataSource dataSource;
    private final MariaDbVecProperties props;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /** 文本/元数据表：id 与向量表一一对应（与 sqlite-vec 的 doc_chunks 同名，便于服务层分流 SQL 复用） */
    private static final String META_TABLE = "doc_chunks";
    private final String vecTable;
    private final String indexName;

    /**
     * 关键词召回用的进程内 Lucene 索引。
     *
     * <p>MariaDB 13 没装 ngram 解析器，无法建中文全文索引（{@code WITH PARSER ngram} 报 Function not defined），
     * 裸 LIKE 全表扫描又太慢，因此关键词召回改由 Lucene 承担：CJK 二元组分词 + BM25 打分，
     * 索引常驻内存（当前语料 2.7 万余块，启动重建约 13 秒，后台执行不影响启动），与向量召回组成 RRF 混合检索。</p>
     */
    private static final Analyzer KEYWORD_ANALYZER = new CJKAnalyzer();
    /** 查询词项至少命中该比例才算相关，避免单个常见二元组（如「的是」）把无关块拉进候选 */
    private static final double KEYWORD_MIN_SHOULD_RATIO = 0.25;
    /** 全量重建的最小间隔：批量导入时写入频繁，避免每个批次都触发一次 10 秒级重建 */
    private static final long KEYWORD_REBUILD_MIN_INTERVAL_MS = 60_000;

    private volatile IndexSearcher keywordSearcher;
    private volatile DirectoryReader keywordReader;
    private volatile Directory keywordDirectory;
    /** 索引是否需要重建：写入/删除后置位，重建完成后清除 */
    private volatile boolean keywordIndexDirty = true;
    /** 写入代际：重建期间又有写入时保留脏标记，避免漏掉新数据 */
    private final java.util.concurrent.atomic.AtomicLong keywordWriteSeq = new java.util.concurrent.atomic.AtomicLong();
    private volatile long keywordIndexBuiltAt = 0;
    private volatile long keywordRebuildScheduleAt = 0;
    private final ExecutorService keywordIndexExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "keyword-index-builder");
        t.setDaemon(true);
        return t;
    });

    public MariaDbVectorStore(EmbeddingModel embeddingModel, DataSource dataSource, MariaDbVecProperties props) {
        this.embeddingModel = embeddingModel;
        this.dataSource = dataSource;
        this.props = props;
        this.vecTable = props.getTableName();
        this.indexName = props.getIndexName();
        // 启动即建表建索引（fail-fast）：否则启动期存量归集逻辑（KnowledgeBaseService.backfillVectors）
        // 会在首次写入前查询 doc_chunks 而失败。数据库在启动时本就可达（JPA/Hikari 已连接）。
        try (Connection connection = dataSource.getConnection()) {
            initSchema(connection);
        } catch (Exception e) {
            throw new IllegalStateException("初始化 MariaDB 向量库失败: " + e.getMessage(), e);
        }
    }

    /** 惰性初始化：建文本表、向量表与余弦 MHNSW 索引（幂等）。 */
    private synchronized Connection conn() {
        try {
            Connection connection = dataSource.getConnection();
            initSchema(connection);
            return connection;
        } catch (Exception e) {
            throw new RuntimeException("初始化 MariaDB 向量库失败: " + e.getMessage(), e);
        }
    }

    private void initSchema(Connection conn) throws Exception {
        int dims = props.getDimensions();
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS " + META_TABLE + " ("
                    + "id BIGINT AUTO_INCREMENT PRIMARY KEY, "
                    + "doc_id VARCHAR(255) NOT NULL, content LONGTEXT, metadata TEXT)");
            st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_doc_chunks_doc_id ON " + META_TABLE + " (doc_id)");
            st.execute("CREATE TABLE IF NOT EXISTS " + vecTable + " ("
                    + "id BIGINT PRIMARY KEY, "
                    + "embedding VECTOR(" + dims + ") NOT NULL)");
            ensureVectorIndex(conn, st);
        }
    }

    /**
     * 应用启动完成后异步预热关键词索引（2 万余块约 1~2 秒，放后台避免拖慢启动）。
     * 预热未完成时关键词召回返回空列表，混合检索自动退化为纯向量召回。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void warmupKeywordIndex() {
        scheduleKeywordRebuild();
    }

    /** 提交一次重建任务；单线程执行器天然串行，5 秒内不重复排队 */
    private void scheduleKeywordRebuild() {
        if (keywordIndexExecutor.isShutdown()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - keywordRebuildScheduleAt < 5_000) {
            return;
        }
        keywordRebuildScheduleAt = now;
        keywordIndexExecutor.submit(this::rebuildKeywordIndex);
    }

    /**
     * 用 {@code doc_chunks} 全量重建 Lucene 索引。
     *
     * <p>构建到新目录再整体替换，查询线程始终看到完整索引。写入/删除后置脏标记，
     * 由下一次查询或写入触发重建；为免批量导入时反复重建（2.7 万块约 13 秒），
     * 两次重建之间至少间隔 {@link #KEYWORD_REBUILD_MIN_INTERVAL_MS}。</p>
     */
    private synchronized void rebuildKeywordIndex() {
        long now = System.currentTimeMillis();
        if (!keywordIndexDirty && keywordSearcher != null) {
            return;
        }
        if (keywordSearcher != null && now - keywordIndexBuiltAt < KEYWORD_REBUILD_MIN_INTERVAL_MS) {
            return; // 刚建过：保留脏标记，等间隔过后由后续触发重来
        }
        long seqAtStart = keywordWriteSeq.get();
        long tStart = System.nanoTime();
        Directory dir = null;
        DirectoryReader reader = null;
        try {
            dir = new ByteBuffersDirectory();
            int count = 0;
            try (IndexWriter writer = new IndexWriter(dir, new IndexWriterConfig(KEYWORD_ANALYZER));
                 Connection conn = dataSource.getConnection();
                 Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT doc_id, content FROM " + META_TABLE)) {
                while (rs.next()) {
                    String content = rs.getString(2);
                    if (content == null || content.isBlank()) {
                        continue;
                    }
                    org.apache.lucene.document.Document doc = new org.apache.lucene.document.Document();
                    doc.add(new StringField("doc_id", rs.getString(1), Field.Store.YES));
                    doc.add(new TextField("content", content, Field.Store.NO));
                    writer.addDocument(doc);
                    count++;
                }
                writer.commit();
            }
            reader = DirectoryReader.open(dir);
            IndexSearcher searcher = new IndexSearcher(reader);

            // 先切换再关闭旧索引：旧索引可能正被查询线程持有，关闭失败只记日志
            DirectoryReader oldReader = keywordReader;
            Directory oldDir = keywordDirectory;
            keywordSearcher = searcher;
            keywordReader = reader;
            keywordDirectory = dir;
            keywordIndexBuiltAt = System.currentTimeMillis();
            // 重建期间若有新写入，脏标记保留，等下一次触发再补
            keywordIndexDirty = keywordWriteSeq.get() != seqAtStart;
            closeQuietly(oldReader, oldDir);
            log.info("关键词索引重建完成: {} 块, 耗时 {}ms", count, (System.nanoTime() - tStart) / 1_000_000);
        } catch (Exception e) {
            closeQuietly(reader, dir);
            keywordIndexDirty = true;
            log.warn("关键词索引重建失败，关键词召回暂不可用（退化为纯向量检索）: {}", e.getMessage());
        }
    }

    /** 停机时释放关键词索引占用的堆内存与重建线程 */
    @PreDestroy
    public void shutdownKeywordIndex() {
        keywordIndexExecutor.shutdownNow();
        closeQuietly(keywordReader, keywordDirectory);
        keywordSearcher = null;
        keywordReader = null;
        keywordDirectory = null;
    }

    private void closeQuietly(DirectoryReader reader, Directory dir) {
        try {
            if (reader != null) {
                reader.close();
            }
        } catch (Exception e) {
            log.debug("关闭旧关键词索引 reader 失败: {}", e.getMessage());
        }
        try {
            if (dir != null) {
                dir.close();
            }
        } catch (Exception e) {
            log.debug("关闭旧关键词索引目录失败: {}", e.getMessage());
        }
    }

    /**
     * 把查询串切成 Lucene 布尔查询：CJK 二元组按 SHOULD 组合，
     * 要求至少命中 {@link #KEYWORD_MIN_SHOULD_RATIO} 的词项，在保证召回的同时过滤噪声。
     */
    private Query buildKeywordQuery(String text) throws IOException {
        Set<String> terms = new LinkedHashSet<>();
        try (TokenStream ts = KEYWORD_ANALYZER.tokenStream("content", text)) {
            CharTermAttribute termAttr = ts.addAttribute(CharTermAttribute.class);
            ts.reset();
            while (ts.incrementToken()) {
                String term = termAttr.toString();
                if (!term.isBlank()) {
                    terms.add(term);
                }
            }
            ts.end();
        }
        if (terms.isEmpty()) {
            return null;
        }
        BooleanQuery.Builder builder = new BooleanQuery.Builder();
        for (String term : terms) {
            builder.add(new TermQuery(new Term("content", term)), BooleanClause.Occur.SHOULD);
        }
        builder.setMinimumNumberShouldMatch(Math.max(1, (int) Math.ceil(terms.size() * KEYWORD_MIN_SHOULD_RATIO)));
        return builder.build();
    }

    /**
     * 按 doc_id 批量回表取正文与元数据（索引里只存 doc_id，内容与元数据仍以 DB 为准），
     * 再按 Lucene 打分顺序过滤、截断。
     */
    private List<Document> fetchChunkDocuments(List<String> docIds, Filter.Expression filter, int topK) throws Exception {
        Map<String, Document> byId = new HashMap<>();
        try (Connection conn = conn()) {
            for (int from = 0; from < docIds.size(); from += 200) {
                List<String> batch = docIds.subList(from, Math.min(from + 200, docIds.size()));
                String placeholders = batch.stream().map(ignored -> "?").collect(Collectors.joining(", "));
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT doc_id, content, metadata FROM " + META_TABLE + " WHERE doc_id IN (" + placeholders + ")")) {
                    for (int i = 0; i < batch.size(); i++) {
                        ps.setString(i + 1, batch.get(i));
                    }
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            String content = rs.getString(2);
                            if (content == null || content.isBlank()) {
                                continue;
                            }
                            Map<String, Object> meta = rs.getString(3) == null
                                    ? Map.of() : objectMapper.readValue(rs.getString(3), Map.class);
                            byId.put(rs.getString(1), new Document(rs.getString(1), content, meta));
                        }
                    }
                }
            }
        }
        List<Document> result = new ArrayList<>();
        for (String docId : docIds) {
            Document doc = byId.get(docId);
            if (doc == null) {
                continue;
            }
            if (!matches(filter, doc.getMetadata())) {
                continue;
            }
            result.add(doc);
            if (result.size() >= topK) {
                break;
            }
        }
        return result;
    }

    /**
     * 确保向量表存在余弦 MHNSW 索引。
     * 索引距离类型在建索引时由 mhnsw_default_distance 决定，必须先设置成 cosine，
     * 否则 VEC_DISTANCE_COSINE 查询不会命中索引（走全表 filesort）。
     */
    private void ensureVectorIndex(Connection conn, Statement st) throws Exception {
        boolean exists = false;
        try (ResultSet rs = st.executeQuery("SELECT 1 FROM information_schema.statistics"
                + " WHERE table_schema = DATABASE() AND table_name = '" + vecTable
                + "' AND index_name = '" + indexName + "'")) {
            exists = rs.next();
        }
        if (exists) {
            return;
        }
        st.execute("SET SESSION mhnsw_default_distance='cosine'");
        st.execute("ALTER TABLE " + vecTable + " ADD VECTOR INDEX " + indexName + " (embedding)");
        log.info("已为 {} 创建余弦 MHNSW 向量索引 {}", vecTable, indexName);
    }

    @Override
    public void add(List<Document> documents) {
        if (documents == null || documents.isEmpty()) {
            return;
        }
        try (Connection conn = conn()) {
            for (Document doc : documents) {
                float[] vector = embeddingModel.embed(doc.getText());
                String vectorJson = objectMapper.writeValueAsString(vector);
                String metaJson = objectMapper.writeValueAsString(
                        doc.getMetadata() == null ? Map.of() : doc.getMetadata());
                long id;
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO " + META_TABLE + "(doc_id, content, metadata) VALUES (?,?,?)",
                        Statement.RETURN_GENERATED_KEYS)) {
                    ps.setString(1, doc.getId());
                    ps.setString(2, doc.getText());
                    ps.setString(3, metaJson);
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        keys.next();
                        id = keys.getLong(1);
                    }
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO " + vecTable + "(id, embedding) VALUES (?, VEC_FromText(?))")) {
                    ps.setLong(1, id);
                    ps.setString(2, vectorJson);
                    ps.executeUpdate();
                }
            }
            log.info("已写入 {} 个向量块到 MariaDB", documents.size());
            keywordWriteSeq.incrementAndGet();
            keywordIndexDirty = true;
            scheduleKeywordRebuild();
        } catch (Exception e) {
            throw new RuntimeException("MariaDB 向量库写入失败: " + e.getMessage(), e);
        }
    }

    @Override
    public List<Document> similaritySearch(SearchRequest request) {
        long tStart = System.nanoTime();
        try (Connection conn = conn()) {
            float[] queryVector = embeddingModel.embed(request.getQuery());
            String qJson = objectMapper.writeValueAsString(queryVector);
            long tVectorDone = System.nanoTime();
            int topK = request.getTopK();
            Filter.Expression filter = request.getFilterExpression();
            // MariaDB 13 的 MHNSW 索引不支持过滤下推：带 WHERE/join 的向量查询实测仍会遍历全量
            // 候选（2.6 万行全量 ~9.3s）。因此带过滤时不再取全量候选，改用固定候选池
            // （默认 2000，可配），在候选池内做内存过滤取 topK，避免全表距离计算 + filesort。
            // 候选池越小检索越快，但目标知识库占语料比例过低时召回可能不足，需按库规模调参。
            int k = filter != null ? props.getFilterCandidateK() : topK;
            // 距离函数须与索引构建距离（cosine）一致才会命中 MHNSW 索引。
            // 关键：query 向量必须先解析成会话变量 @qv，再用 @qv 检索。
            // 若把 VEC_FromText(?) 直接写进 SELECT/ORDER BY，优化器不会提升为常量，
            // 会对索引命中的每个候选行重复解析约 27KB 的 JSON（实测 ~1s+）。
            // 实测：VEC_FromText 内联 -> 1173ms；@qv 会话变量 -> 99ms。
            try (PreparedStatement ps = conn.prepareStatement("SET @qv = VEC_FromText(?)")) {
                ps.setString(1, qJson);
                ps.execute();
            }
            String sql = "SELECT v.id, VEC_DISTANCE_COSINE(v.embedding, @qv) AS d"
                    + " FROM " + vecTable + " v"
                    + " ORDER BY VEC_DISTANCE_COSINE(v.embedding, @qv) LIMIT ?";
            List<Long> ids = new ArrayList<>();
            List<Float> distances = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setInt(1, k);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        ids.add(rs.getLong(1));
                        distances.add(rs.getFloat(2));
                    }
                }
            }
            long tAnnDone = System.nanoTime();
            // 批量回表（避免逐行 N+1 查询；IN 无序，按 id 建索引后按候选顺序重建结果）
            Map<Long, String[]> rowsById = new HashMap<>();
            if (!ids.isEmpty()) {
                for (int off = 0; off < ids.size(); off += 200) {
                    List<Long> batch = ids.subList(off, Math.min(ids.size(), off + 200));
                    String ph = batch.stream().map(i -> "?").collect(Collectors.joining(","));
                    try (PreparedStatement ps = conn.prepareStatement(
                            "SELECT id, doc_id, content, metadata FROM " + META_TABLE
                                    + " WHERE id IN (" + ph + ")")) {
                        for (int i = 0; i < batch.size(); i++) {
                            ps.setLong(i + 1, batch.get(i));
                        }
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                rowsById.put(rs.getLong(1), new String[]{
                                        rs.getString(2), rs.getString(3), rs.getString(4)});
                            }
                        }
                    }
                }
            }
            long tFetchDone = System.nanoTime();
            List<Document> result = new ArrayList<>();
            double threshold = request.getSimilarityThreshold();
            String metric = props.getMetric() == null ? "" : props.getMetric().toLowerCase();
            for (int i = 0; i < ids.size() && result.size() < topK; i++) {
                String[] row = rowsById.get(ids.get(i));
                if (row == null) {
                    continue;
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
                Map<String, Object> meta = row[2] == null ? Map.of()
                        : objectMapper.readValue(row[2], Map.class);
                if (!matches(filter, meta)) {
                    continue;
                }
                result.add(new Document(row[0], row[1], meta));
            }
            log.debug("[timing] MariaDB 向量检索: topK={}, filter={}, 候选={}, 返回{} -> 总{}ms"
                            + " (向量embedding {}ms / ANN查询 {}ms / 回表 {}ms / 组装filter {}ms)",
                    topK, filter == null ? "无" : "有", ids.size(), result.size(),
                    (System.nanoTime() - tStart) / 1_000_000,
                    (tVectorDone - tStart) / 1_000_000,
                    (tAnnDone - tVectorDone) / 1_000_000,
                    (tFetchDone - tAnnDone) / 1_000_000,
                    (System.nanoTime() - tFetchDone) / 1_000_000);
            return result;
        } catch (Exception e) {
            throw new RuntimeException("MariaDB 向量库检索失败: " + e.getMessage(), e);
        }
    }

    /**
     * 图谱重建用：列出向量库中已存的文本块原文（图谱抽取不依赖上传原文件）。
     * kbId 过滤走元数据 JSON，与检索时的 kbId 过滤口径一致。
     */
    @Override
    public List<GraphChunkSource.Chunk> listChunks(Long kbId, int limit) {
        String sql = "SELECT doc_id, content, metadata FROM " + META_TABLE + " WHERE content IS NOT NULL"
                + (kbId == null ? "" : " AND JSON_UNQUOTE(JSON_EXTRACT(metadata,'$.kbId')) = ?")
                + " ORDER BY id LIMIT ?";
        List<GraphChunkSource.Chunk> chunks = new ArrayList<>();
        try (Connection conn = conn(); PreparedStatement ps = conn.prepareStatement(sql)) {
            int idx = 1;
            if (kbId != null) {
                ps.setString(idx++, String.valueOf(kbId));
            }
            ps.setInt(idx, Math.max(1, limit));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> meta = rs.getString("metadata") == null
                            ? Map.of() : objectMapper.readValue(rs.getString("metadata"), Map.class);
                    chunks.add(new GraphChunkSource.Chunk(
                            rs.getString("doc_id"),
                            rs.getString("content"),
                            text(meta.get("source")),
                            text(meta.get("storageRef")),
                            kbIdOf(meta.get("kbId"))));
                }
            }
        } catch (Exception e) {
            log.warn("读取向量库文本块失败: {}", e.getMessage());
        }
        return chunks;
    }

    private String text(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    /**
     * 关键词召回：走进程内 Lucene 索引（CJK 二元组 + BM25），按相关度降序返回。
     *
     * <p>候选池取 topK 的若干倍，回表取正文与元数据后在内存里按同一套 matches 语义过滤，
     * 与向量召回保持一致的知识库范围。索引尚未就绪（首次启动预热中）时返回空列表，
     * 由上层混合检索退化为纯向量召回。</p>
     */
    @Override
    public List<Document> search(String query, int topK, Filter.Expression filter) {
        if (topK <= 0) {
            return List.of();
        }
        IndexSearcher searcher = keywordSearcher;
        if (searcher == null) {
            // 索引未就绪：本次退化为纯向量召回，同时触发一次后台重建
            log.debug("关键词召回跳过：索引尚未就绪（预热中）");
            scheduleKeywordRebuild();
            return List.of();
        }
        if (keywordIndexDirty) {
            // 有新写入：先用旧索引回答，后台补建
            scheduleKeywordRebuild();
        }
        String keywords = normalizeKeywords(query);
        if (keywords.isBlank()) {
            log.debug("关键词召回跳过：查询清洗后为空, 原始查询=[{}]", query);
            return List.of();
        }
        long tStart = System.nanoTime();
        int pool = Math.min(Math.max(topK * 10, 100), 1000);
        try {
            Query q = buildKeywordQuery(keywords);
            if (q == null) {
                log.debug("关键词召回跳过：分词无有效词项");
                return List.of();
            }
            TopDocs topDocs = searcher.search(q, pool);
            List<String> docIds = new ArrayList<>(topDocs.scoreDocs.length);
            for (ScoreDoc scoreDoc : topDocs.scoreDocs) {
                String docId = searcher.storedFields().document(scoreDoc.doc).get("doc_id");
                if (docId != null) {
                    docIds.add(docId);
                }
            }
            List<Document> result = fetchChunkDocuments(docIds, filter, topK);
            log.debug("[timing] Lucene 关键词检索: 词='{}', 命中={}, 候选池={}, 返回{} -> {}ms",
                    keywords, topDocs.totalHits.value, pool, result.size(),
                    (System.nanoTime() - tStart) / 1_000_000);
            return result;
        } catch (Exception e) {
            log.warn("Lucene 关键词检索失败: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 取命中块的相邻块（同一文档、行号相邻）。文档归属按 storageRef/source 判定，
     * 避免跨文件误拼；返回的块带 expandFor=锚点文档 id，供上下文扩展按锚点插入。
     */
    @Override
    public List<Document> neighbors(List<Document> anchors, int radius, int maxAnchors) {
        if (anchors == null || anchors.isEmpty() || maxAnchors <= 0) {
            return List.of();
        }
        long tStart = System.nanoTime();
        int r = Math.max(radius, 1);
        List<Document> targets = anchors.stream().limit(maxAnchors).toList();
        List<Document> result = new ArrayList<>();
        try (Connection conn = conn()) {
            // 1) 批量把 doc_id 映射成行号（Document 只有 doc_id，行号才可做邻域查询）
            Map<String, Long> rowIdByDocId = new HashMap<>();
            String placeholders = targets.stream().map(t -> "?").collect(Collectors.joining(","));
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id, doc_id FROM " + META_TABLE + " WHERE doc_id IN (" + placeholders + ")")) {
                for (int i = 0; i < targets.size(); i++) {
                    ps.setString(i + 1, targets.get(i).getId());
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        rowIdByDocId.put(rs.getString(2), rs.getLong(1));
                    }
                }
            }
            // 2) 逐个锚点取行号邻域，再用文档归属过滤
            for (Document anchor : targets) {
                Long rowId = rowIdByDocId.get(anchor.getId());
                if (rowId == null) {
                    continue;
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT id, doc_id, content, metadata FROM " + META_TABLE
                                + " WHERE id BETWEEN ? AND ? AND id <> ?")) {
                    ps.setLong(1, rowId - r);
                    ps.setLong(2, rowId + r);
                    ps.setLong(3, rowId);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            String content = rs.getString("content");
                            if (content == null || content.isBlank()) {
                                continue;
                            }
                            Map<String, Object> meta = rs.getString("metadata") == null
                                    ? Map.of() : objectMapper.readValue(rs.getString("metadata"), Map.class);
                            if (!sameDocument(anchor.getMetadata(), meta)) {
                                continue;
                            }
                            Map<String, Object> copy = new HashMap<>(meta);
                            copy.put("expandFor", anchor.getId());
                            copy.put("chunkExpanded", "true");
                            result.add(new Document(rs.getString("doc_id"), content, copy));
                        }
                    }
                }
            }
            log.debug("[timing] 相邻上下文扩展: 锚点{}个, 半径{}, 追加{}条 -> {}ms",
                    targets.size(), r, result.size(), (System.nanoTime() - tStart) / 1_000_000);
        } catch (Exception e) {
            log.warn("取相邻文本块失败: {}", e.getMessage());
            return List.of();
        }
        return result;
    }

    /** 是否属于同一原始文档：优先按 storageRef 比对，其次按 source 文件名。 */
    private static boolean sameDocument(Map<String, Object> anchorMeta, Map<String, Object> meta) {
        String anchorRef = body(anchorMeta.get("storageRef"));
        if (!anchorRef.isEmpty()) {
            return anchorRef.equals(body(meta.get("storageRef")));
        }
        String anchorSource = body(anchorMeta.get("source"));
        return !anchorSource.isEmpty() && anchorSource.equals(body(meta.get("source")));
    }

    private static String body(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }

    /** 中文/英文停用词与疑问词，关键词召回前剔除，避免高频虚词稀释全文相关度。 */
    private static final Set<String> STOPWORDS = Set.of(
            "的", "是", "在", "了", "和", "与", "或", "有", "对", "把", "被", "就", "也", "都",
            "什么", "如何", "怎么", "怎样", "为什么", "为何", "哪个", "哪些", "是否", "请问",
            "帮我", "我想知道", "我想了解", "告诉我", "一下", "可以", "需要", "应该",
            "the", "a", "an", "is", "are", "was", "were", "of", "to", "in", "for", "on", "with",
            "and", "or", "what", "how", "why", "when", "where", "which", "who");

    private static final Pattern NON_WORD = Pattern.compile("[^\\p{IsHan}a-zA-Z0-9]+");

    /**
     * 把自然语言问题清洗成关键词串：按非文字符号切段、去停用词、限制长度。
     * ngram 全文索引本身就按 2-gram 匹配，这里只做「降噪」，不引入分词依赖。
     */
    private static String normalizeKeywords(String query) {
        if (query == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (String part : NON_WORD.split(query)) {
            String word = part.trim();
            if (word.length() < 2 || STOPWORDS.contains(word.toLowerCase(Locale.ROOT))) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(word);
            if (sb.length() >= 200) {
                break;
            }
        }
        return sb.toString();
    }

    private Long kbIdOf(Object v) {
        String s = text(v).trim();
        if (s.isEmpty()) {
            return null;
        }
        try {
            return Long.valueOf(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    @Override
    public void delete(List<String> idList) {
        if (idList == null || idList.isEmpty()) {
            return;
        }
        try (Connection conn = conn()) {
            String placeholders = idList.stream().map(ignored -> "?").collect(Collectors.joining(", "));
            List<Long> ids = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id FROM " + META_TABLE + " WHERE doc_id IN (" + placeholders + ")")) {
                for (int i = 0; i < idList.size(); i++) {
                    ps.setString(i + 1, idList.get(i));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        ids.add(rs.getLong(1));
                    }
                }
            }
            if (ids.isEmpty()) {
                return;
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM " + META_TABLE + " WHERE doc_id IN (" + placeholders + ")")) {
                for (int i = 0; i < idList.size(); i++) {
                    ps.setString(i + 1, idList.get(i));
                }
                ps.executeUpdate();
            }
            String idPlaces = ids.stream().map(ignored -> "?").collect(Collectors.joining(", "));
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM " + vecTable + " WHERE id IN (" + idPlaces + ")")) {
                for (int i = 0; i < ids.size(); i++) {
                    ps.setLong(i + 1, ids.get(i));
                }
                ps.executeUpdate();
            }
            keywordWriteSeq.incrementAndGet();
            keywordIndexDirty = true;
            scheduleKeywordRebuild();
        } catch (Exception e) {
            throw new RuntimeException("MariaDB 向量库删除失败: " + e.getMessage(), e);
        }
    }

    @Override
    public void delete(Filter.Expression filterExpression) {
        if (filterExpression == null) {
            return;
        }
        try (Connection conn = conn()) {
            List<Long> ids = new ArrayList<>();
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT id, metadata FROM " + META_TABLE)) {
                while (rs.next()) {
                    long id = rs.getLong(1);
                    String metaJson = rs.getString(2);
                    Map<String, Object> meta = metaJson == null ? Map.of()
                            : objectMapper.readValue(metaJson, Map.class);
                    if (matches(filterExpression, meta)) {
                        ids.add(id);
                    }
                }
            }
            if (ids.isEmpty()) {
                return;
            }
            String places = ids.stream().map(ignored -> "?").collect(Collectors.joining(", "));
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM " + META_TABLE + " WHERE id IN (" + places + ")")) {
                for (int i = 0; i < ids.size(); i++) {
                    ps.setLong(i + 1, ids.get(i));
                }
                ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM " + vecTable + " WHERE id IN (" + places + ")")) {
                for (int i = 0; i < ids.size(); i++) {
                    ps.setLong(i + 1, ids.get(i));
                }
                ps.executeUpdate();
            }
            log.info("MariaDB 向量库已按过滤条件删除 {} 个向量块", ids.size());
            keywordWriteSeq.incrementAndGet();
            keywordIndexDirty = true;
            scheduleKeywordRebuild();
        } catch (Exception e) {
            throw new RuntimeException("MariaDB 向量库按条件删除失败: " + e.getMessage(), e);
        }
    }

    /**
     * 在内存中判断一条元数据是否满足过滤表达式（与 sqlite-vec 实现一致）。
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
