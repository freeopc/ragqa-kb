package benguo.ragkb.controller;

import benguo.ragkb.config.RequireAdmin;
import benguo.ragkb.entity.KnowledgeBase;
import benguo.ragkb.service.KnowledgeBaseService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 知识库管理 REST 接口：多知识库的新建 / 列表 / 改名 / 删除。
 * 删除时连带清除该库的向量块与上传文件记录。
 */
@RestController
@RequestMapping("/api/rag/kbs")
@RequiredArgsConstructor
public class KnowledgeBaseController {

    private final KnowledgeBaseService knowledgeBaseService;

    /** 全部知识库（按创建顺序）。 */
    @GetMapping
    public List<KnowledgeBase> list() {
        return knowledgeBaseService.list();
    }

    /** 新建知识库（需管理登录）。 */
    @RequireAdmin
    @PostMapping
    public KnowledgeBase create(@RequestBody(required = false) Map<String, String> body) {
        return knowledgeBaseService.create(
                body == null ? null : body.get("name"),
                body == null ? null : body.get("description"));
    }

    /** 知识库功能配置（如删除开关 deleteEnabled），供前端控制按钮显隐。 */
    @GetMapping("/settings")
    public Map<String, Object> settings() {
        return knowledgeBaseService.settings();
    }

    /** 修改知识库名称/描述（需管理登录）。 */
    @RequireAdmin
    @PutMapping("/{id}")
    public KnowledgeBase update(@PathVariable Long id,
                                @RequestBody(required = false) Map<String, String> body) {
        return knowledgeBaseService.update(id,
                body == null ? null : body.get("name"),
                body == null ? null : body.get("description"));
    }

    /** 删除知识库（连带清除该库的向量块与上传记录，需管理登录）。 */
    @RequireAdmin
    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable Long id) {
        return knowledgeBaseService.delete(id);
    }
}