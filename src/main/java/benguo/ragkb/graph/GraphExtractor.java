package benguo.ragkb.graph;

import benguo.ragkb.config.Neo4jProperties;
import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.ai.ollama.api.OllamaOptions;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 实体关系抽取器：调用纯 LLM（无检索、无记忆）从文本块中抽取知识图谱数据。
 *
 * <p>对齐 WeKnora 的两阶段抽取：实体逐块抽取，关系以“批窗口”为单位抽取，
 * 这样相邻文本块之间的隐含关系也能进入图谱，而不是只能靠单块内共现。</p>
 *
 * <p>输出约定为 JSON，但小模型偶尔会夹带解释或 ```json 围栏，此处按宽松方式提取
 * 首个 { 到末个 } 之间的内容再解析，解析失败只记日志并跳过，不阻断入库。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GraphExtractor {

    private final ChatClient plainChatClient;
    private final ChatModel chatModel;
    private final Neo4jProperties props;

    /**
     * 宽松解析器：模型输出的 description 里常带 LaTeX/正则转义（如 \$ \_ \a），
     * 严格 JSON 会报 "Unrecognized character escape" 而整块丢弃。
     * 这里放开任意反斜杠转义、控制字符、单引号与尾逗号，尽量把可用结果救回来。
     */
    private static final ObjectMapper LENIENT = JsonMapper.builder()
            .enable(JsonReadFeature.ALLOW_BACKSLASH_ESCAPING_ANY_CHARACTER)
            .enable(JsonReadFeature.ALLOW_UNESCAPED_CONTROL_CHARS)
            .enable(JsonReadFeature.ALLOW_SINGLE_QUOTES)
            .enable(JsonReadFeature.ALLOW_TRAILING_COMMA)
            .enable(JsonReadFeature.ALLOW_UNQUOTED_FIELD_NAMES)
            .build();

    /** 单块实体数与单批关系数上限，防止异常长文本产出过多节点 */
    private static final int MAX_ENTITIES = 20;
    private static final int MAX_RELATIONS = 30;

    /** 关系抽取窗口的原文上限：批内多块合并后可能很长，避免提示词无限膨胀 */
    private static final int RELATION_TEXT_LIMIT = 15000;

    private static final String ENTITY_PROMPT = """
            你是知识图谱实体抽取器。请从给定文本中抽取实体，只输出一个 JSON 对象，不要输出任何解释或 Markdown 代码块。
            JSON 结构：
            {"entities":[{"name":"实体名称","type":"类型","description":"一句话说明"}]}
            要求：
            1. 实体名称必须使用文本中出现的原词，不要臆造或翻译。
            2. 类型从以下取值中选择：设备、部件、参数、故障、原因、解决方案、组织、人物、软件、文档、概念。
            3. 最多 20 个实体；信息不足时输出 {"entities":[]}。
            """;

    private static final String RELATION_PROMPT = """
            你是知识图谱关系抽取器。给定实体清单与原文（可能包含多个连续文本块），只抽取清单内实体之间的关系，只输出一个 JSON 对象，不要输出任何解释或 Markdown 代码块。
            JSON 结构：
            {"relations":[{"source":"实体名称","target":"实体名称","type":"关系","description":"关系说明"}]}
            要求：
            1. source/target 必须与实体清单中的名称完全一致，只写名称本身，不要附带类型、括号或引号，不得新增实体，不得翻译或缩写。
            2. 重点关注跨文本块、跨段落的关系；同一对实体只保留信息量最大的一条。
            3. type 用 2-6 个字（如 属于、包含、导致、解决、位于、依赖）。
            4. 最多 30 条关系；没有关系时输出 {"relations":[]}。
            """;

    /** 从单个文本块抽取实体；失败返回空列表。 */
    public List<GraphModels.Entity> extractEntities(String text) {
        if (!StringUtils.hasText(text)) {
            return List.of();
        }
        String content = callLlm(ENTITY_PROMPT, clamp(text, props.getExtractCharLimit()), "实体抽取");
        if (content == null) {
            return List.of();
        }
        List<GraphModels.Entity> entities = parseEntities(content);
        if (entities.isEmpty()) {
            log.debug("实体抽取无结果，原始输出: {}", abbreviate(content));
        }
        return entities;
    }

    /**
     * 以一批文本块为窗口抽取关系：实体清单由各块的实体抽取结果合并而来，
     * 提示词只允许在清单内建立连接，避免模型凭空造节点导致 Neo4j MATCH 落空。
     */
    public List<GraphModels.Relation> extractRelations(List<GraphModels.Entity> entities, String text) {
        if (entities == null || entities.isEmpty() || !StringUtils.hasText(text)) {
            return List.of();
        }
        String content = callLlm(RELATION_PROMPT,
                entityList(entities) + "\n\n原文：\n" + clamp(text, RELATION_TEXT_LIMIT), "关系抽取");
        if (content == null) {
            return List.of();
        }
        List<GraphModels.Relation> relations = parseRelations(content, entities);
        if (relations.isEmpty()) {
            log.debug("关系抽取无结果，原始输出: {}", abbreviate(content));
        }
        return relations;
    }

    private String callLlm(String system, String user, String label) {
        try {
            ChatClient.ChatClientRequestSpec spec = plainChatClient.prompt()
                    .system(system)
                    .user(user);
            ChatOptions options = extractOptions();
            if (options != null) {
                spec = spec.options(options);
            }
            return spec.call().content();
        } catch (Exception e) {
            log.warn("图谱{}调用 LLM 失败: {}", label, e.getMessage());
            return null;
        }
    }

    private String entityList(List<GraphModels.Entity> entities) {
        StringBuilder sb = new StringBuilder("实体清单：\n");
        for (GraphModels.Entity e : entities) {
            sb.append("- ").append(e.name()).append('（').append(e.type()).append('）');
            if (StringUtils.hasText(e.description())) {
                sb.append('：').append(e.description());
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private String clamp(String text, int limit) {
        return text.length() > limit ? text.substring(0, limit) : text;
    }

    /**
     * 抽取专用模型参数：未配置 rag.neo4j.extract-model 时沿用主模型名，
     * 但仍覆盖温度，确保低温设置在实际抽取中生效，而不是被静默忽略。
     * 按当前 ChatModel 的实现类构造对应的 Options，
     * 使 Ollama（本地）与 OpenAI 兼容端点（DeepSeek/百炼）两种模式都能用同一配置项。
     */
    private ChatOptions extractOptions() {
        Double temperature = props.getExtractTemperature();
        String model = props.getExtractModel();
        if (!StringUtils.hasText(model)) {
            ChatOptions defaults = chatModel.getDefaultOptions();
            model = defaults == null ? null : defaults.getModel();
        }
        if (chatModel instanceof OllamaChatModel) {
            OllamaOptions.Builder builder = OllamaOptions.builder().temperature(temperature);
            if (StringUtils.hasText(model)) {
                builder.model(model);
            }
            return builder.build();
        }
        if (chatModel instanceof OpenAiChatModel) {
            OpenAiChatOptions.Builder builder = OpenAiChatOptions.builder().temperature(temperature);
            if (StringUtils.hasText(model)) {
                builder.model(model);
            }
            return builder.build();
        }
        log.warn("抽取模型配置被忽略：当前对话模型 {} 不支持按请求覆盖参数",
                chatModel.getClass().getSimpleName());
        return null;
    }

    /** 宽松解析实体输出：剥离代码块围栏，截取首个 { 到末个 } 的 JSON。 */
    List<GraphModels.Entity> parseEntities(String content) {
        JsonNode root = jsonRoot(content);
        if (root == null) {
            return List.of();
        }
        List<GraphModels.Entity> entities = new ArrayList<>();
        for (JsonNode n : root.path("entities")) {
            String name = trim(n.path("name").asText(""), 80);
            // 单字符名基本来自公式/变量碎片（y、x、H），进图谱只会制造大量噪声节点
            if (!StringUtils.hasText(name) || name.length() < 2) {
                continue;
            }
            if (entities.size() >= MAX_ENTITIES) {
                break;
            }
            String type = trim(n.path("type").asText("概念"), 20);
            entities.add(new GraphModels.Entity(name,
                    StringUtils.hasText(type) ? type : "概念",
                    trim(n.path("description").asText(""), 300)));
        }
        return entities;
    }

    /** 解析关系输出：端点必须在实体清单内，同一对实体只保留一条。 */
    List<GraphModels.Relation> parseRelations(String content, List<GraphModels.Entity> entities) {
        JsonNode root = jsonRoot(content);
        if (root == null) {
            return List.of();
        }
        // 模型常把类型写进端点（如“礼教（概念）”），这里按归一化后的名称映射回实体清单
        Map<String, String> canonical = new HashMap<>();
        entities.forEach(e -> canonical.putIfAbsent(normalizeName(e.name()), e.name()));
        Set<String> pairs = new HashSet<>();
        List<GraphModels.Relation> relations = new ArrayList<>();
        int dropped = 0;
        for (JsonNode n : root.path("relations")) {
            String source = canonical.get(normalizeName(trim(n.path("source").asText(""), 80)));
            String target = canonical.get(normalizeName(trim(n.path("target").asText(""), 80)));
            String type = trim(n.path("type").asText("关联"), 20);
            if (source == null || target == null || source.equals(target)) {
                dropped++;
                continue;
            }
            if (!pairs.add(source + '\u0000' + target)) {
                continue;
            }
            if (relations.size() >= MAX_RELATIONS) {
                break;
            }
            relations.add(new GraphModels.Relation(source, target,
                    StringUtils.hasText(type) ? type : "关联",
                    trim(n.path("description").asText(""), 300)));
        }
        if (dropped > 0) {
            log.debug("关系抽取丢弃 {} 条：端点不在实体清单或端点非法", dropped);
        }
        return relations;
    }

    /** 端点名归一化：去掉括号内的类型标注、空白与引号，并统一大小写。 */
    private String normalizeName(String name) {
        if (name == null) {
            return "";
        }
        return name.trim()
                .replaceAll("（[^）]*）", "")
                .replaceAll("\\([^)]*\\)", "")
                .replaceAll("\\s+", "")
                .replace("“", "")
                .replace("”", "")
                .toLowerCase(Locale.ROOT);
    }

    private JsonNode jsonRoot(String content) {
        if (!StringUtils.hasText(content)) {
            return null;
        }
        int start = content.indexOf('{');
        int end = content.lastIndexOf('}');
        if (start < 0 || end <= start) {
            log.debug("图谱抽取输出不含 JSON: {}", abbreviate(content));
            return null;
        }
        try {
            return LENIENT.readTree(content.substring(start, end + 1));
        } catch (Exception e) {
            log.warn("图谱抽取结果解析失败: {}", e.getMessage());
            return null;
        }
    }

    private String trim(String s, int max) {
        if (s == null) {
            return "";
        }
        String v = s.trim();
        return v.length() > max ? v.substring(0, max) : v;
    }

    private String abbreviate(String s) {
        return s.length() > 200 ? s.substring(0, 200) + "…" : s;
    }
}
