package benguo.ragkb.service;

import benguo.ragkb.entity.ChatMessage;
import benguo.ragkb.repository.ChatMessageRepository;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 基于 JPA/SQLite 的 {@link ChatMemoryRepository} 实现：把对话消息持久化到
 * chat_message 表，使多会话记忆在应用重启后依然保留。配合 {@code MessageWindowChatMemory}
 * 使用，内存窗口负责给模型提供最近若干条，DB 负责落盘恢复。
 */
@Component
public class JpaChatMemoryRepository implements ChatMemoryRepository {

    private final ChatMessageRepository repo;

    public JpaChatMemoryRepository(ChatMessageRepository repo) {
        this.repo = repo;
    }

    @Override
    @Transactional(readOnly = true)
    public List<String> findConversationIds() {
        // 取所有会话 ID 的去重列表（按 created 排序以稳定输出）
        return repo.findAll().stream()
                .map(ChatMessage::getConversationId)
                .distinct()
                .collect(Collectors.toList());
    }

    @Override
    @Transactional(readOnly = true)
    public List<Message> findByConversationId(String conversationId) {
        return repo.findByConversationIdOrderByIdAsc(conversationId).stream()
                .map(JpaChatMemoryRepository::toMessage)
                .collect(Collectors.toList());
    }

    @Override
    @Transactional
    public void saveAll(String conversationId, List<Message> messages) {
        // 覆盖写之前先记下已有 assistant 消息的引用来源，按「类型+内容」回填，
        // 否则每次保存记忆都会把上次回答落盘的 sources 一并删掉。
        Map<String, String> sourcesByContent = repo.findByConversationIdOrderByIdAsc(conversationId).stream()
                .filter(e -> "assistant".equals(e.getType()) && e.getSources() != null)
                .collect(Collectors.toMap(e -> e.getType() + '\u0000' + e.getContent(),
                        ChatMessage::getSources, (a, b) -> a));
        // 全量覆盖写：先清空该会话原有消息，再落盘最新列表，保证与内存窗口一致
        repo.deleteByConversationId(conversationId);
        if (messages == null || messages.isEmpty()) {
            return;
        }
        List<ChatMessage> entities = new ArrayList<>(messages.size());
        for (Message m : messages) {
            ChatMessage e = new ChatMessage();
            e.setConversationId(conversationId);
            e.setType(m.getMessageType().getValue());
            e.setContent(m.getText() == null ? "" : m.getText());
            e.setSources(sourcesByContent.get(e.getType() + '\u0000' + e.getContent()));
            entities.add(e);
        }
        repo.saveAll(entities);
    }

    @Override
    @Transactional
    public void deleteByConversationId(String conversationId) {
        repo.deleteByConversationId(conversationId);
    }

    /** DB 实体转回 Spring AI Message */
    private static Message toMessage(ChatMessage e) {
        MessageType type = fromValue(e.getType());
        return switch (type) {
            case SYSTEM -> new SystemMessage(e.getContent());
            case ASSISTANT -> new AssistantMessage(e.getContent());
            default -> new UserMessage(e.getContent());
        };
    }

    private static MessageType fromValue(String value) {
        if (value == null) return MessageType.USER;
        try {
            return MessageType.fromValue(value);
        } catch (Exception ex) {
            return MessageType.USER;
        }
    }
}