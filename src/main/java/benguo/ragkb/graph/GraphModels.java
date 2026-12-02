package benguo.ragkb.graph;

import java.util.List;

/**
 * 图谱领域模型：抽取结果与查询视图，均为不可变记录。
 */
public final class GraphModels {

    private GraphModels() {
    }

    /** 抽取出的实体 */
    public record Entity(String name, String type, String description) {
    }

    /** 抽取出的实体关系（source → target） */
    public record Relation(String source, String target, String type, String description) {
    }

    /** 图谱节点（供前端可视化），mentions 为引用该实体的文本块数 */
    public record GraphNode(String name, String type, String description, String kbId, long mentions) {
    }

    /** 图谱边（供前端可视化），weight 为关系强度（1–10，按共现次数归一） */
    public record GraphEdge(String source, String target, String type, String description, double weight) {
    }

    /** 一张子图：节点 + 边 */
    public record GraphView(List<GraphNode> nodes, List<GraphEdge> edges) {

        public static GraphView empty() {
            return new GraphView(List.of(), List.of());
        }
    }
}
