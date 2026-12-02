package benguo.ragkb.graph;

import benguo.ragkb.config.Messages;
import benguo.ragkb.config.RequireAdmin;
import benguo.ragkb.entity.KnowledgeBase;
import benguo.ragkb.service.KnowledgeBaseService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 知识图谱 REST 接口：状态统计、子图检索、存量重建与清空。
 */
@Slf4j
@RestController
@RequestMapping("/api/rag/graph")
@RequiredArgsConstructor
public class GraphController {

    private final GraphStore graphStore;
    private final GraphIndexService graphIndexService;
    private final KnowledgeBaseService knowledgeBaseService;
    /** 面向用户的提示文案（按请求语言本地化） */
    private final Messages messages;

    /** 图谱状态：是否启用、连接地址、实体/关系/文本块规模。 */
    @GetMapping("/status")
    public Map<String, Object> status() {
        return graphStore.status();
    }

    /**
     * 关键词子图检索：返回命中实体及其一跳关系，供前端可视化。
     *
     * @param kbId 知识库过滤；为空时检索全部对外可见知识库
     */
    @GetMapping("/search")
    public Map<String, Object> search(@RequestParam String keyword,
                                      @RequestParam(required = false) Long kbId,
                                      @RequestParam(defaultValue = "40") int limit) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("enabled", graphStore.enabled());
        if (!graphStore.enabled() || keyword == null || keyword.isBlank()) {
            result.put("nodes", List.of());
            result.put("edges", List.of());
            return result;
        }
        List<String> kbIds = kbId != null ? List.of(String.valueOf(kbId)) : visibleKbIds();
        GraphModels.GraphView view = graphStore.search(keyword.trim(), kbIds,
                Math.max(1, Math.min(limit, 200)));
        result.put("nodes", view.nodes());
        result.put("edges", view.edges());
        result.put("kbIds", kbIds);
        return result;
    }

    /**
     * 后台重建图谱：重新解析已上传原文件并抽取实体关系（需管理登录）。
     * 已建图的文件自动跳过，可反复调用分批续建。
     *
     * @param kbId     仅重建该知识库；为空时处理全部知识库
     * @param maxFiles 本次最多处理的文件数（上限 100）
     */
    @PostMapping("/rebuild")
    @RequireAdmin
    public Map<String, Object> rebuild(@RequestParam(required = false) Long kbId,
                                       @RequestParam(defaultValue = "10") int maxFiles) {
        return graphIndexService.rebuild(kbId, maxFiles);
    }

    /**
     * 从向量库已存文本块重建图谱（需管理登录）：原文件缺失或存于对象存储时使用。
     * 已建图的块自动跳过，可反复调用分批续建。
     *
     * @param kbId      仅重建该知识库；为空时处理全部知识库
     * @param maxChunks 本次最多处理的文本块数（上限 30000）
     */
    @PostMapping("/rebuild-store")
    @RequireAdmin
    public Map<String, Object> rebuildFromStore(@RequestParam(required = false) Long kbId,
                                                @RequestParam(defaultValue = "2000") int maxChunks) {
        return graphIndexService.rebuildFromStore(kbId, maxChunks);
    }

    /** 清空指定知识库的图谱数据（需管理登录，且必须指定 kbId）。 */
    @DeleteMapping
    @RequireAdmin
    public Map<String, Object> clear(@RequestParam(required = false) Long kbId) {
        // 全局异常处理把缺参归为 500，这里显式校验以便返回 400 与明确提示
        if (kbId == null) {
            throw new IllegalArgumentException(messages.get("graph.kb.required"));
        }
        return graphStore.clear(kbId);
    }

    /** 当前对外可见的知识库 ID 集合（隔离中的诊断库不在内）。 */
    private List<String> visibleKbIds() {
        return knowledgeBaseService.list().stream()
                .map(KnowledgeBase::getId)
                .map(String::valueOf)
                .toList();
    }
}
