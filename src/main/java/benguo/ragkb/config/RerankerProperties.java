package benguo.ragkb.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * RAG 重排器配置，对应 application.yml 的 rag.reranker 前缀。
 */
@Data
@ConfigurationProperties(prefix = "rag.reranker")
public class RerankerProperties {

    /** 重排器类型：local（本地 llama-server /v1/rerank）| dashscope（阿里云百炼原生 Rerank API） */
    private String type = "local";

    /** 阿里云百炼 API Key（type=dashscope 时必填，通常来自环境变量 DASHSCOPE_API_KEY） */
    private String apiKey = "";

    /** llama-server(bge-reranker) 地址 */
    private String baseUrl = "http://localhost:8787";

    /** 请求超时时间 */
    private Duration timeout = Duration.ofSeconds(30);

    /** 召回后送入重排器的候选数量 */
    private int topK = 20;

    /** 重排后保留的文档数量 */
    private int topN = 5;

    /**
     * 相关性过滤阈值：只保留重排得分与「最高分」之差不超过该值的文档。
     * bge-reranker 输出 logits，相关文档明显高于无关文档（实测同一批候选里
     * 相关块约 -2.7，无关块约 -11），因此按相对落差过滤即可剔除明确不相关的碎片，
     * 避免它们污染送入 LLM 的上下文。设为 0 或负数表示关闭过滤。
     */
    private double scoreGap = 3.0;

    /**
     * 重排得分绝对值下限：低于该值的文档即使排名靠前也丢弃（0 或负数表示关闭）。
     * 相对落差过滤（scoreGap）在「整批候选都不相关」时仍会保留 topN 条，
     * 例如查询「Milano」时百炼重排给所有候选都是 0.006 左右的无关分，需要这层兜底。
     */
    private double minScore = 0.0;

    /** 重排模型名，透传给 rerank 接口（须匹配 llama-server 8787 实际加载的模型 id） */
    private String model = "./bge-reranker-v2-m3-Q4_K_M.gguf";
}