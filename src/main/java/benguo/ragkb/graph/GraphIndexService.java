package benguo.ragkb.graph;

import benguo.ragkb.config.Neo4jProperties;
import benguo.ragkb.entity.UploadFileRecord;
import benguo.ragkb.repository.UploadFileRepository;
import benguo.ragkb.service.FileStorageService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.reader.tika.TikaDocumentReader;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 图谱索引服务：把入库的文本块异步交给 LLM 抽取实体关系后写入 Neo4j。
 *
 * <p>抽取采用两阶段：实体逐块抽取，关系按批窗口（默认 5 块）合并抽取，
 * 成本与耗时都不低，因此统一放到后台线程池执行，不阻塞上传/问答主链路；
 * 功能关闭时所有方法直接返回。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GraphIndexService {

    private final GraphStore graphStore;
    private final GraphExtractor extractor;
    private final Neo4jProperties props;
    private final UploadFileRepository uploadFileRepository;
    private final FileStorageService fileStorage;
    /** 向量库提供的文本块来源（目前仅 MariaDB 实现；未实现时重建走原文件路径） */
    private final ObjectProvider<GraphChunkSource> chunkSourceProvider;

    private ExecutorService executor;

    @PostConstruct
    void init() {
        if (graphStore.enabled()) {
            int threads = Math.max(1, props.getExtractConcurrency());
            executor = Executors.newFixedThreadPool(threads, r -> {
                Thread t = new Thread(r, "graph-index");
                t.setDaemon(true);
                return t;
            });
            log.info("图谱索引线程已启动（并发 {}）", threads);
        }
    }

    @PreDestroy
    void shutdown() {
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    /** 异步索引一批文本块（上传/文本入库/问答沉淀时调用）。 */
    public void indexAsync(List<Document> chunks, String source, String storageRef, Long kbId) {
        if (!graphStore.enabled() || executor == null || chunks == null || chunks.isEmpty()) {
            return;
        }
        List<Document> copy = new ArrayList<>(chunks);
        executor.execute(() -> index(copy, source, storageRef, kbId));
    }

    /**
     * 同步索引：逐块抽取实体，再按批窗口抽取关系并写入，
     * 最多处理 rag.neo4j.extract-max-chunks 个块。
     *
     * @return 实际写入图谱的块数
     */
    public int index(List<Document> chunks, String source, String storageRef, Long kbId) {
        if (!graphStore.enabled() || chunks == null || chunks.isEmpty()) {
            return 0;
        }
        int limit = Math.max(1, props.getExtractMaxChunks());
        int batchSize = batchSize();
        int written = 0;
        List<BatchChunk> batch = new ArrayList<>();
        for (Document doc : chunks) {
            if (written >= limit) {
                break;
            }
            String text = doc.getText();
            if (!StringUtils.hasText(text) || text.length() < 30) {
                continue;
            }
            List<GraphModels.Entity> entities = extractor.extractEntities(text);
            if (entities.isEmpty()) {
                continue;
            }
            graphStore.writeChunk(doc.getId(), text, source, storageRef, kbId, written, entities);
            batch.add(new BatchChunk(text, entities));
            written++;
            if (batch.size() >= batchSize) {
                flushRelations(batch, source, kbId);
                batch.clear();
            }
        }
        flushRelations(batch, source, kbId);
        if (written > 0) {
            log.info("图谱抽取完成: 来源={}，写入 {} 个文本块 (kbId={})", source, written, kbId);
        }
        return written;
    }

    /**
     * 后台重建：重新解析已上传的原文件并抽取图谱（用于开启图谱功能后补建存量数据）。
     * 立即返回，实际处理在后台队列中串行执行。
     *
     * <p>已建过图的文件会被跳过，因此可以反复调用同一接口分批续建，直到 pending 为 0。</p>
     *
     * @param kbId     仅重建该知识库；为 null 时处理全部知识库
     * @param maxFiles 本次最多处理的文件数（上限 100）
     */
    public Map<String, Object> rebuild(Long kbId, int maxFiles) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (!graphStore.enabled() || executor == null) {
            result.put("status", "disabled");
            result.put("files", 0);
            return result;
        }
        List<UploadFileRecord> files = kbId != null
                ? uploadFileRepository.findByKbId(kbId)
                : uploadFileRepository.findAllByOrderByCreatedAtDesc();
        Set<String> indexed = graphStore.indexedStorageRefs(kbId);
        List<UploadFileRecord> pending = new ArrayList<>();
        for (UploadFileRecord f : files) {
            if (!indexed.contains(f.getStorageRef())) {
                pending.add(f);
            }
        }
        int limit = Math.max(1, Math.min(maxFiles, 100));
        List<UploadFileRecord> targets = new ArrayList<>(
                pending.subList(0, Math.min(limit, pending.size())));
        executor.execute(() -> targets.forEach(this::rebuildFile));
        result.put("status", "started");
        result.put("files", targets.size());
        // 本次启动后还剩多少文件未建图（含本批），据此判断是否还需要继续调用
        result.put("pending", pending.size());
        result.put("total", files.size());
        result.put("skipped", files.size() - pending.size());
        return result;
    }

    /**
     * 从向量库已存的 chunk 原文重建图谱：不依赖上传原文件，适用于原始文件缺失
     * （如元信息库已迁移、原文件放在对象存储）的场景。
     *
     * <p>已写入图谱的块按 docId 跳过，可反复调用分批续建。</p>
     *
     * @param kbId      仅重建该知识库；为 null 时处理全部知识库
     * @param maxChunks 本次最多读取并处理的文本块数（上限 30000）
     */
    public Map<String, Object> rebuildFromStore(Long kbId, int maxChunks) {
        Map<String, Object> result = new LinkedHashMap<>();
        GraphChunkSource source = chunkSourceProvider.getIfAvailable();
        if (!graphStore.enabled() || executor == null || source == null) {
            result.put("status", source == null ? "unsupported" : "disabled");
            result.put("chunks", 0);
            return result;
        }
        int limit = Math.max(1, Math.min(maxChunks, 30000));
        List<GraphChunkSource.Chunk> chunks = source.listChunks(kbId, limit);
        Set<String> existing = graphStore.existingDocIds(
                chunks.stream().map(GraphChunkSource.Chunk::docId).toList());
        List<GraphChunkSource.Chunk> todo = chunks.stream()
                .filter(c -> !existing.contains(c.docId()))
                .toList();
        // 先按知识库分组，再按批窗口提交：同一批只包含同一知识库的块，关系不会跨库混写
        int batchSize = batchSize();
        Map<Long, List<GraphChunkSource.Chunk>> byKb = new LinkedHashMap<>();
        for (GraphChunkSource.Chunk c : todo) {
            byKb.computeIfAbsent(c.kbId(), k -> new ArrayList<>()).add(c);
        }
        byKb.values().forEach(list -> {
            for (int i = 0; i < list.size(); i += batchSize) {
                List<GraphChunkSource.Chunk> part = new ArrayList<>(
                        list.subList(i, Math.min(i + batchSize, list.size())));
                executor.execute(() -> indexStoredBatch(part));
            }
        });
        result.put("status", "started");
        result.put("kbId", kbId);
        result.put("loaded", chunks.size());
        result.put("chunks", todo.size());
        result.put("skipped", chunks.size() - todo.size());
        return result;
    }

    /** 抽取并写入一批来自向量库的文本块：逐块写实体，批末抽关系；单块失败不影响后续。 */
    private void indexStoredBatch(List<GraphChunkSource.Chunk> batch) {
        log.debug("图谱批处理开始: {} 个文本块", batch.size());
        List<BatchChunk> extracted = new ArrayList<>();
        Long kbId = null;
        String source = "";
        for (GraphChunkSource.Chunk chunk : batch) {
            try {
                String text = chunk.text();
                if (!StringUtils.hasText(text) || text.length() < 30) {
                    log.debug("图谱批次跳过空文本块 doc={}", chunk.docId());
                    continue;
                }
                List<GraphModels.Entity> entities = extractor.extractEntities(text);
                if (entities.isEmpty()) {
                    log.debug("图谱批次跳过无实体文本块 doc={}", chunk.docId());
                    continue;
                }
                graphStore.writeChunk(chunk.docId(), text, chunk.source(), chunk.storageRef(),
                        chunk.kbId(), 0, entities);
                extracted.add(new BatchChunk(text, entities));
                if (kbId == null) {
                    kbId = chunk.kbId();
                }
                if (!StringUtils.hasText(source)) {
                    source = chunk.source();
                }
            } catch (Exception e) {
                log.warn("图谱重建（向量库块）失败 doc={}: {}", chunk.docId(), e.getMessage());
            }
        }
        flushRelations(extracted, source, kbId);
    }

    /** 重建单个文件：解析 → 切块 → 索引；单文件失败不影响后续文件。 */
    private void rebuildFile(UploadFileRecord record) {
        try {
            String filename = record.getFileName();
            var resource = fileStorage.resolve(record.getStorageRef());
            if ("epub".equals(extension(filename))) {
                log.info("图谱重建暂不支持 EPUB，跳过: {}", filename);
                return;
            }
            List<Document> docs = new TikaDocumentReader(resource).get();
            if (docs.isEmpty()) {
                return;
            }
            List<Document> chunks = new TokenTextSplitter().split(docs).stream()
                    .filter(d -> StringUtils.hasText(d.getText()))
                    .toList();
            index(chunks, filename, record.getStorageRef(), record.getKbId());
        } catch (Exception e) {
            log.warn("图谱重建失败 {}: {}", record.getFileName(), e.getMessage());
        }
    }

    /** 合并批内实体后抽取跨块关系；关系只会落在本批已写入的实体上。 */
    private void flushRelations(List<BatchChunk> batch, String source, Long kbId) {
        if (batch.isEmpty()) {
            log.debug("图谱批处理结束: 本批没有可建关系的文本块");
            return;
        }
        Map<String, GraphModels.Entity> merged = new LinkedHashMap<>();
        StringBuilder text = new StringBuilder();
        for (BatchChunk chunk : batch) {
            text.append(chunk.text()).append("\n\n");
            for (GraphModels.Entity e : chunk.entities()) {
                merged.merge(e.name(), e, GraphIndexService::preferEntity);
            }
        }
        List<GraphModels.Relation> relations = extractor.extractRelations(
                new ArrayList<>(merged.values()), text.toString());
        log.debug("图谱关系抽取: {} 个文本块、{} 个实体，得到 {} 条关系",
                batch.size(), merged.size(), relations.size());
        if (relations.isEmpty()) {
            return;
        }
        Map<String, String> typeByName = new LinkedHashMap<>();
        merged.forEach((name, e) -> typeByName.put(name, e.type()));
        graphStore.writeRelations(kbId, typeByName, relations, source);
    }

    /** 同名实体保留描述更完整的一份 */
    private static GraphModels.Entity preferEntity(GraphModels.Entity a, GraphModels.Entity b) {
        String da = a.description() == null ? "" : a.description();
        String db = b.description() == null ? "" : b.description();
        return da.length() >= db.length() ? a : b;
    }

    private int batchSize() {
        return Math.max(1, props.getRelationBatchSize());
    }

    private String extension(String filename) {
        int idx = filename == null ? -1 : filename.lastIndexOf('.');
        return idx < 0 ? "" : filename.substring(idx + 1).toLowerCase(Locale.ROOT);
    }

    /** 批窗口内单个文本块的抽取结果 */
    private record BatchChunk(String text, List<GraphModels.Entity> entities) {
    }
}
