package benguo.ragkb.repository;

import benguo.ragkb.entity.QuestionRecord;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

/**
 * 问答记录仓库：关键字分页查询，按提问时间倒序。
 */
@Repository
public interface QuestionRecordRepository extends JpaRepository<QuestionRecord, Long> {

    /**
     * 按问题/回答/用户/IP 关键字模糊匹配（不区分大小写），分页查询。
     * keyword 为空时返回全部记录。
     */
    @Query("""
            select q from QuestionRecord q
            where (:keyword is null or lower(q.question) like lower(concat('%', :keyword, '%'))
                       or lower(coalesce(q.answer, '')) like lower(concat('%', :keyword, '%'))
                       or lower(coalesce(q.username, '')) like lower(concat('%', :keyword, '%'))
                       or lower(coalesce(q.ip, '')) like lower(concat('%', :keyword, '%')))
            """)
    Page<QuestionRecord> search(@Param("keyword") String keyword, Pageable pageable);
}