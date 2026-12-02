package benguo.ragkb.service;

import benguo.ragkb.config.Messages;
import benguo.ragkb.entity.KnowledgeBase;
import benguo.ragkb.entity.UploadFileRecord;
import benguo.ragkb.graph.GraphStore;
import benguo.ragkb.repository.UploadFileRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一次性清理：图谱中 storageRef 为空的旧粘贴文本节点。
 *
 * <p>改造前的粘贴文本写图谱时没有 storageRef/source。回填上传记录后，先把正文一致的旧图谱块
 * 补链到新记录的存储键（这样以后删除记录能连带清理），再把仍然无主的旧块删除。
 * 「精品问答」节点不参与清理，避免误删。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LegacyGraphCleanupService {

    /** 回填记录的上传人标记，用于识别由历史粘贴文本补建的记录 */
    private static final String BACKFILL_USER = "system-backfill";

    private final GraphStore graphStore;
    private final KnowledgeBaseService knowledgeBaseService;
    private final UploadFileRepository uploadFileRepository;
    private final FileStorageService fileStorage;
    /** 面向用户的提示文案（按请求语言本地化） */
    private final Messages messages;

    /**
     * 执行清理（可重复调用）。
     *
     * @param kbId 只清理指定知识库；为空时清理全部知识库
     * @return relinked=补链的图谱块数，documents=删除的旧图谱块数，entities=清理的孤儿实体数
     */
    public Map<String, Object> cleanup(Long kbId) {
        if (!graphStore.enabled()) {
            throw new IllegalStateException(messages.get("graph.disabled"));
        }
        List<KnowledgeBase> targets = knowledgeBaseService.list();
        if (kbId != null) {
            targets = targets.stream().filter(kb -> kbId.equals(kb.getId())).toList();
            if (targets.isEmpty()) {
                throw new IllegalArgumentException(messages.get("graph.kb.not-found", kbId));
            }
        }
        int relinked = 0;
        int processed = 0;
        long deletedDocs = 0;
        long deletedEntities = 0;
        for (KnowledgeBase kb : targets) {
            processed++;
            relinked += relinkBackfilled(kb.getId());
            Map<String, Object> cleared = graphStore.clearLegacyEmptyRef(kb.getId());
            deletedDocs += ((Number) cleared.getOrDefault("documents", 0)).longValue();
            deletedEntities += ((Number) cleared.getOrDefault("entities", 0)).longValue();
        }
        log.info("旧图谱块清理完成：补链 {} 个，删除旧块 {} 个，清理孤儿实体 {} 个", relinked, deletedDocs, deletedEntities);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("relinked", relinked);
        result.put("documents", deletedDocs);
        result.put("entities", deletedEntities);
        result.put("kbs", processed);
        return result;
    }

    /** 按回填记录的原文件内容，把同库内 storageRef 为空且正文一致的旧图谱块补链。 */
    private int relinkBackfilled(Long kbId) {
        int relinked = 0;
        for (UploadFileRecord record : uploadFileRepository.findByKbId(kbId)) {
            if (!BACKFILL_USER.equals(record.getUsername())
                    || !StringUtils.hasText(record.getStorageRef())) {
                continue;
            }
            try {
                String text = fileStorage.resolve(record.getStorageRef()).getContentAsString(StandardCharsets.UTF_8);
                relinked += graphStore.relinkEmptyRef(kbId, text, record.getStorageRef(), record.getFileName());
            } catch (Exception e) {
                log.warn("读取回填原文件 {} 失败，跳过补链: {}", record.getFileName(), e.getMessage());
            }
        }
        return relinked;
    }
}
