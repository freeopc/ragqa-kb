package benguo.ragkb.repository;

import benguo.ragkb.entity.ChatMessage;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * 会话消息仓库：按会话查询历史消息（正序）、清理会话消息。
 */
@Repository
public interface ChatMessageRepository extends JpaRepository<ChatMessage, Long> {

    List<ChatMessage> findByConversationIdOrderByIdAsc(String conversationId);

    void deleteByConversationId(String conversationId);

    /** 取某会话中最后一条指定类型的消息（用于给刚生成的回答补写引用来源）。 */
    ChatMessage findTopByConversationIdAndTypeOrderByIdDesc(String conversationId, String type);
}