package benguo.ragkb.service;

import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.generation.augmentation.QueryAugmenter;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 知识库上下文增强器：替代 Spring AI 默认的 {@code ContextualQueryAugmenter}。
 *
 * <p>默认模板把所有文档直接拼在 problem 之前，且空召回时要求模型回答「无法回答」。
 * 这里借鉴 WeKnora 的上下文模板，做了三件事：</p>
 * <ul>
 *   <li>先列出本次命中的文档清单（{@code <documents>}），再按 {@code <context id="N">}
 *       逐条编号给出片段，让模型能区分「有哪些资料」与「资料里写了什么」；</li>
 *   <li>把用户请求单独成段放在最后，前面只放源数据与当前时间等请求元数据；</li>
 *   <li>空召回时给出「说明缺少依据 + 建议下一步」的兜底指令，而不是生硬地拒绝回答。</li>
 * </ul>
 *
 * <p>上下文直接拼字符串而不是走 PromptTemplate，避免文档正文里的花括号被当成占位符。</p>
 */
public class KnowledgeContextAugmenter implements QueryAugmenter {

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    @Override
    public Query augment(Query query, List<Document> documents) {
        String question = query == null || query.text() == null ? "" : query.text();
        if (documents == null || documents.isEmpty()) {
            return new Query(emptyContextPrompt(question));
        }
        String contexts = formatContexts(documents);
        String prompt = "## 参考资料（源数据）\n"
                + documentHeader(documents)
                + contexts
                + "\n\n## 请求元数据\n当前时间：" + nowText()
                + "\n\n## 用户请求\n" + question
                + "\n\n## 输出要求\n"
                + "回答中每一条来自上述资料的事实或结论，都要在句末标注来源片段编号，例如「……（公元959年）[2]」。\n"
                + "编号取自上面每个 <context id=\"n\"> 的 id，可同时标注多个（如 [1][3]）；"
                + "不要标注不存在的编号，也不要编造文件名。纯推测或用通用知识补充的内容不要标注编号。";
        return new Query(prompt);
    }

    /** 每个唯一来源列一行文档标题，帮助模型回答「有哪些文档/资料」类问题。 */
    private String documentHeader(List<Document> documents) {
        Map<String, String> sources = new LinkedHashMap<>();
        for (Document d : documents) {
            String source = metadata(d, "source");
            if (StringUtils.hasText(source)) {
                sources.putIfAbsent(source, source);
            }
        }
        if (sources.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("<documents>\n");
        for (String title : sources.values()) {
            sb.append("<document>\n<title>").append(escape(title)).append("</title>\n</document>\n");
        }
        sb.append("</documents>\n\n");
        return sb.toString();
    }

    /** 编号排列命中片段；同一来源片段重复出现时仍保留（它们通常是不同段落）。 */
    private String formatContexts(List<Document> documents) {
        StringBuilder sb = new StringBuilder();
        int index = 0;
        for (Document d : documents) {
            String text = d.getText();
            if (!StringUtils.hasText(text)) {
                continue;
            }
            index++;
            String source = metadata(d, "source");
            sb.append("<context id=\"").append(index).append('"');
            if (StringUtils.hasText(source)) {
                sb.append(" source=\"").append(escape(source)).append('"');
            }
            sb.append('>').append(text.strip()).append("</context>\n");
        }
        return sb.toString();
    }

    /** 空召回时的引导：如实说明缺少依据，给出可行下一步，不把「没检索到」等同于「不存在」。 */
    private String emptyContextPrompt(String question) {
        return "## 检索结果\n"
                + "本次没有从知识库中检索到与用户请求直接相关的内容。检索不到不代表该知识或该事实不存在。\n\n"
                + "## 用户请求\n" + question + "\n\n"
                + "请如实说明没有找到可引用的知识库依据，并给出可行的下一步建议"
                + "（例如换一种说法、补充更具体的关键词，或指定要查阅的文档）。\n"
                + "如果你用通用知识补充说明，必须明确标注「以下内容不来自知识库」，不要把它当作知识库依据。";
    }

    private static String metadata(Document d, String key) {
        Object value = d.getMetadata().get(key);
        if (value == null) {
            return "";
        }
        String text = String.valueOf(value);
        return text.isBlank() ? "" : text;
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    private static String nowText() {
        LocalDateTime now = LocalDateTime.now();
        return now.format(TIME_FORMAT) + " "
                + now.getDayOfWeek().getDisplayName(java.time.format.TextStyle.FULL,
                java.util.Locale.CHINA);
    }
}
