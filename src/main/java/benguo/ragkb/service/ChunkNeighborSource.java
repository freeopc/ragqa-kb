package benguo.ragkb.service;

import org.springframework.ai.document.Document;

import java.util.List;

/**
 * 文本块的相邻上下文来源。按「同一文档内、行号相邻」取命中块的前后块，
 * 用于把切碎的片段补成连续上下文（小块负责命中，大段负责喂给模型）。
 */
public interface ChunkNeighborSource {

    /**
     * 取若干锚点块的相邻块。
     *
     * @param anchors   命中块（按相关性排序）
     * @param radius    邻域半径，1 表示前后各一块
     * @param maxAnchors 最多处理的锚点数量
     * @return 相邻块列表，每条的 metadata 中带 expandFor=锚点文档 id；无相邻块时返回空列表
     */
    List<Document> neighbors(List<Document> anchors, int radius, int maxAnchors);
}
