package benguo.ragkb.service;

import benguo.ragkb.config.Messages;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * 服务器本地目录批量导入服务：
 * 扫描指定目录下满足扩展名条件的文件，异步逐个解析写入知识库，并对外提供进度查询。
 * 受两个开关约束：功能总开关 rag.dir-import.enabled（默认关闭）；
 * 导入路径白名单 rag.dir-import.base-dir（仅允许其自身及子目录）。
 */
@Slf4j
@Service
public class DirectoryImportService {

    /** 系统默认支持导入的扩展名（与上传白名单一致，MOBI/AZW 当前无可靠解析，自动跳过内容为空的文件） */
    private static final Set<String> DEFAULT_EXTS = Set.of(
            "pdf", "doc", "docx", "txt", "html", "htm", "md", "markdown",
            "mhtml", "mht", "chm", "ppt", "pptx", "xls", "xlsx", "xlsm", "csv", "epub");

    /** 功能总开关：false 时拒绝一切目录导入请求 */
    @Value("${rag.dir-import.enabled:false}")
    private boolean dirImportEnabled;

    /** 导入路径白名单：仅允许导入该绝对目录及其子目录 */
    @Value("${rag.dir-import.base-dir:}")
    private String dirImportBaseDir;

    private final RagService ragService;
    /** 面向用户的提示文案（按请求语言本地化） */
    private final Messages messages;

    /** 正在运行或已结束的导入任务，key 为 jobId */
    private final ConcurrentHashMap<String, JobProgress> jobs = new ConcurrentHashMap<>();

    private final ExecutorService executor = Executors.newCachedThreadPool(new ThreadFactory() {
        private final AtomicInteger seq = new AtomicInteger(1);

        @Override
        public Thread newThread(Runnable r) {
            return new Thread(r, "dir-import-" + seq.getAndIncrement());
        }
    });

    public DirectoryImportService(RagService ragService, Messages messages) {
        this.ragService = ragService;
        this.messages = messages;
    }

    /**
     * 目录导入功能的开放状态与白名单（供前端展示提示/禁用表单）。
     */
    public Map<String, Object> settings() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", dirImportEnabled);
        m.put("baseDir", StringUtils.hasText(dirImportBaseDir) ? dirImportBaseDir : "");
        return m;
    }

    /**
     * 校验目录并启动异步导入。
     *
     * @param dirPath    服务器绝对目录路径
     * @param extensions 扩展名过滤条件（小写、无点）；为空则用默认支持集合
     * @param recursive  是否递归子目录
     * @param kbId       目标知识库 ID（为 null 时不打归属标记）
     * @return 任务 ID，用于查询进度
     */
    public String start(String dirPath, List<String> extensions, boolean recursive, Long kbId) {
        ensureAllowed(dirPath);
        Path dir = Paths.get(dirPath);
        if (!Files.isDirectory(dir)) {
            throw new IllegalArgumentException(messages.get("dir.not-found", dirPath));
        }
        Set<String> exts = normalizeExts(extensions);
        List<Path> files = scan(dir, exts, recursive);

        String jobId = UUID.randomUUID().toString().replace("-", "");
        JobProgress p = new JobProgress(jobId, files.size());
        jobs.put(jobId, p);
        p.setStatus("running");

        executor.submit(() -> run(jobId, files, kbId));
        log.info("目录导入任务 {} 启动，共 {} 个文件（{}，kbId={}）", jobId, files.size(), dirPath, kbId);
        return jobId;
    }

    /**
     * 功能开关与路径白名单双重校验：
     * 1) 功能未开放时直接拒绝；
     * 2) 导入目录必须是白名单 base-dir 自身或其子目录（Path.startsWith 按路径段判断，
     *    天然避免 /data/knowledge2 这类前缀绕过的路径穿越）。
     */
    private void ensureAllowed(String dirPath) {
        if (!dirImportEnabled) {
            throw new IllegalStateException(messages.get("dir.import.disabled"));
        }
        if (StringUtils.hasText(dirImportBaseDir)) {
            Path base = Paths.get(dirImportBaseDir).toAbsolutePath().normalize();
            Path target = Paths.get(dirPath).toAbsolutePath().normalize();
            if (!target.startsWith(base)) {
                throw new IllegalArgumentException(messages.get("dir.import.outside-base", base));
            }
        }
    }

    /** 查询任务进度，任务不存在返回 null。 */
    public JobProgress get(String jobId) {
        return jobs.get(jobId);
    }

    private void run(String jobId, List<Path> files, Long kbId) {
        JobProgress p = jobs.get(jobId);
        for (Path file : files) {
            p.setCurrent(file.getFileName().toString());
            try {
                byte[] bytes = Files.readAllBytes(file);
                String ext = extOf(file.getFileName().toString());
                String contentType = contentTypeOf(file, bytes, ext);
                // 复用上传入库逻辑：保存原文件 + 记录元信息 + 解析入库，用户标记为 system
                RagService.IngestResult r = ragService.ingestFile(bytes,
                        new RagService.UploadInfo(file.getFileName().toString(), contentType, null, "system"),
                        kbId);
                if (r.isDupe()) {
                    p.incrementSkipped();
                    log.info("目录导入跳过重复文件 {}", file);
                } else if (r.ingested() > 0) {
                    p.incrementSuccess();
                } else {
                    p.incrementFailed(file.getFileName() + " 未解析出内容");
                }
            } catch (Exception e) {
                p.incrementFailed(file.getFileName() + " " + e.getMessage());
                log.warn("目录导入失败 {}: {}", file, e.getMessage());
            }
            p.incrementDone();
        }
        p.setStatus("finished");
        p.setFinishedAt(System.currentTimeMillis());
        log.info("目录导入任务 {} 完成：成功 {}，跳过重复 {}，失败 {}", jobId, p.getSuccess(), p.getSkipped(), p.getFailed());
    }

    /** 递归/平铺扫描目录，返回满足扩展名条件的文件（按名称排序）。 */
    private List<Path> scan(Path dir, Set<String> exts, boolean recursive) {
        List<Path> result = new ArrayList<>();
        try (Stream<Path> stream = Files.walk(dir, recursive ? Integer.MAX_VALUE : 1)) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> exts.contains(extOf(p.getFileName().toString())))
                    .sorted()
                    .forEach(result::add);
        } catch (IOException e) {
            throw new IllegalStateException(messages.get("dir.scan.failed", e.getMessage()), e);
        }
        return result;
    }

    private Set<String> normalizeExts(List<String> extensions) {
        if (extensions == null || extensions.isEmpty()) {
            return DEFAULT_EXTS;
        }
        Set<String> set = new LinkedHashSet<>();
        for (String raw : extensions) {
            String s = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
            if (s.startsWith(".")) {
                s = s.substring(1);
            }
            if (!s.isEmpty()) {
                set.add(s);
            }
        }
        return set.isEmpty() ? DEFAULT_EXTS : set;
    }

    private String extOf(String name) {
        int i = name == null ? -1 : name.lastIndexOf('.');
        return i < 0 ? "" : name.substring(i + 1).toLowerCase(Locale.ROOT);
    }

    /** 推断 content-type：优先操作系统探测，其次按扩展名兜底。 */
    private String contentTypeOf(Path file, byte[] bytes, String ext) {
        try {
            String ct = Files.probeContentType(file);
            if (ct != null) {
                return ct;
            }
        } catch (IOException ignored) {
            // 探测失败时走扩展名兜底
        }
        return switch (ext) {
            case "pdf" -> "application/pdf";
            case "txt", "md", "markdown" -> "text/plain";
            case "html", "htm" -> "text/html";
            case "doc" -> "application/msword";
            case "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "ppt" -> "application/vnd.ms-powerpoint";
            case "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation";
            case "xls" -> "application/vnd.ms-excel";
            case "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            case "xlsm" -> "application/vnd.ms-excel.sheet.macroEnabled.12";
            case "epub" -> "application/epub+zip";
            case "chm" -> "application/vnd.ms-htmlhelp";
            case "mhtml", "mht" -> "message/rfc822";
            default -> "application/octet-stream";
        };
    }

    /** 导入任务进度。 */
    public static class JobProgress {
        private final String jobId;
        private final int total;
        private final AtomicInteger done = new AtomicInteger();
        private final AtomicInteger success = new AtomicInteger();
        private final AtomicInteger failed = new AtomicInteger();
        private final AtomicInteger skipped = new AtomicInteger();
        private final List<String> errors = new ArrayList<>();
        private volatile String status = "pending";
        private volatile String current = "";
        private volatile long finishedAt = 0;

        public JobProgress(String jobId, int total) {
            this.jobId = jobId;
            this.total = total;
        }

        public String getJobId() { return jobId; }

        public int getTotal() { return total; }

        public int getDone() { return done.get(); }

        public int getSuccess() { return success.get(); }

        public int getFailed() { return failed.get(); }

        public int getSkipped() { return skipped.get(); }

        public String getStatus() { return status; }

        public void setStatus(String status) { this.status = status; }

        public String getCurrent() { return current; }

        public void setCurrent(String current) { this.current = current; }

        public long getFinishedAt() { return finishedAt; }

        public void setFinishedAt(long finishedAt) { this.finishedAt = finishedAt; }

        /** 进度 0~100 */
        public int getPercent() {
            if (total <= 0) {
                return finishedAt > 0 ? 100 : 0;
            }
            return Math.min(100, (int) ((double) done.get() / total * 100));
        }

        public List<String> getErrors() {
            synchronized (errors) {
                return new ArrayList<>(errors);
            }
        }

        void incrementDone() { done.incrementAndGet(); }

        void incrementSuccess() { success.incrementAndGet(); }

        void incrementSkipped() { skipped.incrementAndGet(); }

        void incrementFailed(String msg) {
            failed.incrementAndGet();
            synchronized (errors) {
                if (errors.size() < 100) {
                    errors.add(msg);
                }
            }
        }
    }
}