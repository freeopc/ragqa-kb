package benguo.ragkb.controller;

import benguo.ragkb.config.Messages;
import benguo.ragkb.config.RequireAdmin;
import benguo.ragkb.service.DirectoryImportService;
import benguo.ragkb.service.KnowledgeBaseService;
import benguo.ragkb.service.LegacyGraphCleanupService;
import benguo.ragkb.service.PasteBackfillService;
import benguo.ragkb.service.RagService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.AbstractResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRange;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * RAG 知识库问答 REST 接口。
 */
@RestController
@RequestMapping("/api/rag")
@RequiredArgsConstructor
@Slf4j
public class RagController {

    private final RagService ragService;
    private final DirectoryImportService directoryImportService;
    private final KnowledgeBaseService knowledgeBaseService;
    private final PasteBackfillService pasteBackfillService;
    private final LegacyGraphCleanupService legacyGraphCleanupService;
    private final benguo.ragkb.service.ChmService chmService;
    private final benguo.ragkb.service.XlsPreviewService xlsPreviewService;
    /** 面向用户的提示文案（按请求语言本地化） */
    private final Messages messages;

    @GetMapping("/chat")
    public Map<String, String> chat(@RequestParam String question,
                                    @RequestParam(required = false, defaultValue = "default") String conversationId,
                                    @RequestParam(required = false) Long kbId,
                                    HttpServletRequest request) {
        String ip = clientIp(request);
        String username = StringUtils.hasText(request.getHeader("X-User-Name"))
                ? request.getHeader("X-User-Name") : "anonymous";
        return Map.of("answer", ragService.ask(question, conversationId, ip, username, kbId));
    }

    /** 流式问答（SSE）：返回 Flux<String>，前端可首字即显示，避免长回答等待。 */
    @GetMapping(value = "/chat/stream", produces = org.springframework.http.MediaType.TEXT_EVENT_STREAM_VALUE)
    public reactor.core.publisher.Flux<String> chatStream(@RequestParam String question,
                                                          @RequestParam(required = false, defaultValue = "default") String conversationId,
                                                          @RequestParam(required = false) Long kbId,
                                                          @RequestParam(required = false) String lang,
                                                          HttpServletRequest request,
                                                          jakarta.servlet.http.HttpServletResponse response) {
        // 告知代理层不要缓冲 SSE 流，保证浏览器能逐字收到（否则 vite/http-proxy 会整块缓冲后一次性 flush）
        response.setHeader("X-Accel-Buffering", "no");
        response.setHeader("Cache-Control", "no-cache");
        // EventSource 不能自定义请求头，语言改由 lang 查询参数传入；
        // 提示词在 stream() 里同步拼装，所以这里设置线程本地 Locale 即可命中
        Locale locale = Messages.localeOf(lang);
        org.springframework.context.i18n.LocaleContextHolder.setLocale(locale);
        String ip = clientIp(request);
        String username = StringUtils.hasText(request.getHeader("X-User-Name"))
                ? request.getHeader("X-User-Name") : "anonymous";
        // 每个 token 包成 JSON（data:{"t":" 原token"}）下发：值以 { 开头，
        // 避免 EventSource 按 SSE 规范剥离 data: 值开头的一个空格，导致英文前导空格丢失（Idon'tknow.）。
        // 前端用 JSON.parse(e.data).t 还原。
        // 回答结束后另发一条 data:{"sources":[...]}，供前端展示「这段回答来自哪篇文章」。
        return ragService.stream(question, conversationId, ip, username, kbId)
                .map(ev -> ev.token() != null
                        ? wrapSsePayload(ev.token())
                        : wrapSourcesPayload(ev.sources()))
                // 响应已按 text/event-stream 建立，异常不能再走 @RestControllerAdvice 的 JSON 分支
                // （那样会因 No converter for Map with text/event-stream 变成 500）。这里在流内
                // 补发一条 {error:"..."} 后正常结束，前端据此提示失败原因。
                .onErrorResume(e -> {
                    log.error("流式问答失败: {}", e.toString(), e);
                    return reactor.core.publisher.Flux.just(wrapErrorPayload(messages.get(locale, "chat.failed")));
                });
    }

    /** 流内错误事件：与 token 一样包成 JSON，前端识别 error 字段后提示用户 */
    private static String wrapErrorPayload(String message) {
        try {
            return SSE_OM.writeValueAsString(java.util.Map.of("error", message));
        } catch (Exception e) {
            return "{\"error\":\"\"}";
        }
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper SSE_OM = new com.fasterxml.jackson.databind.ObjectMapper();

    private static String wrapSsePayload(String token) {
        try {
            return SSE_OM.writeValueAsString(java.util.Map.of("t", token));
        } catch (Exception e) {
            return "{\"t\":\"\"}";
        }
    }

    private static String wrapSourcesPayload(List<RagService.Source> sources) {
        try {
            return SSE_OM.writeValueAsString(java.util.Map.of("sources", sources));
        } catch (Exception e) {
            return "{\"sources\":[]}";
        }
    }

    @GetMapping("/stats")
    public Map<String, Object> stats() {
        return ragService.stats();
    }

    /**
     * 粘贴文本入库：每条文本保存为 .txt 原文件并生成上传记录，可在「上传记录」页查看与删除。
     *
     * @param kbId 目标知识库 ID
     */
    @PostMapping("/ingest")
    public Map<String, Object> ingest(@RequestBody Map<String, List<String>> body,
                                      @RequestParam(required = false) Long kbId,
                                      HttpServletRequest request) {
        List<String> texts = body.get("texts");
        if (texts == null || texts.isEmpty()) {
            return Map.of("ingested", 0);
        }
        String uploadIp = clientIp(request);
        String username = StringUtils.hasText(request.getHeader("X-User-Name"))
                ? request.getHeader("X-User-Name") : "anonymous";
        RagService.UploadInfo info = new RagService.UploadInfo(null, "text/plain", uploadIp, username);
        return Map.of("ingested", ragService.ingest(texts, kbId, info));
    }

    /**
     * 一次性回填：把改造前的历史粘贴文本补建成上传记录（可重复调用，已回填的不会重复建档）。
     */
    @PostMapping("/maintenance/backfill-paste")
    @RequireAdmin
    public Map<String, Object> backfillPaste() {
        return pasteBackfillService.backfill();
    }

    /**
     * 一次性清理：补链并删除图谱中 storageRef 为空的旧粘贴文本节点（诊断库与精品问答除外）。
     *
     * @param kbId 只清理指定知识库；为空时清理全部非诊断知识库
     */
    @PostMapping("/maintenance/cleanup-legacy-graph")
    @RequireAdmin
    public Map<String, Object> cleanupLegacyGraph(@RequestParam(required = false) Long kbId) {
        return legacyGraphCleanupService.cleanup(kbId);
    }

    /**
     * 维护任务：把已上传的 PDF 全部按页重新解析入库，使检索命中的片段带页码（预览可跳到对应页）。
     * 可重复执行：每次都会先删除该文件旧块再写入新块。
     */
    @PostMapping("/maintenance/reindex-pdf")
    @RequireAdmin
    public Map<String, Object> reindexPdf() {
        return ragService.reindexPdfFiles();
    }

    /**
     * 上传文档（PDF / Word / Text / HTML 等）解析后写入指定知识库。
     *
     * @param files 前端 el-upload 以字段名 files 上传的一个或多个文件
     * @param kbId  目标知识库 ID
     */
    @PostMapping("/upload")
    public Map<String, Object> upload(@RequestParam("files") MultipartFile[] files,
                                      @RequestParam(required = false) Long kbId,
                                      HttpServletRequest request) {
        if (files == null || files.length == 0) {
            return Map.of("ingested", 0, "size", 0);
        }
        String uploadIp = clientIp(request);
        String username = StringUtils.hasText(request.getHeader("X-User-Name"))
                ? request.getHeader("X-User-Name") : "anonymous";
        int total = 0;
        int size = 0;
        int skipped = 0;
        int failed = 0;
        for (MultipartFile file : files) {
            if (file.isEmpty()) {
                continue;
            }
            size++;
            try {
                RagService.UploadInfo info = new RagService.UploadInfo(
                        file.getOriginalFilename(), file.getContentType(), uploadIp, username);
                RagService.IngestResult r = ragService.ingestFile(file.getBytes(), info, kbId);
                total += r.ingested();
                if (r.isDupe()) {
                    skipped++;
                } else if (r.ingested() == 0) {
                    failed++;
                }
            } catch (Exception e) {
                log.warn("上传/入库失败 {}: {}", file.getOriginalFilename(), e.getMessage());
                failed++;
            }
        }
        return Map.of("ingested", total, "size", size, "skipped", skipped, "failed", failed);
    }

    /** 分页查询上传文件元信息（支持关键字与知识库过滤，按时间倒序）。 */
    @GetMapping("/uploads")
    public Map<String, Object> uploads(@RequestParam(defaultValue = "") String keyword,
                                       @RequestParam(required = false) Long kbId,
                                       @RequestParam(defaultValue = "1") int page,
                                       @RequestParam(defaultValue = "10") int size) {
        return ragService.pageUploads(keyword, kbId, Math.max(page - 1, 0), size);
    }

    /** 删除单条上传文件（连带清除其向量块、图谱、上传记录与原文件，需管理登录）。 */
    @RequireAdmin
    @DeleteMapping("/uploads/{id}")
    public Map<String, Object> deleteUpload(@PathVariable Long id) {
        return knowledgeBaseService.deleteUploadFile(id);
    }

    /** 分页查询问答记录（支持关键字，按提问时间倒序）。 */
    @GetMapping("/questions")
    public Map<String, Object> questions(@RequestParam(defaultValue = "") String keyword,
                                         @RequestParam(defaultValue = "1") int page,
                                         @RequestParam(defaultValue = "10") int size) {
        return ragService.pageQuestions(keyword, Math.max(page - 1, 0), size);
    }

    /**
     * 把一条已确认的高质量问答沉淀进知识库（问题+回答拼块写入向量库）。
     * 同一记录重复操作会跳过，返回 skipped。
     *
     * @param kbId 目标知识库 ID；不传时归入默认知识库
     */
    @PostMapping("/questions/{id}/to-knowledge")
    public Map<String, Object> toKnowledge(@PathVariable Long id,
                                           @RequestParam(required = false) Long kbId) {
        Long target = kbId != null ? kbId : knowledgeBaseService.resolveDefaultKbId();
        RagService.PromoteResult r = ragService.promoteAnswerToKnowledge(id, target);
        return Map.of("recordId", r.recordId(), "status", r.status(), "ingested", r.ingested());
    }

    /**
     * 导入服务器本地目录下满足扩展名条件的文件（异步）。
     * 成功后返回 jobId，前端通过 GET /api/rag/dir/import/{jobId} 轮询进度。
     * 功能未开放（403）或路径不在白名单内（400）时返回明确错误消息。
     */
    @PostMapping("/dir/import")
    public ResponseEntity<Map<String, Object>> dirImport(@RequestBody DirImportRequest req) {
        try {
            String jobId = directoryImportService.start(req.getPath(), req.getExtensions(),
                    Boolean.TRUE.equals(req.getRecursive()), req.getKbId());
            return ResponseEntity.ok(Map.of("jobId", jobId));
        } catch (IllegalStateException e) {
            // 功能开关未开放
            return ResponseEntity.status(403).body(Map.of("error", e.getMessage()));
        } catch (IllegalArgumentException e) {
            // 路径不在白名单内 / 目录不可读 / 扫描失败
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    /** 查询目录导入任务进度。 */
    @GetMapping("/dir/import/{jobId}")
    public ResponseEntity<DirectoryImportService.JobProgress> dirImportProgress(@PathVariable String jobId) {
        DirectoryImportService.JobProgress p = directoryImportService.get(jobId);
        if (p == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(p);
    }

    /** 目录导入功能的开放状态与路径白名单（前端据此禁用表单/提示）。 */
    @GetMapping("/dir/import/settings")
    public Map<String, Object> dirImportSettings() {
        return directoryImportService.settings();
    }

    /** 预览上传文件正文文本（按需截断）。 */
    @GetMapping("/file/{storageRef}/preview")
    public Map<String, Object> preview(@PathVariable String storageRef,
                                       @RequestParam(defaultValue = "20000") int maxLen) {
        RagService.PreviewResult r = ragService.preview(storageRef, maxLen);
        return Map.of("fileName", r.fileName(), "ok", r.ok(), "content", r.content());
    }

    /** 目录导入请求体。 */
    public static class DirImportRequest {
        private String path;
        private List<String> extensions;
        private Boolean recursive;
        /** 目标知识库 ID */
        private Long kbId;

        public String getPath() { return path; }

        public void setPath(String path) { this.path = path; }

        public List<String> getExtensions() { return extensions; }

        public void setExtensions(List<String> extensions) { this.extensions = extensions; }

        public Boolean getRecursive() { return recursive; }

        public void setRecursive(Boolean recursive) { this.recursive = recursive; }

        public Long getKbId() { return kbId; }

        public void setKbId(Long kbId) { this.kbId = kbId; }
    }

    /** 取真实客户端 IP（兼容代理转发）。 */
    private String clientIp(HttpServletRequest request) {
        String xff = request.getHeader("X-Forwarded-For");
        if (StringUtils.hasText(xff)) {
            int i = xff.indexOf(',');
            String first = i < 0 ? xff : xff.substring(0, i);
            if (StringUtils.hasText(first)) {
                return first.trim();
            }
        }
        return request.getRemoteAddr();
    }

    /**
     * 下载已保存的上传原文件。storageRef 由上传时写入向量库的元数据返回。
     */
    @GetMapping("/file/{storageRef}")
    public ResponseEntity<Resource> download(@PathVariable String storageRef) {
        RagService.StoredFile sf = ragService.getStoredFile(storageRef);
        String filename = sf.filename() != null ? sf.filename() : "download";
        String encoded = URLEncoder.encode(filename, StandardCharsets.UTF_8).replace("+", "%20");
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" + encoded + "\"; filename*=UTF-8''" + encoded)
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(sf.resource());
    }

    /**
     * 原文件内联预览：按扩展名返回正确的 Content-Type，并支持 HTTP Range。
     * PDF / 图片 / 音视频可直接在浏览器里渲染（大文件按需分段加载）。
     */
    @GetMapping("/file/{storageRef}/raw")
    public ResponseEntity<?> raw(@PathVariable String storageRef,
                                 @RequestHeader(value = HttpHeaders.RANGE, required = false) String rangeHeader) {
        RagService.StoredFile sf = ragService.getStoredFile(storageRef);
        Resource res = sf.resource();
        if (!res.exists()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("error", "原文件不存在，可能已被清理，请重新上传"));
        }
        String filename = sf.filename() != null ? sf.filename() : storageRef;
        MediaType type = contentTypeOf(filename);
        String disposition = inlineDisposition(filename);

        long length;
        try {
            length = res.contentLength();
        } catch (Exception e) {
            length = -1;
        }

        ResponseEntity.BodyBuilder full = ResponseEntity.ok()
                .contentType(type)
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition)
                .header(HttpHeaders.ACCEPT_RANGES, "bytes");
        if ("html".equals(type.getSubtype())) {
            // CSP sandbox：保持禁脚本、禁表单，站点不会被同源内容攻击。
            // allow-same-origin 让前端 iframe 能读取本文档做引用定位（否则文档是不透明源）。
            full.header("Content-Security-Policy",
                    "sandbox allow-same-origin; default-src 'none'; style-src 'unsafe-inline'");
        }
        if (!StringUtils.hasText(rangeHeader) || length <= 0) {
            return full.body(res);
        }

        HttpRange range;
        try {
            range = HttpRange.parseRanges(rangeHeader).get(0);
        } catch (Exception e) {
            // Range 头不合法（或服务器不支持分段）时退回整文件，保证预览不失败
            return full.body(res);
        }
        long start = range.getRangeStart(length);
        long end = range.getRangeEnd(length);
        long count = end - start + 1;
        return ResponseEntity.status(HttpStatus.PARTIAL_CONTENT)
                .contentType(type)
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition)
                .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                .header(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + length)
                .contentLength(count)
                .body(slice(res, start, count));
    }

    /**
     * 取文件的 [start, start+count) 字节片段。
     *
     * <p>不用 ResourceRegion：Spring 的消息转换器对带预设 Content-Type 的 ResourceRegion
     * 支持有限（text/plain 会报 No converter）。这里包成普通 Resource，由
     * ResourceHttpMessageConverter 直接写出，Content-Range 由调用方设置。</p>
     */
    private Resource slice(Resource source, long start, long count) {
        return new AbstractResource() {
            @Override
            public String getDescription() {
                return "byte range " + start + "-" + (start + count - 1);
            }

            @Override
            public InputStream getInputStream() throws IOException {
                InputStream in = source.getInputStream();
                long skipped = 0;
                while (skipped < start) {
                    long n = in.skip(start - skipped);
                    if (n <= 0) {
                        if (in.read() < 0) {
                            break;
                        }
                        n = 1;
                    }
                    skipped += n;
                }
                return new InputStream() {
                    private long remaining = count;

                    @Override
                    public int read() throws IOException {
                        if (remaining <= 0) {
                            return -1;
                        }
                        int b = in.read();
                        if (b >= 0) {
                            remaining--;
                        }
                        return b;
                    }

                    @Override
                    public int read(byte[] buf, int off, int len) throws IOException {
                        if (remaining <= 0) {
                            return -1;
                        }
                        int n = in.read(buf, off, (int) Math.min(len, remaining));
                        if (n > 0) {
                            remaining -= n;
                        }
                        return n;
                    }

                    @Override
                    public void close() throws IOException {
                        in.close();
                    }
                };
            }

            @Override
            public long contentLength() {
                return count;
            }
        };
    }

    /** 内联展示的文件名（中文按 RFC 5987 编码，避免乱码） */
    private String inlineDisposition(String filename) {
        String encoded = URLEncoder.encode(filename, StandardCharsets.UTF_8).replace("+", "%20");
        return "inline; filename=\"" + encoded + "\"; filename*=UTF-8''" + encoded;
    }

    /** Excel(.xls) 预览：POI 解析列宽/行高/字体/填充/边框/合并单元格，供前端按样式渲染。 */
    @GetMapping("/file/{storageRef}/xls-json")
    public Map<String, Object> xlsJson(@PathVariable String storageRef) {
        try {
            return xlsPreviewService.sheets(storageRef);
        } catch (Exception e) {
            log.warn("xls 样式解析失败 {}: {}", storageRef, e.getMessage());
            return Map.of("sheets", List.of(), "error", String.valueOf(e.getMessage()));
        }
    }

    /** CHM 预览：目录树（解析 CHM 自带的 hhc 目录，无 hhc 时退化为 HTML 文件列表）。 */
    @GetMapping("/file/{storageRef}/chm-toc")
    public Map<String, Object> chmToc(@PathVariable String storageRef) {
        try {
            return chmService.toc(storageRef);
        } catch (Exception e) {
            log.warn("CHM 目录解析失败 {}: {}", storageRef, e.getMessage());
            return Map.of("items", List.of(), "entry", "", "error", String.valueOf(e.getMessage()));
        }
    }

    /**
     * CHM 定位：在解包后的所有页面里搜索引用片段，返回首个命中页面的相对路径。
     * 前端拿到路径后切到该页，再做滚动与高亮；找不到时 path 为空。
     */
    @GetMapping("/file/{storageRef}/chm-locate")
    public Map<String, Object> chmLocate(@PathVariable String storageRef,
                                         @RequestParam(name = "q", required = false) String snippet) {
        try {
            String path = chmService.locate(storageRef, snippet);
            return Map.of("path", path == null ? "" : path);
        } catch (Exception e) {
            log.warn("CHM 片段定位失败 {}: {}", storageRef, e.getMessage());
            return Map.of("path", "");
        }
    }

    /**
     * CHM 预览：解包后的内部页面/资源。路径保持在 {@code /chm/} 之后，
     * 页面内的相对链接（如 images/x.png）会解析到同一前缀，图片与样式因此能正常加载。
     */
    @GetMapping("/file/{storageRef}/chm/**")
    public ResponseEntity<?> chmPage(@PathVariable String storageRef, HttpServletRequest request) {
        String path = "";
        try {
            String decoded = new java.net.URI(request.getRequestURI()).getPath();
            int idx = decoded.indexOf("/chm/");
            if (idx >= 0) {
                path = decoded.substring(idx + 5);
            }
            byte[] content = chmService.pageBytes(storageRef, path);
            String name = path.substring(path.lastIndexOf('/') + 1);
            MediaType type = contentTypeOf(name);
            ResponseEntity.BodyBuilder builder = ResponseEntity.ok()
                    .contentType(type)
                    .header(HttpHeaders.CONTENT_DISPOSITION, inlineDisposition(name));
            if ("html".equals(type.getSubtype())) {
                // CHM 页面常内嵌脚本，sandbox 禁执行；放开同源图片/样式，版式才完整。
                // allow-same-origin 让前端 iframe 能读取页面做引用定位（否则文档是不透明源）。
                builder.header("Content-Security-Policy",
                        "sandbox allow-same-origin; default-src 'none'; img-src * data:; style-src * 'unsafe-inline'; font-src *");
            }
            return builder.body(new org.springframework.core.io.ByteArrayResource(content));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("error", "CHM 页面不存在: " + path));
        }
    }

    /**
     * 按扩展名推断预览用的 Content-Type。
     * HTML/XML 等可执行内容一律按纯文本返回，避免上传文件在站点同源下执行脚本。
     */
    private MediaType contentTypeOf(String filename) {
        String name = filename == null ? "" : filename.toLowerCase(Locale.ROOT);
        int dot = name.lastIndexOf('.');
        String ext = dot >= 0 ? name.substring(dot + 1) : "";
        return switch (ext) {
            case "pdf" -> MediaType.APPLICATION_PDF;
            case "png" -> MediaType.IMAGE_PNG;
            case "jpg", "jpeg" -> MediaType.IMAGE_JPEG;
            case "gif" -> MediaType.IMAGE_GIF;
            case "bmp" -> MediaType.parseMediaType("image/bmp");
            case "webp" -> MediaType.parseMediaType("image/webp");
            case "svg" -> MediaType.parseMediaType("image/svg+xml");
            case "mp3" -> MediaType.parseMediaType("audio/mpeg");
            case "wav" -> MediaType.parseMediaType("audio/wav");
            case "ogg", "oga" -> MediaType.parseMediaType("audio/ogg");
            case "m4a" -> MediaType.parseMediaType("audio/mp4");
            case "flac" -> MediaType.parseMediaType("audio/flac");
            case "mp4" -> MediaType.parseMediaType("video/mp4");
            case "webm" -> MediaType.parseMediaType("video/webm");
            case "mov" -> MediaType.parseMediaType("video/quicktime");
            case "mkv" -> MediaType.parseMediaType("video/x-matroska");
            case "avi" -> MediaType.parseMediaType("video/x-msvideo");
            case "csv" -> MediaType.parseMediaType("text/csv;charset=UTF-8");
            case "css" -> MediaType.parseMediaType("text/css;charset=UTF-8");
            case "xls" -> MediaType.parseMediaType("application/vnd.ms-excel");
            case "xlsx" -> MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
            case "xlsm" -> MediaType.parseMediaType("application/vnd.ms-excel.sheet.macroEnabled.12");
            case "txt", "log", "md", "markdown", "json", "xml", "yml", "yaml",
                 "ini", "conf", "properties", "sql", "java", "py", "js", "ts", "sh", "bat"
                    -> MediaType.parseMediaType("text/plain;charset=UTF-8");
            // HTML 交给浏览器渲染（前端用 sandbox iframe 承载），并配合 CSP sandbox 禁止脚本执行
            case "html", "htm" -> MediaType.parseMediaType("text/html;charset=UTF-8");
            default -> MediaType.APPLICATION_OCTET_STREAM;
        };
    }
}