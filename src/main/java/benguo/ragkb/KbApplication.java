package benguo.ragkb;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.neo4j.Neo4jAutoConfiguration;

/**
 * 知识库与问答服务应用入口。
 */
// 排除 Neo4j 自动配置：只要驱动在 classpath 上，Boot 就会无条件创建 Driver Bean。
// 图谱由 rag.neo4j.enabled 开关控制，Driver 由 Neo4jConfig 按需创建，避免未启用时误连实例。
@SpringBootApplication(exclude = Neo4jAutoConfiguration.class)
public class KbApplication {

    public static void main(String[] args) {
        // PDFBox 解析 PDF 时会把字体缓存写到用户主目录(user.home)，服务可能无写权限而抛
        // FileNotFoundException。pdfbox.fontcache 必须指向一个已存在且可写的目录，
        // 否则会回退到 user.home。这里指向系统临时目录，避免上传 PDF 时因缓存失败。
        System.setProperty("pdfbox.fontcache", System.getProperty("java.io.tmpdir"));

        SpringApplication.run(KbApplication.class, args);
    }
}