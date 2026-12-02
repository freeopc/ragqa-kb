package benguo.ragkb.graph;

import benguo.ragkb.entity.KnowledgeBase;
import benguo.ragkb.service.KnowledgeBaseService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.postretrieval.document.DocumentPostProcessor;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 图谱上下文注入：在向量召回（且已完成重排）之后，把问题命中实体的图谱信息
 * 作为一条额外文档追加到上下文中，实现「向量召回 + 图谱关联」双路增强。
 *
 * <p>放在重排之后是为了让图谱文档不参与相关性打分的截断，保证它稳定进入上下文；
 * 图谱无命中时原样返回向量召回结果，问答行为与未启用图谱时完全一致。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GraphDocumentPostProcessor implements DocumentPostProcessor {

    private final GraphStore graphStore;
    private final KnowledgeBaseService knowledgeBaseService;

    @Override
    public List<Document> process(Query query, List<Document> documents) {
        if (!graphStore.enabled()) {
            return documents;
        }
        List<String> kbIds = allowedKbIds(parseKbId(query.context().get(GraphStore.CTX_KB_ID)));
        if (kbIds.isEmpty()) {
            return documents;
        }
        String context = graphStore.buildContext(query.text(), kbIds);
        if (!StringUtils.hasText(context)) {
            return documents;
        }
        List<Document> merged = new ArrayList<>(documents);
        merged.add(new Document(context, Map.of("source", "知识图谱", "graph", "true")));
        log.debug("图谱上下文已注入: kbIds={}, 长度={}", kbIds, context.length());
        return merged;
    }

    /**
     * 本次问答允许的图谱知识库范围："0"（全局数据）在检索语句中始终可见。
     * 指定了 kbId 就只查该库；否则查全部对外可见的知识库（已排除隔离中的诊断库）。
     */
    private List<String> allowedKbIds(Long kbId) {
        if (kbId != null) {
            return List.of(String.valueOf(kbId));
        }
        return knowledgeBaseService.list().stream()
                .map(KnowledgeBase::getId)
                .map(String::valueOf)
                .toList();
    }

    private Long parseKbId(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number n) {
            return n.longValue();
        }
        String s = String.valueOf(value).trim();
        if (s.isEmpty()) {
            return null;
        }
        try {
            return Long.valueOf(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
