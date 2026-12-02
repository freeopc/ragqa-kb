package benguo.ragkb.service;

import benguo.ragkb.config.Messages;
import benguo.ragkb.config.RagStorageProperties;
import io.minio.BucketExistsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.GetObjectArgs;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.UUID;

/**
 * 上传原文件的存储服务：按配置在 本地目录 / MinIO 之间切换。
 * LOCAL 默认；切换为 MINIO 需在 rag.storage.minio 配置地址与密钥。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FileStorageService {

    private final RagStorageProperties props;
    /** 面向用户的提示文案（按请求语言本地化） */
    private final Messages messages;

    /** 保存文件，返回可用 {@link #resolve} 取回的存储键。 */
    public String store(String originalFilename, byte[] bytes) {
        if ("MINIO".equalsIgnoreCase(props.getType())) {
            return storeMinio(originalFilename, bytes);
        }
        return storeLocal(originalFilename, bytes);
    }

    /** 按存储键取回文件内容。 */
    public Resource resolve(String key) {
        if ("MINIO".equalsIgnoreCase(props.getType())) {
            return resolveMinio(key);
        }
        return new FileSystemResource(localFile(key));
    }

    /** 从存储键中还原原始文件名（键形如 {@code uuid-原名}）。 */
    public String originalName(String key) {
        int i = key.indexOf('-');
        return i >= 0 ? key.substring(i + 1) : key;
    }

    /** 删除存储键对应的原文件，文件已不存在视为删除成功。 */
    public boolean delete(String key) {
        if (!StringUtils.hasText(key)) {
            return false;
        }
        try {
            if ("MINIO".equalsIgnoreCase(props.getType())) {
                client().removeObject(RemoveObjectArgs.builder()
                        .bucket(bucket())
                        .object(new File(key).getName())
                        .build());
                return true;
            }
            return Files.deleteIfExists(localFile(key).toPath());
        } catch (Exception e) {
            log.warn("删除原文件失败 {}: {}", key, e.getMessage());
            return false;
        }
    }

    // ---------- LOCAL ----------

    private String storeLocal(String name, byte[] bytes) {
        try {
            Path dir = Paths.get(props.getLocal().getBaseDir());
            Files.createDirectories(dir);
            String key = UUID.randomUUID().toString().replace("-", "") + "-" + sanitize(name);
            Files.write(dir.resolve(key), bytes);
            return key;
        } catch (Exception e) {
            throw new IllegalStateException(messages.get("storage.save.local-failed", e.getMessage()), e);
        }
    }

    private File localFile(String key) {
        // 仅允许单层文件名，防止路径穿越
        String name = new File(key).getName();
        File file = new File(props.getLocal().getBaseDir(), name);
        if (file.exists()) {
            return file;
        }
        // 历史目录导入的存储键是按 ISO-8859-1 解码写入数据库的（形如 èµæ²»é...），
        // 而落盘文件名是正确的 UTF-8 中文名。这里做一次还原，避免老文件预览/下载报"原文件不存在"。
        String repaired = repairName(name);
        if (!repaired.equals(name)) {
            File alt = new File(props.getLocal().getBaseDir(), repaired);
            if (alt.exists()) {
                return alt;
            }
        }
        return file;
    }

    /** 把被按 ISO-8859-1 解码的 UTF-8 文件名还原（仅用于兼容历史存储键）。 */
    private String repairName(String name) {
        try {
            return new String(name.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return name;
        }
    }

    // ---------- MINIO ----------

    private MinioClient client() {
        return MinioClient.builder()
                .endpoint(props.getMinio().getEndpoint())
                .credentials(props.getMinio().getAccessKey(), props.getMinio().getSecretKey())
                .build();
    }

    private String bucket() {
        return StringUtils.hasText(props.getMinio().getBucket())
                ? props.getMinio().getBucket() : "rag-uploads";
    }

    private String storeMinio(String name, byte[] bytes) {
        try {
            MinioClient c = client();
            if (!c.bucketExists(BucketExistsArgs.builder().bucket(bucket()).build())) {
                c.makeBucket(MakeBucketArgs.builder().bucket(bucket()).build());
            }
            String key = UUID.randomUUID().toString().replace("-", "") + "-" + sanitize(name);
            c.putObject(PutObjectArgs.builder()
                    .bucket(bucket())
                    .object(key)
                    .stream(new ByteArrayInputStream(bytes), bytes.length, -1)
                    .build());
            return key;
        } catch (Exception e) {
            throw new IllegalStateException(messages.get("storage.save.minio-failed", e.getMessage()), e);
        }
    }

    private Resource resolveMinio(String key) {
        try {
            MinioClient c = client();
            InputStream in = c.getObject(GetObjectArgs.builder().bucket(bucket()).object(new File(key).getName()).build());
            byte[] bytes = in.readAllBytes();
            return new ByteArrayResource(bytes, "application/octet-stream") {
                @Override
                public String getFilename() {
                    return originalName(key);
                }
            };
        } catch (Exception e) {
            throw new IllegalStateException(messages.get("storage.read.minio-failed", e.getMessage()), e);
        }
    }

    private String sanitize(String name) {
        if (name == null) {
            return "file";
        }
        String n = new File(name).getName();
        return n.isBlank() ? "file" : n.replaceAll("[\\s]", "_");
    }
}