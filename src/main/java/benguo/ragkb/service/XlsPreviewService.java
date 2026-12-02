package benguo.ragkb.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.hssf.usermodel.HSSFCell;
import org.apache.poi.hssf.usermodel.HSSFCellStyle;
import org.apache.poi.hssf.usermodel.HSSFFont;
import org.apache.poi.hssf.usermodel.HSSFRow;
import org.apache.poi.hssf.usermodel.HSSFSheet;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.hssf.util.HSSFColor;
import org.apache.poi.ss.usermodel.BorderStyle;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.usermodel.VerticalAlignment;
import org.apache.poi.ss.util.CellRangeAddress;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 老版 .xls（BIFF/OLE2）预览解析：exceljs 只支持 xlsx，这里用 POI HSSF 读取列宽、行高、
 * 字体、填充、边框、对齐与合并单元格，输出与前端 exceljs 渲染模型一致的结构。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class XlsPreviewService {

    /** 与前端一致的行列上限，避免超大表撑爆 JSON 与浏览器 */
    private static final int MAX_ROWS = 500;
    private static final int MAX_COLS = 40;

    private final FileStorageService fileStorage;

    /** 解析为 { sheets: [{ name, cols(像素宽), rows: [{ height, cells: [{ text, rowspan, colspan, style }] }] }], truncated } */
    public Map<String, Object> sheets(String storageRef) throws Exception {
        Resource resource = fileStorage.resolve(storageRef);
        try (InputStream in = resource.getInputStream();
             HSSFWorkbook wb = new HSSFWorkbook(in)) {
            DataFormatter fmt = new DataFormatter();
            ColorCache colors = new ColorCache(wb);
            Map<Short, Map<String, Object>> styleCache = new HashMap<>();
            List<Map<String, Object>> sheets = new ArrayList<>();
            boolean truncated = false;
            for (int si = 0; si < wb.getNumberOfSheets(); si++) {
                HSSFSheet sheet = wb.getSheetAt(si);
                if (sheet.getPhysicalNumberOfRows() == 0) {
                    continue;
                }
                int lastRow = Math.min(sheet.getLastRowNum(), MAX_ROWS - 1);
                int maxCol = 0;
                for (int r = 0; r <= lastRow; r++) {
                    HSSFRow row = sheet.getRow(r);
                    if (row != null && row.getLastCellNum() > maxCol) {
                        maxCol = row.getLastCellNum();
                    }
                }
                int colCount = Math.min(maxCol, MAX_COLS);
                if (maxCol > MAX_COLS || sheet.getLastRowNum() + 1 > MAX_ROWS) {
                    truncated = true;
                }
                if (colCount <= 0) {
                    continue;
                }
                List<Double> cols = new ArrayList<>();
                for (int c = 0; c < colCount; c++) {
                    cols.add((double) Math.max(24, Math.round(sheet.getColumnWidthInPixels(c))));
                }
                // 合并单元格：主单元格写跨行列数，被覆盖的单元格跳过
                Map<String, int[]> spans = new HashMap<>();
                Set<String> covered = new HashSet<>();
                for (int i = 0; i < sheet.getNumMergedRegions(); i++) {
                    CellRangeAddress ra = sheet.getMergedRegion(i);
                    int r1 = ra.getFirstRow();
                    int c1 = ra.getFirstColumn();
                    if (r1 > lastRow || c1 >= colCount) {
                        continue;
                    }
                    int r2 = Math.min(ra.getLastRow(), lastRow);
                    int c2 = Math.min(ra.getLastColumn(), colCount - 1);
                    spans.put(r1 + ":" + c1, new int[]{r2 - r1 + 1, c2 - c1 + 1});
                    for (int r = r1; r <= r2; r++) {
                        for (int c = c1; c <= c2; c++) {
                            if (r != r1 || c != c1) {
                                covered.add(r + ":" + c);
                            }
                        }
                    }
                }
                double defaultHeight = sheet.getDefaultRowHeightInPoints();
                List<Map<String, Object>> rows = new ArrayList<>();
                for (int r = 0; r <= lastRow; r++) {
                    HSSFRow row = sheet.getRow(r);
                    List<Map<String, Object>> cells = new ArrayList<>();
                    for (int c = 0; c < colCount; c++) {
                        if (covered.contains(r + ":" + c)) {
                            continue;
                        }
                        HSSFCell cell = row == null ? null : row.getCell(c);
                        int[] span = spans.get(r + ":" + c);
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("text", cell == null ? "" : textOf(cell, fmt));
                        item.put("rowspan", span == null ? 1 : span[0]);
                        item.put("colspan", span == null ? 1 : span[1]);
                        item.put("style", cell == null ? null : styleOf(wb, cell.getCellStyle(), colors, styleCache));
                        cells.add(item);
                    }
                    Map<String, Object> rowItem = new LinkedHashMap<>();
                    if (row != null && Math.abs(row.getHeightInPoints() - defaultHeight) > 0.5) {
                        rowItem.put("height", Math.round(row.getHeightInPoints() * 1.333));
                    }
                    rowItem.put("cells", cells);
                    rows.add(rowItem);
                }
                sheets.add(Map.of("name", sheet.getSheetName(), "cols", cols, "rows", rows));
            }
            return Map.of("sheets", sheets, "truncated", truncated);
        }
    }

    /** 单元格显示文本（数字/日期按单元格格式输出） */
    private static String textOf(HSSFCell cell, DataFormatter fmt) {
        try {
            String v = fmt.formatCellValue(cell);
            return v == null ? "" : v;
        } catch (Exception e) {
            return "";
        }
    }

    /** 单元格样式 → CSS 行内样式（与前端 exceljs 分支使用同一套属性名） */
    private static Map<String, Object> styleOf(HSSFWorkbook wb,
                                               HSSFCellStyle style,
                                               ColorCache colors,
                                               Map<Short, Map<String, Object>> cache) {
        short key = style.getIndex();
        Map<String, Object> cached = cache.get(key);
        if (cached != null) {
            return cached.isEmpty() ? null : cached;
        }
        Map<String, Object> css = new LinkedHashMap<>();
        HSSFFont font = style.getFont(wb);
        if (font != null) {
            String name = font.getFontName();
            if (name != null && !name.isBlank()) {
                css.put("fontFamily", "\"" + name + "\", \"Microsoft YaHei\", sans-serif");
            }
            short pt = font.getFontHeightInPoints();
            if (pt > 0) {
                css.put("fontSize", String.format(Locale.ROOT, "%.1fpx", pt * 1.333));
            }
            if (font.getBold()) {
                css.put("fontWeight", "700");
            }
            if (font.getItalic()) {
                css.put("fontStyle", "italic");
            }
            if (font.getUnderline() != 0) {
                css.put("textDecoration", "underline");
            }
            String fc = colors.hex(font.getColor());
            if (fc != null) {
                css.put("color", fc);
            }
        }
        if (style.getFillPattern() == FillPatternType.SOLID_FOREGROUND) {
            String bg = colors.hex(style.getFillForegroundColor());
            if (bg != null) {
                css.put("background", bg);
                if (!css.containsKey("color") && isDark(bg)) {
                    css.put("color", "#fff");
                }
            }
        }
        switch (style.getAlignment()) {
            case LEFT -> css.put("textAlign", "left");
            case CENTER -> css.put("textAlign", "center");
            case RIGHT -> css.put("textAlign", "right");
            case JUSTIFY, DISTRIBUTED -> css.put("textAlign", "justify");
            default -> { }
        }
        switch (style.getVerticalAlignment()) {
            case TOP -> css.put("verticalAlign", "top");
            case CENTER -> css.put("verticalAlign", "middle");
            case BOTTOM -> css.put("verticalAlign", "bottom");
            default -> { }
        }
        if (style.getWrapText()) {
            css.put("whiteSpace", "pre-wrap");
        }
        border(css, "Top", style.getBorderTop(), colors.hex(style.getTopBorderColor()));
        border(css, "Right", style.getBorderRight(), colors.hex(style.getRightBorderColor()));
        border(css, "Bottom", style.getBorderBottom(), colors.hex(style.getBottomBorderColor()));
        border(css, "Left", style.getBorderLeft(), colors.hex(style.getLeftBorderColor()));
        cache.put(key, css);
        return css.isEmpty() ? null : css;
    }

    private static void border(Map<String, Object> css, String side, BorderStyle bs, String color) {
        if (bs == null || bs == BorderStyle.NONE) {
            return;
        }
        String line = switch (bs) {
            case HAIR -> "1px dotted";
            case THIN -> "1px solid";
            case MEDIUM -> "2px solid";
            case THICK -> "3px solid";
            case DOUBLE -> "3px double";
            case DOTTED -> "1px dotted";
            case DASHED -> "1px dashed";
            case MEDIUM_DASHED -> "2px dashed";
            case DASH_DOT -> "1px dashed";
            case MEDIUM_DASH_DOT -> "2px dashed";
            case DASH_DOT_DOT -> "1px dotted";
            default -> "1px solid";
        };
        css.put("border" + side, line + " " + (color == null ? "#c8c8c8" : color));
    }

    private static boolean isDark(String hex) {
        try {
            int r = Integer.parseInt(hex.substring(1, 3), 16);
            int g = Integer.parseInt(hex.substring(3, 5), 16);
            int b = Integer.parseInt(hex.substring(5, 7), 16);
            return (0.299 * r + 0.587 * g + 0.114 * b) < 140;
        } catch (Exception e) {
            return false;
        }
    }

    /** 调色板索引 → CSS 颜色（同一索引只解析一次） */
    private static final class ColorCache {
        private final HSSFWorkbook wb;
        private final Map<Short, String> cache = new HashMap<>();

        private ColorCache(HSSFWorkbook wb) {
            this.wb = wb;
        }

        private String hex(short index) {
            // 0 = 自动、64 = 默认前景，两者都不应着色
            if (index <= 0 || index == 64) {
                return null;
            }
            if (cache.containsKey(index)) {
                return cache.get(index);
            }
            String value = null;
            try {
                HSSFColor color = wb.getCustomPalette().getColor(index);
                if (color != null) {
                    short[] t = color.getTriplet();
                    if (t != null && t.length >= 3) {
                        value = String.format("#%02X%02X%02X", t[0], t[1], t[2]);
                    }
                }
            } catch (Exception e) {
                log.debug("解析 xls 调色板颜色失败 {}: {}", index, e.getMessage());
            }
            cache.put(index, value);
            return value;
        }
    }
}
