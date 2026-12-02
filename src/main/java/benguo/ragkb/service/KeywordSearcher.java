package benguo.ragkb.service;

import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.filter.Filter;

import java.util.List;

/**
 * 关键词（全文）召回能力，用于与向量召回组成混合检索。
 * 当前由 MariaDB 向量库实现（进程内 Lucene 索引，CJK 二元组分词 + BM25）。
 */
public interface KeywordSearcher {

    /**
     * 按关键词命中程度召回文本块。
     *
     * @param query  用户问题（实现内部负责去标点/去停用词等轻量清洗）
     * @param topK   返回条数上限
     * @param filter 元数据过滤表达式（知识库范围），结构与向量召回保持一致
     * @return 按相关度降序的文本块；全文索引不可用时返回空列表
     */
    List<Document> search(String query, int topK, Filter.Expression filter);
}
