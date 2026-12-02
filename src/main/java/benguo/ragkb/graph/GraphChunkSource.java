package benguo.ragkb.graph;

import java.util.List;

/**
 * 图谱重建的文本块来源：直接从向量库已存的 chunk 原文抽取，不依赖上传原文件。
 *
 * <p>用于原文件缺失或存放在对象存储的场景；由当前向量库实现类按需提供
 * （目前 MariaDB 实现了，pgvector/sqlite-vec 未实现时该接口取不到 Bean）。</p>
 */
public interface GraphChunkSource {

    /** 按知识库列出可抽取的文本块；kbId 为空表示全部知识库。 */
    List<Chunk> listChunks(Long kbId, int limit);

    /** 一个待抽取的文本块：docId 与向量库 doc_id 一致，保证图谱块可溯源到向量块。 */
    record Chunk(String docId, String text, String source, String storageRef, Long kbId) {
    }
}
