package org.aibi.export;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.aibi.export.SheetTooLargeException.Limit;
import org.aibi.export.SheetUnreadableException.Reason;
import org.apache.poi.ss.usermodel.DateUtil;
import org.xml.sax.Attributes;

/**
 * Second pass over a worksheet: takes the cells to import and leaves out hidden and covered ones, whose text is never
 * kept (架构 §2.16.4).
 */
final class SheetCells extends XmlHandler {

    /** Excel's own limit, in UTF-16 code units. */
    static final int MAX_NUMBER_FORMAT_LENGTH = 255;

    private static final Element WORKSHEET = Element.of("worksheet", Element.of("sheetData", Element.of("row",
            Element.of("c", Element.of("f"), Element.of("v"), Element.of("is", Element.of("t"),
                    Element.of("r", RunLooks.properties(), Element.of("t")))))));

    private static final Comparator<ReadCell> CELL_ORDER = Comparator.comparingInt(ReadCell::row)
            .thenComparingInt(ReadCell::column);

    /**
     * What a cell shows.
     *
     * @param align how Excel aligns it by itself, {@code null} for like text
     * @param runs  fonts of the parts of the text, {@code null} without
     */
    private record Content(String text, TabularAlign align, RunLooks.Runs runs) {

        static final Content NONE = new Content("", null, null);
    }

    /** What is known so far about a merged region. */
    private static final class Region {
        private int style = StyleSheet.NO_STYLE;
        private Content content = Content.NONE;
        private StyleSheet.Line top;
        private StyleSheet.Line right;
        private StyleSheet.Line bottom;
        private StyleSheet.Line left;
        private boolean isImported;
        /** Whether it has a top left cell, which is not hidden. */
        private boolean isTopLeftVisible;
    }

    private final LineVisibility rows;
    private final LineVisibility columns;
    private final MergeSweep mergeSweep;
    private final FormulaRanges formulaRanges;
    private final SharedStrings strings;
    private final StyleSheet styles;
    private final CellStyles cellStyles;
    private final ShownText shownText;
    private final boolean date1904;
    private final ReadLimits limits;

    private final List<ReadCell> cells = new ArrayList<>();
    /** By their range in the file. */
    private final Map<TabularMerge, Region> regions = new LinkedHashMap<>();
    private int imported;
    private int totalText;
    private int formulas;
    private int coveredTexts;
    private int unknownFormats;
    private int cellsWithControlCharacters;
    /** Used range of the file, with hidden rows and columns. */
    private int lastUsedRow;
    private int lastUsedColumn;

    // the cell being read
    private int row;
    private int column;
    private String type;
    private int style;
    private TabularMerge merge;
    private boolean hidden;
    private boolean covered;
    private boolean formula;
    private final CellText content;
    private final RunLooks runs;

    SheetCells(SheetOutline outline, SharedStrings strings, StyleSheet styles, boolean date1904, ReadLimits limits,
            Deadline deadline) {
        super(MAIN_NAMESPACE, WORKSHEET, deadline);
        this.rows = outline.rows();
        this.columns = outline.columns();
        this.mergeSweep = new MergeSweep(outline.merges());
        this.formulaRanges = new FormulaRanges(outline.formulaRanges());
        this.strings = strings;
        this.styles = styles;
        this.cellStyles = new CellStyles(styles);
        this.shownText = new ShownText(date1904);
        this.date1904 = date1904;
        this.limits = limits;
        this.content = new CellText(limits.cellTextCodePoints());
        this.runs = new RunLooks(styles.colors());
        for (TabularMerge range : outline.merges()) {
            Region region = new Region();
            regions.put(range, region);
            // also an empty one, which often is a place for data
            if (visibleRows(range) > 1 || visibleColumns(range) > 1) {
                importRegion(range, region);
            }
        }
    }

    /** Once, after reading. Sorted by row and column. */
    List<ReadCell> takeCells() {
        List<ReadCell> all = new ArrayList<>(cells);
        regions.forEach((range, region) -> {
            if (region.isImported) {
                all.add(readRegion(range, region));
            } else {
                cellStyles.skipRegion(region.style);
            }
        });
        all.sort(CELL_ORDER);
        return all;
    }

    private ReadCell readRegion(TabularMerge range, Region region) {
        if (region.isTopLeftVisible) {
            // not checked yet if it is empty
            formatOf(region.style, range.firstRow(), range.firstColumn());
        }
        StyleSheet.Lines lines = new StyleSheet.Lines(region.top, region.right, region.bottom, region.left,
                styles.lines(region.style).hasDiagonal());
        return new ReadCell(rows.visibleUpTo(range.firstRow() - 1) + 1, columns.visibleUpTo(range.firstColumn() - 1) + 1,
                visibleRows(range), visibleColumns(range), region.content.text,
                cellStyles.of(region.style, region.content.align, lines, region.content.runs));
    }

    /** What was changed in the cells taken. */
    CellStyles cellStyles() {
        return cellStyles;
    }

    /** Hidden rows down to the last used one, i.e. one with an imported cell or a hidden cell that is not empty. */
    int hiddenRows() {
        return rows.hiddenUpTo(lastUsedRow);
    }

    int hiddenColumns() {
        return columns.hiddenUpTo(lastUsedColumn);
    }

    int formulas() {
        return formulas;
    }

    int coveredTexts() {
        return coveredTexts;
    }

    int unknownFormats() {
        return unknownFormats;
    }

    int cellsWithControlCharacters() {
        return cellsWithControlCharacters;
    }

    // ---- reading ----------------------------------------------------------------------------------

    @Override
    void open(String name, Attributes attributes) {
        switch (name) {
            case "row" -> {
                row = SheetOutline.nextRow(row, attributes);
                column = 0;
            }
            case "c" -> openCell(attributes);
            case "f" -> formula = true;
            default -> runs.open(name, attributes);
        }
    }

    private void openCell(Attributes attributes) {
        int previous = column;
        String ref = attributes.getValue("r");
        if (ref == null) {
            column++;
        } else {
            CellRef position = CellRef.parse(ref);
            if (position.row() != row) {
                throw SheetUnreadableException.corrupted();
            }
            column = position.column();
        }
        // ascending for the same reasons as rows
        if (column <= previous || column > TabularSheet.MAX_EXCEL_COLUMNS) {
            throw SheetUnreadableException.corrupted();
        }
        type = attributes.getValue("t");
        String number = attributes.getValue("s");
        style = number == null ? 0 : parseNumber(number);
        merge = mergeSweep.at(row, column);
        hidden = rows.isHidden(row) || columns.isHidden(column);
        covered = merge != null && (row != merge.firstRow() || column != merge.firstColumn());
        formula = formulaRanges.contain(row, column);
        content.clear();
        runs.take();
    }

    @Override
    void text(String name, char[] chars, int start, int length) {
        // what Excel calculated before saving is not read
        if (formula || !name.equals("inlineStr".equals(type) ? "t" : "v")) {
            return;
        }
        content.append(chars, start, length);
        runs.text();
        if (!hidden && !covered && content.isTooLong()) {
            throw textTooLong();
        }
    }

    @Override
    void close(String name) {
        switch (name) {
            case "c" -> closeCell();
            case "r" -> runs.closeRun();
            case "t", "v" -> {
                if (!hidden && !covered) {
                    content.endElement();
                }
            }
            default -> { }
        }
    }

    private void closeCell() {
        boolean hasValue = formula || !content.isEmpty();
        if (hidden && (hasValue || styles.isVisible(style))) {
            use(row, column);
        }
        if (!hidden && covered && hasValue) {
            coveredTexts++;
        }
        Content shown = Content.NONE;
        if (!hidden && !covered) {
            if (formula) {
                formulas++;
            } else if (hasValue) {
                shown = readContent();
            }
        }
        if (merge != null) {
            closeCellOf(regions.get(merge), shown);
        } else if (!hidden) {
            if (!shown.text.isEmpty() || styles.isVisible(style)) {
                countImported(row, row, column, column);
                formatOf(style, row, column);
                cells.add(new ReadCell(rows.visibleUpTo(row), columns.visibleUpTo(column), 1, 1, shown.text,
                        cellStyles.of(style, shown.align, styles.lines(style), shown.runs)));
            } else {
                cellStyles.skip(style);
            }
        }
    }

    /** The first line on each side is that of the region, even if the cell is hidden. */
    private void closeCellOf(Region region, Content shown) {
        StyleSheet.Lines lines = styles.lines(style);
        if (row == merge.firstRow() && region.top == null) {
            region.top = lines.top();
        }
        if (row == merge.lastRow() && region.bottom == null) {
            region.bottom = lines.bottom();
        }
        if (column == merge.firstColumn() && region.left == null) {
            region.left = lines.left();
        }
        if (column == merge.lastColumn() && region.right == null) {
            region.right = lines.right();
        }
        if (!covered) {
            region.style = style;
            region.content = shown;
            region.isTopLeftVisible = !hidden;
        }
        // with one cell left it is an ordinary cell, imported if there is something to see
        if (!region.isImported && (!region.content.text.isEmpty() || styles.fill(region.style).color() != null
                || region.top != null || region.right != null || region.bottom != null || region.left != null)) {
            importRegion(merge, region);
        }
    }

    // ---- text -------------------------------------------------------------------------------------

    private Content readContent() {
        // before formatting, as a long format can make a long text of each number
        String format = formatOf(style, row, column);
        Content read = switch (type) {
            case null -> readNumber(parseValue(content.take()), format);
            case "n" -> readNumber(parseValue(content.take()), format);
            case "d" -> readNumber(parseDate(content.take()), format);
            case "s" -> {
                String index = content.take();
                yield new Content(shownText.ofText(strings.get(index), format), null, strings.runs(index));
            }
            case "inlineStr" -> new Content(shownText.ofText(content.take(), format), null, runs.take());
            case "str" -> new Content(shownText.ofText(content.take(), format), null, null);
            case "b" -> new Content(shownText.ofBooleanOrError(isTrue(content.take()) ? "TRUE" : "FALSE", format),
                    TabularAlign.CENTER, null);
            case "e" -> new Content(shownText.ofBooleanOrError(content.take(), format), TabularAlign.CENTER, null);
            default -> throw SheetUnreadableException.corrupted();
        };
        String text = read.text;
        if (text.isEmpty()) {
            return Content.NONE;
        }
        if (text.codePointCount(0, text.length()) > limits.cellTextCodePoints()) {
            throw textTooLong();
        }
        totalText += text.length();
        if (totalText > limits.totalTextLength()) {
            throw new SheetTooLargeException(Limit.TOTAL_TEXT, limits.totalTextLength(), null, null);
        }
        ExcelExporter.SanitizedText clean = ExcelExporter.sanitizeXmlText(text);
        if (clean.replaced()) {
            cellsWithControlCharacters++;
        }
        return new Content(clean.text(), read.align, read.runs);
    }

    private Content readNumber(double value, String format) {
        ShownText.Shown shown = shownText.ofNumber(value, format);
        if (!shown.isFormatKnown()) {
            unknownFormats++;
        }
        return new Content(shown.text(), TabularAlign.RIGHT, null);
    }

    private static double parseValue(String value) {
        String stripped = value.strip();
        // Java reads more than that as a number
        if (!stripped.matches("[-+]?[0-9.]+([eE][-+]?[0-9]+)?")) {
            throw SheetUnreadableException.corrupted();
        }
        return parseMeasure(stripped);
    }

    /** A date in ISO 8601, which Excel can write instead of a number. */
    private double parseDate(String value) {
        try {
            String stripped = value.strip();
            if (!stripped.contains("T")) {
                return DateUtil.getExcelDate(LocalDate.parse(stripped, DateTimeFormatter.ISO_DATE), date1904);
            }
            if (stripped.startsWith("T")) {
                return LocalTime.parse(stripped.substring(1), DateTimeFormatter.ISO_TIME).toNanoOfDay()
                        / (double) LocalTime.MAX.toNanoOfDay();
            }
            return DateUtil.getExcelDate(LocalDateTime.parse(stripped, DateTimeFormatter.ISO_DATE_TIME), date1904);
        } catch (DateTimeException e) {
            throw SheetUnreadableException.corrupted();
        }
    }

    /** The number format of a cell to import, {@code null} if its number is unknown. */
    private String formatOf(int cellStyle, int cellRow, int cellColumn) {
        String format = styles.format(cellStyle);
        if (format != null && format.length() > MAX_NUMBER_FORMAT_LENGTH) {
            throw new SheetUnreadableException(Reason.NUMBER_FORMAT_TOO_LONG, cellRow, cellColumn);
        }
        return format;
    }

    private SheetUnreadableException textTooLong() {
        return new SheetUnreadableException(Reason.CELL_TEXT_TOO_LONG, row, column);
    }

    // ---- limits and used range --------------------------------------------------------------------

    private void importRegion(TabularMerge range, Region region) {
        region.isImported = true;
        countImported(range.firstRow(), range.lastRow(), range.firstColumn(), range.lastColumn());
    }

    /** Counts a cell or region to import, given by its range in the file. */
    private void countImported(int firstRow, int lastRow, int firstColumn, int lastColumn) {
        checkLimit(Limit.ROWS, rows.visibleUpTo(lastRow), limits.rows(), firstRow, firstColumn);
        checkLimit(Limit.COLUMNS, columns.visibleUpTo(lastColumn), limits.columns(), firstRow, firstColumn);
        checkLimit(Limit.CELLS, ++imported, limits.cells(), firstRow, firstColumn);
        use(lastRow, lastColumn);
    }

    private static void checkLimit(Limit limit, int actual, int max, int row, int column) {
        if (actual > max) {
            throw new SheetTooLargeException(limit, max, row, column);
        }
    }

    private void use(int usedRow, int usedColumn) {
        lastUsedRow = Math.max(lastUsedRow, usedRow);
        lastUsedColumn = Math.max(lastUsedColumn, usedColumn);
    }

    private int visibleRows(TabularMerge range) {
        return rows.visibleBetween(range.firstRow(), range.lastRow());
    }

    private int visibleColumns(TabularMerge range) {
        return columns.visibleBetween(range.firstColumn(), range.lastColumn());
    }
}
