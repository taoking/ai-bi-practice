package org.aibi.report.render;

import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

import org.aibi.export.TabularAlign;
import org.aibi.export.TabularCell;
import org.aibi.export.TabularCellStyle;
import org.aibi.export.TabularMerge;
import org.aibi.export.TabularNumberFormat;
import org.aibi.export.TabularSheet;
import org.aibi.export.TabularTimeGrain;
import org.aibi.report.template.ReportTemplate.NumberFormat;

/**
 * Turns a {@link ReportResult} into the input of {@code export}, and a report name into the header that names the
 * downloaded file (CR-008 §6.3, 架构 §2.15.6).
 */
public final class ReportExportAdapter {

    private static final String EXTENSION = ".xlsx";
    /** When nothing usable is left of the name. */
    private static final String DEFAULT_NAME = "report";
    /** Besides letters and digits, what RFC 5987 lets through without encoding ({@code attr-char}). */
    private static final String ATTR_CHARS = "!#$&+-.^_`|~";
    /**
     * The browser shows its own local time; the file cannot know it, so it names the zone. With the offset too: when
     * daylight saving time ends, an hour comes twice.
     */
    private static final DateTimeFormatter GENERATED_AT =
            DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss'（'VV'，UTC'xxx'）'");

    private ReportExportAdapter() {
    }

    /**
     * Cells, merges and column widths one to one, only booleans become the text that the page shows; below them the
     * query time, then the notices of the result.
     *
     * @param zone of the query time (架构 §2.8.6)
     */
    static TabularSheet toSheet(String reportName, ReportResult result, ZoneId zone) {
        List<TabularCellStyle> styles = result.styles().stream().map(ReportExportAdapter::style).toList();
        List<TabularCell> cells = new ArrayList<>(result.cells().size());
        List<TabularMerge> merges = new ArrayList<>();
        for (ReportResult.Cell cell : result.cells()) {
            cells.add(new TabularCell(cell.row(), cell.column(), value(cell.value()), styles.get(cell.style())));
            if (cell.rowSpan() != null || cell.columnSpan() != null) {
                merges.add(TabularMerge.ofSpan(cell.row(), cell.column(), cell.rowSpan() == null ? 1 : cell.rowSpan(),
                        cell.columnSpan() == null ? 1 : cell.columnSpan()));
            }
        }
        List<String> footer = new ArrayList<>(1 + result.notices().size());
        footer.add("取数时间：" + GENERATED_AT.format(result.generatedAt().atZone(zone)));
        result.notices().forEach(notice -> footer.add(notice.message()));
        return new TabularSheet(reportName, result.rowCount(), result.columnCount(), result.columnWidths(), cells,
                merges, footer);
    }

    private static Object value(Object value) {
        return value instanceof Boolean b ? ParameterResolver.formatBoolean(b) : value;
    }

    private static TabularCellStyle style(ReportResult.Style style) {
        NumberFormat format = style.numberFormat();
        return new TabularCellStyle(style.dataType(),
                style.timeGrain() == null ? null : TabularTimeGrain.valueOf(style.timeGrain().name()),
                format == null ? null : new TabularNumberFormat(
                        TabularNumberFormat.Type.valueOf(format.type().name()), format.decimals(), format.grouping()),
                style.align() == null ? null : TabularAlign.valueOf(style.align().name()));
    }

    /**
     * {@code Content-Disposition} of the file: an ASCII {@code filename} for old clients and the real one as
     * {@code filename*} (RFC 5987). The name comes from a user, so nothing of it may end the value or the header.
     */
    public static String contentDisposition(String reportName) {
        String name = cleanName(reportName);
        return "attachment; filename=\"" + asciiName(name) + EXTENSION + "\"; filename*=UTF-8''"
                + encode(name + EXTENSION);
    }

    private static String cleanName(String reportName) {
        StringBuilder clean = new StringBuilder(reportName.length());
        reportName.codePoints().forEach(c -> clean.appendCodePoint(isUnsafe(c) ? ' ' : c));
        String name = clean.toString().strip();
        return name.isEmpty() ? DEFAULT_NAME : name;
    }

    /** Control characters and separators of a header or a path. */
    private static boolean isUnsafe(int c) {
        return isControl(c) || c == '/' || c == '\\' || c == '"' || c == ';';
    }

    /** Also line and paragraph separators, and those that reverse the reading direction. */
    static boolean isControl(int c) {
        return Character.isISOControl(c) || c == 0x2028 || c == 0x2029 || c == 0x200E || c == 0x200F
                || (c >= 0x202A && c <= 0x202E) || (c >= 0x2066 && c <= 0x2069);
    }

    /** {@code %} goes too: some browsers decode it in {@code filename}. */
    private static String asciiName(String name) {
        StringBuilder ascii = new StringBuilder(name.length());
        name.codePoints().forEach(c -> ascii.append(c >= ' ' && c <= '~' && c != '%' ? (char) c : '_'));
        return ascii.chars().anyMatch(ReportExportAdapter::isAsciiAlphanumeric) ? ascii.toString() : DEFAULT_NAME;
    }

    private static String encode(String value) {
        StringBuilder encoded = new StringBuilder(value.length() * 3);
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            if (isAsciiAlphanumeric(b) || (b > 0 && ATTR_CHARS.indexOf(b) >= 0)) {
                encoded.append((char) b);
            } else {
                encoded.append('%').append(String.format("%02X", b));
            }
        }
        return encoded.toString();
    }

    private static boolean isAsciiAlphanumeric(int c) {
        return (c >= '0' && c <= '9') || (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z');
    }
}
