package org.aibi.export;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.aibi.export.SheetTooLargeException.Limit;
import org.aibi.export.SheetUnreadableException.Reason;
import org.xml.sax.Attributes;

/**
 * Second pass over a worksheet: takes the cells to import and leaves out hidden and covered ones, whose text is never
 * kept (架构 §2.16.4).
 */
final class SheetCells extends XmlHandler {

    private static final Element WORKSHEET = Element.of("worksheet", Element.of("sheetData", Element.of("row",
            Element.of("c", Element.of("f"), Element.of("v"),
                    Element.of("is", Element.of("t"), Element.of("r", Element.of("t")))))));

    private static final Comparator<ReadCell> CELL_ORDER = Comparator.comparingInt(ReadCell::row)
            .thenComparingInt(ReadCell::column);

    private final LineVisibility rows;
    private final LineVisibility columns;
    private final List<TabularMerge> merges;
    private final MergeSweep mergeSweep;
    private final FormulaRanges formulaRanges;
    private final SharedStrings strings;
    private final ReadLimits limits;

    private final List<ReadCell> cells = new ArrayList<>();
    /** Text of regions that stay merged, by their range in the file. */
    private final Map<TabularMerge, String> mergeTexts = new HashMap<>();
    private int imported;
    private int totalText;
    private int cellsWithControlCharacters;
    /** Used range of the file, with hidden rows and columns. */
    private int lastUsedRow;
    private int lastUsedColumn;

    // the cell being read
    private int row;
    private int column;
    private String type;
    private TabularMerge merge;
    private boolean hidden;
    private boolean covered;
    private boolean formula;
    private final CellText content;

    SheetCells(SheetOutline outline, SharedStrings strings, ReadLimits limits, Deadline deadline) {
        super(MAIN_NAMESPACE, WORKSHEET, deadline);
        this.rows = outline.rows();
        this.columns = outline.columns();
        this.merges = outline.merges();
        this.mergeSweep = new MergeSweep(merges);
        this.formulaRanges = new FormulaRanges(outline.formulaRanges());
        this.strings = strings;
        this.limits = limits;
        this.content = new CellText(limits.cellTextCodePoints());
        for (TabularMerge region : merges) {
            if (staysMerged(region)) {
                mergeTexts.put(region, "");
                countImported(region.firstRow(), region.lastRow(), region.firstColumn(), region.lastColumn());
            }
        }
    }

    /** Sorted by row and column. */
    List<ReadCell> cells() {
        List<ReadCell> all = new ArrayList<>(cells);
        mergeTexts.forEach((region, text) -> all.add(new ReadCell(
                rows.visibleUpTo(region.firstRow() - 1) + 1, columns.visibleUpTo(region.firstColumn() - 1) + 1,
                visibleRows(region), visibleColumns(region), text, TabularCellStyle.DEFAULT_STRING)));
        all.sort(CELL_ORDER);
        return all;
    }

    /** Hidden rows down to the last used one, i.e. one with an imported cell or a hidden cell with a value. */
    int hiddenRows() {
        return rows.hiddenUpTo(lastUsedRow);
    }

    int hiddenColumns() {
        return columns.hiddenUpTo(lastUsedColumn);
    }

    int cellsWithControlCharacters() {
        return cellsWithControlCharacters;
    }

    @Override
    void open(String name, Attributes attributes) {
        switch (name) {
            case "row" -> {
                row = SheetOutline.nextRow(row, attributes);
                column = 0;
            }
            case "c" -> openCell(attributes);
            case "f" -> formula = true;
            default -> { }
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
        merge = mergeSweep.at(row, column);
        hidden = rows.isHidden(row) || columns.isHidden(column);
        covered = merge != null && (row != merge.firstRow() || column != merge.firstColumn());
        formula = formulaRanges.contain(row, column);
        content.clear();
    }

    @Override
    void text(String name, char[] chars, int start, int length) {
        // what Excel calculated before saving is not read
        if (formula || !name.equals("inlineStr".equals(type) ? "t" : "v")) {
            return;
        }
        content.append(chars, start, length);
        if (!hidden && !covered && content.isTooLong()) {
            throw textTooLong();
        }
    }

    @Override
    void close(String name) {
        switch (name) {
            case "c" -> closeCell();
            case "t", "v" -> {
                if (!hidden && !covered) {
                    content.endElement();
                }
            }
            default -> { }
        }
    }

    private void closeCell() {
        if (hidden || covered) {
            if (hidden && (formula || !content.isEmpty())) {
                use(row, column);
            }
            return;
        }
        if (formula || content.isEmpty()) {
            return;
        }
        String text = readText();
        if (text.isEmpty()) {
            return;
        }
        totalText += text.length();
        if (totalText > limits.totalTextLength()) {
            throw new SheetTooLargeException(Limit.TOTAL_TEXT, limits.totalTextLength(), null, null);
        }
        if (merge != null && mergeTexts.containsKey(merge)) {
            mergeTexts.put(merge, text);
            return;
        }
        // of a region with one cell left the range still counts as used
        countImported(row, merge == null ? row : merge.lastRow(), column, merge == null ? column : merge.lastColumn());
        cells.add(new ReadCell(rows.visibleUpTo(row), columns.visibleUpTo(column), 1, 1, text,
                TabularCellStyle.DEFAULT_STRING));
    }

    /** Numbers, dates, booleans and errors are still as stored, not as Excel shows them; #676 formats them. */
    private String readText() {
        String text = "s".equals(type) ? strings.get(content.take()) : content.take();
        if (text.codePointCount(0, text.length()) > limits.cellTextCodePoints()) {
            throw textTooLong();
        }
        ExcelExporter.SanitizedText clean = ExcelExporter.sanitizeXmlText(text);
        if (clean.replaced()) {
            cellsWithControlCharacters++;
        }
        return clean.text();
    }

    private SheetUnreadableException textTooLong() {
        return new SheetUnreadableException(Reason.CELL_TEXT_TOO_LONG, row, column);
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

    private boolean staysMerged(TabularMerge region) {
        return visibleRows(region) > 1 || visibleColumns(region) > 1;
    }

    private int visibleRows(TabularMerge region) {
        return rows.visibleBetween(region.firstRow(), region.lastRow());
    }

    private int visibleColumns(TabularMerge region) {
        return columns.visibleBetween(region.firstColumn(), region.lastColumn());
    }
}
