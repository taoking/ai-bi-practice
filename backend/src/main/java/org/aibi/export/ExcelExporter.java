package org.aibi.export;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Supplier;

import org.aibi.common.type.DataType;
import org.aibi.export.StyleCache.Look;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.streaming.SXSSFSheet;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.springframework.stereotype.Component;

/**
 * Streams a {@link TabularSheet} into an {@code .xlsx} workbook using Apache POI SXSSF (架构 §2.16, CR-008 §6.3,
 * ADR-009).
 *
 * <p>Guarantees:
 * <ul>
 *   <li>Bounded memory via {@link SXSSFWorkbook} sliding window ({@value #ROW_ACCESS_WINDOW_SIZE} rows); always calls
 *       {@link SXSSFWorkbook#dispose()} and {@link SXSSFWorkbook#close()} on both normal and exceptional paths.</li>
 *   <li>Creates each combination of formatting once ({@link StyleCache}), to stay well below Excel's 64,000-style
 *       limit; without styles and print setup in the input, the file has none either.</li>
 *   <li>Never writes Excel formulas; protects text cells starting with {@code =}, {@code +}, {@code -}, {@code @},
 *       {@code \t}, or {@code \r} (including after leading whitespace) with {@code quotePrefix = true}.</li>
 *   <li>Implements all four CR-008 §6.3 edge cases:
 *       (1) pre-checks 32,767 UTF-16 char text limit before creating the workbook,
 *       (2) rounds decimals to at most 8 places then handles &gt;15 significant digits (integer &gt;15 digits as text;
 *           fraction trimmed to 15 significant digits with footer notice),
 *       (3) writes pre-1900 dates as text,
 *       (4) replaces XML 1.0 illegal control characters and lone surrogates with {@code '?'} with footer notice.</li>
 * </ul>
 */
@Component
public class ExcelExporter {

    /** Excel hard limit on text characters per cell (UTF-16 code units). */
    public static final int MAX_CELL_TEXT_LENGTH = 32_767;
    /** Maximum decimal places kept before evaluating Excel's 15-significant-digit limit (CR-008 §5.5.6, §6.3). */
    public static final int MAX_DECIMAL_SCALE = 8;
    /** Excel IEEE-754 significant digit precision limit. */
    public static final int EXCEL_MAX_SIGNIFICANT_DIGITS = 15;
    /** Earliest year represented safely as an Excel date serial (CR-008 §6.3 case 3). */
    public static final int EXCEL_MIN_DATE_YEAR = 1900;
    /** Maximum length of an Excel worksheet name. */
    public static final int MAX_SHEET_NAME_LENGTH = 31;
    /** Default Excel column width in 1/256 character units (~14 chars). */
    public static final int DEFAULT_COLUMN_WIDTH = 14 * 256;
    /** Maximum Excel column width in 1/256 character units (255 chars). */
    public static final int MAX_COLUMN_WIDTH = 255 * 256;
    /** SXSSF in-memory row window size (架构 §2.16.1). */
    public static final int ROW_ACCESS_WINDOW_SIZE = 100;

    static final String DATE_FORMAT = "yyyy-mm-dd";
    static final String DATETIME_FORMAT = "yyyy-mm-dd hh:mm:ss";

    private static final DateTimeFormatter ISO_DATE = DateTimeFormatter.ISO_LOCAL_DATE;
    private static final DateTimeFormatter PLAIN_DATETIME = new DateTimeFormatterBuilder()
            .append(DateTimeFormatter.ISO_LOCAL_DATE)
            .appendLiteral(' ')
            .appendPattern("HH:mm:ss")
            .toFormatter();

    private static final Comparator<TabularCell> CELL_ORDER = Comparator
            .comparingInt(TabularCell::row)
            .thenComparingInt(TabularCell::column);

    private final Supplier<SXSSFWorkbook> workbookFactory;

    public ExcelExporter() {
        this(() -> new SXSSFWorkbook(ROW_ACCESS_WINDOW_SIZE));
    }

    /** Package-private constructor for tests verifying workbook disposal and failure cleanup. */
    ExcelExporter(Supplier<SXSSFWorkbook> workbookFactory) {
        this.workbookFactory = Objects.requireNonNull(workbookFactory, "workbookFactory");
    }

    /** Exports {@code sheet} to an in-memory {@code .xlsx} byte array. */
    public byte[] exportXlsx(TabularSheet sheet) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
        try {
            exportXlsx(sheet, out);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write xlsx bytes", e);
        }
        return out.toByteArray();
    }

    /**
     * Streams {@code sheet} as {@code .xlsx} into {@code out}.
     *
     * @throws CellTextTooLongException before creating any workbook if any cell exceeds {@value #MAX_CELL_TEXT_LENGTH}
     *                                  UTF-16 characters
     * @throws IOException              if writing to {@code out} fails (temporary SXSSF files are still disposed)
     */
    public void exportXlsx(TabularSheet sheet, OutputStream out) throws IOException {
        Objects.requireNonNull(sheet, "sheet");
        Objects.requireNonNull(out, "out");

        List<TabularCell> orderedCells = orderAndValidateCells(sheet.cells());
        preValidateBeforeWorkbook(sheet, orderedCells);

        try (SXSSFWorkbook workbook = workbookFactory.get()) {
            try {
                writeWorkbook(workbook, sheet, orderedCells);
                workbook.write(out);
            } finally {
                workbook.dispose();
            }
        }
    }

    /**
     * Cleans Excel-illegal worksheet name characters ({@code \ / ? * [ ] :}, control chars, lone surrogates, leading
     * or trailing single quotes) and truncates to 31 UTF-16 code units without splitting surrogate pairs.
     */
    public static String sanitizeSheetName(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "Sheet1";
        }
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), MAX_SHEET_NAME_LENGTH));
        int len = raw.length();
        for (int i = 0; i < len; i++) {
            char c = raw.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 < len && Character.isLowSurrogate(raw.charAt(i + 1))) {
                    sb.append(c).append(raw.charAt(i + 1));
                    i++;
                } else {
                    sb.append(' ');
                }
            } else if (Character.isLowSurrogate(c) || isIllegalSheetNameChar(c)) {
                sb.append(' ');
            } else {
                sb.append(c);
            }
        }
        String trimmed = stripOuterWhitespaceAndQuotes(sb.toString());
        if (trimmed.length() > MAX_SHEET_NAME_LENGTH) {
            int cut = MAX_SHEET_NAME_LENGTH;
            if (Character.isHighSurrogate(trimmed.charAt(cut - 1))) {
                cut--;
            }
            trimmed = stripOuterWhitespaceAndQuotes(trimmed.substring(0, cut));
        }
        return trimmed.isEmpty() ? "Sheet1" : trimmed;
    }

    /**
     * Replaces XML 1.0 illegal control characters ({@code 0x00..0x08}, {@code 0x0B}, {@code 0x0C}, {@code 0x0E..0x1F},
     * {@code 0xFFFE}, {@code 0xFFFF}) and lone UTF-16 surrogates with {@code '?'}; preserves {@code \t}, {@code \n},
     * {@code \r} and valid supplementary characters (CR-008 §6.3 case 4).
     */
    static SanitizedText sanitizeXmlText(String text) {
        StringBuilder sb = null;
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 < len && Character.isLowSurrogate(text.charAt(i + 1))) {
                    if (sb != null) {
                        sb.append(c).append(text.charAt(i + 1));
                    }
                    i++;
                } else {
                    if (sb == null) {
                        sb = new StringBuilder(len);
                        sb.append(text, 0, i);
                    }
                    sb.append('?');
                }
            } else if (Character.isLowSurrogate(c) || !isValidXml10BmpChar(c)) {
                if (sb == null) {
                    sb = new StringBuilder(len);
                    sb.append(text, 0, i);
                }
                sb.append('?');
            } else if (sb != null) {
                sb.append(c);
            }
        }
        return sb == null ? new SanitizedText(text, false) : new SanitizedText(sb.toString(), true);
    }

    /**
     * Returns {@code true} if {@code text} (after XML control-char cleaning) begins with a formula trigger character
     * ({@code =}, {@code +}, {@code -}, {@code @}, {@code \t}, {@code \r}) either immediately or after leading
     * whitespace (CR-008 §6.3, 架构 §2.16.2 item 5).
     */
    static boolean needsQuotePrefix(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (isFormulaTrigger(c)) {
                return true;
            }
            if (!Character.isWhitespace(c)) {
                return false;
            }
        }
        return false;
    }

    /** Formats a date under a non-DAY time grain to match the web view display (frontend {@code formatTimeGrain}). */
    static String formatTimeGrain(LocalDate date, TabularTimeGrain grain) {
        String iso = ISO_DATE.format(date);
        String yearPart = iso.substring(0, iso.length() - 6);
        return switch (grain) {
            case DAY -> iso;
            case WEEK -> iso + " 周";
            case MONTH -> iso.substring(0, iso.length() - 3);
            case QUARTER -> yearPart + " Q" + ((date.getMonthValue() - 1) / 3 + 1);
            case YEAR -> yearPart;
        };
    }

    static int pixelToColumnWidth(Integer px) {
        if (px == null) {
            return DEFAULT_COLUMN_WIDTH;
        }
        long units = Math.round(px * 36.57);
        return (int) Math.min(MAX_COLUMN_WIDTH, Math.max(256L, units));
    }

    // ---- pre-validation & ordering -----------------------------------------------------------------

    private static List<TabularCell> orderAndValidateCells(List<TabularCell> cells) {
        if (cells.size() <= 1) {
            return cells;
        }
        boolean sorted = true;
        TabularCell prev = cells.get(0);
        for (int i = 1; i < cells.size(); i++) {
            TabularCell curr = cells.get(i);
            int cmp = CELL_ORDER.compare(prev, curr);
            if (cmp == 0) {
                throw new IllegalArgumentException("Duplicate cell at (" + curr.row() + ", " + curr.column() + ")");
            }
            if (cmp > 0) {
                sorted = false;
                break;
            }
            prev = curr;
        }
        if (sorted) {
            return cells;
        }
        List<TabularCell> copy = new ArrayList<>(cells);
        copy.sort(CELL_ORDER);
        for (int i = 1; i < copy.size(); i++) {
            TabularCell a = copy.get(i - 1);
            TabularCell b = copy.get(i);
            if (a.row() == b.row() && a.column() == b.column()) {
                throw new IllegalArgumentException("Duplicate cell at (" + b.row() + ", " + b.column() + ")");
            }
        }
        return copy;
    }

    private static void preValidateBeforeWorkbook(TabularSheet sheet, List<TabularCell> orderedCells) {
        for (TabularCell cell : orderedCells) {
            Object value = cell.value();
            switch (value) {
                case null -> {
                    // Blank cell: always valid.
                }
                case String s -> {
                    if (s.length() > MAX_CELL_TEXT_LENGTH) {
                        throw new CellTextTooLongException(cell.row(), cell.column(), s.length(), MAX_CELL_TEXT_LENGTH);
                    }
                }
                case Number n -> validateNumericValue(cell, n);
                case Boolean b -> {
                    // Always within Excel text/value bounds.
                }
                case LocalDate d -> {
                    // Always within Excel text/value bounds.
                }
                case LocalDateTime dt -> {
                    // Always within Excel text/value bounds.
                }
                default -> throw new IllegalArgumentException(
                        "Unsupported cell value type at (" + cell.row() + ", " + cell.column() + "): "
                                + value.getClass().getName());
            }
        }

        int footerStartRow1Based = sheet.rowCount() == 0 ? 1 : sheet.rowCount() + 2;
        List<String> footerLines = sheet.footerLines();
        if (!footerLines.isEmpty() && (long) footerStartRow1Based - 1 + footerLines.size() > TabularSheet.MAX_EXCEL_ROWS) {
            throw new IllegalArgumentException("Sheet body plus footer exceeds Excel's maximum row count of "
                    + TabularSheet.MAX_EXCEL_ROWS);
        }
        for (int i = 0; i < footerLines.size(); i++) {
            String line = footerLines.get(i);
            if (line.length() > MAX_CELL_TEXT_LENGTH) {
                throw new CellTextTooLongException(footerStartRow1Based + i, 1, line.length(), MAX_CELL_TEXT_LENGTH);
            }
        }
    }

    private static void validateNumericValue(TabularCell cell, Number n) {
        BigDecimal bd = toBigDecimal(n);
        if (cell.style().dataType() == DataType.STRING) {
            long plainLen = plainStringLength(bd);
            if (plainLen > MAX_CELL_TEXT_LENGTH) {
                throw new CellTextTooLongException(cell.row(), cell.column(), plainLen, MAX_CELL_TEXT_LENGTH);
            }
            return;
        }
        BigDecimal rounded = roundToMaxScale(bd);
        if (rounded.compareTo(BigDecimal.ZERO) == 0) {
            return;
        }
        long integerDigits = (long) rounded.precision() - rounded.scale();
        if (integerDigits > MAX_CELL_TEXT_LENGTH) {
            throw new CellTextTooLongException(cell.row(), cell.column(),
                    plainStringLength(rounded), MAX_CELL_TEXT_LENGTH);
        }
        if (integerDigits > EXCEL_MAX_SIGNIFICANT_DIGITS) {
            BigDecimal normalized = stripTrailingZerosSafe(rounded);
            long plainLen = plainStringLength(normalized);
            if (plainLen > MAX_CELL_TEXT_LENGTH) {
                throw new CellTextTooLongException(cell.row(), cell.column(), plainLen, MAX_CELL_TEXT_LENGTH);
            }
        }
    }

    // ---- workbook writing --------------------------------------------------------------------------

    private static void writeWorkbook(SXSSFWorkbook workbook, TabularSheet sheet, List<TabularCell> orderedCells) {
        SXSSFSheet sxssfSheet = workbook.createSheet(sanitizeSheetName(sheet.sheetName()));
        applyColumnWidths(sxssfSheet, sheet);
        applyMergedRegions(sxssfSheet, sheet.merges());
        if (sheet.page() != null) {
            PageSetup.apply(sxssfSheet, sheet.page());
        }

        StyleCache styles = new StyleCache(workbook);
        int truncatedDecimalCells = 0;
        int replacedControlCharCells = 0;

        BorderPlan borders = BorderPlan.of(sheet, orderedCells);
        RowWriter rows = new RowWriter(sxssfSheet, RowHeights.of(sheet, orderedCells));
        long[] cellsToAdd = borders.cellsToAdd();
        int added = 0;

        for (TabularCell cell : orderedCells) {
            long position = BorderPlan.position(cell);
            for (; added < cellsToAdd.length && cellsToAdd[added] < position; added++) {
                writeBorderOnlyCell(rows, cellsToAdd[added], borders, styles);
            }
            Look look = Look.of(cell.style(), borders.at(position));
            WriteStats stats = writeBodyCell(rows.createCell(position), cell, look, styles);
            if (stats.decimalTruncated) {
                truncatedDecimalCells++;
            }
            if (stats.controlCharsReplaced) {
                replacedControlCharCells++;
            }
        }
        for (; added < cellsToAdd.length; added++) {
            writeBorderOnlyCell(rows, cellsToAdd[added], borders, styles);
        }
        rows.finish();

        writeFooters(sxssfSheet, sheet, styles, truncatedDecimalCells, replacedControlCharCells);
    }

    /** A part of a merged cell, or an empty place in the repeated header. */
    private static void writeBorderOnlyCell(RowWriter rows, long position, BorderPlan borders,
            StyleCache styles) {
        Look look = new Look(HorizontalAlignment.GENERAL, null, null, borders.at(position), false);
        rows.createCell(position).setCellStyle(styles.get(StyleCache.GENERAL_FORMAT, look, false));
    }

    private static void applyColumnWidths(SXSSFSheet sxssfSheet, TabularSheet sheet) {
        List<Integer> widths = sheet.columnWidthsPx();
        for (int col = 0; col < sheet.columnCount(); col++) {
            Integer px = widths == null ? null : widths.get(col);
            sxssfSheet.setColumnWidth(col, pixelToColumnWidth(px));
        }
    }

    private static void applyMergedRegions(SXSSFSheet sxssfSheet, List<TabularMerge> merges) {
        for (TabularMerge merge : merges) {
            // Bounds and non-overlap are already verified by TabularSheet; unsafe avoids O(M^2) scan in POI.
            sxssfSheet.addMergedRegionUnsafe(new CellRangeAddress(
                    merge.firstRow() - 1,
                    merge.lastRow() - 1,
                    merge.firstColumn() - 1,
                    merge.lastColumn() - 1));
        }
    }

    private static WriteStats writeBodyCell(Cell poiCell, TabularCell cell, Look look, StyleCache styles) {
        TabularCellStyle cellStyle = cell.style();
        Object value = cell.value();

        if (value == null) {
            poiCell.setBlank();
            poiCell.setCellStyle(styles.get(StyleCache.GENERAL_FORMAT, look, false));
            return WriteStats.NONE;
        }

        if (value instanceof Boolean b) {
            if (cellStyle.dataType() == DataType.STRING) {
                return writeStringCell(poiCell, b.toString(), look, styles);
            }
            poiCell.setCellValue(b);
            poiCell.setCellStyle(styles.get(StyleCache.GENERAL_FORMAT, look, false));
            return WriteStats.NONE;
        }

        if (value instanceof Number n) {
            BigDecimal bd = toBigDecimal(n);
            if (cellStyle.dataType() == DataType.STRING) {
                return writeStringCell(poiCell, bd.toPlainString(), look, styles);
            }
            return writeNumericCell(poiCell, bd, cellStyle.effectiveNumberFormat(), look, styles);
        }

        if (value instanceof LocalDate date) {
            return writeDateCell(poiCell, date, cellStyle.timeGrain(), look, styles);
        }

        if (value instanceof LocalDateTime dateTime) {
            return writeDateTimeCell(poiCell, dateTime, cellStyle.timeGrain(), look, styles);
        }

        if (value instanceof String s) {
            return writeStringCell(poiCell, s, look, styles);
        }

        throw new IllegalArgumentException("Unsupported cell value type: " + value.getClass().getName());
    }

    private static WriteStats writeNumericCell(Cell poiCell, BigDecimal raw, TabularNumberFormat format,
            Look look, StyleCache styles) {
        BigDecimal rounded = roundToMaxScale(raw);
        if (rounded.compareTo(BigDecimal.ZERO) == 0) {
            poiCell.setCellValue(0.0d);
            poiCell.setCellStyle(styles.get(format.toExcelFormatString(), look, false));
            return WriteStats.NONE;
        }

        BigDecimal normalized = stripTrailingZerosSafe(rounded);
        int integerDigits = Math.max(0, normalized.precision() - normalized.scale());

        // CR-008 §6.3 case 2a: integer part > 15 digits -> write as plain string (quotePrefix if negative).
        if (integerDigits > EXCEL_MAX_SIGNIFICANT_DIGITS) {
            String plain = normalized.toPlainString();
            poiCell.setCellValue(plain);
            poiCell.setCellStyle(styles.get(StyleCache.GENERAL_FORMAT, look, needsQuotePrefix(plain)));
            return WriteStats.NONE;
        }

        // CR-008 §6.3 case 2b: integer part <= 15 digits, total significant digits > 15 -> trim fraction.
        boolean truncated = false;
        BigDecimal toWrite = normalized;
        if (normalized.precision() > EXCEL_MAX_SIGNIFICANT_DIGITS) {
            int targetScale = EXCEL_MAX_SIGNIFICANT_DIGITS - integerDigits;
            toWrite = normalized.setScale(targetScale, RoundingMode.HALF_UP);
            truncated = true;
        }

        poiCell.setCellValue(toWrite.doubleValue());
        poiCell.setCellStyle(styles.get(format.toExcelFormatString(), look, false));
        return truncated ? WriteStats.DECIMAL_TRUNCATED : WriteStats.NONE;
    }

    private static WriteStats writeDateCell(Cell poiCell, LocalDate date, TabularTimeGrain grain,
            Look look, StyleCache styles) {
        if (grain != null && grain != TabularTimeGrain.DAY) {
            return writeStringCell(poiCell, formatTimeGrain(date, grain), look, styles);
        }
        if (date.getYear() < EXCEL_MIN_DATE_YEAR) {
            return writeStringCell(poiCell, ISO_DATE.format(date), look, styles);
        }
        poiCell.setCellValue(date);
        poiCell.setCellStyle(styles.get(DATE_FORMAT, look, false));
        return WriteStats.NONE;
    }

    private static WriteStats writeDateTimeCell(Cell poiCell, LocalDateTime dateTime, TabularTimeGrain grain,
            Look look, StyleCache styles) {
        LocalDateTime truncated = dateTime.truncatedTo(ChronoUnit.SECONDS);
        if (grain != null) {
            return writeDateCell(poiCell, truncated.toLocalDate(), grain, look, styles);
        }
        if (truncated.getYear() < EXCEL_MIN_DATE_YEAR) {
            return writeStringCell(poiCell, PLAIN_DATETIME.format(truncated), look, styles);
        }
        poiCell.setCellValue(truncated);
        poiCell.setCellStyle(styles.get(DATETIME_FORMAT, look, false));
        return WriteStats.NONE;
    }

    private static WriteStats writeStringCell(Cell poiCell, String raw, Look look, StyleCache styles) {
        SanitizedText sanitized = sanitizeXmlText(raw);
        boolean quotePrefix = needsQuotePrefix(sanitized.text());
        poiCell.setCellValue(sanitized.text());
        poiCell.setCellStyle(styles.get(StyleCache.GENERAL_FORMAT, look, quotePrefix));
        return sanitized.replaced() ? WriteStats.CONTROL_CHARS_REPLACED : WriteStats.NONE;
    }

    private static void writeFooters(SXSSFSheet sxssfSheet, TabularSheet sheet, StyleCache styles,
            int truncatedDecimalCells, int replacedControlCharCells) {
        List<String> lines = new ArrayList<>(sheet.footerLines().size() + 2);
        lines.addAll(sheet.footerLines());
        if (truncatedDecimalCells > 0) {
            lines.add("有 " + truncatedDecimalCells + " 格数值因超过 Excel 15 位精度限制减少了小数位");
        }
        if (replacedControlCharCells > 0) {
            lines.add("有 " + replacedControlCharCells + " 格文本包含 Excel 不支持的控制字符，已替换为 ?");
        }
        if (lines.isEmpty()) {
            return;
        }

        int footerStartRow = sheet.rowCount() == 0 ? 0 : sheet.rowCount() + 1;
        if ((long) footerStartRow + lines.size() > TabularSheet.MAX_EXCEL_ROWS) {
            throw new IllegalArgumentException("Sheet body plus footer exceeds Excel's maximum row count of "
                    + TabularSheet.MAX_EXCEL_ROWS);
        }

        boolean wrap = sheet.page() != null;
        // Merged, so that a long line does not reach beyond the table and shrink the whole print to fit its width.
        boolean merge = wrap && sheet.columnCount() > 1;
        long tableWidth = merge ? tableWidth(sxssfSheet, sheet.columnCount()) : 0;
        Look look = new Look(HorizontalAlignment.LEFT, null, null, null, wrap);
        for (int i = 0; i < lines.size(); i++) {
            int rowIndex = footerStartRow + i;
            Row row = sxssfSheet.createRow(rowIndex);
            Cell cell = row.createCell(0);
            String text = sanitizeXmlText(lines.get(i)).text();
            cell.setCellValue(text);
            cell.setCellStyle(styles.get(StyleCache.GENERAL_FORMAT, look, needsQuotePrefix(text)));
            if (merge) {
                sxssfSheet.addMergedRegionUnsafe(
                        new CellRangeAddress(rowIndex, rowIndex, 0, sheet.columnCount() - 1));
                row.setHeightInPoints(PageSetup.wrappedHeight(text, tableWidth));
            }
        }
    }

    private static long tableWidth(SXSSFSheet sxssfSheet, int columnCount) {
        long width = 0;
        for (int col = 0; col < columnCount; col++) {
            width += sxssfSheet.getColumnWidth(col);
        }
        return width;
    }

    // ---- numeric & character utilities -------------------------------------------------------------

    private static BigDecimal toBigDecimal(Number n) {
        return switch (n) {
            case BigDecimal bd -> bd;
            case BigInteger bi -> new BigDecimal(bi);
            case Long l -> BigDecimal.valueOf(l);
            case Integer i -> BigDecimal.valueOf(i);
            case Short s -> BigDecimal.valueOf(s);
            case Byte b -> BigDecimal.valueOf(b);
            case Double d -> {
                if (!Double.isFinite(d)) {
                    throw new IllegalArgumentException("Non-finite double value cannot be exported: " + d);
                }
                yield BigDecimal.valueOf(d);
            }
            case Float f -> {
                if (!Float.isFinite(f)) {
                    throw new IllegalArgumentException("Non-finite float value cannot be exported: " + f);
                }
                yield BigDecimal.valueOf(f.doubleValue());
            }
            default -> new BigDecimal(n.toString());
        };
    }

    private static BigDecimal roundToMaxScale(BigDecimal raw) {
        return raw.scale() > MAX_DECIMAL_SCALE ? raw.setScale(MAX_DECIMAL_SCALE, RoundingMode.HALF_UP) : raw;
    }

    private static BigDecimal stripTrailingZerosSafe(BigDecimal value) {
        BigDecimal stripped = value.stripTrailingZeros();
        return stripped.scale() < 0 ? stripped.setScale(0, RoundingMode.UNNECESSARY) : stripped;
    }

    /** Exact UTF-16 length of {@code value.toPlainString()} computed in O(1) without allocating the string. */
    private static long plainStringLength(BigDecimal value) {
        if (value.compareTo(BigDecimal.ZERO) == 0) {
            return value.scale() > 0 ? 2L + value.scale() : 1L;
        }
        long sign = value.signum() < 0 ? 1L : 0L;
        long scale = value.scale();
        long integerDigits = (long) value.precision() - scale;
        if (scale <= 0) {
            return sign + integerDigits;
        }
        if (integerDigits > 0) {
            return sign + integerDigits + 1L + scale;
        }
        // |value| < 1: "0." + scale digits
        return sign + 2L + scale;
    }

    private static boolean isFormulaTrigger(char c) {
        return c == '=' || c == '+' || c == '-' || c == '@' || c == '\t' || c == '\r';
    }

    private static boolean isValidXml10BmpChar(char c) {
        return c == 0x09 || c == 0x0A || c == 0x0D
                || (c >= 0x20 && c <= 0xD7FF)
                || (c >= 0xE000 && c <= 0xFFFD);
    }

    private static boolean isIllegalSheetNameChar(char c) {
        return c < 0x20 || c == 0x7F
                || c == '\\' || c == '/' || c == '?' || c == '*' || c == '[' || c == ']' || c == ':'
                || c == 0xFFFE || c == 0xFFFF;
    }

    private static String stripOuterWhitespaceAndQuotes(String s) {
        int start = 0;
        int end = s.length();
        while (start < end && (Character.isWhitespace(s.charAt(start)) || s.charAt(start) == '\'')) {
            start++;
        }
        while (end > start && (Character.isWhitespace(s.charAt(end - 1)) || s.charAt(end - 1) == '\'')) {
            end--;
        }
        return s.substring(start, end);
    }

    // ---- helper records ----------------------------------------------------------------------------

    record SanitizedText(String text, boolean replaced) {
    }

    private record WriteStats(boolean decimalTruncated, boolean controlCharsReplaced) {
        static final WriteStats NONE = new WriteStats(false, false);
        static final WriteStats DECIMAL_TRUNCATED = new WriteStats(true, false);
        static final WriteStats CONTROL_CHARS_REPLACED = new WriteStats(false, true);
    }

    /** Creates the body rows; positions must come in ascending order, because written rows leave the memory. */
    private static final class RowWriter {

        private final SXSSFSheet sheet;
        /** By 1-based row; removed once written. */
        private final TreeMap<Integer, Float> heights;
        private int currentRow;
        private Row row;

        RowWriter(SXSSFSheet sheet, TreeMap<Integer, Float> heights) {
            this.sheet = sheet;
            this.heights = heights;
        }

        Cell createCell(long position) {
            int next = BorderPlan.row(position);
            if (next != currentRow) {
                createEmptyRowsBefore(next);
                row = createRow(next);
                currentRow = next;
            }
            return row.createCell(BorderPlan.column(position) - 1);
        }

        void finish() {
            createEmptyRowsBefore(Integer.MAX_VALUE);
        }

        /** Rows without any cell that still need a height. */
        private void createEmptyRowsBefore(int next) {
            while (!heights.isEmpty() && heights.firstKey() < next) {
                createRow(heights.firstKey());
            }
        }

        private Row createRow(int number) {
            Row created = sheet.createRow(number - 1);
            Float height = heights.remove(number);
            if (height != null) {
                created.setHeightInPoints(height);
            }
            return created;
        }
    }
}
