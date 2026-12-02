package benguo.ragkb.service;

import benguo.ragkb.config.Messages;
import benguo.ragkb.entity.ImageAssetRecord;
import benguo.ragkb.repository.ImageAssetRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 图片 OCR：调用阿里云百炼的 qwen-vl-ocr（OpenAI 兼容端点），把图片里的文字识别出来存进
 * {@code rag_image_asset.ocr_text}，让「图片长廊」可以按截图里的按钮/参数名搜索图片。
 *
 * <p>识别是显式触发的后台任务：一次只跑一个，前端轮询状态展示进度；
 * 未识别的记录保持 ocr_text = null，识别过但没文字的写空串，避免下次重复调用。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ImageOcrService {

    private final ImageAssetRepository imageAssetRepository;
    private final FileStorageService fileStorage;
    private final ImageIndexService imageIndexService;
    private final ObjectMapper objectMapper;
    /** 面向用户的提示文案（按请求语言本地化） */
    private final Messages messages;

    @Value("${rag.ocr.enabled:true}")
    private boolean enabled;

    @Value("${rag.ocr.base-url:https://dashscope.aliyuncs.com/compatible-mode}")
    private String baseUrl;

    @Value("${rag.ocr.api-key:}")
    private String apiKey;

    @Value("${rag.ocr.model:qwen-vl-ocr}")
    private String model;

    @Value("${rag.ocr.concurrency:4}")
    private int concurrency;

    /** OCR 结果最多保留的字符数，避免个别整页截图把列撑爆 */
    private static final int MAX_TEXT = 8000;

    private static final String PROMPT =
            "识别图片中的全部文字，按阅读顺序输出纯文本。不要翻译、不要总结、不要补充说明；"
                    + "如果没有文字，只回复空内容。";

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "image-ocr");
        t.setDaemon(true);
        return t;
    });

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicInteger done = new AtomicInteger();
    private final AtomicInteger failed = new AtomicInteger();
    /** 本轮识别出文字的图片 id：任务结束后统一写入向量库，问答检索才能命中 */
    private final java.util.Queue<Long> recognized = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private volatile int total;
    private volatile long startedAt;
    private volatile long finishedAt;
    private volatile String lastError;

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    /** 启动一次后台识别任务（limit > 0 时只处理前 limit 张，便于先小批量试跑）。 */
    public Map<String, Object> start(int limit) {
        if (!enabled) {
            throw new IllegalStateException(messages.get("ocr.disabled"));
        }
        if (!StringUtils.hasText(apiKey)) {
            throw new IllegalStateException(messages.get("ocr.no-key"));
        }
        if (!running.compareAndSet(false, true)) {
            throw new IllegalStateException(messages.get("ocr.busy"));
        }
        try {
            List<Long> ids = imageAssetRepository.findPendingIds();
            if (limit > 0 && ids.size() > limit) {
                ids = ids.subList(0, limit);
            }
            total = ids.size();
            done.set(0);
            failed.set(0);
            recognized.clear();
            lastError = null;
            startedAt = System.currentTimeMillis();
            finishedAt = 0;
            if (ids.isEmpty()) {
                running.set(false);
                finishedAt = System.currentTimeMillis();
                return status();
            }
            List<Long> queue = ids;
            executor.execute(() -> runJob(queue));
            log.info("图片 OCR 任务启动：待识别 {} 张，并发 {}", total, Math.max(concurrency, 1));
        } catch (RuntimeException e) {
            running.set(false);
            throw e;
        }
        return status();
    }

    /** 任务进度：未运行时也返回待识别数量，便于前端提示。 */
    public Map<String, Object> status() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("running", running.get());
        body.put("total", total);
        body.put("done", done.get());
        body.put("failed", failed.get());
        body.put("startedAt", startedAt);
        body.put("finishedAt", finishedAt);
        body.put("lastError", lastError);
        body.put("pending", imageAssetRepository.countByOcrTextIsNull());
        body.put("model", model);
        body.put("enabled", enabled);
        return body;
    }

    private void runJob(List<Long> ids) {
        int threads = Math.max(1, Math.min(concurrency, 8));
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<CompletableFuture<Void>> futures = ids.stream()
                    .map(id -> CompletableFuture.runAsync(() -> ocrOne(id), pool))
                    .toList();
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
        } catch (Exception e) {
            lastError = e.getMessage();
            log.warn("图片 OCR 任务异常: {}", e.getMessage());
        } finally {
            pool.shutdown();
            running.set(false);
            finishedAt = System.currentTimeMillis();
            int indexed = 0;
            try {
                indexed = imageIndexService.indexIds(new java.util.ArrayList<>(recognized));
            } catch (Exception e) {
                lastError = "图片入库失败：" + e.getMessage();
                log.warn("图片 OCR 后入库失败: {}", e.getMessage());
            }
            log.info("图片 OCR 任务结束：共 {} 张，成功 {}，失败 {}，入库 {}，耗时 {}s", total,
                    done.get(), failed.get(), indexed, (finishedAt - startedAt) / 1000);
        }
    }

    /** 识别单张图片；失败保持 ocr_text = null，下次触发时会重试。 */
    private void ocrOne(Long id) {
        try {
            ImageAssetRecord asset = imageAssetRepository.findById(id).orElse(null);
            if (asset == null || asset.getOcrText() != null) {
                return;
            }
            String ext = extension(asset.getFileName());
            if ("svg".equals(ext)) {
                // 矢量图没有位图内容，OCR 无意义；写空串标记已处理
                saveText(asset, "");
                done.incrementAndGet();
                return;
            }
            Resource res = fileStorage.resolve(asset.getStorageRef());
            if (!res.exists()) {
                failed.incrementAndGet();
                return;
            }
            byte[] data;
            try (InputStream in = res.getInputStream()) {
                data = in.readAllBytes();
            }
            String contentType = StringUtils.hasText(asset.getContentType())
                    ? asset.getContentType() : "image/png";
            String text = recognize(data, contentType);
            saveText(asset, text);
            if (StringUtils.hasText(text)) {
                recognized.add(id);
            }
            done.incrementAndGet();
        } catch (Exception e) {
            failed.incrementAndGet();
            lastError = e.getMessage();
            log.warn("图片 OCR 失败 #{}: {}", id, e.getMessage());
        }
    }

    private void saveText(ImageAssetRecord asset, String text) {
        asset.setOcrText(text == null ? "" : text);
        imageAssetRepository.save(asset);
    }

    /** 调用 qwen-vl-ocr：图片以 data URL 内联传入，返回识别文本。 */
    private String recognize(byte[] data, String contentType) throws Exception {
        String dataUrl = "data:" + contentType + ";base64,"
                + Base64.getEncoder().encodeToString(data);
        Map<String, Object> body = Map.of(
                "model", model,
                "temperature", 0,
                "messages", List.of(Map.of(
                        "role", "user",
                        "content", List.of(
                                Map.of("type", "image_url", "image_url", Map.of("url", dataUrl)),
                                Map.of("type", "text", "text", PROMPT)))));
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(trimTrailingSlash(baseUrl) + "/v1/chat/completions"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .timeout(Duration.ofSeconds(90))
                .POST(HttpRequest.BodyPublishers.ofString(
                        objectMapper.writeValueAsString(body), StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            String err = response.body() == null ? "" : response.body();
            throw new IllegalStateException("OCR 返回 " + response.statusCode() + ": "
                    + err.substring(0, Math.min(200, err.length())));
        }
        JsonNode root = objectMapper.readTree(response.body());
        JsonNode content = root.path("choices").path(0).path("message").path("content");
        String text = content.isTextual() ? content.asText() : "";
        if (!content.isTextual() && content.isArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode part : content) {
                sb.append(part.path("text").asText(""));
            }
            text = sb.toString();
        }
        return clean(text);
    }

    /** 去掉多余空白并截断，方便前端搜索与展示。 */
    private static String clean(String text) {
        if (text == null) {
            return "";
        }
        String s = text.replace("\r", "").replaceAll("\n{3,}", "\n\n").trim();
        return s.length() <= MAX_TEXT ? s : s.substring(0, MAX_TEXT);
    }

    private static String trimTrailingSlash(String s) {
        return s != null && s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    private static String extension(String name) {
        if (name == null) {
            return "";
        }
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase();
    }
}
