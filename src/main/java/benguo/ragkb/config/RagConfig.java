package benguo.ragkb.config;

import benguo.ragkb.graph.GraphDocumentPostProcessor;
import benguo.ragkb.service.ChunkExpansionPostProcessor;
import benguo.ragkb.service.ChunkNeighborSource;
import benguo.ragkb.service.HybridDocumentRetriever;
import benguo.ragkb.service.JpaChatMemoryRepository;
import benguo.ragkb.service.KeywordSearcher;
import benguo.ragkb.service.KnowledgeContextAugmenter;
import benguo.ragkb.service.MariaDbVectorStore;
import benguo.ragkb.service.QueryUnderstandingService;
import benguo.ragkb.service.RagService;
import benguo.ragkb.service.RerankerDocumentPostProcessor;
import benguo.ragkb.service.RetrievalCapture;
import benguo.ragkb.service.RetryingEmbeddingModel;
import benguo.ragkb.service.SqliteVectorStore;
import benguo.ragkb.service.TruncatingEmbeddingModel;
import benguo.ragkb.service.WindowedChatMemory;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import org.springframework.ai.rag.postretrieval.document.DocumentPostProcessor;
import org.springframework.ai.rag.retrieval.search.DocumentRetriever;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.List;

/**
 * RAG ChatClient 配置：将向量库作为知识库检索源，并接入重排器。
 * 向量库可按 rag.vectorstore.type 切换：sqlitevec（本地）或 pgvector（回退）。
 */
@Slf4j
@Configuration
@EnableConfigurationProperties({RerankerProperties.class, RagStorageProperties.class,
        SqliteVecProperties.class, MariaDbVecProperties.class, Neo4jProperties.class,
        HybridRetrievalProperties.class})
public class RagConfig {

    /**
     * sqlite-vec 向量库 Bean：仅当 rag.vectorstore.type=sqlitevec 时装配。
     * 回退（pgvector）时该 Bean 不生成，由 spring-ai pgvector 自动配置提供 VectorStore。
     */
    @Bean
    @ConditionalOnProperty(name = "rag.vectorstore.type", havingValue = "sqlitevec")
    VectorStore sqliteVectorStore(EmbeddingModel embeddingModel, SqliteVecProperties props) {
        return new SqliteVectorStore(embeddingModel, props);
    }

    /**
     * MariaDB 13 向量库 Bean：仅当 rag.vectorstore.type=mariadb 时装配。
     * 复用共享 DataSource（同库存文本/元数据与向量），建索引时自动设置 cosine 距离。
     */
    @Bean
    @ConditionalOnProperty(name = "rag.vectorstore.type", havingValue = "mariadb")
    MariaDbVectorStore mariadbVectorStore(EmbeddingModel embeddingModel, DataSource dataSource,
                                          MariaDbVecProperties props) {
        return new MariaDbVectorStore(embeddingModel, dataSource, props);
    }

    /**
     * 统一给容器里的 EmbeddingModel 套一层 MRL 截断（Qwen3-Embedding-4B 的 2560 维
     * 超过 pgvector 建索引的 2000 维上限）。用 BeanPostProcessor 而不是重新声明 @Bean：
     * 既不动 spring-ai 自动配置的 bean 定义，也让 pgvector 自动配置与 sqlite-vec 都拿到
     * 同一个截断后的模型，保证「写入」与「查询」用的是同一套向量变换。
     *
     * <p>声明为 static：BeanPostProcessor 属于基础设施 bean，需尽早实例化。</p>
     */
    @Bean
    static BeanPostProcessor embeddingTruncatePostProcessor(
            @Value("${rag.embedding.truncate-dims:1024}") int truncateDims,
            @Value("${rag.embedding.retry.max-attempts:6}") int maxAttempts,
            @Value("${rag.embedding.retry.base-delay-ms:2000}") long baseDelayMs,
            @Value("${rag.embedding.batch-size:10}") int batchSize) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (truncateDims > 0 && bean instanceof EmbeddingModel model
                        && !(model instanceof TruncatingEmbeddingModel)) {
                    // 截断（MRL）在最内层，重试在外层：重试到的是已截断的结果，
                    // 写入与查询仍共用同一套向量变换；429/5xx 时按指数退避自动重试，
                    // 并保证单次请求文本条数不超过 batchSize（百炼 text-embedding-v3 上限 10）。
                    TruncatingEmbeddingModel truncated = new TruncatingEmbeddingModel(model, truncateDims);
                    return new RetryingEmbeddingModel(truncated, maxAttempts, baseDelayMs, batchSize);
                }
                return bean;
            }
        };
    }

    /**
     * 查询理解服务：多轮对话时把「历史 + 当前问题」改写成自包含的检索查询，
     * 同时判断本轮是否需要知识库检索（寒暄/闲聊/纯追问走纯对话链路）。
     * 使用不含 advisor 的干净 ChatClient，避免改写请求再次触发检索或记忆造成递归。
     */
    @Bean
    QueryUnderstandingService queryUnderstandingService(ChatClient.Builder builder, ChatMemory chatMemory) {
        return new QueryUnderstandingService(builder, chatMemory);
    }

    @Bean
    RetrievalAugmentationAdvisor retrievalAugmentationAdvisor(VectorStore vectorStore,
                                                              RerankerDocumentPostProcessor rerankerPostProcessor,
                                                              GraphDocumentPostProcessor graphPostProcessor,
                                                              HybridRetrievalProperties hybrid,
                                                              ObjectProvider<KeywordSearcher> keywordSearcherProvider,
                                                              ObjectProvider<ChunkNeighborSource> neighborSourceProvider) {
        // 检索后处理顺序：重排（决定最终名次）→ 相邻块扩展（补连续上下文）→ 图谱注入（不参与打分）
        List<DocumentPostProcessor> postProcessors = new ArrayList<>();
        postProcessors.add(rerankerPostProcessor);
        ChunkNeighborSource neighborSource = neighborSourceProvider.getIfAvailable();
        if (neighborSource != null && hybrid.isExpandEnabled()) {
            postProcessors.add(new ChunkExpansionPostProcessor(neighborSource,
                    hybrid.getExpandRadius(), hybrid.getExpandMaxDocs()));
        }
        postProcessors.add(graphPostProcessor);
        // 最后一个：把最终交给模型的文档写进本次请求的捕获器，供前端展示「回答来源」。
        // 放在重排/扩块/图谱之后，保证记录的就是模型实际读到的内容。
        postProcessors.add((query, documents) -> {
            Object capture = query.context().get(RagService.CAPTURE_KEY);
            if (capture instanceof RetrievalCapture c) {
                c.set(documents);
            }
            return documents;
        });

        // 混合检索器：关键词召回能力由向量库实现（当前仅 MariaDB 有全文索引），
        // 其他后端注入不到时自动退化为纯向量召回，链路与改造前一致。
        DocumentRetriever retriever = new HybridDocumentRetriever(
                vectorStore, keywordSearcherProvider.getIfAvailable(), hybrid);

        return RetrievalAugmentationAdvisor.builder()
                .documentRetriever(retriever)
                .documentPostProcessors(postProcessors.toArray(new DocumentPostProcessor[0]))
                .queryAugmenter(new KnowledgeContextAugmenter())
                .build();
    }

    /**
     * 会话记忆：按 conversationId 保存同一次对话的历史消息。JPA/SQLite 持久化，
     * 后端重启后上下文仍在。采用「窗口读、全量写」：模型只看到最近 20 条（约 10 轮），
     * 前端历史会话仍能完整回看。历史过长会稀释当前问题、增加无关干扰（WeKnora 默认仅 5 轮）。
     */
    @Bean
    ChatMemory chatMemory(JpaChatMemoryRepository repo,
                          @Value("${rag.chat.max-history-messages:20}") int maxMessages) {
        return new WindowedChatMemory(repo, Math.max(maxMessages, 4));
    }

    @Bean
    MessageChatMemoryAdvisor messageChatMemoryAdvisor(ChatMemory chatMemory) {
        // 会话 ID 从请求 context 的 chat_memory_conversation_id 参数读取（RagService 下发）。
        return MessageChatMemoryAdvisor.builder(chatMemory)
                .conversationId("default")
                .build();
    }

    /**
     * 会话标题后台生成线程池：create 接口立即返回，LLM 命名在后台执行，
     * 完成后由前端轮询列表感知更新，不阻塞首问的问答流程。
     */
    @Bean
    java.util.concurrent.Executor titleExecutor() {
        var ex = new org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor();
        ex.setCorePoolSize(1);
        ex.setMaxPoolSize(2);
        ex.setQueueCapacity(50);
        ex.setThreadNamePrefix("title-gen-");
        ex.initialize();
        return ex;
    }

    /** 知识库问答 ChatClient：对话记忆 + RAG 检索增强。 */
    @Bean
    ChatClient chatClient(ChatClient.Builder builder, RetrievalAugmentationAdvisor advisor,
                          MessageChatMemoryAdvisor memoryAdvisor) {
        return builder
                .defaultAdvisors(memoryAdvisor, advisor)
                .build();
    }

    /**
     * 纯对话 ChatClient：只带对话记忆、不跑 RAG 检索。
     * 用于查询理解判定为寒暄、闲聊或「仅凭历史即可回答」的追问，
     * 避免无关检索结果污染上下文，也避免模型被迫回答「知识库中没有相关内容」。
     */
    @Bean
    ChatClient chatOnlyChatClient(ChatClient.Builder builder, MessageChatMemoryAdvisor memoryAdvisor) {
        return builder.defaultAdvisors(memoryAdvisor).build();
    }

    /**
     * 会话标题生成专用 ChatClient：纯 LLM（无 RAG 检索、无对话记忆 advisor）。
     * 命名只需根据用户问题提炼标题，带上 RAG 反而有害：检索不到相关内容时模型会回答
     * 「不知道」/「无法回答」，标题就被写成了这类回复。
     */
    @Bean
    ChatClient titleChatClient(ChatClient.Builder builder) {
        return builder.build();
    }

    /**
     * ROMeo 日志诊断专用：完全干净的 ChatClient（无 RAG 检索、无对话记忆），
     * 用于日志"抽取问题条目"与"结构化诊断"两步纯 LLM 调用。builder 由容器按注入点
     * 提供独立实例，不会带上 {@link #chatClient}/{@link #titleChatClient} 设置的默认 advisor。
     */
    @Bean
    ChatClient plainChatClient(ChatClient.Builder builder) {
        return builder.build();
    }
}