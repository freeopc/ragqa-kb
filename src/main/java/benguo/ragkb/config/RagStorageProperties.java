package benguo.ragkb.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 上传原文件的存储配置：可选 LOCAL（本地目录）或 MINIO（对象存储），默认 LOCAL。
 */
@Data
@ConfigurationProperties(prefix = "rag.storage")
public class RagStorageProperties {

    /** 存储类型：LOCAL / MINIO */
    private String type = "LOCAL";

    private Local local = new Local();

    private Minio minio = new Minio();

    @Data
    public static class Local {
        /** 本地存储根目录 */
        private String baseDir = "${user.dir}/data/uploads";
    }

    @Data
    public static class Minio {
        private String endpoint;
        private String accessKey;
        private String secretKey;
        private String bucket = "rag-uploads";
    }
}