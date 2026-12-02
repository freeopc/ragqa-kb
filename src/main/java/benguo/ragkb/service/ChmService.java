package benguo.ragkb.service;

import benguo.ragkb.config.Messages;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.tika.parser.microsoft.chm.ChmExtractor;
import org.apache.tika.parser.microsoft.chm.DirectoryListingEntry;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * CHM（Microsoft 编译帮助）预览：纯 Java 解析，不依赖 hh.exe。
 *
 * <p>Tika 的 CHM 解析器自带 ITSF 与 LZX 解压实现，这里用它把 CHM 内的 HTML/图片/CSS
 * 全部解到一个缓存目录（按 storageRef 缓存，只解一次），前端再按「目录树 + iframe」渲染。
 * 页面内的相对链接（如 {@code images/x.png}）会解析到同一路径前缀，因此资源能正常加载。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChmService {

    private final FileStorageService fileStorage;
    /** 面向用户的提示文案（按请求语言本地化） */
    private final Messages messages;

    /** 解包缓存根目录（临时目录，随系统清理） */
    private static final Path CACHE_ROOT = Paths.get(System.getProperty("java.io.tmpdir"), "ragqa-chm");

    /** 已解包的 storageRef 集合，避免重复解包 */
    private static final java.util.Set<String> EXTRACTED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static final String[] TOC_CANDIDATES = {"toc.hhc", "index.hhc", "contents.hhc"};
    private static final String[] ENTRY_CANDIDATES = {"index.htm", "index.html", "default.htm", "default.html"};

    /** CHM 目录树 + 首页路径：{items:[{name, path, children}], entry:"首页相对路径"} */
    public Map<String, Object> toc(String storageRef) throws Exception {
        File dir = extract(storageRef);
        List<Map<String, Object>> items = readTocTree(dir);
        String entry = findEntry(dir, items);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", items);
        result.put("entry", entry);
        return result;
    }

    /**
     * 读取页面/资源字节。CHM 里的 HTML 常见 GB2312/GBK 编码，
     * 非 UTF-8 时统一转成 UTF-8 并改写 meta 声明，避免浏览器按错误编码解析成乱码。
     */
    public byte[] pageBytes(String storageRef, String relativePath) throws Exception {
        File file = pageFile(storageRef, relativePath);
        byte[] raw = Files.readAllBytes(file.toPath());
        if (!isHtml(file.getName()) || isValidUtf8(raw)) {
            return raw;
        }
        String text = new String(raw, java.nio.charset.Charset.forName("GB18030"));
        text = text.replaceAll("(?i)charset=gb(2312|k)", "charset=utf-8");
        return text.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 在 CHM 解包后的页面里搜索引用片段，返回首个命中页面的相对路径；找不到返回 null。
     *
     * <p>片段来自全文抽取，页面里可能被标签/换行打断，所以先去掉标签、空白与 Markdown 标记，
     * 再依次用 16 / 12 / 8 个字的前缀匹配，尽量容忍排版差异。</p>
     */
    public String locate(String storageRef, String snippet) throws Exception {
        String needle = normalizeText(snippet);
        if (needle.length() < 6) {
            return null;
        }
        File dir = extract(storageRef);
        Path base = dir.toPath().toAbsolutePath().normalize();
        List<Path> pages;
        try (Stream<Path> walk = Files.walk(base)) {
            pages = walk.filter(Files::isRegularFile)
                    .filter(p -> isHtml(p.getFileName().toString()))
                    .sorted()
                    .limit(2000)
                    .toList();
        }
        int[] lengths = { Math.min(16, needle.length()), Math.min(12, needle.length()), Math.min(8, needle.length()) };
        for (Path page : pages) {
            String text = normalizeText(htmlTextOf(page));
            if (text.isEmpty()) {
                continue;
            }
            for (int len : lengths) {
                if (text.contains(needle.substring(0, len))) {
                    return base.relativize(page).toString().replace('\\', '/');
                }
            }
        }
        return null;
    }

    /** 抽取页面纯文本（GBK 系列按 GB18030 解码），失败返回空串 */
    private String htmlTextOf(Path page) {
        try {
            byte[] raw = Files.readAllBytes(page);
            String html = isValidUtf8(raw)
                    ? new String(raw, StandardCharsets.UTF_8)
                    : new String(raw, java.nio.charset.Charset.forName("GB18030"));
            return Jsoup.parse(html).text();
        } catch (Exception e) {
            return "";
        }
    }

    /** 去掉 Markdown 标记、空白与大小写差异，便于跨标签匹配 */
    private String normalizeText(String text) {
        if (text == null) {
            return "";
        }
        return text.replaceAll("[`*_#>|~\\[\\](){}]", "")
                .replaceAll("\\s+", "")
                .toLowerCase(Locale.ROOT);
    }

    /** 解包后的内部页面/资源文件；路径被限制在解包目录内，防目录穿越。 */
    public File pageFile(String storageRef, String relativePath) throws Exception {
        File dir = extract(storageRef);
        Path base = dir.toPath().toAbsolutePath().normalize();
        String rel = relativePath == null ? "" : relativePath.replace('\\', '/');
        Path target = base.resolve(rel).normalize();
        if (!target.startsWith(base) || !Files.isRegularFile(target)) {
            throw new IllegalArgumentException(messages.get("chm.page-not-found", relativePath));
        }
        return target.toFile();
    }

    /** 解包目录（图片抽取等场景需要遍历其中的资源文件）。 */
    public File extractDir(String storageRef) throws Exception {
        return extract(storageRef);
    }

    /** 解包（带缓存）：把 CHM 内所有条目写到 {@code <tmp>/ragqa-chm/<hash>/} 下。 */
    private File extract(String storageRef) throws Exception {
        String key = sha1(storageRef).substring(0, 16);
        Path dir = CACHE_ROOT.resolve(key);
        Path marker = dir.resolve(".done");
        if (EXTRACTED.contains(key) && Files.exists(marker)) {
            return dir.toFile();
        }
        synchronized (ChmService.class) {
            if (EXTRACTED.contains(key) && Files.exists(marker)) {
                return dir.toFile();
            }
            Files.createDirectories(dir);
            try (InputStream in = fileStorage.resolve(storageRef).getInputStream()) {
                ChmExtractor extractor = new ChmExtractor(in);
                int count = 0;
                for (DirectoryListingEntry entry : extractor.getChmDirList().getDirectoryListingEntryList()) {
                    String name = entry.getName();
                    if (name == null || name.isBlank()) {
                        continue;
                    }
                    String rel = name.replace('\\', '/');
                    if (rel.endsWith("/")) {
                        continue; // 目录条目（如 $WWAssociativeLinks/）不落盘
                    }
                    while (rel.startsWith("/")) {
                        rel = rel.substring(1);
                    }
                    // 系统条目（::DataSpace、::DataLibrary 等）不落盘；带 .. 的路径直接丢弃
                    if (rel.isBlank() || rel.startsWith("::") || rel.contains("..")) {
                        continue;
                    }
                    try {
                        byte[] data = extractor.extractChmEntry(entry);
                        if (data == null) {
                            continue;
                        }
                        Path out = dir.resolve(rel).normalize();
                        if (!out.startsWith(dir)) {
                            continue;
                        }
                        Files.createDirectories(out.getParent());
                        Files.write(out, data);
                        count++;
                    } catch (Exception e) {
                        // 单个条目解压/写盘失败不影响整体（CHM 里常混有特殊系统条目）
                        log.debug("CHM 条目解压失败 {}: {}", rel, e.getMessage());
                    }
                }
                Files.writeString(marker, "entries=" + count, StandardCharsets.UTF_8);
                EXTRACTED.add(key);
                log.info("CHM 解包完成: {} -> {} 个文件", storageRef, count);
            }
            return dir.toFile();
        }
    }

    /** 目录树：优先解析 .hhc（CHM 自带目录），没有则退化为 HTML 文件扁平列表。 */
    private List<Map<String, Object>> readTocTree(File dir) throws Exception {
        List<File> hhcs = new ArrayList<>(listByExt(dir, ".hhc")); // walk().toList() 不可变，排序前先复制
        // 优先常见目录名，否则取体积最大的（通常是主目录）
        hhcs.sort(Comparator
                .comparingInt((File f) -> tocPriority(f.getName()))
                .thenComparingLong((File f) -> -f.length()));
        for (File hhc : hhcs) {
            try {
                List<Map<String, Object>> items = parseHhc(hhc);
                if (!items.isEmpty()) {
                    return items;
                }
            } catch (Exception e) {
                log.debug("解析 CHM 目录失败 {}: {}", hhc.getName(), e.getMessage());
            }
        }
        return listHtmlFiles(dir);
    }

    private static int tocPriority(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        for (int i = 0; i < TOC_CANDIDATES.length; i++) {
            if (n.equals(TOC_CANDIDATES[i])) {
                return i;
            }
        }
        return TOC_CANDIDATES.length;
    }

    /** 解析 hhc：按 <object type="text/sitemap"> 的 Name/Local 与 UL 嵌套深度建树。 */
    private List<Map<String, Object>> parseHhc(File hhc) throws Exception {
        byte[] raw = Files.readAllBytes(hhc.toPath());
        String html = isValidUtf8(raw)
                ? new String(raw, StandardCharsets.UTF_8)
                : new String(raw, java.nio.charset.Charset.forName("GB18030"));
        Document doc = Jsoup.parse(html, hhc.getAbsolutePath());
        List<Map<String, Object>> root = new ArrayList<>();
        // stackNodes 的第 i 个元素是「深度 i+1 的最近一个节点」，用于把后续节点挂到正确的父节点
        List<Map<String, Object>> stackNodes = new ArrayList<>();
        for (Element obj : doc.select("object")) {
            if (!"text/sitemap".equalsIgnoreCase(obj.attr("type"))) {
                continue;
            }
            Element nameParam = obj.selectFirst("param[name=Name]");
            Element localParam = obj.selectFirst("param[name=Local]");
            String name = nameParam == null ? "" : nameParam.attr("value").trim();
            String local = localParam == null ? "" : localParam.attr("value").trim().replace('\\', '/');
            if (name.isEmpty() && local.isEmpty()) {
                continue;
            }
            int depth = 0;
            for (Element p = obj.parent(); p != null; p = p.parent()) {
                if ("ul".equals(p.tagName())) {
                    depth++;
                }
            }
            int d = Math.max(depth, 1); // 顶层条目至少是深度 1
            while (stackNodes.size() > d - 1) {
                stackNodes.remove(stackNodes.size() - 1);
            }
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> parentChildren = d == 1
                    ? root
                    : (List<Map<String, Object>>) stackNodes.get(d - 2).get("children");
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("name", name.isEmpty() ? local : name);
            node.put("path", local);
            node.put("children", new ArrayList<Map<String, Object>>());
            parentChildren.add(node);
            stackNodes.add(node);
        }
        return root;
    }

    /** 无 hhc 时的扁平列表：按路径排序的 HTML 文件。 */
    private List<Map<String, Object>> listHtmlFiles(File dir) throws Exception {
        Path base = dir.toPath();
        List<Map<String, Object>> items = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(base, 4)) {
            List<Path> htmls = walk.filter(Files::isRegularFile)
                    .filter(p -> isHtml(p.getFileName().toString()))
                    .sorted()
                    .limit(500)
                    .toList();
            for (Path p : htmls) {
                String rel = base.relativize(p).toString().replace('\\', '/');
                Map<String, Object> node = new LinkedHashMap<>();
                node.put("name", rel);
                node.put("path", rel);
                node.put("children", new ArrayList<Map<String, Object>>());
                items.add(node);
            }
        }
        return items;
    }

    /** 首页：优先目录树第一条可跳转节点，其次 index/default，最后任意 HTML。 */
    private String findEntry(File dir, List<Map<String, Object>> items) throws Exception {
        String fromToc = firstTocPath(items);
        if (fromToc != null) {
            return fromToc;
        }
        for (String candidate : ENTRY_CANDIDATES) {
            File f = new File(dir, candidate);
            if (f.isFile()) {
                return candidate;
            }
        }
        List<Map<String, Object>> flat = listHtmlFiles(dir);
        for (Map<String, Object> item : flat) {
            String path = String.valueOf(item.get("path"));
            if (!path.isBlank()) {
                return path;
            }
        }
        return "";
    }

    private String firstTocPath(List<Map<String, Object>> items) {
        for (Map<String, Object> item : items) {
            String path = String.valueOf(item.getOrDefault("path", ""));
            if (!path.isBlank()) {
                return path;
            }
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> children = (List<Map<String, Object>>) item.get("children");
            if (children != null && !children.isEmpty()) {
                String nested = firstTocPath(children);
                if (nested != null) {
                    return nested;
                }
            }
        }
        return null;
    }

    private List<File> listByExt(File dir, String ext) throws Exception {
        try (Stream<Path> walk = Files.walk(dir.toPath(), 4)) {
            return walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(ext))
                    .map(Path::toFile)
                    .toList();
        }
    }

    /** 是否为合法 UTF-8 字节（CHM 页面多为 GBK，非法 UTF-8 即按 GB18030 解码） */
    private static boolean isValidUtf8(byte[] raw) {
        try {
            StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(raw));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isHtml(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.endsWith(".htm") || n.endsWith(".html");
    }

    private static String sha1(String text) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
