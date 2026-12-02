package benguo.ragkb.repository;

import benguo.ragkb.entity.Conversation;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * 会话仓库：按用户隔离查询会话列表（倒序），按会话 ID 查询单个会话。
 */
@Repository
public interface ConversationRepository extends JpaRepository<Conversation, Long> {

    List<Conversation> findByUsernameOrderByUpdatedAtDesc(String username);

    Optional<Conversation> findByConversationId(String conversationId);

    /** 按会话 ID 删除（派生删除查询在自身事务内运行，无需托管实体；避免跨事务对游离实体 remove 报错） */
    void deleteByConversationId(String conversationId);
}