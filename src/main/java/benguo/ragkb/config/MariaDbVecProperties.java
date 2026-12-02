package benguo.ragkb.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * MariaDB 13 向量库配置（仅在 rag.vectorstore.type=mariadb 时使用）。
 *
 * <p>MariaDB 13 原生支持 VECTOR(n) 类型与 MHNSW 向量索引（VECTOR KEY），
 * 上限 16383 维，可承载 Qwen3-Embedding-4B 的完整 2560 维输出，无需 MRL 截断。</p>
 */
@Data
@ConfigurationProperties(prefix = "rag.vectorstore.mariadb")
public class MariaDbVecProperties {

    /** 向量维度，需与 Embedding 模型输出一致（当前 2560，Qwen3-Embedding-4B 原始维度） */
    private int dimensions = 2560;

    /** 距离度量：cosine（推荐，与 mhnsw_default_distance 索引构建距离一致） */
    private String metric = "cosine";

    /** 向量表名（含 embedding 列与 MHNSW 索引；doc_id/content/metadata 存 doc_chunks） */
    private String tableName = "vec_docs";

    /** MHNSW 向量索引名 */
    private String indexName = "idx_vec_cosine";

    /**
     * 带元数据过滤时（知识库问答/诊断）的向量候选池规模。
     * MariaDB 13 的 MHNSW 索引不支持过滤下推，带 WHERE 的向量查询仍会遍历全量候选
     * （实测 2.6 万行 ~9.3s）。因此带过滤时取前 N 个最近邻候选，在内存中过滤取 topK。
     * 候选池越大召回越稳但越慢；目标知识库占语料比例过低时需调大。
     */
    private int filterCandidateK = 2000;
}
