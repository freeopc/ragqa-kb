package benguo.ragkb.repository;

import benguo.ragkb.entity.KnowledgeBase;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * 知识库仓库。
 */
@Repository
public interface KnowledgeBaseRepository extends JpaRepository<KnowledgeBase, Long> {

    /** 全部知识库（按创建顺序，默认库最先） */
    List<KnowledgeBase> findAllByOrderByIdAsc();

    Optional<KnowledgeBase> findByName(String name);

    boolean existsByName(String name);
}