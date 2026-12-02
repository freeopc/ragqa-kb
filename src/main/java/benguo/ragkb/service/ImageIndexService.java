package benguo.ragkb.service;

import benguo.ragkb.entity.ImageAssetRecord;
import benguo.ragkb.repository.ImageAssetRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 图片入库：把 OCR 文本写成独立的向量块，让问答检索能命中图片。
 *
 * <p>每个图片块都带 {@code docType=image}、{@code storageRef=图片自身}、
 * {@code sourceStorageRef=原文档}，因此：
 * 前端点开来源直接看到图片本身，还能按原文档引用跳到 PDF 对应页；
 * 删除原文档时也能按 {@code sourceStorageRef} 精确清掉它抽出的图片块。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ImageIndexService {

    private final VectorStore vectorStore;
    private final ImageAssetRepository imageAssetRepository;

    /** 图片块类型标记：用于「重建图片索引」时整体清理，以及前端区分来源类型 */
    public static final String DOC_TYPE_KEY = "docType";
    public static final String DOC_TYPE_IMAGE = "image";

    /** 原文档存储引用：图片块记录它，便于删除与「查看原文」 */
    public static final String SOURCE_REF_KEY = "sourceStorageRef";

    /** 单张图的 OCR 文本入库上限，避免个别整页截图撑爆单块 */
    private static final int MAX_TEXT = 6000;

    /** 批量写入的块数：一次 embedding 过多容易超时，分批更稳 */
    private static final int BATCH = 32;

    /** 是否已有图片块（重建前用于判断） */
    public static Filter.Expression allImageFilter() {
        return new Filter.Expression(Filter.ExpressionType.EQ,
                new Filter.Key(DOC_TYPE_KEY), new Filter.Value(DOC_TYPE_IMAGE));
    }

    /** 某来源文档抽出的全部图片块 */
    public static Filter.Expression imageSourceFilter(String sourceStorageRef) {
        return new Filter.Expression(Filter.ExpressionType.EQ,
                new Filter.Key(SOURCE_REF_KEY), new Filter.Value(sourceStorageRef));
    }

    /**
     * 重建全部图片索引：先清掉旧的图片块，再把有 OCR 文本的图片重新写入。
     *
     * @return 写入块数
     */
    public int indexAll() {
        vectorStore.delete(allImageFilter());
        int total = writeAll(imageAssetRepository.findByOcrTextIsNotNull());
        log.info("图片索引重建完成：{} 张（有文字）写入向量库", total);
        return total;
    }

    /**
     * 单张图片入库：先删该图旧块再写新块，重复识别不会产生重复来源。
     * OCR 没有文字时不写入（并清掉可能存在的旧块）。
     */
    public void indexOne(ImageAssetRecord asset) {
        if (asset == null || asset.getId() == null) {
            return;
        }
        try {
            vectorStore.delete(new Filter.Expression(Filter.ExpressionType.EQ,
                    new Filter.Key("imageId"), new Filter.Value(String.valueOf(asset.getId()))));
            if (!StringUtils.hasText(asset.getOcrText())) {
                return;
            }
            vectorStore.add(List.of(toDocument(asset)));
        } catch (Exception e) {
            log.warn("图片入库失败 #{}: {}", asset.getId(), e.getMessage());
        }
    }

    /** OCR 任务结束后批量入库本次识别成功的图片（首次识别，无需先删旧块）。 */
    public int indexIds(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return 0;
        }
        List<ImageAssetRecord> assets = imageAssetRepository.findAllById(ids);
        return writeAll(assets);
    }

    /**
     * 重建某个来源文档的图片块：重抽图片后资产 id/storageRef 都会变，
     * 必须整组替换，否则会留下指向已删除图片的旧块。
     */
    public int reindexSource(String sourceStorageRef) {
        if (!StringUtils.hasText(sourceStorageRef)) {
            return 0;
        }
        vectorStore.delete(imageSourceFilter(sourceStorageRef));
        return writeAll(imageAssetRepository.findBySourceRef(sourceStorageRef));
    }

    private int writeAll(List<ImageAssetRecord> assets) {
        List<Document> buffer = new ArrayList<>(BATCH);
        int total = 0;
        for (ImageAssetRecord asset : assets) {
            if (!StringUtils.hasText(asset.getOcrText())) {
                continue;
            }
            buffer.add(toDocument(asset));
            if (buffer.size() >= BATCH) {
                vectorStore.add(buffer);
                total += buffer.size();
                buffer.clear();
            }
        }
        if (!buffer.isEmpty()) {
            vectorStore.add(buffer);
            total += buffer.size();
        }
        return total;
    }

    private Document toDocument(ImageAssetRecord asset) {
        int page = asset.getPageNumber() == null ? 0 : asset.getPageNumber();
        String place = page > 0 ? "第 " + page + " 页" : "";
        StringBuilder text = new StringBuilder();
        text.append("【图片文字】来源：").append(asset.getSourceName());
        if (!place.isEmpty()) {
            text.append(' ').append(place);
        }
        text.append('\n');
        String ocr = asset.getOcrText();
        text.append(ocr.length() <= MAX_TEXT ? ocr : ocr.substring(0, MAX_TEXT));

        Map<String, Object> metadata = new LinkedHashMap<>();
        // 只放原文档名：页码与「图片」标记由前端根据 page / image 字段渲染，避免重复显示
        metadata.put("source", asset.getSourceName());
        metadata.put("storageRef", asset.getStorageRef());
        metadata.put(SOURCE_REF_KEY, asset.getSourceRef());
        metadata.put(DOC_TYPE_KEY, DOC_TYPE_IMAGE);
        metadata.put("imageId", String.valueOf(asset.getId()));
        metadata.put("page_number", page);
        if (asset.getKbId() != null) {
            metadata.put(KnowledgeBaseService.KB_ID_KEY, String.valueOf(asset.getKbId()));
        }
        return new Document(text.toString(), metadata);
    }
}
