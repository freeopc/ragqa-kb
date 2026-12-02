package benguo.ragkb.service;

import benguo.ragkb.config.HybridRetrievalProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.retrieval.search.DocumentRetriever;
import org.springframework.ai.rag.retrieval.search.VectorStoreDocumentRetriever;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.ai.vectorstore.filter.FilterExpressionTextParser;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 混合检索器：向量召回 + 关键词全文召回，用 RRF 融合后交给重排器。
 *
 * <p>替换默认的 {@link VectorStoreDocumentRetriever}。两路召回各自取候选池，
 * RRF 只按名次计分（score = Σ weight / (k + rank)），因此余弦相似度与全文相关度
 * 的分数尺度差异不影响融合结果；融合后再按 {@code rag.hybrid.fuse-top-k} 截断，
 * 由重排器做精排。</p>
 *
 * <p>关键词召回不可用时（如 sqlite/pgvector 模式、全文索引创建失败）自动退化为纯向量召回，
 * 问答链路行为与改造前一致。</p>
 */
@Slf4j
public class HybridDocumentRetriever implements DocumentRetriever {

    /** 关键词查询扩展最多生成的变体数（含原查询），变体越多全文检索开销越大。 */
    private static final int MAX_KEYWORD_VARIANTS = 3;

    /** 引号、书名号、括号内的短语：通常正是用户想查的实体名或文档标题。 */
    private static final java.util.regex.Pattern QUOTED = java.util.regex.Pattern.compile(
            "(?:\"|“|「|『|《|')([^\"“”「」『』《》']{2,40})(?:\"|”|」|』|》|')");

    /** 疑问词与客套语：对 BM25 没有区分度，去掉后剩下的才是真正的检索词。 */
    private static final java.util.regex.Pattern QUESTION_WORDS = java.util.regex.Pattern.compile(
            "请问|麻烦|帮我|帮忙|我想知道|想知道|查询一下|查一下|查找|搜索|"
                    + "是什么|有哪些|有什么|怎么样|怎么|如何|为什么|为何|多少|是否|"
                    + "介绍一下|简述一下|解释一下|介绍|简述|概述|讲解|解释|列举|讲讲|"
                    + "能不能|可不可以|吗|呢|吧|一下");

    private final VectorStore vectorStore;
    private final KeywordSearcher keywordSearcher;
    private final HybridRetrievalProperties props;

    public HybridDocumentRetriever(VectorStore vectorStore, KeywordSearcher keywordSearcher,
                                   HybridRetrievalProperties props) {
        this.vectorStore = vectorStore;
        this.keywordSearcher = keywordSearcher;
        this.props = props;
    }

    @Override
    public List<Document> retrieve(Query query) {
        Filter.Expression filter = filterOf(query);
        // 检索用「查询理解」的改写结果：多轮对话里的「它 / 这个方案」已被消解成完整查询，
        // 用户原话仍保留在对话记忆里，不受影响。
        String text = retrievalText(query);
        List<Document> vectorHits = vectorSearch(text, filter);

        if (!props.isEnabled() || keywordSearcher == null) {
            return limit(vectorHits);
        }

        List<Document> keywordHits;
        try {
            keywordHits = keywordSearch(text, filter);
        } catch (Exception e) {
            // 关键词召回失败不能拖垮问答主链路，退化为纯向量结果
            log.warn("关键词召回失败，本次退化为纯向量检索: {}", e.getMessage());
            return limit(vectorHits);
        }
        if (keywordHits.isEmpty()) {
            return limit(vectorHits);
        }

        List<Document> fused = rrf(vectorHits, keywordHits);
        log.debug("混合检索: 向量{}条 + 关键词{}条 -> RRF融合{}条，最终取{}条",
                vectorHits.size(), keywordHits.size(), fused.size(), Math.min(fused.size(), props.getFuseTopK()));
        List<Document> result = limit(fused);
        log.debug("融合后候选来源: {}", sourcesOf(result));
        return result;
    }

    /** 优先用查询理解产出的改写查询；没有时退回原始问题。 */
    private static String retrievalText(Query query) {
        Object rewrite = query.context().get(RagService.REWRITE_QUERY_KEY);
        if (rewrite != null && StringUtils.hasText(rewrite.toString())) {
            return rewrite.toString();
        }
        return query.text();
    }

    /**
     * 关键词召回 + 本地查询扩展。
     *
     * <p>借鉴 WeKnora 的 QueryExpansion：把长问题切成若干关键词变体（去掉「请问 / 是什么」等
     * 疑问词、抽取引号内的短语、按标点分段），每个变体单独跑一次全文检索，再按 RRF 合并候选池。
     * 长问句直接丢给 BM25 时，疑问词与被疑问词稀释了关键词项的贡献；拆成短变体后
     * 编号、型号、专有名词的命中率明显提升。</p>
     */
    private List<Document> keywordSearch(String text, Filter.Expression filter) {
        List<List<Document>> pools = new ArrayList<>();
        for (String variant : keywordVariants(text)) {
            try {
                List<Document> hits = keywordSearcher.search(variant, props.getKeywordTopK(), filter);
                if (hits != null && !hits.isEmpty()) {
                    pools.add(hits);
                }
            } catch (Exception e) {
                log.debug("关键词变体「{}」召回失败: {}", variant, e.getMessage());
            }
        }
        if (pools.isEmpty()) {
            return List.of();
        }
        if (pools.size() == 1) {
            return pools.get(0);
        }
        Map<String, Document> byId = new LinkedHashMap<>();
        Map<String, Double> scores = new HashMap<>();
        for (List<Document> pool : pools) {
            addRanks(pool, 1.0, byId, scores);
        }
        List<Document> merged = new ArrayList<>(byId.values());
        merged.sort(Comparator.comparingDouble((Document d) -> scores.getOrDefault(d.getId(), 0.0)).reversed());
        int top = Math.max(props.getKeywordTopK(), 1);
        return merged.size() <= top ? merged : merged.subList(0, top);
    }

    /** 生成最多 {@link #MAX_KEYWORD_VARIANTS} 个检索变体：原查询优先，其次短语/去疑问词/分段结果。 */
    private static List<String> keywordVariants(String text) {
        List<String> variants = new ArrayList<>();
        if (!StringUtils.hasText(text)) {
            return variants;
        }
        String original = text.trim();

        List<String> candidates = new ArrayList<>();
        // 1) 去掉疑问词与客套语后的核心查询优先：像「介绍一下集合」里的「介绍」在与正文无关的
        // 语料（如资治通鉴）中也会命中大量碎片，原句不再作为检索词，只保留去掉客套语后的核心词
        String stripped = QUESTION_WORDS.matcher(original).replaceAll(" ").replaceAll("\\s+", " ").trim();
        if (StringUtils.hasText(stripped)) {
            candidates.add(stripped);
        }
        // 2) 引号/书名号/括号里的内容通常是用户真正想查的实体或标题
        java.util.regex.Matcher quoted = QUOTED.matcher(original);
        while (quoted.find()) {
            candidates.add(quoted.group(1));
        }
        // 3) 按标点/分隔符切段，取较长的段作为独立关键词
        for (String part : original.split("[,，。;；、/|｜？?！!\\n]+")) {
            String p = part.trim();
            if (p.length() >= 2) {
                candidates.add(p);
            }
        }

        for (String candidate : candidates) {
            if (variants.size() >= MAX_KEYWORD_VARIANTS) {
                break;
            }
            String c = candidate == null ? "" : candidate.trim();
            // 仍含疑问词/客套语的变体（典型是未清洗的原句）跳过：这些词在任何语料里都常见，
            // 单独检索会把资治通鉴这类无关库的大批碎片拉进候选池
            if (c.length() >= 2 && !QUESTION_WORDS.matcher(c).find() && !variants.contains(c)) {
                variants.add(c);
            }
        }
        // 兜底：核心词被全部剔除（例如整句都是疑问词）时仍用原句检索
        if (variants.isEmpty() && original.length() >= 2) {
            variants.add(original);
        }
        return variants;
    }

    private static List<String> sourcesOf(List<Document> docs) {
        return docs.stream()
                .map(d -> String.valueOf(d.getMetadata().getOrDefault("source", "?")))
                .distinct()
                .toList();
    }

    private List<Document> vectorSearch(String text, Filter.Expression filter) {
        SearchRequest request = SearchRequest.builder()
                .query(text)
                .filterExpression(filter)
                .similarityThreshold(props.getVectorThreshold())
                .topK(props.getVectorTopK())
                .build();
        List<Document> hits = vectorStore.similaritySearch(request);
        return hits == null ? List.of() : hits;
    }

    /**
     * Reciprocal Rank Fusion：同一文档在两路召回中的名次折算成分数后相加。
     * 向量结果作为主文档（保留其元数据），关键词结果仅补充向量没召回的部分。
     *
     * <p>关键点：每一路先在「本路候选池」内把名次分归一化到 [0, weight]，
     * 否则两路候选池都取满 topK 时，高权重那一路的最后一名也会高于另一路的第一名
     * （0.7/(60+20) &gt; 0.3/(60+1)），关键词召回等于永远进不了融合结果。</p>
     */
    private List<Document> rrf(List<Document> vectorHits, List<Document> keywordHits) {
        Map<String, Document> byId = new LinkedHashMap<>();
        Map<String, Double> scores = new HashMap<>();
        addRanks(vectorHits, props.getVectorWeight(), byId, scores);
        addRanks(keywordHits, props.getKeywordWeight(), byId, scores);

        List<Document> ranked = new ArrayList<>(byId.values());
        ranked.sort(Comparator.comparingDouble((Document d) -> scores.getOrDefault(d.getId(), 0.0)).reversed());
        return ranked;
    }

    /** 单路名次分：weight/(k+rank)，再按本路最高分/最低分归一化到 [0, weight]。 */
    private void addRanks(List<Document> docs, double weight,
                          Map<String, Document> byId, Map<String, Double> scores) {
        int n = docs.size();
        if (n == 0) {
            return;
        }
        int k = Math.max(props.getRrfK(), 1);
        double best = weight / (k + 1);
        double worst = weight / (k + n);
        double span = best - worst;
        for (int i = 0; i < n; i++) {
            Document doc = docs.get(i);
            byId.putIfAbsent(doc.getId(), doc);
            double raw = weight / (k + i + 1);
            double norm = span > 0 ? (raw - worst) / span * weight : weight;
            scores.merge(doc.getId(), norm, Double::sum);
        }
    }

    private List<Document> limit(List<Document> documents) {
        int top = Math.max(props.getFuseTopK(), 1);
        return documents.size() <= top ? documents : documents.subList(0, top);
    }

    /**
     * 取本次请求的元数据过滤表达式。与 {@link VectorStoreDocumentRetriever} 一致：
     * 优先用请求 context 中的 FILTER_EXPRESSION（可能是表达式对象，也可能是其字符串形式）。
     */
    private Filter.Expression filterOf(Query query) {
        Object raw = query.context().get(VectorStoreDocumentRetriever.FILTER_EXPRESSION);
        if (raw instanceof Filter.Expression expression) {
            return expression;
        }
        if (raw != null && StringUtils.hasText(raw.toString())) {
            return new FilterExpressionTextParser().parse(raw.toString());
        }
        return null;
    }
}
