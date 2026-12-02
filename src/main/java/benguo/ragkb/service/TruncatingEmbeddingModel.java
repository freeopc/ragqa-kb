package benguo.ragkb.service;

import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.BatchingStrategy;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingOptions;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * embedding 维度截断包装器（MRL / Matryoshka）。
 *
 * <p>背景：pgvector 对 {@code vector} 类型建 HNSW/IVFFlat 索引存在 <b>2000 维上限</b>，
 * 而 Qwen3-Embedding-4B 原始输出 2560 维，超出后建索引会失败。Qwen3-Embedding 系列
 * 训练时使用了 MRL，允许直接截取前 N 维并重新做 L2 归一化，检索质量损失很小。</p>
 *
 * <p>因此这里把底层模型（Ollama，2560 维）包一层：所有 embedding 结果统一截断到
 * {@code targetDims} 维并 L2 归一化，<b>写入与查询走同一套变换</b>，保证向量空间一致。</p>
 *
 * <p>注意：截断是有损的，且必须与库中已存向量使用相同维度。切换 {@code targetDims}
 * 后需同步重建向量库（并把存量向量按同样规则截断，见 {@code VectorMigrator}）。</p>
 *
 * <p>实现上只覆盖终结方法 {@link #call(EmbeddingRequest)} 与 {@link #embed(Document)}
 * （EmbeddingModel 的其余默认方法都汇聚到这两个），并重写 {@link #dimensions()}
 * 让下游（如 pgvector 自动配置）拿到截断后的维度。</p>
 */
public class TruncatingEmbeddingModel implements EmbeddingModel {

    private final EmbeddingModel delegate;
    private final int targetDims;

    /**
     * @param delegate   底层 embedding 模型（输出原始维度）
     * @param targetDims 目标维度；<=0 表示不截断
     */
    public TruncatingEmbeddingModel(EmbeddingModel delegate, int targetDims) {
        this.delegate = delegate;
        this.targetDims = targetDims;
    }

    /** 截断目标维度；未启用截断时为 0。 */
    public int targetDims() {
        return targetDims;
    }

    public EmbeddingModel delegate() {
        return delegate;
    }

    @Override
    public EmbeddingResponse call(EmbeddingRequest request) {
        EmbeddingResponse response = delegate.call(request);
        List<Embedding> truncated = new ArrayList<>(response.getResults().size());
        for (Embedding e : response.getResults()) {
            truncated.add(new Embedding(truncate(e.getOutput()), e.getIndex()));
        }
        return new EmbeddingResponse(truncated, response.getMetadata());
    }

    @Override
    public float[] embed(Document document) {
        return truncate(delegate.embed(document));
    }

    @Override
    public List<float[]> embed(List<Document> documents, EmbeddingOptions options, BatchingStrategy batchingStrategy) {
        List<float[]> vectors = delegate.embed(documents, options, batchingStrategy);
        List<float[]> out = new ArrayList<>(vectors.size());
        for (float[] v : vectors) {
            out.add(truncate(v));
        }
        return out;
    }

    @Override
    public int dimensions() {
        // 直接用配置值作为维度，避免启动期为了探测维度而向 Ollama 发一次无谓请求；
        // 该值必须与 spring.ai.vectorstore.pgvector.dimensions 以及 sqlite-vec 的 dimensions 保持一致。
        return targetDims > 0 ? targetDims : delegate.dimensions();
    }

    /** 截断前 targetDims 维并 L2 归一化（MRL 标准做法）。 */
    private float[] truncate(float[] v) {
        if (v == null) {
            return null;
        }
        float[] out = (targetDims > 0 && targetDims < v.length) ? Arrays.copyOf(v, targetDims) : v;
        double sum = 0;
        for (float f : out) {
            sum += (double) f * f;
        }
        double norm = Math.sqrt(sum);
        if (norm > 0) {
            for (int i = 0; i < out.length; i++) {
                out[i] = (float) (out[i] / norm);
            }
        }
        return out;
    }
}