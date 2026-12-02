package benguo.ragkb.controller;

import benguo.ragkb.config.RequireAdmin;
import benguo.ragkb.entity.ImageAssetRecord;
import benguo.ragkb.repository.ImageAssetRepository;
import benguo.ragkb.service.ImageExtractService;
import benguo.ragkb.service.ImageOcrService;
import benguo.ragkb.service.ImageIndexService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 图片长廊：浏览文档解析时抽取的图片，支持关键字与来源文档筛选。
 */
@RestController
@RequestMapping("/api/rag/images")
@RequiredArgsConstructor
@Slf4j
public class ImageGalleryController {

    private final ImageAssetRepository imageAssetRepository;
    private final ImageExtractService imageExtractService;
    private final ImageOcrService imageOcrService;
    private final ImageIndexService imageIndexService;

    /**
     * 分页查询图片资产。
     *
     * @param kbId      知识库 ID，为空时查全部
     * @param keyword   关键字（匹配来源文档名或图片名）
     * @param sourceRef 来源文档存储键，用于只看某一份文档的图片
     */
    @GetMapping
    public Map<String, Object> list(@RequestParam(required = false) Long kbId,
                                    @RequestParam(defaultValue = "") String keyword,
                                    @RequestParam(defaultValue = "") String sourceRef,
                                    @RequestParam(defaultValue = "1") int page,
                                    @RequestParam(defaultValue = "30") int size) {
        String kw = StringUtils.hasText(keyword) ? keyword.trim() : null;
        // 按空格拆词后逐词 AND：OCR 文本里换行/空格不稳定，整串匹配会漏掉「Trend Display」
        String[] words = kw == null ? new String[0] : kw.split("\\s+");
        String k1 = words.length > 0 ? words[0] : null;
        String k2 = words.length > 1 ? words[1] : null;
        String k3 = words.length > 2 ? words[2] : null;
        String k4 = words.length > 3 ? words[3] : null;
        String src = StringUtils.hasText(sourceRef) ? sourceRef : null;
        int pageIndex = Math.max(page - 1, 0);
        int pageSize = Math.min(Math.max(size, 1), 100);
        Page<ImageAssetRecord> result = imageAssetRepository.search(kbId, src, k1, k2, k3, k4,
                PageRequest.of(pageIndex, pageSize));
        List<Map<String, Object>> items = new ArrayList<>(result.getNumberOfElements());
        for (ImageAssetRecord a : result.getContent()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", a.getId());
            item.put("storageRef", a.getStorageRef());
            item.put("sourceRef", a.getSourceRef());
            item.put("sourceName", a.getSourceName());
            item.put("fileName", a.getFileName());
            item.put("page", a.getPageNumber());
            item.put("width", a.getWidth());
            item.put("height", a.getHeight());
            item.put("size", a.getFileSize());
            item.put("contentType", a.getContentType());
            items.add(item);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", items);
        body.put("total", result.getTotalElements());
        body.put("page", pageIndex + 1);
        body.put("size", pageSize);
        return body;
    }

    /** 来源文档聚合：画廊「来源文档」筛选下拉用。 */
    @GetMapping("/sources")
    public List<Map<String, Object>> sources(@RequestParam(required = false) Long kbId) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (Object[] row : imageAssetRepository.sources(kbId)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("sourceRef", row[0]);
            item.put("sourceName", row[1] == null ? row[0] : row[1]);
            item.put("count", row[2]);
            items.add(item);
        }
        return items;
    }

    /**
     * 维护任务：对已上传文件重新抽取图片（存量回填）。
     * 可重复执行，每次都会先清掉该来源的旧图片再重抽。
     */
    @PostMapping("/maintenance/extract")
    @RequireAdmin
    public Map<String, Object> extract() {
        return imageExtractService.extractAll();
    }

    /**
     * 维护任务：对尚未识别的图片跑 OCR（后台执行，立即返回任务状态）。
     *
     * @param limit 只处理前 N 张，便于先小批量试跑；不传或 0 表示全部
     */
    @PostMapping("/maintenance/ocr")
    @RequireAdmin
    public Map<String, Object> ocr(@RequestParam(defaultValue = "0") int limit) {
        try {
            return imageOcrService.start(limit);
        } catch (IllegalStateException e) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    /** OCR 任务进度：done/total、失败数、剩余待识别数量。 */
    @GetMapping("/ocr-status")
    @RequireAdmin
    public Map<String, Object> ocrStatus() {
        return imageOcrService.status();
    }

    /**
     * 维护任务：把已识别文字的图片重新写入向量库（问答来源可直接命中图片）。
     * 新建/重建索引后可随时执行，内部会先清空旧图片块再写入，不会产生重复来源。
     */
    @PostMapping("/maintenance/reindex")
    @RequireAdmin
    public Map<String, Object> reindex() {
        return Map.of("indexed", imageIndexService.indexAll());
    }
}
