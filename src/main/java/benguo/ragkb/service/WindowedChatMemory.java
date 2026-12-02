package benguo.ragkb.service;

import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.ai.chat.messages.Message;
import org.springframework.util.Assert;

import java.util.ArrayList;
import java.util.List;

/**
 * 「窗口读、全量写」的对话记忆。
 *
 * <p>Spring AI 的 {@code MessageWindowChatMemory} 在写入时就把窗口外的消息裁掉，
 * 而这里的 {@link ChatMemoryRepository} 与前端历史会话共用同一张 chat_message 表，
 * 结果是为了控制模型 token 而裁掉的历史，也从前端会话记录里消失了。</p>
 *
 * <p>因此把「给模型看多少」与「存多少」拆开：<b>写</b>时全量落盘（历史会话可完整回看），
 * <b>读</b>时只返回最近 {@code maxMessages} 条（模型只看到最近几轮，避免长历史稀释当前问题）。
 * 与 WeKnora 的做法一致：服务端保留完整会话，送给模型的历史只取最近若干轮。</p>
 */
public class WindowedChatMemory implements ChatMemory {

    private final ChatMemoryRepository repository;
    private final int maxMessages;

    public WindowedChatMemory(ChatMemoryRepository repository, int maxMessages) {
        Assert.notNull(repository, "repository cannot be null");
        Assert.isTrue(maxMessages > 0, "maxMessages must be greater than 0");
        this.repository = repository;
        this.maxMessages = maxMessages;
    }

    @Override
    public void add(String conversationId, List<Message> messages) {
        Assert.hasText(conversationId, "conversationId cannot be null or empty");
        Assert.notNull(messages, "messages cannot be null");
        Assert.noNullElements(messages, "messages cannot contain null elements");
        List<Message> all = new ArrayList<>(repository.findByConversationId(conversationId));
        all.addAll(messages);
        repository.saveAll(conversationId, all);
    }

    @Override
    public List<Message> get(String conversationId) {
        Assert.hasText(conversationId, "conversationId cannot be null or empty");
        List<Message> all = repository.findByConversationId(conversationId);
        if (all.size() <= maxMessages) {
            return all;
        }
        return new ArrayList<>(all.subList(all.size() - maxMessages, all.size()));
    }

    @Override
    public void clear(String conversationId) {
        Assert.hasText(conversationId, "conversationId cannot be null or empty");
        repository.deleteByConversationId(conversationId);
    }
}
