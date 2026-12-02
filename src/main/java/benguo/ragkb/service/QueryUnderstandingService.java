package benguo.ragkb.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.util.StringUtils;

/**
 * 查询理解：在同一次 LLM 调用里完成「检索查询改写 + 用户意图分类」。
 *
 * <p>借鉴 WeKnora 的 QueryUnderstand 插件：多轮对话中先结合历史把当前问题改写成
 * 自包含的检索查询（消解「它 / 这个 / 那个单位」等指代），同时判断本轮是否需要检索知识库。
 * 不需要检索的寒暄、闲聊或纯追问改用纯对话链路，避免无关文档被硬塞进上下文，
 * 也避免模型因为检索为空而回答「知识库中没有相关内容」。</p>
 *
 * <p>首轮对话没有历史可依赖，直接用轻量规则判断寒暄类问题；其余情况一律检索，
 * 这样既不为首问增加模型调用延迟，也不会漏掉知识库问题。</p>
 */
@Slf4j
public class QueryUnderstandingService {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 改写时最多带入的历史消息条数（约 6 轮问答），控制 token 预算。 */
    private static final int MAX_HISTORY_MESSAGES = 12;

    /** 历史回答只保留前若干字符：改写只需要理解话题与实体，不需要完整答案。 */
    private static final int MAX_HISTORY_ANSWER_CHARS = 600;

    /** 寒暄词：首轮没有历史时，由「短句 + 只含寒暄词」判断，不额外调用模型。 */
    private static final java.util.regex.Pattern GREETING_WORDS = java.util.regex.Pattern.compile(
            "你好|您好|哈喽|嗨|谢谢|多谢|感谢|再见|拜拜|早上好|下午好|晚上好|晚安|"
                    + "hi|hello|hey|thanks|thankyou|bye",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    /** 知识库问题的特征词：出现在句子里就说明有实质提问，不能当成寒暄。 */
    private static final java.util.regex.Pattern KB_HINT = java.util.regex.Pattern.compile(
            "是什么|有哪些|有什么|怎么|如何|为什么|为何|多少|哪|谁|何时|何处|"
                    + "流程|制度|规范|文档|文件|报告|数据|知识库|宏|参数|配置|含义|作用|区别");

    /** 标点与空白：剥掉后剩下的若只是寒暄词，才按寒暄处理（「你好，谢谢你！」→「你好谢谢你」）。 */
    private static final java.util.regex.Pattern PUNCTUATION = java.util.regex.Pattern.compile(
            "[\\p{Punct}，。！？、；：“”‘’（）《》【】\\s]");

    /** 首轮寒暄/闲聊的快速判断（不调用模型）。 */
    private static final java.util.regex.Pattern CHITCHAT = java.util.regex.Pattern.compile(
            "^(你是谁|你叫什么|你是什么|你能做什么|你会什么|讲个笑话|说个笑话|今天天气|现在几点)"
                    + "[^，,。！？!?]{0,12}$");

    private static final String SYSTEM_PROMPT = """
            你是检索查询理解助手，需要在同一次输出里完成两件事：
            1. 结合对话历史，把当前问题改写成一个自包含、适合知识库检索的查询；
            2. 判断用户意图，只能从给定类别里选一个。

            ## 改写规则
            - 消解指代：把「它、这个、那个、他、她、该单位、前面提到的机构」等替换成历史中的明确主体。
            - 补全省略的主语、宾语与限定条件，让问题脱离对话也能被检索理解。
            - 保留原始意图与语言（中文问题仍用中文），保留实体名、型号、编号、专有名词原文。
            - 不要生成「请在知识库中查找……」「请搜索……」这类元指令，改写结果本身必须包含真正的检索关键词。
            - 不要回答问题，不要解释，不要加引号；如果当前问题已经完整，原样输出。
            - 如果用户只是要求整理、读取、列出、对比知识库内容，保留其中的主题词与文档/标签名，不要删成「数据」两个字。

            ## 意图分类（按优先级从上到下，第一个匹配即采用）
            1. greeting：纯寒暄、致谢或告别，没有实质问题（你好、谢谢、再见）。
            2. follow_up：问题明确指向之前的对话内容，仅凭历史回答即可，不需要新的知识库检索
               （上面第二点展开讲讲、你刚才说的方案再详细说说）。
               注意：如果同时提到知识库、文档、报告，或要求查找相关资料，仍属于 kb_search。
            3. chitchat：闲聊或询问助手自身，不需要检索（你是谁、讲个笑话）。
            4. clarification：问题含糊或信息不足，但仍需要检索知识库才能较好回答。
            5. summarize：只要求总结/回顾对话本身，不涉及知识库内容。
            6. kb_search：需要检索知识库才能回答的问题，包括查找、读取、整理、列出、对比知识库内容。
            默认：拿不准时一律选 kb_search。

            ## 输出格式
            只输出一个 JSON 对象，不要 Markdown、不要代码块、不要任何额外文字：
            {"rewrite_query":"改写后的查询","intent":"意图类别"}
            """;

    private final ChatClient chatClient;
    private final ChatMemory chatMemory;

    /**
     * @param builder 使用不带任何默认 advisor 的 ChatClient.Builder 新建干净客户端，
     *                避免改写请求再次触发 RAG 检索或写入对话记忆。
     */
    public QueryUnderstandingService(ChatClient.Builder builder, ChatMemory chatMemory) {
        this.chatClient = builder.build();
        this.chatMemory = chatMemory;
    }

    /** 本轮查询理解结果：用于检索的改写查询 + 意图。 */
    public record Plan(String rewriteQuery, Intent intent) {

        /** 缺失或异常时的安全默认：按知识库检索处理。 */
        public static Plan fallback(String question) {
            return new Plan(question, Intent.KB_SEARCH);
        }

        /** 是否走知识库检索链路。 */
        public boolean needsRetrieval() {
            return intent == Intent.KB_SEARCH || intent == Intent.CLARIFICATION;
        }
    }

    /** 意图类别；未知值一律按 kb_search 处理，避免漏检索。 */
    public enum Intent {
        KB_SEARCH, CLARIFICATION, GREETING, CHITCHAT, FOLLOW_UP, SUMMARIZE;

        static Intent of(String raw) {
            if (!StringUtils.hasText(raw)) {
                return KB_SEARCH;
            }
            String value = raw.trim().toLowerCase(java.util.Locale.ROOT).replace('-', '_');
            return switch (value) {
                case "greeting", "thanks", "farewell" -> GREETING;
                case "follow_up", "followup" -> FOLLOW_UP;
                case "chitchat", "chat" -> CHITCHAT;
                case "clarification" -> CLARIFICATION;
                case "summarize", "summary" -> SUMMARIZE;
                case "kb_search", "knowledge_base_search", "search" -> KB_SEARCH;
                default -> KB_SEARCH;
            };
        }
    }

    /**
     * 理解当前问题。无历史时用规则快速判断寒暄类问题，其余直接按检索处理；
     * 有历史时才调用模型完成改写与意图分类。模型调用失败会回退到原始问题 + 检索。
     */
    public Plan understand(String question, String conversationId) {
        String q = question == null ? "" : question.trim();
        if (!StringUtils.hasText(q)) {
            return Plan.fallback(q);
        }

        String historyText = historyText(conversationId);
        if (!StringUtils.hasText(historyText)) {
            return new Plan(q, heuristicIntent(q));
        }

        try {
            String raw = chatClient.prompt()
                    .system(SYSTEM_PROMPT)
                    .user("## 对话历史\n" + historyText
                            + "\n\n## 当前问题\n" + q
                            + "\n\n## JSON 输出")
                    .options(ChatOptions.builder()
                            .temperature(0.2)
                            .maxTokens(400)
                            .build())
                    .call()
                    .content();
            Plan plan = parse(raw, q);
            log.debug("查询理解: 原文='{}' -> 改写='{}', 意图={}", q, plan.rewriteQuery(), plan.intent());
            return plan;
        } catch (Exception e) {
            log.warn("查询理解失败，回退为原始问题 + 知识库检索: {}", e.getMessage());
            return Plan.fallback(q);
        }
    }

    /**
     * 解析模型输出的 JSON。模型偶尔会包 Markdown 代码块或夹带解释，
     * 因此先剥离代码块，再截取第一个 { 到最后一个 } 的子串；解析失败时保留原始问题。
     */
    private Plan parse(String raw, String question) {
        if (!StringUtils.hasText(raw)) {
            return Plan.fallback(question);
        }
        String content = raw.trim()
                .replaceAll("^```(?:json)?\\s*", "")
                .replaceAll("\\s*```$", "")
                .trim();
        int start = content.indexOf('{');
        int end = content.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return Plan.fallback(question);
        }
        try {
            JsonNode node = JSON.readTree(content.substring(start, end + 1));
            String rewrite = firstText(node, "rewrite_query", "rewritten_query", "query", "question", "rewrite");
            String intent = firstText(node, "intent", "type", "category");
            String rewritten = cleanRewrite(rewrite);
            return new Plan(StringUtils.hasText(rewritten) ? rewritten : question, Intent.of(intent));
        } catch (Exception e) {
            log.debug("查询理解 JSON 解析失败: {}", e.getMessage());
            return Plan.fallback(question);
        }
    }

    private static String firstText(JsonNode node, String... keys) {
        for (String key : keys) {
            JsonNode value = node.get(key);
            if (value != null && value.isTextual()) {
                String text = value.asText();
                if (StringUtils.hasText(text)) {
                    return text;
                }
            }
        }
        return "";
    }

    /** 去掉模型可能加上的前缀/引号/换行，并压缩连续空白。 */
    private static String cleanRewrite(String text) {
        if (!StringUtils.hasText(text)) {
            return "";
        }
        String s = text.trim()
                .replaceAll("^(改写后?的?查询|检索查询|改写结果|Query)\\s*[：:]\\s*", "")
                .replaceAll("^[\"“”'‘’「」『』]+|[\"“”'‘’「」『』]+$", "")
                .replaceAll("\\s+", " ")
                .trim();
        return s;
    }

    /**
     * 无历史时的轻量意图判断：典型寒暄/闲聊不检索，其余一律检索。
     *
     * <p>寒暄判断放宽为「短语 + 只含寒暄词」：首轮问「你好，谢谢你」这类客套话不应触发
     * 一次没有结果的检索（既慢，又会答成「未检索到相关内容」）。只要句子里出现
     * 「是什么 / 怎么 / 流程 / 文档」等实质提问特征，仍按知识库检索处理。</p>
     */
    private static Intent heuristicIntent(String question) {
        if (CHITCHAT.matcher(question).matches()) {
            return Intent.CHITCHAT;
        }
        String compact = PUNCTUATION.matcher(question).replaceAll("");
        if (compact.length() <= 12
                && GREETING_WORDS.matcher(compact).find()
                && !KB_HINT.matcher(compact).find()) {
            return Intent.CHITCHAT;
        }
        return Intent.KB_SEARCH;
    }

    /**
     * 把对话记忆整理成「用户 / 助手」问答文本。只取最近若干条，
     * 并对过长的历史回答截断，避免改写请求本身超出 token 上限。
     */
    private String historyText(String conversationId) {
        if (!StringUtils.hasText(conversationId)) {
            return "";
        }
        try {
            java.util.List<Message> history = chatMemory.get(conversationId);
            if (history == null || history.isEmpty()) {
                return "";
            }
            int from = Math.max(0, history.size() - MAX_HISTORY_MESSAGES);
            StringBuilder sb = new StringBuilder();
            for (int i = from; i < history.size(); i++) {
                Message m = history.get(i);
                MessageType type = m.getMessageType();
                if (type != MessageType.USER && type != MessageType.ASSISTANT) {
                    continue;
                }
                String text = m.getText() == null ? "" : m.getText().trim();
                if (!StringUtils.hasText(text)) {
                    continue;
                }
                if (type == MessageType.ASSISTANT && text.length() > MAX_HISTORY_ANSWER_CHARS) {
                    text = text.substring(0, MAX_HISTORY_ANSWER_CHARS) + "……";
                }
                sb.append(type == MessageType.USER ? "用户：" : "助手：")
                        .append(text)
                        .append('\n');
            }
            return sb.toString();
        } catch (Exception e) {
            log.warn("读取对话历史失败，按无历史处理: {}", e.getMessage());
            return "";
        }
    }
}
