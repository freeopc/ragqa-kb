package benguo.ragkb.config;

import benguo.ragkb.graph.GraphStore;
import lombok.extern.slf4j.Slf4j;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Config;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.URI;
import java.util.concurrent.TimeUnit;

/**
 * Neo4j 连接配置：仅在 rag.neo4j.enabled=true 时创建 Driver 与基础约束/索引。
 *
 * <p>直接使用官方 Driver 而不引入 Spring Data Neo4j：图谱写入走手写 Cypher，
 * 关闭功能时容器里完全没有 Driver Bean，也不会产生自动配置或健康检查。</p>
 */
@Slf4j
@Configuration
@ConditionalOnProperty(prefix = "rag.neo4j", name = "enabled", havingValue = "true")
public class Neo4jConfig {

    @Bean(destroyMethod = "close")
    Driver neo4jDriver(Neo4jProperties props) {
        return GraphDatabase.driver(URI.create(props.getUri()),
                AuthTokens.basic(props.getUsername(), props.getPassword()),
                // 连接超时压短：图谱是增强链路，实例不可用时不能拖慢问答主流程
                Config.builder()
                        .withConnectionTimeout(3, TimeUnit.SECONDS)
                        .withMaxTransactionRetryTime(5, TimeUnit.SECONDS)
                        .build());
    }

    /**
     * 启动时创建唯一约束与查询索引（IF NOT EXISTS，可重复执行）。
     * 连接失败只告警不阻断启动：图谱是增强能力，不应影响问答主链路。
     */
    @Bean
    ApplicationRunner neo4jSchemaInitializer(Driver driver, GraphStore graphStore) {
        return args -> {
            try {
                driver.verifyConnectivity();
                graphStore.ensureSchema();
                log.info("Neo4j 知识图谱已启用: {}", driver.getClass().getSimpleName());
            } catch (Exception e) {
                log.warn("Neo4j 连接/初始化失败，图谱功能暂不可用: {}", e.getMessage());
            }
        };
    }
}
