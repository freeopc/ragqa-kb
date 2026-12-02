package benguo.ragkb.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Neo4j 知识图谱（GraphRAG）配置，对应 application.yml 的 rag.neo4j 前缀。
 *
 * <p>默认关闭：未部署 Neo4j 实例时保持 enabled=false，图谱相关 Bean 不装配，
 * 入库与问答链路均退化为原有的纯向量 RAG，不影响现有功能。</p>
 */
@Data
@ConfigurationProperties(prefix = "rag.neo4j")
public class Neo4jProperties {

    /** 是否启用知识图谱功能 */
    private boolean enabled = false;

    /** Bolt 连接地址 */
    private String uri = "bolt://localhost:7687";

    /** 用户名 */
    private String username = "neo4j";

    /** 密码 */
    private String password = "";

    /** 数据库名；留空表示使用服务端默认库 */
    private String database = "neo4j";

    /** 单个文件最多送 LLM 做实体抽取的文本块数（每块一次调用，控制后台成本） */
    private int extractMaxChunks = 20;

    /** 关系抽取的批窗口大小：每 N 个文本块合并一次关系抽取，使跨块关系也能进入图谱 */
    private int relationBatchSize = 5;

    /** 单次抽取送入 LLM 的字符上限 */
    private int extractCharLimit = 3000;

    /** 实体关系抽取专用模型名；留空沿用主对话模型（spring.ai.model.chat 对应的模型） */
    private String extractModel = "";

    /** 抽取温度：低温让 JSON 结构与实体命名更稳定 */
    private Double extractTemperature = 0.2;

    /** 抽取并发线程数：每块一次 LLM 调用，单线程吞吐有限，重建存量数据时需并发提速 */
    private int extractConcurrency = 4;

    /** 问答时按问题匹配到的实体数上限 */
    private int searchLimit = 20;

    /** 注入问答上下文的图谱三元组上限 */
    private int maxContextTriples = 30;

    /** 注入问答上下文的图谱关联原文片段上限 */
    private int maxContextChunks = 4;
}
