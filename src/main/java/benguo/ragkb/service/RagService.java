package benguo.ragkb.service;

import benguo.ragkb.config.Messages;
import benguo.ragkb.config.SqliteVecProperties;
import benguo.ragkb.entity.ChatMessage;
import benguo.ragkb.entity.Conversation;
import benguo.ragkb.entity.QuestionRecord;
import benguo.ragkb.entity.UploadFileRecord;
import benguo.ragkb.graph.GraphIndexService;
import benguo.ragkb.graph.GraphStore;
import benguo.ragkb.repository.ChatMessageRepository;
import benguo.ragkb.repository.ConversationRepository;
import benguo.ragkb.repository.QuestionRecordRepository;
import benguo.ragkb.repository.UploadFileRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.document.Document;
import reactor.core.publisher.Flux;
import org.springframework.ai.reader.pdf.PagePdfDocumentReader;
import org.springframework.ai.reader.pdf.config.PdfDocumentReaderConfig;
import org.springframework.ai.reader.tika.TikaDocumentReader;
import org.springframework.ai.rag.retrieval.search.VectorStoreDocumentRetriever;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.util.StringUtils;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

import org.jsoup.Jsoup;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * RAG 问答与知识库管理服务。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RagService {

    private final ChatClient chatClient;
    /** 纯对话客户端：只带对话记忆、不跑 RAG 检索（寒暄/闲聊/纯追问走这条链路）。 */
    private final ChatClient chatOnlyChatClient;
    private final QueryUnderstandingService queryUnderstandingService;
    private final VectorStore vectorStore;
    private final DataSource dataSource;
    private final FileStorageService fileStorage;
    private final UploadFileRepository uploadFileRepository;
    private final QuestionRecordRepository questionRecordRepository;
    private final ConversationRepository conversationRepository;
    private final ChatMessageRepository chatMessageRepository;
    private final SqliteVecProperties sqliteVecProperties;
    private final GraphIndexService graphIndexService;
    private final ImageExtractService imageExtractService;
    /** 面向用户的提示文案（按请求语言本地化） */
    private final Messages messages;

    /** 向量库后端类型：sqlitevec | pgvector。决定 stats() 走哪套查询（两者表名/语法不同） */
    @Value("${rag.vectorstore.type:pgvector}")
    private String vectorStoreType;

    /** 只读统计：向量库行数、示例数据与已建索引（仅用于排障，不改数据）。 */
    public Map<String, Object> stats() {
        Map<String, Object> result = new LinkedHashMap<>();
        if ("sqlitevec".equalsIgnoreCase(vectorStoreType)) {
            sqliteStats(result);
        } else if ("mariadb".equalsIgnoreCase(vectorStoreType)) {
            mariadbStats(result);
        } else {
            pgvectorStats(result);
        }
        return result;
    }

    /** pgvector（PostgreSQL）模式统计。 */
    private void pgvectorStats(Map<String, Object> result) {
        try (Connection conn = dataSource.getConnection();
             Statement s = conn.createStatement()) {
            try (ResultSet r = s.executeQuery("select count(*) from vector_store")) {
                r.next();
                result.put("rows", r.getInt(1));
            }
            List<String> samples = new ArrayList<>();
            try (ResultSet r = s.executeQuery(
                    "select id, left(content, 50), metadata->>'source' as src from vector_store order by id limit 6")) {
                while (r.next()) {
                    samples.add("[" + r.getString(1) + "] " + r.getString(2) + " | src=" + r.getString(3));
                }
            }
            result.put("samples", samples);
            List<String> indexes = new ArrayList<>();
            try (ResultSet r = s.executeQuery("select indexname from pg_indexes where tablename='vector_store'")) {
                while (r.next()) {
                    indexes.add(r.getString(1));
                }
            }
            result.put("indexes", indexes);
        } catch (Exception e) {
            result.put("error", String.valueOf(e));
        }
    }

    /**
     * sqlite-vec 模式统计。向量库与元信息库是分离的两个文件，此处直连向量库
     * 读取 doc_chunks（普通表，读取文本无需加载 vec0 扩展）。
     */
    private void sqliteStats(Map<String, Object> result) {
        String dbPath = sqliteVecProperties.expand(sqliteVecProperties.getDbPath());
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
             Statement s = conn.createStatement()) {
            try (ResultSet r = s.executeQuery("select count(*) from doc_chunks")) {
                r.next();
                result.put("rows", r.getInt(1));
            }
            List<String> samples = new ArrayList<>();
            try (ResultSet r = s.executeQuery(
                    "select doc_id, substr(content, 1, 50), json_extract(metadata, '$.source')"
                            + " from doc_chunks order by rowid limit 6")) {
                while (r.next()) {
                    samples.add("[" + r.getString(1) + "] " + r.getString(2) + " | src=" + r.getString(3));
                }
            }
            result.put("samples", samples);
            List<String> indexes = new ArrayList<>();
            try (ResultSet r = s.executeQuery(
                    "select name from sqlite_master where type='index' and tbl_name='doc_chunks'")) {
                while (r.next()) {
                    indexes.add(r.getString(1));
                }
            }
            result.put("indexes", indexes);
        } catch (Exception e) {
            result.put("error", String.valueOf(e));
        }
    }

    /** MariaDB 13 向量库模式统计。文本/元数据存 doc_chunks，向量与索引存 vec_docs。 */
    private void mariadbStats(Map<String, Object> result) {
        try (Connection conn = dataSource.getConnection();
             Statement s = conn.createStatement()) {
            try (ResultSet r = s.executeQuery("select count(*) from doc_chunks")) {
                r.next();
                result.put("rows", r.getInt(1));
            }
            List<String> samples = new ArrayList<>();
            try (ResultSet r = s.executeQuery(
                    "select doc_id, left(content, 50), json_unquote(json_extract(metadata, '$.source')) as src"
                            + " from doc_chunks order by id limit 6")) {
                while (r.next()) {
                    samples.add("[" + r.getString(1) + "] " + r.getString(2) + " | src=" + r.getString(3));
                }
            }
            result.put("samples", samples);
            List<String> indexes = new ArrayList<>();
            try (ResultSet r = s.executeQuery(
                    "select index_name from information_schema.statistics"
                            + " where table_schema = database() and table_name in ('doc_chunks', 'vec_docs')"
                            + " group by table_name, index_name order by table_name")) {
                while (r.next()) {
                    indexes.add(r.getString(1));
                }
            }
            result.put("indexes", indexes);
        } catch (Exception e) {
            result.put("error", String.valueOf(e));
        }
    }

    /**
     * 基于知识库内容进行问答，并将本次问答记录（问题、回答、IP、用户、时间）写入数据库。
     *
     * @param question 用户问题
     * @param ip       来源 IP
     * @param username 提问用户
     * @param kbId     指定检索的知识库 ID；为 null 时跨全部知识库检索
     * @return 检索增强后的回答
     */
    public String ask(String question, String conversationId, String ip, String username, Long kbId) {
        long t0 = System.nanoTime();
        Locale locale = LocaleContextHolder.getLocale();
        QueryUnderstandingService.Plan plan = understand(question, conversationId);
        String answer = plan.needsRetrieval()
                ? chatClient.prompt()
                        .system(systemPrompt(locale))
                        .advisors(a -> applyAdvisorParams(a, conversationId, kbId, null, plan))
                        .user(question)
                        .call()
                        .content()
                : chatOnlyChatClient.prompt()
                        .system(pureChatPrompt(locale))
                        .advisors(a -> a.param(MEMORY_CONVERSATION_ID_KEY, conversationId))
                        .user(question)
                        .call()
                        .content();
        log.debug("[timing] LLM 对话一次(非流式): {}ms, 回答{}字, 意图={}", (System.nanoTime() - t0) / 1_000_000,
                answer == null ? 0 : answer.length(), plan.intent());
        touchConversation(conversationId, ip, username);
        recordQuestion(question, answer, conversationId, ip, username);
        return answer;
    }

    /**
     * 基于知识库检索增强，流式生成回答（SSE）。问答在流结束后持久化。
     *
     * <p>先做一次查询理解：改写检索查询并判断意图。寒暄、闲聊或仅凭历史可答的追问
     * 走纯对话链路，不检索知识库；其余问题带着改写查询进入混合检索与重排。</p>
     *
     * @param kbId 指定检索的知识库 ID；为 null 时跨全部知识库检索
     * @return 生成文本的增量 Flux（每个元素是一个文本片段）
     */
    public Flux<StreamEvent> stream(String question, String conversationId, String ip, String username, Long kbId) {
        StringBuilder answer = new StringBuilder(1024);
        RetrievalCapture capture = new RetrievalCapture();
        // 响应式流在模型回调线程上完成，那里拿不到请求线程的 LocaleContextHolder，先捕获下来
        Locale locale = LocaleContextHolder.getLocale();
        QueryUnderstandingService.Plan plan = understand(question, conversationId);
        long t0 = System.nanoTime();
        Flux<String> tokens = plan.needsRetrieval()
                ? chatClient.prompt()
                        .system(systemPrompt(locale))
                        .advisors(a -> applyAdvisorParams(a, conversationId, kbId, capture, plan))
                        .user(question)
                        .stream()
                        .content()
                : chatOnlyChatClient.prompt()
                        .system(pureChatPrompt(locale))
                        .advisors(a -> a.param(MEMORY_CONVERSATION_ID_KEY, conversationId))
                        .user(question)
                        .stream()
                        .content();
        Flux<StreamEvent> tokenEvents = tokens
                .doOnNext(answer::append)
                .doOnComplete(() -> {
                    log.debug("[timing] LLM 对话流式完成: {}ms, 回答{}字, 意图={}",
                            (System.nanoTime() - t0) / 1_000_000, answer.length(), plan.intent());
                    touchConversation(conversationId, ip, username);
                    recordQuestion(question, answer.toString(), conversationId, ip, username);
                })
                .doOnError(e -> log.warn("流式问答异常: {}", e.getMessage()))
                .map(StreamEvent::ofToken);
        // 回答结束后再下发引用来源：此时检索管线的后处理器已把文档写入捕获器。
        // 纯对话链路没有检索结果，下发空来源让前端统一收尾。
        return tokenEvents.concatWith(Flux.defer(() -> {
            List<Source> sources = plan.needsRetrieval() ? sourcesOf(capture, locale) : List.of();
            // 落盘到回答消息上，切回历史会话时仍能显示「参考来源」
            persistSources(conversationId, answer.toString(), sources);
            return Flux.just(StreamEvent.ofSources(sources));
        }));
    }

    /** 查询理解失败时回退为「原始问题 + 知识库检索」，保证问答不会因改写环节中断。 */
    private QueryUnderstandingService.Plan understand(String question, String conversationId) {
        try {
            QueryUnderstandingService.Plan plan = queryUnderstandingService.understand(question, conversationId);
            return plan == null ? QueryUnderstandingService.Plan.fallback(question) : plan;
        } catch (Exception e) {
            log.warn("查询理解异常，回退为知识库检索: {}", e.getMessage());
            return QueryUnderstandingService.Plan.fallback(question);
        }
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper SOURCES_OM =
            new com.fasterxml.jackson.databind.ObjectMapper();

    /**
     * 把本次回答的来源写到最后一条 assistant 消息上。
     * 仅在消息内容与本次回答完全一致时写入，避免流式落盘与记忆保存的顺序异常导致来源挂到别的回答上。
     */
    private void persistSources(String conversationId, String answer, List<Source> sources) {
        if (conversationId == null || conversationId.isBlank() || sources == null || sources.isEmpty()) {
            return;
        }
        try {
            ChatMessage last = chatMessageRepository
                    .findTopByConversationIdAndTypeOrderByIdDesc(conversationId, "assistant");
            if (last == null || !answer.equals(last.getContent())) {
                log.debug("未找到与本次回答匹配的 assistant 消息，跳过来源落盘 (conversationId={})", conversationId);
                return;
            }
            last.setSources(SOURCES_OM.writeValueAsString(sources));
            chatMessageRepository.save(last);
        } catch (Exception e) {
            log.warn("持久化回答来源失败: {}", e.getMessage());
        }
    }

    /** 请求上下文键：本次问答的检索结果捕获器（由 RagConfig 的后处理器写入）。 */
    public static final String CAPTURE_KEY = "rag_retrieval_capture";

    /**
     * 请求上下文键：查询理解产出的改写查询。检索器与重排器优先用它而不是用户原话，
     * 这样多轮对话里的指代（「它 / 这个方案」）才能被消解成可检索的完整查询。
     */
    public static final String REWRITE_QUERY_KEY = "rag_rewrite_query";

    /** 请求上下文键：本轮意图（kb_search / clarification / greeting …），供检索与后处理按需分支。 */
    public static final String INTENT_KEY = "rag_intent";

    /** 流式问答事件：token 增量与引用来源二选一非空。 */
    public record StreamEvent(String token, List<Source> sources) {
        public static StreamEvent ofToken(String token) {
            return new StreamEvent(token, null);
        }

        public static StreamEvent ofSources(List<Source> sources) {
            return new StreamEvent(null, sources);
        }
    }

    /**
     * 回答引用的原文来源：一条来源对应上下文里的一处 {@code <context id>} 片段，
     * 前端据此把正文中的 [n] 变成可点击引用，并在预览里定位到该片段。
     *
     * @param id        与 {@code <context id>} 一致的片段编号
     * @param fileName  来源文件名
     * @param storageRef 原文件存储引用（预览用）
     * @param snippet   命中片段（列表展示 + 预览内定位）
     * @param page      命中片段所在页码（PDF 按页解析，0 表示未知），预览据此跳到对应页
     * @param graph     是否为知识图谱来源（无原文件，改为展示子图）
     * @param graphEntities 图谱来源的实体名，用于子图检索
     * @param image     是否为图片来源（OCR 文本入库的图片块）
     * @param imageSourceRef 图片来源所属的原文档存储引用（「查看原文」与清理用）
     */
    public record Source(int id, String fileName, String storageRef, String snippet,
                         int page, boolean graph, List<String> graphEntities,
                         boolean image, String imageSourceRef) {
    }

    /** 命中片段截断长度（列表展示 + 预览内定位）。 */
    private static final int SOURCE_SNIPPET_MAX = 160;

    /**
     * 从捕获的检索文档里组装回答引用的来源列表（保持检索顺序）。
     *
     * <p>片段编号必须与 {@link KnowledgeContextAugmenter} 给 {@code <context id>} 的编号完全一致：
     * 该增强器按文档顺序编号、跳过空正文；这里用同样的规则累加，回答里的 [n] 才能指到正确的片段。
     * 因此这里不能截断条目数——否则模型引用到后面的片段时，前端点 [9] 会找不到对应来源。</p>
     */
    private List<Source> sourcesOf(RetrievalCapture capture, Locale locale) {
        List<Source> sources = new ArrayList<>();
        int contextId = 0;
        for (Document d : capture.get()) {
            if (!StringUtils.hasText(d.getText())) {
                continue; // 空片段不参与编号，与上下文增强器的编号规则保持一致
            }
            contextId++;
            String fileName = metadataValue(d, "source");
            String storageRef = metadataValue(d, "storageRef");
            boolean isGraph = "true".equalsIgnoreCase(metadataValue(d, "graph")) || "知识图谱".equals(fileName);
            boolean isImage = ImageIndexService.DOC_TYPE_IMAGE.equalsIgnoreCase(metadataValue(d, "docType"));
            String imageSourceRef = metadataValue(d, ImageIndexService.SOURCE_REF_KEY);
            // 图谱来源与无名片段按当前语言取名，其余沿用上传时的原始文件名
            if (isGraph) {
                fileName = messages.get(locale, "source.graph");
            } else if (fileName == null) {
                fileName = messages.get(locale, "source.unknown");
            }
            // 没有来源名的片段也要占一条，保证编号与上下文一致（点开时提示无原文件）
            sources.add(new Source(contextId, fileName,
                    storageRef == null ? "" : storageRef,
                    isImage ? imageSnippet(d.getText()) : snippet(d.getText()), pageNumber(d), isGraph,
                    isGraph ? graphEntities(d.getText()) : List.of(),
                    isImage, imageSourceRef == null ? "" : imageSourceRef));
        }
        return sources;
    }

    /** 图谱上下文文本形如「· 实体（类型） —[关系]→ 实体（类型）」，取左侧实体名作为子图查询种子。 */
    private static List<String> graphEntities(String text) {
        List<String> names = new ArrayList<>();
        if (!StringUtils.hasText(text)) {
            return names;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("·\\s*([^（\\n]{1,40})（").matcher(text);
        while (m.find() && names.size() < 5) {
            String name = m.group(1).trim();
            if (StringUtils.hasText(name) && !names.contains(name)) {
                names.add(name);
            }
        }
        return names;
    }

    private static String metadataValue(Document d, String key) {
        Object v = d.getMetadata().get(key);
        if (v == null) {
            return null;
        }
        String s = String.valueOf(v);
        return s.isBlank() ? null : s;
    }

    /** PDF 按页解析时带出的页码（从 1 开始）；其他格式没有该元数据，返回 0 表示未知。 */
    private static int pageNumber(Document d) {
        Object v = d.getMetadata().get("page_number");
        if (v == null) {
            return 0;
        }
        try {
            return Integer.parseInt(String.valueOf(v));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** 命中片段单行化并截断，供来源列表展示。 */
    private static String snippet(String text) {
        if (text == null) {
            return "";
        }
        String oneLine = text.replaceAll("\\s+", " ").trim();
        return oneLine.length() > SOURCE_SNIPPET_MAX
                ? oneLine.substring(0, SOURCE_SNIPPET_MAX) + "…" : oneLine;
    }

    /**
     * 图片来源的片段：图片块文本首行是「【图片文字】来源：xxx」，列表里没必要重复，
     * 只展示识别出的文字本身（前端会在文件名后标「图片」并给缩略图）。
     */
    private static String imageSnippet(String text) {
        if (text == null) {
            return "";
        }
        String body = text.replaceFirst("^【图片文字】[^\\n]*\\n?", "");
        return snippet(body);
    }

    /**
     * 下发 advisor 参数：会话记忆 ID，以及（可选）知识库过滤表达式。
     * 过滤表达式通过 {@link VectorStoreDocumentRetriever#FILTER_EXPRESSION} 键进入请求上下文，
     * 由 RetrievalAugmentationAdvisor 注入到 Query.context，检索器据此只召回指定知识库的向量块。
     *
     * <p>kbId 为 null 表示跨全部知识库检索，此时若诊断专用库处于隔离状态（默认），
     * 会附加「排除诊断库」的过滤表达式，避免诊断内容混入普通问答。</p>
     */
    private void applyAdvisorParams(ChatClient.AdvisorSpec spec, String conversationId, Long kbId,
                                    RetrievalCapture capture, QueryUnderstandingService.Plan plan) {
        spec.param(MEMORY_CONVERSATION_ID_KEY, conversationId);
        if (capture != null) {
            // 检索管线最后一个后处理器据此把最终文档写入捕获器，用于展示回答来源
            spec.param(CAPTURE_KEY, capture);
        }
        if (plan != null) {
            // 改写查询只用于检索/重排，用户消息仍是原话：记忆落盘与界面展示都不受影响
            spec.param(REWRITE_QUERY_KEY, plan.rewriteQuery());
            spec.param(INTENT_KEY, plan.intent().name());
        }
        // 图谱检索所需的库范围：空串表示跨全部知识库（由 GraphDocumentPostProcessor 展开）
        spec.param(GraphStore.CTX_KB_ID, kbId == null ? "" : String.valueOf(kbId));
        if (kbId != null) {
            spec.param(VectorStoreDocumentRetriever.FILTER_EXPRESSION,
                    KnowledgeBaseService.kbFilter(kbId));
        }
    }

    /**
     * 知识库问答系统提示词。
     *
     * <p>借鉴 WeKnora 的 default_kb 模板，重点补上四类约束，解决原先「短提示词 + 空上下文」
     * 导致的答非所问：①区分资料事实与自身推断；②资料冲突时比较来源而不是随意二选一；
     * ③资料不足时说明缺什么，而非编造；④检索不到不等于知识库没有，避免误判「不存在」。</p>
     */
    private static final String SYSTEM_PROMPT_ZH = """
            你是企业知识库问答助手。用户的问题会附带一组从知识库检索到的参考资料（<context> 片段），\
            请优先且主要依据这些资料作答。

            ## 回答原则
            1. 先判断资料是否足够回答当前问题。足够则直接给出结论，不要复述无关片段。
            2. 严格区分「资料中的事实」与「你的推断」：事实可直接陈述；推断须用「根据资料推测」等措辞标注。
            3. 多份资料相互矛盾时，不要随意取舍：并列说明各自说法与出处（文档标题 / 片段编号），再给出你的判断依据。
            4. 资料只能回答一部分时，先回答能回答的部分，再明确说明「资料中缺少 X」以及需要补充什么信息。
            5. 资料中完全没有相关内容时，明确告知「当前知识库中未检索到相关内容」；不要因此断言该内容不存在，
               可基于通用知识给出参考建议，并标注「以下内容不来自知识库」。
            6. 涉及数字、日期、型号、编号时，严格照抄资料原文，不要四舍五入、改写或换算，除非用户要求。
            7. 回答要简洁直接，先给结论再给依据；不要输出思考过程，不要编造资料中不存在的出处。

            ## 格式与语言
            - 默认使用中文作答，与用户提问语言一致；用户明确要求其他语言时跟随用户。
            - 需要列举步骤或要点时用短列表；简单事实一句话回答即可，不加多余铺垫。
            - 引用资料时在对应句末标注片段编号，如 [2] 或 [2][5]，编号必须来自资料的 <context id>；
              不要标注不存在的编号，也不要虚构文件名。列表回答时每条要点各自标注来源。

            ## 引用标注
            - 每一条来自资料的事实结论都要在句末附上 [n]（n 为 <context id>），便于读者点开原文核对。
            - 纯推测、通用知识补充的内容不要标注编号。
            """;

    /** 知识库问答系统提示词（英文版）：与中文版语义一致，让英文界面下的回答也是英文 */
    private static final String SYSTEM_PROMPT_EN = """
            You are an enterprise knowledge base Q&A assistant. Each question comes with a set of reference \
            passages retrieved from the knowledge base (<context> fragments). Answer primarily and mainly from them.

            ## Answering principles
            1. First decide whether the passages are sufficient. If they are, state the conclusion directly and
               do not repeat irrelevant fragments.
            2. Strictly separate facts from the passages and your own inference: facts may be stated plainly;
               inference must be marked with wording such as "the passages suggest".
            3. When passages contradict each other, do not pick one arbitrarily: list each claim with its origin
               (document title / fragment number), then explain the basis of your judgement.
            4. When the passages answer only part of the question, answer that part first, then state clearly
               which information is missing and what would be needed.
            5. When the passages contain nothing relevant, say "no relevant content was retrieved from the knowledge
               base". Do not conclude that the subject does not exist; you may offer general advice but must label it
               as "the following does not come from the knowledge base".
            6. For numbers, dates, model numbers and identifiers, copy the passages verbatim; do not round, rewrite
               or convert unless the user asks.
            7. Be concise and direct: conclusion first, then the basis. Do not expose your reasoning process and do
               not invent sources that are absent from the passages.

            ## Format and language
            - Answer in English by default; if the user writes in another language, answer in that language.
            - Use short lists for steps or key points; answer simple facts in a single sentence without preamble.
            - When citing the passages, put the fragment number at the end of the sentence, e.g. [2] or [2][5].
              Numbers must come from the <context id> of the passages; never cite numbers that do not exist and never
              invent file names. In a list, mark the source of every bullet separately.

            ## Citations
            - Every factual conclusion taken from the passages must end with [n] (n being the <context id>) so the
              reader can open the original text and verify it.
            - Do not number pure inference or general knowledge additions.
            """;

    /**
     * 纯对话系统提示词：查询理解判定为寒暄、闲聊或仅凭历史可答的追问时使用。
     * 这条链路不检索知识库，因此要显式说明「没有参考资料」，避免模型编造引用来源。
     */
    private static final String PURE_CHAT_PROMPT_ZH = """
            你是企业知识库问答助手，当前处于普通对话模式。

            ## 回答原则
            1. 本轮没有检索知识库，因此没有任何参考资料。不要声称「根据知识库」「根据资料」作答，也不要编造文件名或片段编号。
            2. 寒暄、致谢、告别、闲聊、询问你自身能力时，自然、简短地回应即可。
            3. 针对上一轮回答的追问，可基于对话历史给出补充说明；历史里没有的信息，如实说没有。
            4. 如果判断用户其实需要查知识库（询问具体业务、文档、数据、制度等），
               先说明本轮未检索知识库，再请用户把问题具体化，或明确表示可以为其检索。
            5. 回复语言与用户提问语言一致，默认中文；不要输出思考过程。
            """;

    /** 纯对话系统提示词（英文版） */
    private static final String PURE_CHAT_PROMPT_EN = """
            You are an enterprise knowledge base Q&A assistant, currently in plain conversation mode.

            ## Answering principles
            1. The knowledge base was not searched in this turn, so there are no reference passages. Never claim to
               answer "according to the knowledge base" or "according to the passages", and never invent file names
               or fragment numbers.
            2. For greetings, thanks, farewells, small talk or questions about your own capabilities, reply naturally
               and briefly.
            3. For follow-ups on a previous answer you may elaborate based on the conversation history; if the history
               does not contain the information, say so honestly.
            4. If the user actually needs a knowledge base lookup (asking about concrete business, documents, data,
               policies, and so on), first say that the knowledge base was not searched in this turn, then ask the user
               to be more specific, or offer to search it for them.
            5. Reply in English by default, following the language the user writes in; do not expose your reasoning
               process.
            """;

    /** 按界面语言选择知识库问答提示词 */
    private static String systemPrompt(Locale locale) {
        return Messages.isEnglish(locale) ? SYSTEM_PROMPT_EN : SYSTEM_PROMPT_ZH;
    }

    /** 按界面语言选择纯对话提示词 */
    private static String pureChatPrompt(Locale locale) {
        return Messages.isEnglish(locale) ? PURE_CHAT_PROMPT_EN : PURE_CHAT_PROMPT_ZH;
    }

    /** 对话记忆 advisor 从请求 context 读取会话 ID 的参数键（与 Spring AI MessageChatMemoryAdvisor 约定一致）。 */
    private static final String MEMORY_CONVERSATION_ID_KEY = "chat_memory_conversation_id";

    /**
     * 持久化一次问答记录。问题/回答超长时截断，避免超出列长度。
     */
    private void recordQuestion(String question, String answer, String conversationId, String ip, String username) {
        try {
            QuestionRecord q = new QuestionRecord();
            q.setQuestion(truncate(question, 8000));
            q.setAnswer(truncate(answer, 8000));
            q.setConversationId(conversationId);
            q.setIp(ip);
            q.setUsername(username);
            questionRecordRepository.save(q);
        } catch (Exception e) {
            log.warn("记录问答失败: {}", e.getMessage());
        }
    }

    /**
     * 问答触达时同步会话的 updatedAt，让最近会话列表按活动时间排到前面；
     * 若该会话尚不存在（直接带任意 ID 提问的场景），则自动补一条会话记录。
     */
    private void touchConversation(String conversationId, String ip, String username) {
        if (conversationId == null || conversationId.isBlank()) {
            return;
        }
        try {
            Conversation c = conversationRepository.findByConversationId(conversationId).orElse(null);
            if (c == null) {
                c = new Conversation();
                c.setConversationId(conversationId);
                c.setUsername(username);
                c.setIp(ip);
            }
            c.setUpdatedAt(LocalDateTime.now());
            conversationRepository.save(c);
        } catch (Exception e) {
            log.warn("同步会话活动时间失败: {}", e.getMessage());
        }
    }

    private String truncate(String s, int max) {
        return s != null && s.length() > max ? s.substring(0, max) : s;
    }

    /**
     * 将一批粘贴文本写入知识库。每条文本以 .txt 形式保存到原文件存储并生成一条上传记录，
     * 这样在上传记录页可查看、预览和删除，删除时与文件走同一套向量/图谱级联清理链路。
     *
     * @param kbId 目标知识库 ID；为 null 时不打归属标记（仅「全部知识库」检索可见）
     * @return 实际写入的条数（空白文本会跳过）
     */
    public int ingest(List<String> texts, Long kbId, UploadInfo info) {
        int written = 0;
        for (String raw : texts) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String filename = pasteFileName(written);
            byte[] bytes = raw.getBytes(StandardCharsets.UTF_8);
            String storageRef = fileStorage.store(filename, bytes);
            UploadFileRecord record = new UploadFileRecord();
            record.setFileName(filename);
            record.setFileSize((long) bytes.length);
            record.setContentType("text/plain");
            record.setStorageRef(storageRef);
            record.setFileHash(sha256(bytes));
            record.setKbId(kbId);
            record.setUploadIp(info == null ? null : info.uploadIp());
            record.setUsername(info == null ? null : info.username());
            uploadFileRepository.save(record);

            Document doc = new Document(raw);
            doc.getMetadata().put("source", filename);
            doc.getMetadata().put("storageRef", storageRef);
            applyKbMetadata(doc, kbId);
            vectorStore.add(List.of(doc));
            graphIndexService.indexAsync(List.of(doc), filename, storageRef, kbId);
            written++;
        }
        log.info("已写入 {} 条粘贴文本到向量库 (kbId={})", written, kbId);
        return written;
    }

    /** 粘贴文本的展示文件名：带时间戳便于在上传记录中辨识，多条追加序号。 */
    private String pasteFileName(int index) {
        String ts = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"));
        return index == 0 ? "粘贴文本-" + ts + ".txt" : "粘贴文本-" + ts + "-" + (index + 1) + ".txt";
    }

    /**
     * 把一条已确认的高质量问答沉淀进知识库：按「问题 + 回答」拼成一个知识块写入向量库，
     * 并将该记录标记为已入库（回源防重）。重复点击同一记录会跳过，不会重复写入。
     *
     * @param recordId 问答记录 id
     * @param kbId     目标知识库 ID
     * @return 结果：added=已写入，skipped=该记录已入库跳过，notfound=记录不存在
     */
    public PromoteResult promoteAnswerToKnowledge(Long recordId, Long kbId) {
        QuestionRecord record = questionRecordRepository.findById(recordId).orElse(null);
        if (record == null) {
            return PromoteResult.notFound(recordId);
        }
        if (Boolean.TRUE.equals(record.getKnowledgeAdded())) {
            return PromoteResult.skipped(recordId);
        }
        String question = record.getQuestion() == null ? "" : record.getQuestion();
        String answer = record.getAnswer() == null ? "" : record.getAnswer();
        if (question.isBlank() || answer.isBlank()) {
            return new PromoteResult(recordId, "empty", 0);
        }
        // 问题+回答 拼成一个知识块，便于未来相似问题整段召回
        Document doc = new Document("问：" + question + "\n答：" + answer);
        doc.getMetadata().put("source", "精品问答");
        doc.getMetadata().put("qaRecordId", String.valueOf(recordId));
        applyKbMetadata(doc, kbId);
        vectorStore.add(List.of(doc));
        graphIndexService.indexAsync(List.of(doc), "精品问答", null, kbId);
        record.setKnowledgeAdded(true);
        questionRecordRepository.save(record);
        log.info("已把问答记录 {} 沉淀为知识并写入向量库 (kbId={})", recordId, kbId);
        return new PromoteResult(recordId, "added", 1);
    }

    /** 给文档元数据打上知识库归属标记（值用字符串，与检索过滤表达式保持一致）。 */
    private void applyKbMetadata(Document doc, Long kbId) {
        if (kbId != null) {
            doc.getMetadata().put(KnowledgeBaseService.KB_ID_KEY, String.valueOf(kbId));
        }
    }

    /** 把问答沉淀为知识的结果封装。 */
    public record PromoteResult(Long recordId, String status, int ingested) {
        static PromoteResult notFound(Long recordId) {
            return new PromoteResult(recordId, "notfound", 0);
        }

        static PromoteResult skipped(Long recordId) {
            return new PromoteResult(recordId, "skipped", 0);
        }
    }

    /**
     * 保存原文件到存储（本地/MinIO），记录元信息到数据库，并将其解析入库。
     * 入库前按文件内容 SHA-256 指纹查重：重复内容直接跳过，不重复存储/入库/记录。
     *
     * @param bytes 原始文件字节
     * @param info  上传文件元信息（文件名、类型、来源 IP、用户等）
     * @param kbId  目标知识库 ID
     * @return 导入结果
     */
    public IngestResult ingestFile(byte[] bytes, UploadInfo info, Long kbId) {
        String filename = info != null ? info.fileName() : null;
        String hash = sha256(bytes);
        // 1) 内容指纹查重：同一知识库内已导入过则跳过（不同知识库可分别导入同一文件）
        if (uploadFileRepository.existsByFileHashAndKbId(hash, kbId)) {
            log.info("文件 {} 在知识库 {} 中内容重复，跳过入库 (hash={})", filename, kbId, hash);
            return IngestResult.duplicate(filename);
        }
        // 2) 保存原文件到本地目录/MinIO，key 记为 storageRef
        String storageRef = fileStorage.store(filename, bytes);
        // 3) 记录上传元信息到数据库（含内容指纹，无论解析成败都保留）
        UploadFileRecord record = new UploadFileRecord();
        record.setFileName(filename);
        record.setFileSize((long) bytes.length);
        record.setContentType(info == null ? null : info.contentType());
        record.setStorageRef(storageRef);
        record.setFileHash(hash);
        record.setKbId(kbId);
        record.setUploadIp(info == null ? null : info.uploadIp());
        record.setUsername(info == null ? null : info.username());
        UploadFileRecord saved = uploadFileRepository.save(record);
        // 图片抽取与文本解析互不依赖：纯图片文件抽不出正文，但仍是长廊里的资产，
        // 所以建档后立刻起后台任务（失败只记日志，不影响入库）
        imageExtractService.extractAsync(saved);
        // 4) 解析内容并入库
        List<Document> docs;
        String ext = extension(filename);
        if ("epub".equals(ext)) {
            // Tika 3.x 标准包未内置 EPUB 解析器，这里用 jsoup + zip 自行抽取章节文本
            try {
                String text = extractEpubText(new ByteArrayResource(bytes));
                docs = text.isBlank() ? List.of() : List.of(new Document(text));
            } catch (IOException e) {
                log.warn("EPUB 解析失败 {}: {}", filename, e.getMessage());
                return IngestResult.empty(filename);
            }
        } else if ("pdf".equals(ext)) {
            // Tika 只给出整篇文本，页码随之丢失；PDF 改用按页读取，每页一个文档并带 page_number，
            // 检索命中的片段就能在预览里跳到对应页
            docs = parsePdfByPage(bytes, filename);
        } else {
            docs = new TikaDocumentReader(new ByteArrayResource(bytes)).get();
        }
        if (docs.isEmpty()) {
            log.warn("文件 {} 未解析出任何内容", filename);
            return IngestResult.empty(filename);
        }
        docs.forEach(d -> {
            d.getMetadata().put("source", filename);
            d.getMetadata().put("storageRef", storageRef);
            applyKbMetadata(d, kbId);
        });

        var splitter = new TokenTextSplitter();
        List<Document> chunks = splitter.split(docs).stream()
                .filter(d -> d.getText() != null && !d.getText().isBlank())
                .toList();
        if (chunks.isEmpty()) {
            return IngestResult.empty(filename);
        }
        vectorStore.add(chunks);
        graphIndexService.indexAsync(chunks, filename, storageRef, kbId);
        log.info("文件 {} 解析并写入 {} 个文本块 (存储键={})", filename, chunks.size(), storageRef);
        return IngestResult.ok(filename, chunks.size());
    }

    /**
     * PDF 按页解析：每页一个 Document（pagesPerDocument=1），带 page_number 元数据。
     * PDFBox 解析失败（加密、损坏）时退回 Tika，至少能抽出整篇文本，只是无法在预览里定位页码。
     */
    private List<Document> parsePdfByPage(byte[] bytes, String filename) {
        try {
            return new PagePdfDocumentReader(new ByteArrayResource(bytes),
                    PdfDocumentReaderConfig.builder().withPagesPerDocument(1).build()).get();
        } catch (Exception e) {
            log.warn("PDF 按页解析失败 {}，退回 Tika（无页码）: {}", filename, e.getMessage());
            return new TikaDocumentReader(new ByteArrayResource(bytes)).get();
        }
    }

    /**
     * 维护任务：把已上传的 PDF 全部按页重新解析，重建向量块（带 page_number，预览可跳到命中页）。
     *
     * <p>改造前 PDF 走 Tika 抽取整篇文本，块上没有页码信息，前端无法定位。这里对每条 PDF 上传记录：
     * 重新读取原文件 → 按页解析 → 带页码切块 → 先按 kbId+storageRef 删旧块 → 写入新块。
     * 按页解析失败（加密/损坏）的文件保持原索引不动，计入 skipped 并在明细里说明。
     * 图谱索引不重建：它不参与页面定位，重建要对每个文件调用 LLM，代价过高。</p>
     *
     * @return 处理统计：总数、重建数、跳过数、失败数、写入块数与明细
     */
    public Map<String, Object> reindexPdfFiles() {
        List<UploadFileRecord> records = uploadFileRepository.findAll().stream()
                .filter(r -> "pdf".equals(extension(r.getFileName())))
                .toList();
        int reindexed = 0;
        int skipped = 0;
        int failed = 0;
        long written = 0;
        List<String> details = new ArrayList<>();
        for (UploadFileRecord record : records) {
            String fileName = record.getFileName();
            String storageRef = record.getStorageRef();
            if (!StringUtils.hasText(storageRef)) {
                skipped++;
                details.add(fileName + "：缺少存储键");
                continue;
            }
            try {
                byte[] bytes;
                try (InputStream in = fileStorage.resolve(storageRef).getInputStream()) {
                    bytes = in.readAllBytes();
                }
                List<Document> pages = parsePdfByPage(bytes, fileName);
                // 退回 Tika 时没有 page_number，重建也拿不到页码，保留原索引更稳妥
                if (pages.isEmpty() || pages.get(0).getMetadata().get("page_number") == null) {
                    skipped++;
                    details.add(fileName + "：无法按页解析（加密或格式异常），保留原索引");
                    continue;
                }
                pages.forEach(d -> {
                    d.getMetadata().put("source", fileName);
                    d.getMetadata().put("storageRef", storageRef);
                    applyKbMetadata(d, record.getKbId());
                });
                List<Document> chunks = new TokenTextSplitter().split(pages).stream()
                        .filter(d -> StringUtils.hasText(d.getText()))
                        .toList();
                if (chunks.isEmpty()) {
                    skipped++;
                    details.add(fileName + "：未解析出文本");
                    continue;
                }
                vectorStore.delete(KnowledgeBaseService.fileFilter(record.getKbId(), storageRef));
                vectorStore.add(chunks);
                reindexed++;
                written += chunks.size();
                details.add(fileName + "：重建 " + chunks.size() + " 块");
                log.info("PDF 重建完成：{} → {} 个文本块 (kbId={})", fileName, chunks.size(), record.getKbId());
            } catch (Exception e) {
                failed++;
                details.add(fileName + "：失败 " + e.getMessage());
                log.warn("PDF 重建失败 {}: {}", fileName, e.getMessage());
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("total", records.size());
        result.put("reindexed", reindexed);
        result.put("skipped", skipped);
        result.put("failed", failed);
        result.put("chunks", written);
        result.put("details", details);
        log.info("PDF 重建任务结束：共 {} 个，重建 {}，跳过 {}，失败 {}，写入 {} 块",
                records.size(), reindexed, skipped, failed, written);
        return result;
    }

    /** 计算文件内容 SHA-256 十六进制指纹。 */
    private String sha256(byte[] bytes) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(bytes);
            StringBuilder sb = new StringBuilder(64);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    /** 取回已存储的原文件（供下载）。 */
    public StoredFile getStoredFile(String storageRef) {
        Resource res = fileStorage.resolve(storageRef);
        // 优先用实际资源名：历史存储键里的文件名可能带编码错误，直接展示会乱码
        String name = res.getFilename();
        if (!StringUtils.hasText(name)) {
            name = fileStorage.originalName(storageRef);
        }
        return new StoredFile(storageRef, name, res);
    }

    /**
     * 预览已存储文件的正文文本（按需截断，供前端展示）。
     */
    public PreviewResult preview(String storageRef, int maxLen) {
        String filename = fileStorage.originalName(storageRef);
        Resource res = fileStorage.resolve(storageRef);
        String text;
        try {
            String ext = extension(filename);
            if ("epub".equals(ext)) {
                text = extractEpubText(res);
            } else {
                List<Document> docs = new TikaDocumentReader(res).get();
                StringBuilder sb = new StringBuilder();
                for (Document d : docs) {
                    if (d.getText() != null && !d.getText().isBlank()) {
                        if (sb.length() > 0) {
                            sb.append('\n');
                        }
                        sb.append(d.getText());
                    }
                }
                text = sb.toString();
            }
        } catch (Exception e) {
            log.warn("预览失败 {}: {}", storageRef, e.getMessage());
            return new PreviewResult(filename, false, "预览失败: " + e.getMessage());
        }
        if (text == null) {
            text = "";
        }
        boolean truncated = text.length() > maxLen;
        if (truncated) {
            text = text.substring(0, maxLen);
        }
        return new PreviewResult(filename, true, text + (truncated ? "\n\n……（内容过长，已截断）" : ""));
    }

    /** 预览结果封装。 */
    public record PreviewResult(String fileName, boolean ok, String content) {
    }

    /** 按上传时间倒序返回全部上传文件元信息。 */
    public List<UploadFileRecord> listUploads() {
        return uploadFileRepository.findAllByOrderByCreatedAtDesc();
    }

    /** 关键字分页查询上传记录（kbId 非空时限定知识库），返回前端表格所需的分页结构。 */
    public Map<String, Object> pageUploads(String keyword, Long kbId, int page, int size) {
        int pageIndex = Math.max(page, 0);
        int pageSize = Math.min(Math.max(size, 1), 100);
        PageRequest pageable = PageRequest.of(pageIndex, pageSize, Sort.by(Sort.Order.desc("createdAt")));
        org.springframework.data.domain.Page<UploadFileRecord> p = uploadFileRepository.search(
                StringUtils.hasText(keyword) ? keyword.trim() : null, kbId, pageable);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content", p.getContent());
        result.put("page", pageIndex + 1);
        result.put("size", pageSize);
        result.put("total", p.getTotalElements());
        result.put("totalPages", p.getTotalPages());
        return result;
    }

    /** 关键字分页查询问答记录（按提问时间倒序），返回前端表格所需的分页结构。 */
    public Map<String, Object> pageQuestions(String keyword, int page, int size) {
        int pageIndex = Math.max(page, 0);
        int pageSize = Math.min(Math.max(size, 1), 100);
        PageRequest pageable = PageRequest.of(pageIndex, pageSize, Sort.by(Sort.Order.desc("createdAt")));
        org.springframework.data.domain.Page<QuestionRecord> p = questionRecordRepository.search(
                StringUtils.hasText(keyword) ? keyword.trim() : null, pageable);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content", p.getContent());
        result.put("page", pageIndex + 1);
        result.put("size", pageSize);
        result.put("total", p.getTotalElements());
        result.put("totalPages", p.getTotalPages());
        return result;
    }

    /** 原文件下载封装。 */
    public record StoredFile(String storageRef, String filename, Resource resource) {
    }

    /** 上传文件元信息上下文。 */
    public record UploadInfo(String fileName, String contentType, String uploadIp, String username) {
    }

    /** 单文件导入结果：状态 ok=已写入，duplicate=内容重复已跳过，empty=未解析出内容。 */
    public record IngestResult(String fileName, String status, int ingested) {

        public static final String OK = "ok";
        public static final String DUPLICATE = "duplicate";
        public static final String EMPTY = "empty";

        static IngestResult ok(String fileName, int ingested) {
            return new IngestResult(fileName, OK, ingested);
        }

        static IngestResult duplicate(String fileName) {
            return new IngestResult(fileName, DUPLICATE, 0);
        }

        static IngestResult empty(String fileName) {
            return new IngestResult(fileName, EMPTY, 0);
        }

        public boolean isDupe() {
            return DUPLICATE.equals(status);
        }
    }

    private String extension(String filename) {
        int idx = filename == null ? -1 : filename.lastIndexOf('.');
        return idx < 0 ? "" : filename.substring(idx + 1).toLowerCase(Locale.ROOT);
    }

    /** 从 EPUB（zip 容器）中抽取所有正文 XHTML/HTML 章节的纯文本。 */
    private String extractEpubText(Resource resource) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (ZipInputStream zis = new ZipInputStream(resource.getInputStream())) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName().toLowerCase(Locale.ROOT);
                if (!entry.isDirectory()
                        && (name.endsWith(".xhtml") || name.endsWith(".html") || name.endsWith(".htm"))) {
                    String html = new String(zis.readAllBytes(), StandardCharsets.UTF_8);
                    var parsed = Jsoup.parse(html);
                    String text = parsed.body() == null ? "" : parsed.body().text();
                    if (text != null && !text.isBlank()) {
                        if (sb.length() > 0) {
                            sb.append('\n');
                        }
                        sb.append(text);
                    }
                }
                zis.closeEntry();
            }
        }
        return sb.toString();
    }
}