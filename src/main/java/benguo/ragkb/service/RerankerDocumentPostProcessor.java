package benguo.ragkb.service;

import benguo.ragkb.config.RerankerProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.postretrieval.document.DocumentPostProcessor;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.AbstractMap;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * 重排器，作为检索后的 DocumentPostProcessor：对召回的候选文档按相关性打分排序，仅保留 topN。
 * 支持两种后端，通过 rag.reranker.type 切换：
 * <ul>
 *   <li>local：本地 llama-server 的 bge-reranker（/v1/rerank，OpenAI 风格）</li>
 *   <li>dashscope：阿里云百炼原生 Rerank API（gte-rerank-v2，非 OpenAI 兼容）</li>
 * </ul>
 */
@Slf4j
@Component
public class RerankerDocumentPostProcessor implements DocumentPostProcessor {

    private final RerankerProperties props;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;

    public RerankerDocumentPostProcessor(RerankerProperties props, ObjectMapper objectMapper) {
        this.props = props;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(props.getTimeout())
                .build();
    }

    @Override
    public List<Document> process(Query query, List<Document> documents) {
        if (documents == null || documents.isEmpty()) {
            return documents;
        }
        if ("dashscope".equalsIgnoreCase(props.getType())) {
            return rerankWithDashScope(query, documents);
        }
        return rerankWithLocal(query, documents);
    }

    /**
     * 打分用的查询文本：优先用查询理解的改写结果。
     * 多轮对话中的「它 / 那个方案」若直接拿来重排，与文档字面重合度极低，会把正确文档排到后面。
     */
    private static String queryText(Query query) {
        Object rewrite = query.context().get(RagService.REWRITE_QUERY_KEY);
        if (rewrite != null && StringUtils.hasText(rewrite.toString())) {
            return rewrite.toString();
        }
        return query.text();
    }

    /**
     * 本地 llama-server 重排：请求 /v1/rerank（OpenAI 风格），模型名须与 llama-server 实际加载的一致。
     */
    private List<Document> rerankWithLocal(Query query, List<Document> documents) {
        List<String> allTexts = documents.stream()
                .map(Document::getText)
                .toList();

        // llama-server(8787) 物理批大小约 512 tokens；按字符预算分摊截短打分文本，
        // 避免整批超限返回 500。注意仅在“打分”用截短文本，最终返回的仍是完整文档。
        int charBudget = 700; // 约 <512 tokens（中文）
        int perDoc = Math.max(50, charBudget / allTexts.size());
        List<String> texts = allTexts.stream()
                .map(t -> t.length() <= perDoc ? t : t.substring(0, perDoc))
                .toList();

        try {
            String json = objectMapper.writeValueAsString(new RerankRequest(props.getModel(), queryText(query), texts));
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(props.getBaseUrl() + "/v1/rerank"))
                    .header("Content-Type", "application/json")
                    .timeout(props.getTimeout())
                    .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            long t0 = System.nanoTime();
            log.debug("[timing] reranker API(local): {} doc(s) -> {}ms, status={}", documents.size(),
                    (System.nanoTime() - t0) / 1_000_000, response.statusCode());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                log.warn("Reranker 返回非 2xx: {}, body: {}", response.statusCode(),
                        response.body() == null ? "(空)" : response.body().substring(0, Math.min(300, response.body().length())));
                return documents;
            }

            RerankResponse rerank = objectMapper.readValue(response.body(), RerankResponse.class);
            Map<Integer, Double> scoreByIndex = rerank.results().stream()
                    .collect(Collectors.toMap(RerankResult::index, RerankResult::relevanceScore));
            return rankAndFilter(documents, scoreByIndex);
        } catch (Exception e) {
            log.error("重排失败，无法连接到 {}: {}", props.getBaseUrl(), e.getMessage());
            return documents;
        }
    }

    /**
     * 阿里云百炼原生 Rerank API：POST /api/v1/services/rerank/text-rerank/generation，Bearer 鉴权。
     * gte-rerank-v2 输入上限宽松，字符预算可放宽；仍按 index 映射分数后统一走本地排序过滤。
     */
    private List<Document> rerankWithDashScope(Query query, List<Document> documents) {
        if (!StringUtils.hasText(props.getApiKey())) {
            log.warn("DashScope 重排器未配置 api-key（rag.reranker.api-key），跳过重排");
            return documents;
        }

        List<String> allTexts = documents.stream()
                .map(Document::getText)
                .toList();
        // gte-rerank-v2 的单条输入上限约 4000 tokens，是「每条文档」的上限而非整批共享预算：
        // 早先按 1500/N 分摊，15 条候选每条只剩 100 字符，命中的关键内容常被截掉，
        // 导致明明是相关文档却被打出 0.006 这样的无关分。
        int perDoc = 1500;
        List<String> texts = allTexts.stream()
                .map(t -> t.length() <= perDoc ? t : t.substring(0, perDoc))
                .toList();

        try {
            String json = objectMapper.writeValueAsString(new DashScopeRerankRequest(
                    props.getModel(), queryText(query), texts));
            HttpRequest request = HttpRequest.newBuilder()
                    // 百炼工作空间专属端点；旧公共端点 dashscope.aliyuncs.com 对 sk-ws- 工作空间 key 返回 url error
                    .uri(URI.create(props.getBaseUrl() + "/api/v1/services/rerank/text-rerank/text-rerank"))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + props.getApiKey())
                    .timeout(props.getTimeout())
                    .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                    .build();

            long t0 = System.nanoTime();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            log.debug("[timing] reranker API(dashscope): {} doc(s) -> {}ms, status={}", documents.size(),
                    (System.nanoTime() - t0) / 1_000_000, response.statusCode());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                log.warn("DashScope Reranker 返回非 2xx: {}, body: {}", response.statusCode(),
                        response.body() == null ? "(空)" : response.body().substring(0, Math.min(300, response.body().length())));
                return documents;
            }

            DashScopeRerankResponse rerank = objectMapper.readValue(response.body(), DashScopeRerankResponse.class);
            Map<Integer, Double> scoreByIndex = rerank.output().results().stream()
                    .collect(Collectors.toMap(r -> r.index(), r -> r.relevanceScore()));
            return rankAndFilter(documents, scoreByIndex);
        } catch (Exception e) {
            log.error("DashScope 重排失败: {}", e.getMessage());
            return documents;
        }
    }

    /**
     * 按分数降序排序 + 相对落差过滤 + topN 截断。scoreGap<=0 时视为关闭过滤。
     */
    private List<Document> rankAndFilter(List<Document> documents, Map<Integer, Double> scoreByIndex) {
        List<AbstractMap.SimpleEntry<Document, Double>> sorted = IntStream.range(0, documents.size())
                .mapToObj(i -> new AbstractMap.SimpleEntry<>(documents.get(i),
                        scoreByIndex.getOrDefault(i, Double.NEGATIVE_INFINITY)))
                .sorted(Comparator.<AbstractMap.SimpleEntry<Document, Double>>comparingDouble(Map.Entry::getValue)
                        .reversed())
                .toList();

        // 相关性过滤：丢掉与最高分落差过大的候选，避免明确不相关的碎片挤进上下文
        // 干扰生成（如「石科院有多少职工」时 4 篇无关的 ROMeo 宏文档被 topN 强行保留）。
        // scoreGap<=0 时视为关闭相对落差过滤；minScore>0 时先按绝对分剔除，可能全部丢弃（返回空上下文）。
        double gap = props.getScoreGap();
        double best = sorted.isEmpty() ? Double.NEGATIVE_INFINITY : sorted.get(0).getValue();
        // 绝对值下限：整批候选都不相关时（如查询「Milano」重排最高分仅 0.006），
        // 相对落差过滤会把它们全部保留，需先按绝对分剔除，宁可返回空上下文也不喂无关文档。
        double min = props.getMinScore();
        List<AbstractMap.SimpleEntry<Document, Double>> relevant = (min > 0
                ? sorted.stream().filter(e -> e.getValue() >= min)
                : sorted.stream()).toList();
        List<Document> ranked = (gap > 0 ? relevant.stream()
                .filter(e -> e.getValue() >= best - gap)
                : relevant.stream())
                .limit(props.getTopN())
                .map(Map.Entry::getKey)
                .toList();

        log.debug("重排完成: {} -> {} 条，最高分 {}，次高分 {}，绝对下限 {}", documents.size(), ranked.size(),
                best, sorted.size() > 1 ? sorted.get(1).getValue() : Double.NaN, min);
        return ranked;
    }

    record RerankRequest(String model, String query, List<String> documents) {
    }

    record RerankResponse(List<RerankResult> results) {
    }

    record RerankResult(int index, @JsonProperty("relevance_score") double relevanceScore) {
    }

    record DashScopeRerankRequest(String model, DashScopeRerankInput input, DashScopeRerankParameters parameters) {

        DashScopeRerankRequest(String model, String query, List<String> documents) {
            this(model, new DashScopeRerankInput(query, documents), new DashScopeRerankParameters(false));
        }

        record DashScopeRerankInput(String query, List<String> documents) {
        }

        record DashScopeRerankParameters(@JsonProperty("return_documents") boolean returnDocuments) {
        }
    }

    record DashScopeRerankResponse(DashScopeRerankOutput output) {

        record DashScopeRerankOutput(List<DashScopeRerankResult> results) {
        }

        record DashScopeRerankResult(int index, @JsonProperty("relevance_score") double relevanceScore) {
        }
    }
}
