package benguo.ragkb.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.postretrieval.document.DocumentPostProcessor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 命中块相邻上下文扩展：重排后，为排名靠前的命中块补上同一文档中的前后相邻块，
 * 让上下文从「孤立的碎片」变成「连续的段落」（小块负责命中，连续段落负责生成）。
 *
 * <p>放在重排之后执行，只对最终进入上下文的少量块做扩展；扩展块追加在各自锚点之后，
 * 并做 id 去重，避免重复内容挤占 token 预算。无相邻块可用时原样返回。</p>
 */
@Slf4j
public class ChunkExpansionPostProcessor implements DocumentPostProcessor {

    private final ChunkNeighborSource neighborSource;
    private final int radius;
    private final int maxDocs;

    public ChunkExpansionPostProcessor(ChunkNeighborSource neighborSource, int radius, int maxDocs) {
        this.neighborSource = neighborSource;
        this.radius = Math.max(radius, 1);
        this.maxDocs = Math.max(maxDocs, 0);
    }

    @Override
    public List<Document> process(Query query, List<Document> documents) {
        if (documents == null || documents.isEmpty() || maxDocs <= 0) {
            return documents;
        }
        List<Document> neighbors;
        try {
            neighbors = neighborSource.neighbors(documents, radius, maxDocs);
        } catch (Exception e) {
            log.warn("相邻上下文扩展失败，保持原检索结果: {}", e.getMessage());
            return documents;
        }
        if (neighbors == null || neighbors.isEmpty()) {
            return documents;
        }

        Map<String, List<Document>> byAnchor = new HashMap<>();
        for (Document neighbor : neighbors) {
            String anchor = String.valueOf(neighbor.getMetadata().getOrDefault("expandFor", ""));
            byAnchor.computeIfAbsent(anchor, key -> new ArrayList<>()).add(neighbor);
        }

        Set<String> seen = new HashSet<>();
        documents.forEach(d -> seen.add(d.getId()));
        List<Document> merged = new ArrayList<>(documents.size() + neighbors.size());
        for (Document doc : documents) {
            merged.add(doc);
            for (Document neighbor : byAnchor.getOrDefault(doc.getId(), List.of())) {
                if (seen.add(neighbor.getId())) {
                    merged.add(neighbor);
                }
            }
        }
        log.debug("相邻上下文扩展: {} 个命中块 -> 追加 {} 条相邻块，上下文共 {} 条",
                Math.min(maxDocs, documents.size()), merged.size() - documents.size(), merged.size());
        return merged;
    }
}
