package benguo.ragkb.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * sqlite-vec 向量库配置（仅在 rag.vectorstore.type=sqlitevec 时使用）。
 */
@Data
@ConfigurationProperties(prefix = "rag.vectorstore.sqlite-vec")
public class SqliteVecProperties {

    /** SQLite 数据库文件路径（向量表与上传元信息表共用） */
    private String dbPath = "${user.dir}/data/vec.db";

    /** vec0 原生扩展路径；可配绝对路径。缺省时按平台自动推导并从类路径导出
     *  （windows=vec0.dll，linux=vec0.so，mac=vec0.dylib）。 */
    private String dllPath = "${user.dir}/data/native/vec0.dll";

    /** 向量维度，需与 Embedding 模型输出一致（当前 1024） */
    private int dimensions = 1024;

    /** 距离度量：l2 / cosine / ip */
    private String metric = "cosine";

    /** 向量虚表名 */
    private String tableName = "vec_docs";

    /** 展开配置值中的 ${user.dir} 这类系统占位符。 */
    public String expand(String value) {
        if (value == null) {
            return null;
        }
        return value.replace("${user.dir}", System.getProperty("user.dir", "."));
    }
}