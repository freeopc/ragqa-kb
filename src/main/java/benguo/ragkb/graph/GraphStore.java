package benguo.ragkb.graph;

import benguo.ragkb.config.Neo4jProperties;
import lombok.extern.slf4j.Slf4j;
import org.neo4j.driver.Driver;
import org.neo4j.driver.Record;
import org.neo4j.driver.Session;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.Values;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Neo4j 图谱存储与检索。
 *
 * <p>数据模型：</p>
 * <pre>
 * (:GraphDoc {id, source, storageRef, kbId, text})   // 与向量库同源的文本块
 * (:Entity   {key, name, type, description, kbId})    // key = kbId|type|name，按知识库隔离
 * (GraphDoc)-[:MENTIONS]-&gt;(Entity)
 * (Entity)-[:RELATED {type, description}]-&gt;(Entity)
 * </pre>
 *
 * <p>知识库隔离：kbId 以字符串保存，未指定知识库的存量数据记为 "0"（全局可见）。
 * Driver 由 {@link benguo.ragkb.config.Neo4jConfig} 条件装配；未启用时 driver 为空，
 * 本类所有方法安全退化为空结果。</p>
 */
@Slf4j
@Service
public class GraphStore {

    /** 请求上下文键：本次问答的知识库 ID（空串表示跨全部知识库） */
    public static final String CTX_KB_ID = "rag_graph_kb_id";

    /** 未指定知识库时的全局标识 */
    private static final String GLOBAL_KB = "0";

    private static final List<String> SCHEMA_STATEMENTS = List.of(
            "CREATE CONSTRAINT entity_key_unique IF NOT EXISTS FOR (e:Entity) REQUIRE e.key IS UNIQUE",
            "CREATE INDEX entity_name_idx IF NOT EXISTS FOR (e:Entity) ON (e.name)",
            "CREATE INDEX entity_kb_idx IF NOT EXISTS FOR (e:Entity) ON (e.kbId)",
            "CREATE CONSTRAINT graphdoc_id_unique IF NOT EXISTS FOR (d:GraphDoc) REQUIRE d.id IS UNIQUE"
    );

    private static final String WRITE_CHUNK = """
            MERGE (d:GraphDoc {id: $docId})
            SET d.source = $source, d.storageRef = $storageRef, d.kbId = $kbId,
                d.index = $chunkIndex, d.text = $text
            WITH d
            UNWIND $entities AS ent
            MERGE (e:Entity {key: $kbId + '|' + ent.type + '|' + ent.name})
            ON CREATE SET e.name = ent.name, e.type = ent.type, e.description = ent.description, e.kbId = $kbId
            ON MATCH SET e.description = CASE WHEN size(coalesce(e.description, '')) < size(ent.description)
                                             THEN ent.description ELSE e.description END
            MERGE (d)-[:MENTIONS]->(e)
            """;

    /**
     * 关系写入：同一三元组被重复抽取时累加 support（文本块共现次数），
     * 用于前端把关系强度映射为线宽与标签可见性（对齐 WeKnora 的权重思路）。
     */
    private static final String WRITE_RELATIONS = """
            UNWIND $relations AS rel
            MATCH (s:Entity {key: $kbId + '|' + rel.sourceType + '|' + rel.source})
            MATCH (t:Entity {key: $kbId + '|' + rel.targetType + '|' + rel.target})
            MERGE (s)-[r:RELATED {type: rel.type}]->(t)
            ON CREATE SET r.support = 1
            ON MATCH SET r.support = coalesce(r.support, 0) + 1
            SET r.description = rel.description, r.source = $source
            """;

    private static final String MATCH_ENTITIES = """
            MATCH (e:Entity)
            WHERE (e.kbId IN $kbIds OR e.kbId = '0')
              AND (e.name = $kw OR e.name CONTAINS $kw
                   OR (size(e.name) >= 4 AND $kw CONTAINS e.name))
            RETURN e.name AS name, coalesce(e.type, '概念') AS type,
                   coalesce(e.description, '') AS description, e.kbId AS kbId
            ORDER BY size(e.name)
            LIMIT $limit
            """;

    /** 实体名匹配优先：命中名称的实体才是用户想看的中心，避免描述里顺带提到的实体被一起捞出来。 */
    private static final String SEARCH_NODES_BY_NAME = """
            MATCH (e:Entity)
            WHERE (e.kbId IN $kbIds OR e.kbId = '0')
              AND (e.name = $kw OR e.name CONTAINS $kw
                   OR (size(e.name) >= 4 AND $kw CONTAINS e.name))
            RETURN DISTINCT e.name AS name, coalesce(e.type, '概念') AS type,
                   coalesce(e.description, '') AS description, e.kbId AS kbId,
                   size([(d:GraphDoc)-[:MENTIONS]->(e)
                         WHERE (d.kbId IN $kbIds OR d.kbId = '0') | d]) AS mentions
            ORDER BY CASE WHEN e.name = $kw THEN 0 ELSE 1 END, size(e.name)
            LIMIT $limit
            """;

    /** 名称无命中时才回退到描述匹配，否则子图会被"描述里提到该词"的实体撑爆。 */
    private static final String SEARCH_NODES_BY_DESC = """
            MATCH (e:Entity)
            WHERE (e.kbId IN $kbIds OR e.kbId = '0')
              AND coalesce(e.description, '') CONTAINS $kw
            RETURN DISTINCT e.name AS name, coalesce(e.type, '概念') AS type,
                   coalesce(e.description, '') AS description, e.kbId AS kbId,
                   size([(d:GraphDoc)-[:MENTIONS]->(e)
                         WHERE (d.kbId IN $kbIds OR d.kbId = '0') | d]) AS mentions
            ORDER BY size(e.name)
            LIMIT $limit
            """;

    /**
     * 一跳邻接边：support 为关系被重复抽取的次数（新写入时累加），
     * 存量数据没有该属性时用"两端共同被引用的文本块数"兜底，
     * 两者取大再换算为 1–10 的 weight，使老图也能体现关系强弱。
     */
    private static final String SEARCH_EDGES = """
            MATCH (a:Entity)-[r:RELATED]->(b:Entity)
            WHERE (a.name IN $names OR b.name IN $names)
              AND (a.kbId IN $kbIds OR a.kbId = '0')
              AND (b.kbId IN $kbIds OR b.kbId = '0')
            WITH a.name AS source, b.name AS target, coalesce(r.type, '关联') AS type,
                 r AS rel, coalesce(r.support, 1) AS support,
                 size([(d:GraphDoc)-[:MENTIONS]->(a)
                       WHERE (d)-[:MENTIONS]->(b)
                         AND (d.kbId IN $kbIds OR d.kbId = '0') | d]) AS cooccur
            WITH source, target, type, collect(rel)[0] AS rel,
                 max(support) AS support, max(cooccur) AS cooccur
            RETURN source, target, type, coalesce(rel.description, '') AS description,
                   CASE WHEN support >= cooccur THEN support ELSE cooccur END AS support
            LIMIT $limit
            """;

    private static final String CONTEXT_TRIPLES = """
            MATCH (e:Entity)-[r:RELATED]-(n:Entity)
            WHERE e.name IN $names
              AND (e.kbId IN $kbIds OR e.kbId = '0')
              AND (n.kbId IN $kbIds OR n.kbId = '0')
            RETURN e.name AS from, coalesce(e.type, '概念') AS fromType,
                   n.name AS to, coalesce(n.type, '概念') AS toType,
                   coalesce(r.type, '关联') AS type, coalesce(r.description, '') AS description
            LIMIT $limit
            """;

    private static final String CONTEXT_CHUNKS = """
            MATCH (d:GraphDoc)-[:MENTIONS]->(e:Entity)
            WHERE e.name IN $names AND (d.kbId IN $kbIds OR d.kbId = '0')
            RETURN DISTINCT d.text AS text, coalesce(d.source, '') AS source
            LIMIT $limit
            """;

    private final Optional<Driver> driver;
    private final Neo4jProperties props;

    public GraphStore(Optional<Driver> driver, Neo4jProperties props) {
        this.driver = driver;
        this.props = props;
    }

    /** 图谱功能是否可用（已启用且已装配 Driver）。 */
    public boolean enabled() {
        return props.isEnabled() && driver.isPresent();
    }

    /** 启动时创建约束与索引，可重复执行。 */
    public void ensureSchema() {
        if (!enabled()) {
            return;
        }
        try (Session session = open()) {
            for (String cypher : SCHEMA_STATEMENTS) {
                try {
                    session.run(cypher).consume();
                } catch (Exception e) {
                    log.debug("创建图谱约束/索引失败（可能已存在）: {}", e.getMessage());
                }
            }
        }
    }

    /** 图谱规模统计（供状态接口展示）。 */
    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", enabled());
        m.put("uri", props.getUri());
        m.put("database", props.getDatabase());
        if (!enabled()) {
            m.put("entities", 0);
            m.put("relations", 0);
            m.put("documents", 0);
            return m;
        }
        try (Session session = open()) {
            m.put("entities", count(session, "MATCH (e:Entity) RETURN count(e) AS c"));
            m.put("relations", count(session, "MATCH ()-[r:RELATED]->() RETURN count(r) AS c"));
            m.put("documents", count(session, "MATCH (d:GraphDoc) RETURN count(d) AS c"));
        } catch (Exception e) {
            log.warn("读取图谱统计失败: {}", e.getMessage());
            m.put("error", e.getMessage());
        }
        return m;
    }

    /**
     * 写入一个文本块及其实体：块节点、实体节点与 MENTIONS 关系。
     * 实体间关系由 {@link #writeRelations} 在批量窗口抽取后单独写入，
     * 这样关系可以跨越相邻文本块，而不再局限于单块内部。
     *
     * @param docId      文本块 ID（与向量库 Document#getId 一致，便于溯源）
     * @param chunkIndex 块在文件内的序号
     */
    public void writeChunk(String docId, String text, String source, String storageRef,
                           Long kbId, int chunkIndex, List<GraphModels.Entity> entityList) {
        if (!enabled() || entityList == null || entityList.isEmpty()) {
            return;
        }
        String kb = kbId == null ? GLOBAL_KB : String.valueOf(kbId);
        List<Map<String, Object>> entities = new ArrayList<>();
        for (GraphModels.Entity e : entityList) {
            entities.add(Map.of(
                    "name", e.name(),
                    "type", e.type(),
                    "description", e.description() == null ? "" : e.description()));
        }
        try (Session session = open()) {
            session.executeWrite(tx -> {
                tx.run(WRITE_CHUNK, Values.parameters(
                        "docId", docId,
                        "text", text,
                        "source", source == null ? "" : source,
                        "storageRef", storageRef == null ? "" : storageRef,
                        "kbId", kb,
                        "chunkIndex", chunkIndex,
                        "entities", entities)).consume();
                return null;
            });
        } catch (Exception e) {
            log.warn("写入图谱失败 doc={}: {}", docId, e.getMessage());
        }
    }

    /**
     * 写入一批实体关系（支持跨文本块）：端点必须已出现在 typeByName 中，
     * 用名称+类型拼出实体 key，避免 MATCH 不到节点或挂错类型。
     *
     * @param typeByName 本批实体清单（名称 → 类型）
     */
    public void writeRelations(Long kbId, Map<String, String> typeByName,
                               List<GraphModels.Relation> relations, String source) {
        if (!enabled() || typeByName == null || relations == null || relations.isEmpty()) {
            return;
        }
        String kb = kbId == null ? GLOBAL_KB : String.valueOf(kbId);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (GraphModels.Relation r : relations) {
            String sourceType = typeByName.get(r.source());
            String targetType = typeByName.get(r.target());
            if (sourceType == null || targetType == null) {
                continue;
            }
            rows.add(Map.of(
                    "source", r.source(), "sourceType", sourceType,
                    "target", r.target(), "targetType", targetType,
                    "type", r.type(),
                    "description", r.description() == null ? "" : r.description()));
        }
        if (rows.isEmpty()) {
            return;
        }
        try (Session session = open()) {
            session.executeWrite(tx -> {
                tx.run(WRITE_RELATIONS, Values.parameters(
                        "relations", rows,
                        "kbId", kb,
                        "source", source == null ? "" : source)).consume();
                return null;
            });
        } catch (Exception e) {
            log.warn("写入图谱关系失败 kb={}: {}", kb, e.getMessage());
        }
    }

    /**
     * 按关键词检索子图：先匹配实体，再返回这些实体的一跳邻接边与新增节点。
     *
     * @param kbIds 允许的知识库 ID 集合（"0" 全局数据始终可见）
     */
    public GraphModels.GraphView search(String keyword, List<String> kbIds, int limit) {
        if (!enabled() || !StringUtils.hasText(keyword) || kbIds == null || kbIds.isEmpty()) {
            return GraphModels.GraphView.empty();
        }
        try (Session session = open()) {
            List<GraphModels.GraphNode> nodes = session.executeRead(tx -> {
                var result = tx.run(SEARCH_NODES_BY_NAME, Values.parameters(
                        "kw", keyword.trim(), "kbIds", kbIds, "limit", limit));
                List<GraphModels.GraphNode> list = new ArrayList<>();
                while (result.hasNext()) {
                    Record r = result.next();
                    list.add(new GraphModels.GraphNode(
                            str(r, "name"), str(r, "type"), str(r, "description"), str(r, "kbId"),
                            num(r, "mentions")));
                }
                return list;
            });
            if (nodes.isEmpty()) {
                // 名称没有命中时才回退到描述匹配
                nodes = session.executeRead(tx -> {
                    var result = tx.run(SEARCH_NODES_BY_DESC, Values.parameters(
                            "kw", keyword.trim(), "kbIds", kbIds, "limit", limit));
                    List<GraphModels.GraphNode> list = new ArrayList<>();
                    while (result.hasNext()) {
                        Record r = result.next();
                        list.add(new GraphModels.GraphNode(
                                str(r, "name"), str(r, "type"), str(r, "description"), str(r, "kbId"),
                                num(r, "mentions")));
                    }
                    return list;
                });
            }
            if (nodes.isEmpty()) {
                return GraphModels.GraphView.empty();
            }
            List<String> names = nodes.stream().map(GraphModels.GraphNode::name).distinct().toList();
            List<GraphModels.GraphEdge> edges = session.executeRead(tx -> {
                var result = tx.run(SEARCH_EDGES, Values.parameters(
                        "names", names, "kbIds", kbIds, "limit", limit * 4));
                List<GraphModels.GraphEdge> list = new ArrayList<>();
                while (result.hasNext()) {
                    Record r = result.next();
                    list.add(new GraphModels.GraphEdge(
                            str(r, "source"), str(r, "target"), str(r, "type"), str(r, "description"),
                            relationWeight(num(r, "support"))));
                }
                return list;
            });
            return new GraphModels.GraphView(mergeEndpoints(nodes, edges), edges);
        } catch (Exception e) {
            log.warn("图谱检索失败: {}", e.getMessage());
            return GraphModels.GraphView.empty();
        }
    }

    /**
     * 构造问答用的图谱上下文文本：命中实体的一跳关系 + 关联原文片段。
     *
     * @return 无可匹配实体时返回 null（调用方保持原有向量上下文不变）
     */
    public String buildContext(String question, List<String> kbIds) {
        if (!enabled() || !StringUtils.hasText(question) || kbIds == null || kbIds.isEmpty()) {
            return null;
        }
        try (Session session = open()) {
            List<String> names = session.executeRead(tx -> {
                var result = tx.run(MATCH_ENTITIES, Values.parameters(
                        "kw", question.trim(), "kbIds", kbIds, "limit", props.getSearchLimit()));
                List<String> list = new ArrayList<>();
                while (result.hasNext()) {
                    list.add(str(result.next(), "name"));
                }
                return list;
            });
            if (names.isEmpty()) {
                return null;
            }
            List<String> triples = session.executeRead(tx -> {
                var result = tx.run(CONTEXT_TRIPLES, Values.parameters(
                        "names", names, "kbIds", kbIds, "limit", props.getMaxContextTriples()));
                List<String> list = new ArrayList<>();
                Set<String> seen = new HashSet<>();
                while (result.hasNext()) {
                    Record r = result.next();
                    String line = "· " + str(r, "from") + "（" + str(r, "fromType") + "） —["
                            + str(r, "type") + "]→ " + str(r, "to") + "（" + str(r, "toType") + "）"
                            + (StringUtils.hasText(str(r, "description")) ? "：" + str(r, "description") : "");
                    if (seen.add(line)) {
                        list.add(line);
                    }
                }
                return list;
            });
            List<String> chunks = session.executeRead(tx -> {
                var result = tx.run(CONTEXT_CHUNKS, Values.parameters(
                        "names", names, "kbIds", kbIds, "limit", props.getMaxContextChunks()));
                List<String> list = new ArrayList<>();
                while (result.hasNext()) {
                    Record r = result.next();
                    String text = str(r, "text");
                    if (StringUtils.hasText(text)) {
                        String src = str(r, "source");
                        list.add("（来源：" + (StringUtils.hasText(src) ? src : "知识图谱") + "）\n"
                                + (text.length() > 500 ? text.substring(0, 500) + "…" : text));
                    }
                }
                return list;
            });
            if (triples.isEmpty() && chunks.isEmpty()) {
                return null;
            }
            StringBuilder sb = new StringBuilder("以下是与本问题相关的知识图谱信息：\n");
            if (!triples.isEmpty()) {
                sb.append("【实体关系】\n").append(String.join("\n", triples)).append('\n');
            }
            if (!chunks.isEmpty()) {
                sb.append("【图谱关联原文片段】\n").append(String.join("\n", chunks));
            }
            return sb.toString();
        } catch (Exception e) {
            log.warn("构造图谱上下文失败: {}", e.getMessage());
            return null;
        }
    }

    /** 已写入图谱的原文件引用集合（重建时用于跳过已建图的文件，支持分批续建）。 */
    public Set<String> indexedStorageRefs(Long kbId) {
        if (!enabled()) {
            return Set.of();
        }
        try (Session session = open()) {
            return session.executeRead(tx -> {
                var result = kbId == null
                        ? tx.run("MATCH (d:GraphDoc) RETURN DISTINCT d.storageRef AS r")
                        : tx.run("MATCH (d:GraphDoc) WHERE d.kbId = $kb RETURN DISTINCT d.storageRef AS r",
                        Values.parameters("kb", String.valueOf(kbId)));
                Set<String> refs = new HashSet<>();
                while (result.hasNext()) {
                    String ref = str(result.next(), "r");
                    if (StringUtils.hasText(ref)) {
                        refs.add(ref);
                    }
                }
                return refs;
            });
        } catch (Exception e) {
            log.warn("读取已建图文件失败: {}", e.getMessage());
            return Set.of();
        }
    }

    /** 给定文本块 ID 中已写入图谱的那部分（重建时按块跳过，支持分批续建）。 */
    public Set<String> existingDocIds(List<String> docIds) {
        Set<String> found = new HashSet<>();
        if (!enabled() || docIds == null || docIds.isEmpty()) {
            return found;
        }
        List<String> ids = new ArrayList<>(docIds);
        try (Session session = open()) {
            for (int i = 0; i < ids.size(); i += 1000) {
                List<String> batch = ids.subList(i, Math.min(i + 1000, ids.size()));
                session.executeRead(tx -> {
                    var result = tx.run("MATCH (d:GraphDoc) WHERE d.id IN $ids RETURN d.id AS id",
                            Values.parameters("ids", batch));
                    while (result.hasNext()) {
                        String id = str(result.next(), "id");
                        if (StringUtils.hasText(id)) {
                            found.add(id);
                        }
                    }
                    return null;
                });
            }
        } catch (Exception e) {
            log.warn("读取已建图文本块失败: {}", e.getMessage());
        }
        return found;
    }

    /** 清空指定知识库的图谱数据（块节点直删，随后清理失去引用的实体）。 */
    public Map<String, Object> clear(Long kbId) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (!enabled()) {
            result.put("status", "disabled");
            return result;
        }
        String kb = String.valueOf(kbId);
        long docs;
        long entities;
        try (Session session = open()) {
            docs = session.executeWrite(tx -> tx.run(
                    "MATCH (d:GraphDoc) WHERE d.kbId = $kbId DETACH DELETE d",
                    Values.parameters("kbId", kb)).consume().counters().nodesDeleted());
            entities = session.executeWrite(tx -> tx.run(
                    "MATCH (e:Entity) WHERE e.kbId = $kbId AND NOT (e)<-[:MENTIONS]-(:GraphDoc) DETACH DELETE e",
                    Values.parameters("kbId", kb)).consume().counters().nodesDeleted());
        } catch (Exception e) {
            result.put("status", "error");
            result.put("error", e.getMessage());
            return result;
        }
        result.put("status", "cleared");
        result.put("kbId", kbId);
        result.put("documents", docs);
        result.put("entities", entities);
        return result;
    }

    /** 删除指定文件（按存储键）的图谱块节点，并清理失去引用的实体。 */
    public Map<String, Object> clearStorageRef(Long kbId, String storageRef) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (!enabled()) {
            result.put("status", "disabled");
            return result;
        }
        if (!StringUtils.hasText(storageRef)) {
            // 无存储键，无法定位该文件的图谱块
            result.put("status", "skipped");
            return result;
        }
        // 与写入时保持一致：无归属库的块落在 GLOBAL_KB 下
        String kb = kbId == null ? GLOBAL_KB : String.valueOf(kbId);
        long docs;
        long entities;
        try (Session session = open()) {
            docs = session.executeWrite(tx -> tx.run(
                    "MATCH (d:GraphDoc) WHERE d.kbId = $kbId AND d.storageRef = $ref DETACH DELETE d",
                    Values.parameters("kbId", kb, "ref", storageRef)).consume().counters().nodesDeleted());
            entities = session.executeWrite(tx -> tx.run(
                    "MATCH (e:Entity) WHERE e.kbId = $kbId AND NOT (e)<-[:MENTIONS]-(:GraphDoc) DETACH DELETE e",
                    Values.parameters("kbId", kb)).consume().counters().nodesDeleted());
        } catch (Exception e) {
            result.put("status", "error");
            result.put("error", e.getMessage());
            return result;
        }
        result.put("status", "cleared");
        result.put("documents", docs);
        result.put("entities", entities);
        return result;
    }

    /**
     * 把指定知识库中 storageRef 为空、正文与给定文本完全一致的旧图谱块，
     * 关联到补建后的存储键（历史粘贴文本回填后的补链），使其可随记录删除而清理。
     *
     * @return 被补链的块数
     */
    public int relinkEmptyRef(Long kbId, String text, String storageRef, String source) {
        if (!enabled() || !StringUtils.hasText(text) || !StringUtils.hasText(storageRef)) {
            return 0;
        }
        String kb = kbId == null ? GLOBAL_KB : String.valueOf(kbId);
        int[] relinked = {0};
        try (Session session = open()) {
            session.executeWrite(tx -> {
                var result = tx.run(
                        "MATCH (d:GraphDoc) WHERE d.kbId = $kbId AND coalesce(d.storageRef, '') = '' "
                                + "AND d.text = $text SET d.storageRef = $ref, d.source = $source "
                                + "RETURN count(d) AS c",
                        Values.parameters("kbId", kb, "text", text, "ref", storageRef,
                                "source", source == null ? "" : source));
                relinked[0] = result.hasNext() ? (int) result.next().get("c").asLong() : 0;
                return null;
            });
            return relinked[0];
        } catch (Exception e) {
            log.warn("补链旧图谱块失败 kb={}: {}", kb, e.getMessage());
            return 0;
        }
    }

    /**
     * 清理指定知识库中既无 storageRef 也无 source 的旧图谱块（历史粘贴文本遗留），
     * 并删除失去引用的实体。精品问答（source=精品问答）与诊断库不在清理范围内。
     *
     * @return status / documents / entities
     */
    public Map<String, Object> clearLegacyEmptyRef(Long kbId) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (!enabled()) {
            result.put("status", "disabled");
            return result;
        }
        String kb = kbId == null ? GLOBAL_KB : String.valueOf(kbId);
        long docs;
        long entities;
        try (Session session = open()) {
            docs = session.executeWrite(tx -> tx.run(
                    "MATCH (d:GraphDoc) WHERE d.kbId = $kbId AND coalesce(d.storageRef, '') = '' "
                            + "AND coalesce(d.source, '') = '' DETACH DELETE d",
                    Values.parameters("kbId", kb)).consume().counters().nodesDeleted());
            entities = session.executeWrite(tx -> tx.run(
                    "MATCH (e:Entity) WHERE e.kbId = $kbId AND NOT (e)<-[:MENTIONS]-(:GraphDoc) DETACH DELETE e",
                    Values.parameters("kbId", kb)).consume().counters().nodesDeleted());
        } catch (Exception e) {
            result.put("status", "error");
            result.put("error", e.getMessage());
            return result;
        }
        result.put("status", "cleared");
        result.put("documents", docs);
        result.put("entities", entities);
        return result;
    }

    // ---------- 内部工具 ----------

    private Session open() {
        Driver d = driver.orElseThrow(() -> new IllegalStateException("Neo4j 未启用"));
        return StringUtils.hasText(props.getDatabase())
                ? d.session(SessionConfig.forDatabase(props.getDatabase()))
                : d.session();
    }

    private long count(Session session, String cypher) {
        return session.executeRead(tx -> tx.run(cypher).single().get("c").asLong());
    }

    private String str(Record r, String key) {
        var value = r.get(key);
        return value == null || value.isNull() ? "" : value.asString();
    }

    private long num(Record r, String key) {
        var value = r.get(key);
        return value == null || value.isNull() ? 0 : value.asLong();
    }

    /** 共现次数换算为 1–10 的关系强度：1→1、2→2.5、4→4、8→5.5，封顶 10。 */
    private static double relationWeight(long support) {
        double w = 1.0 + Math.log(Math.max(1, support)) / Math.log(2) * 1.5;
        return Math.min(10.0, Math.round(w * 10) / 10.0);
    }

    /** 边两端可能有未出现在命中节点里的邻居，补进节点列表（类型取自边数据）。 */
    private List<GraphModels.GraphNode> mergeEndpoints(List<GraphModels.GraphNode> nodes,
                                                       List<GraphModels.GraphEdge> edges) {
        Map<String, GraphModels.GraphNode> byName = new LinkedHashMap<>();
        for (GraphModels.GraphNode n : nodes) {
            byName.putIfAbsent(n.name(), n);
        }
        for (GraphModels.GraphEdge e : edges) {
            byName.putIfAbsent(e.source(), new GraphModels.GraphNode(e.source(), "概念", "", "", 0));
            byName.putIfAbsent(e.target(), new GraphModels.GraphNode(e.target(), "概念", "", "", 0));
        }
        return new ArrayList<>(byName.values());
    }
}
