package benguo.ragkb.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.embedding.EmbeddingResponseMetadata;
import org.springframework.web.client.HttpStatusCodeException;

import java.util.ArrayList;
import java.util.List;

/**
 * embedding 调用重试包装器。
 *
 * <p>百炼等云端 embedding API 有 TPM/RPM 限流：大批量向量化（如全量重导入上千块文档）
 * 会触发 429 insufficient_quota，服务端瞬时 5xx 也可能偶发。本包装器对所有汇聚到
 * {@link #call(EmbeddingRequest)} 的调用做<b>指数退避重试</b>（默认 2s 起、共 6 次尝试），
 * 避免一次限流导致整批文档入库失败。</p>
 *
 * <p>只对 429（限流/配额）与 5xx（瞬时错误）重试，其余异常原样抛出。
 * 重试参数可通过 {@code rag.embedding.retry.*} 配置。</p>
 *
 * <p>另外承担<b>单请求条数分批</b>职责：Spring AI 默认按 token 数分批（TokenCountBatchingStrategy），
 * 小分块时一批可能塞入远超 10 条文本，而百炼 text-embedding-v3 单次请求最多 10 条，
 * 超限返回 400 InvalidParameter。这里在 call() 入口按 {@code batchSize}（默认 10）强制切分，
 * 每片各自走重试逻辑，再合并结果，从根上保证任何一次 API 请求都不会超条数上限。
 * 条数可通过 {@code rag.embedding.batch-size} 配置。</p>
 */
public class RetryingEmbeddingModel implements EmbeddingModel {

    private static final Logger log = LoggerFactory.getLogger(RetryingEmbeddingModel.class);

    private final EmbeddingModel delegate;
    private final int maxAttempts;
    private final long baseDelayMs;
    private final int batchSize;

    /**
     * @param delegate    底层 embedding 模型（可再包一层 {@link TruncatingEmbeddingModel}）
     * @param maxAttempts 最大尝试次数（含首次），至少 1
     * @param baseDelayMs 首次重试等待毫秒数，之后指数递增（base、2*base、4*base...）
     */
    public RetryingEmbeddingModel(EmbeddingModel delegate, int maxAttempts, long baseDelayMs) {
        this(delegate, maxAttempts, baseDelayMs, 10);
    }

    /**
     * @param delegate    底层 embedding 模型（可再包一层 {@link TruncatingEmbeddingModel}）
     * @param maxAttempts 最大尝试次数（含首次），至少 1
     * @param baseDelayMs 首次重试等待毫秒数，之后指数递增（base、2*base、4*base...）
     * @param batchSize   单次 API 请求最多携带的文本条数（百炼 text-embedding-v3 上限 10）
     */
    public RetryingEmbeddingModel(EmbeddingModel delegate, int maxAttempts, long baseDelayMs, int batchSize) {
        this.delegate = delegate;
        this.maxAttempts = Math.max(1, maxAttempts);
        this.baseDelayMs = Math.max(0, baseDelayMs);
        this.batchSize = Math.max(1, batchSize);
    }

    /**
     * 唯一重写点：EmbeddingModel 的 embed(List)/embed(String) 默认实现都会汇聚到这里，
     * 因此覆盖 call 即可让写入（向量化入库）与查询（query 向量）两条路径都具备重试能力。
     * 同时在此按 batchSize 切分文本条数，避免单次请求超过底层 API 的条数上限。
     */
    @Override
    public EmbeddingResponse call(EmbeddingRequest request) {
        List<String> instructions = request.getInstructions();
        if (instructions.size() <= batchSize) {
            long t0 = System.nanoTime();
            EmbeddingResponse r = execute(() -> delegate.call(request));
            log.debug("[timing] embedding API call: {} text(s) -> {}ms", instructions.size(),
                    (System.nanoTime() - t0) / 1_000_000);
            return r;
        }
        // 分片调用：每片最多 batchSize 条文本，各自独立走重试；结果按下标顺序合并
        List<Embedding> merged = new ArrayList<>(instructions.size());
        EmbeddingResponseMetadata metadata = null;
        int index = 0;
        long t0 = System.nanoTime();
        for (int i = 0; i < instructions.size(); i += batchSize) {
            List<String> chunk = instructions.subList(i, Math.min(i + batchSize, instructions.size()));
            EmbeddingResponse resp = execute(() -> delegate.call(new EmbeddingRequest(chunk, request.getOptions())));
            if (metadata == null) {
                metadata = resp.getMetadata();
            }
            for (Embedding e : resp.getResults()) {
                merged.add(new Embedding(e.getOutput(), index++));
            }
        }
        log.debug("[timing] embedding API call: {} text(s) in {} batch(es) -> {}ms", instructions.size(),
                (instructions.size() + batchSize - 1) / batchSize, (System.nanoTime() - t0) / 1_000_000);
        return new EmbeddingResponse(merged, metadata);
    }

    /** 接口抽象方法：直接走同一套重试逻辑（委托给 delegate 的 embed 路径）。 */
    @Override
    public float[] embed(Document document) {
        long t0 = System.nanoTime();
        float[] v = execute(() -> delegate.embed(document));
        log.debug("[timing] embedding API embed(Document): {}ms", (System.nanoTime() - t0) / 1_000_000);
        return v;
    }

    private <T> T execute(RetrySupplier<T> action) {
        int attempt = 1;
        while (true) {
            try {
                return action.get();
            } catch (RuntimeException e) {
                if (attempt >= maxAttempts || !isRetryable(e)) {
                    throw e;
                }
                long delay = baseDelayMs * (1L << (attempt - 1));
                log.warn("embedding 调用失败(第 {}/{} 次, 原因: {}), {}ms 后重试",
                        attempt, maxAttempts, rootMessage(e), delay);
                sleep(delay);
                attempt++;
            }
        }
    }

    @FunctionalInterface
    private interface RetrySupplier<T> {
        T get();
    }

    /** 只处理 429（限流/配额）与 5xx（服务端瞬时错误），其余原样抛出。 */
    private boolean isRetryable(RuntimeException e) {
        if (e instanceof HttpStatusCodeException hse) {
            int status = hse.getStatusCode().value();
            if (status == 429 || (status >= 500 && status <= 599)) {
                return true;
            }
        }
        String msg = rootMessage(e);
        return msg != null && (msg.contains("429") || msg.contains("insufficient_quota")
                || msg.contains("rate limit") || msg.contains("TooManyRequests") || msg.contains("quota"));
    }

    private static String rootMessage(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        return cur.getMessage() == null ? cur.getClass().getSimpleName() : cur.getMessage();
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("embedding 重试等待被中断", ie);
        }
    }

    @Override
    public int dimensions() {
        return delegate.dimensions();
    }
}
