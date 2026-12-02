package benguo.ragkb.service;

import org.springframework.ai.document.Document;

import java.util.List;

/**
 * 单次问答的检索结果捕获器。
 *
 * <p>请求级对象：RagService 在发起问答时创建，并通过 advisor 参数放进检索上下文；
 * 检索管线的最后一个后处理器把「最终交给模型的文档」写进来，问答结束后由 RagService 读取，
 * 组装成回答引用的原文来源。这样不必依赖 Spring AI 内部上下文键，也不会被并发请求串扰。</p>
 */
public class RetrievalCapture {

    private volatile List<Document> documents = List.of();

    public void set(List<Document> documents) {
        this.documents = documents == null ? List.of() : List.copyOf(documents);
    }

    public List<Document> get() {
        return documents;
    }
}
