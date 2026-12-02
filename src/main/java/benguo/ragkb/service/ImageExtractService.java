package benguo.ragkb.service;

import benguo.ragkb.entity.ImageAssetRecord;
import benguo.ragkb.entity.UploadFileRecord;
import benguo.ragkb.repository.ImageAssetRepository;
import benguo.ragkb.repository.UploadFileRepository;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.graphics.PDXObject;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 图片抽取：把文档里的图片取出来单独存为图片资产，供「图片长廊」集中浏览。
 *
 * <p>覆盖范围：PDF（按页抽 XObject，带页码）、Word/PPT/Excel（OOXML 的 media 目录）、
 * HTML（仅 data: URI 内嵌图）、CHM（解包目录里的图片）、以及直接上传的图片文件。
 * 只在本地解码，不调用任何模型，所以没有 OCR / 图片描述。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ImageExtractService {

    private final FileStorageService fileStorage;
    private final UploadFileRepository uploadFileRepository;
    private final ImageAssetRepository imageAssetRepository;
    private final ImageIndexService imageIndexService;
    private final ChmService chmService;

    private static final Set<String> IMAGE_EXT =
            Set.of("png", "jpg", "jpeg", "gif", "bmp", "webp", "svg");

    /** 过滤规则：长边下限（横幅 logo / 细长截图靠这条保留） */
    private static final int MIN_LONG_SIDE = 64;

    /** 短边下限（纯分隔线不要） */
    private static final int MIN_SHORT_SIDE = 8;

    /** 面积下限（工具条上的 24x24 图标靠这条挡掉） */
    private static final int MIN_AREA = 1024;

    /** 单张图片字节上限：过大的扫描图会拖慢长廊 */
    private static final int MAX_BYTES = 8 * 1024 * 1024;

    /** 单个文档最多抽取的图片数，避免超大 PDF 把库撑爆 */
    private static final int MAX_PER_SOURCE = 500;

    /** 后台抽取线程：上传后自动抽图，不阻塞上传响应 */
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "image-extract");
        t.setDaemon(true);
        return t;
    });

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    /** 上传后异步抽取（失败只记日志，不影响文档入库）。 */
    public void extractAsync(UploadFileRecord record) {
        if (record == null || !StringUtils.hasText(record.getStorageRef())) {
            return;
        }
        Long id = record.getId();
        executor.execute(() -> {
            try {
                extractOne(record);
            } catch (Exception e) {
                log.warn("图片抽取失败 #{} {}: {}", id, record.getFileName(), e.getMessage());
            }
        });
    }

    /**
     * 维护任务：对全部上传记录重新抽取图片。
     * 可重复执行：先删除该来源的旧图片资产与旧图片文件，再重新抽取。
     */
    public Map<String, Object> extractAll() {
        List<UploadFileRecord> records = uploadFileRepository.findAllByOrderByCreatedAtDesc();
        int files = 0;
        int images = 0;
        int skipped = 0;
        int failed = 0;
        List<Map<String, Object>> details = new ArrayList<>();
        for (UploadFileRecord record : records) {
            if (!StringUtils.hasText(record.getStorageRef())) {
                skipped++;
                continue;
            }
            files++;
            try {
                int n = extractOne(record);
                images += n;
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("fileName", record.getFileName());
                d.put("images", n);
                details.add(d);
            } catch (Exception e) {
                failed++;
                log.warn("图片抽取失败 {}: {}", record.getFileName(), e.getMessage());
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("total", records.size());
        result.put("files", files);
        result.put("images", images);
        result.put("skipped", skipped);
        result.put("failed", failed);
        result.put("details", details);
        log.info("图片抽取任务结束：文件 {} 个，图片 {} 张，跳过 {}，失败 {}", files, images, skipped, failed);
        return result;
    }

    /**
     * 抽取单个上传文件的图片并写入资产表。
     *
     * @return 本次新增的图片数
     */
    public synchronized int extractOne(UploadFileRecord record) throws Exception {
        String sourceRef = record.getStorageRef();
        String ext = extension(record.getFileName());
        Resource res = fileStorage.resolve(sourceRef);
        if (!res.exists()) {
            return 0;
        }
        List<Pending> pending = new ArrayList<>();
        if (IMAGE_EXT.contains(ext)) {
            // 图片文件本身就是一张资产：直接引用原存储键，不复制
            byte[] data = readAll(res);
            pending.add(new Pending(record.getFileName(), data, 0));
        } else if ("pdf".equals(ext)) {
            collectPdf(readAll(res), pending);
        } else if ("docx".equals(ext) || "docm".equals(ext) || "dotx".equals(ext)) {
            collectZipMedia(readAll(res), "word/media/", pending);
        } else if ("pptx".equals(ext) || "pptm".equals(ext) || "ppsx".equals(ext) || "potx".equals(ext)) {
            collectZipMedia(readAll(res), "ppt/media/", pending);
        } else if ("xlsx".equals(ext) || "xlsm".equals(ext)) {
            collectZipMedia(readAll(res), "xl/media/", pending);
        } else if ("html".equals(ext) || "htm".equals(ext)) {
            collectHtml(readAll(res), pending);
        } else if ("chm".equals(ext)) {
            collectChm(sourceRef, pending);
        }

        pending = pending.stream().filter(p -> keep(p.data())).limit(MAX_PER_SOURCE).toList();
        replaceAssets(record, pending);
        if (!pending.isEmpty()) {
            log.info("图片抽取完成 {}：{} 张", record.getFileName(), pending.size());
        }
        return pending.size();
    }

    /** 删除某来源的旧资产（含图片文件），再写入本次抽取结果。 */
    private void replaceAssets(UploadFileRecord record, List<Pending> pending) {
        String sourceRef = record.getStorageRef();
        List<ImageAssetRecord> old = imageAssetRepository.findBySourceRef(sourceRef);
        // 重抽取时按「图片标识」继承上次的 OCR 结果：图片内容没变就没必要重新识别（重复计费）
        Map<String, String> oldOcr = new java.util.HashMap<>();
        if (!old.isEmpty()) {
            for (ImageAssetRecord a : old) {
                // 直接上传的图片资产复用源文件，不能删
                if (!sourceRef.equals(a.getStorageRef())) {
                    fileStorage.delete(a.getStorageRef());
                }
                if (a.getOcrText() != null) {
                    oldOcr.put(a.getFileName(), a.getOcrText());
                }
            }
            imageAssetRepository.deleteAll(old);
        }
        if (pending.isEmpty()) {
            return;
        }
        List<ImageAssetRecord> assets = new ArrayList<>(pending.size());
        int index = 0;
        for (Pending p : pending) {
            String assetRef;
            if (IMAGE_EXT.contains(extension(record.getFileName())) && p.page() == 0) {
                assetRef = sourceRef;
            } else {
                assetRef = fileStorage.store(assetName(record.getFileName(), p, ++index), p.data());
            }
            ImageAssetRecord a = new ImageAssetRecord();
            a.setKbId(record.getKbId());
            a.setSourceRef(sourceRef);
            a.setSourceName(record.getFileName());
            a.setStorageRef(assetRef);
            a.setFileName(truncate(p.fileName(), 200));
            a.setOcrText(oldOcr.get(a.getFileName()));
            a.setContentType(contentTypeOf(p.fileName()));
            a.setPageNumber(p.page());
            a.setFileSize((long) p.data().length);
            int[] size = imageSize(p.data());
            a.setWidth(size[0] > 0 ? size[0] : null);
            a.setHeight(size[1] > 0 ? size[1] : null);
            assets.add(a);
        }
        imageAssetRepository.saveAll(assets);
        // 资产 id/storageRef 已变化：重建该来源的图片向量块，避免问答来源指向已删除的图片
        imageIndexService.reindexSource(sourceRef);
    }

    // ---------- PDF ----------

    /** 按页遍历 XObject 取图片；同一张图在多页复用时只保留一次。 */
    private void collectPdf(byte[] bytes, List<Pending> out) {
        Set<String> seen = new HashSet<>();
        try (PDDocument doc = Loader.loadPDF(bytes)) {
            int pages = doc.getNumberOfPages();
            for (int i = 0; i < pages && out.size() < MAX_PER_SOURCE; i++) {
                PDPage page = doc.getPage(i);
                collectPageImages(page.getResources(), i + 1, out, seen, 0);
            }
        } catch (Exception e) {
            log.warn("PDF 图片抽取失败: {}", e.getMessage());
        }
    }

    private void collectPageImages(PDResources res, int pageNo, List<Pending> out,
                                   Set<String> seen, int depth) {
        if (res == null || depth > 3 || out.size() >= MAX_PER_SOURCE) {
            return;
        }
        for (COSName name : res.getXObjectNames()) {
            PDXObject obj;
            try {
                obj = res.getXObject(name);
            } catch (Exception e) {
                continue;
            }
            if (obj instanceof PDImageXObject img) {
                try {
                    BufferedImage bi = img.getImage();
                    // 这里只挡掉极小图（省解码），尺寸/面积规则统一由 keep() 判定
                    if (bi == null || Math.min(bi.getWidth(), bi.getHeight()) < MIN_SHORT_SIDE) {
                        continue;
                    }
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    if (!ImageIO.write(bi, "png", baos)) {
                        continue;
                    }
                    byte[] data = baos.toByteArray();
                    String hash = sha1(data);
                    if (!seen.add(hash)) {
                        continue;
                    }
                    out.add(new Pending("page-" + pageNo + "-" + (out.size() + 1) + ".png", data, pageNo));
                } catch (Exception e) {
                    // 个别图片（CMYK / JPX 等）解码失败不影响其它图片
                    log.debug("PDF 图片解码失败 p{} {}: {}", pageNo, name.getName(), e.getMessage());
                }
            } else if (obj instanceof PDFormXObject form) {
                // 不少 PDF 把页面内容放在 Form XObject 里，图片挂在它的 resources 上
                collectPageImages(form.getResources(), pageNo, out, seen, depth + 1);
            }
        }
    }

    // ---------- OOXML ----------

    private void collectZipMedia(byte[] bytes, String prefix, List<Pending> out) {
        try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            while ((entry = zin.getNextEntry()) != null && out.size() < MAX_PER_SOURCE) {
                String name = entry.getName();
                if (!name.startsWith(prefix) || !IMAGE_EXT.contains(extension(name))) {
                    continue;
                }
                byte[] data = zin.readAllBytes();
                if (keep(data)) {
                    out.add(new Pending(name, data, 0));
                }
            }
        } catch (Exception e) {
            log.warn("Office 图片抽取失败: {}", e.getMessage());
        }
    }

    // ---------- HTML / CHM ----------

    /** HTML 单文件只能拿到内嵌的 data: URI 图片，外链图片没有本地副本。 */
    private void collectHtml(byte[] bytes, List<Pending> out) {
        String html = new String(bytes, StandardCharsets.UTF_8);
        Document doc = Jsoup.parse(html);
        int i = 0;
        for (Element img : doc.select("img[src]")) {
            String src = img.attr("src").trim();
            if (!src.startsWith("data:image/")) {
                continue;
            }
            int comma = src.indexOf(',');
            if (comma < 0) {
                continue;
            }
            String meta = src.substring(5, comma);
            String ext = meta.contains("/") ? meta.substring(meta.indexOf('/') + 1).split(";")[0] : "png";
            try {
                byte[] data = Base64.getDecoder().decode(src.substring(comma + 1));
                if (keep(data)) {
                    out.add(new Pending("inline-" + (++i) + "-" + ext.toLowerCase(Locale.ROOT), data, 0));
                }
            } catch (Exception e) {
                log.debug("HTML 内嵌图片解码失败: {}", e.getMessage());
            }
        }
    }

    private void collectChm(String storageRef, List<Pending> out) {
        try {
            File dir = chmService.extractDir(storageRef);
            Path base = dir.toPath().toAbsolutePath().normalize();
            List<Path> files;
            try (Stream<Path> walk = Files.walk(base)) {
                files = walk.filter(Files::isRegularFile)
                        .filter(p -> IMAGE_EXT.contains(extension(p.getFileName().toString())))
                        .sorted()
                        .limit(MAX_PER_SOURCE)
                        .toList();
            }
            for (Path p : files) {
                byte[] data = Files.readAllBytes(p);
                if (!keep(data)) {
                    continue;
                }
                String rel = base.relativize(p).toString().replace('\\', '/');
                out.add(new Pending(rel, data, 0));
            }
        } catch (Exception e) {
            log.warn("CHM 图片抽取失败 {}: {}", storageRef, e.getMessage());
        }
    }

    // ---------- 工具 ----------

    private record Pending(String fileName, byte[] data, int page) {
    }

    private boolean keep(byte[] data) {
        if (data == null || data.length == 0 || data.length > MAX_BYTES) {
            return false;
        }
        int[] size = imageSize(data);
        if (size[0] <= 0) {
            // 无法解码的（如 svg/webp）按原始体积判断，避免把 1px 图标也收进来
            return data.length > 1024;
        }
        int w = size[0];
        int h = size[1];
        // 用「长边 + 面积」判断而不是「两边都够大」：横幅 logo、细长截图（如 135x44）
        // 长边足够、面积也不小，属于有内容可看的图；而 24x26 的工具条图标会被面积挡掉。
        return Math.max(w, h) >= MIN_LONG_SIDE && Math.min(w, h) >= MIN_SHORT_SIDE
                && (long) w * h >= MIN_AREA;
    }

    /** 图片像素尺寸；无法解码返回 {0,0}。 */
    private int[] imageSize(byte[] data) {
        try {
            BufferedImage bi = ImageIO.read(new ByteArrayInputStream(data));
            return bi == null ? new int[]{0, 0} : new int[]{bi.getWidth(), bi.getHeight()};
        } catch (Exception e) {
            return new int[]{0, 0};
        }
    }

    private byte[] readAll(Resource res) throws Exception {
        try (InputStream in = res.getInputStream()) {
            return in.readAllBytes();
        }
    }

    /** 资产文件名：保留来源名便于排查，同时以扩展名结尾，后端才能给出正确 Content-Type。 */
    private String assetName(String sourceName, Pending p, int index) {
        String base = sourceName == null ? "image" : sourceName.replaceAll("[\\\\/:*?\"<>|]", "_");
        if (base.length() > 40) {
            base = base.substring(0, 40);
        }
        String ext = extension(p.fileName());
        if (!IMAGE_EXT.contains(ext)) {
            ext = "png";
        }
        String page = p.page() > 0 ? "p" + p.page() + "-" : "";
        return truncate(base, 40) + "-" + page + index + "." + ext;
    }

    private static String contentTypeOf(String name) {
        String ext = extension(name);
        return switch (ext) {
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "gif" -> "image/gif";
            case "bmp" -> "image/bmp";
            case "webp" -> "image/webp";
            case "svg" -> "image/svg+xml";
            default -> "application/octet-stream";
        };
    }

    private static String extension(String name) {
        if (name == null) {
            return "";
        }
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max);
    }

    private static String sha1(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] digest = md.digest(bytes);
            StringBuilder sb = new StringBuilder(40);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            return String.valueOf(bytes.length);
        }
    }
}
