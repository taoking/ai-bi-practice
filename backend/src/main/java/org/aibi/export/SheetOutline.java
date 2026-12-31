package org.aibi.export;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;

import org.aibi.export.SheetTooLargeException.Limit;
import org.xml.sax.Attributes;

/**
 * First pass over a worksheet: merged regions, ranges of formulas, hidden rows and columns, column widths, and what is
 * there that is not imported. The regions come after the cells in the file but decide which cells count, hence the two passes (架构 §2.16.4).
 */
final class SheetOutline extends XmlHandler {

    /** In the order the file must have them; each at most once. */
    private static final List<String> SECTIONS = List.of("sheetFormatPr", "cols", "sheetData", "mergeCells");
    private static final Element WORKSHEET = Element.of("worksheet",
            Element.of("sheetFormatPr"),
            Element.of("cols", Element.of("col")),
            Element.of("sheetData", Element.of("row", Element.of("c", Element.of("f")))),
            Element.of("mergeCells", Element.of("mergeCell")),
            Element.of("conditionalFormatting", Element.of("cfRule",
                    Element.of("extLst", Element.of("ext", Element.of("x14:id"))))),
            Element.of("dataValidations", Element.of("dataValidation")),
            Element.of("extLst", Element.of("ext",
                    Element.of("x14:conditionalFormattings", Element.of("x14:conditionalFormatting",
                            Element.of("x14:cfRule"))),
                    Element.of("x14:dataValidations", Element.of("x14:dataValidation")))));

    /** As a range: one can span all columns. */
    private record ColumnWidth(int first, int last, int px) {
    }

    private final int maxMerges;
    private final StyleSheet styles;
    private final LineVisibility rows = new LineVisibility(TabularSheet.MAX_EXCEL_ROWS);
    private final LineVisibility columns = new LineVisibility(TabularSheet.MAX_EXCEL_COLUMNS);
    private final BitSet listedColumns = new BitSet();
    private final List<ColumnWidth> widths = new ArrayList<>();
    private final List<TabularMerge> merges = new ArrayList<>();
    private final List<CellRange> formulaRanges = new ArrayList<>();
    private int section = -1;
    private int row;
    private boolean columnsHiddenByDefault;
    private int conditionalFormats;
    private int extendedConditionalFormats;
    private int continuedConditionalFormats;
    private boolean dataValidations;
    private boolean rowOrColumnStyles;

    SheetOutline(int maxMerges, StyleSheet styles, Deadline deadline) {
        super(MAIN_NAMESPACE, WORKSHEET, deadline);
        this.maxMerges = maxMerges;
        this.styles = styles;
    }

    LineVisibility rows() {
        return rows;
    }

    LineVisibility columns() {
        return columns;
    }

    /** With the ranges of the file, except those that are hidden completely. They do not overlap. */
    List<TabularMerge> merges() {
        return merges;
    }

    /** Ranges filled by one formula, which only one of their cells has; the others have just a result. */
    List<CellRange> formulaRanges() {
        return formulaRanges;
    }

    /** Pixels, {@code null} if the column has no width of its own. */
    Integer widthOf(int column) {
        for (ColumnWidth width : widths) {
            if (width.first <= column && column <= width.last) {
                return width.px;
            }
        }
        return null;
    }

    /** Rules, of which one can be written in two places: what Excel 2007 does not know is in the other one. */
    int conditionalFormats() {
        return conditionalFormats + Math.max(0, extendedConditionalFormats - continuedConditionalFormats);
    }

    boolean hasDataValidations() {
        return dataValidations;
    }

    /** Whether a whole row or column that is not hidden has a background or borders. */
    boolean hasRowOrColumnStyles() {
        return rowOrColumnStyles;
    }

    @Override
    void open(String name, Attributes attributes) {
        int position = SECTIONS.indexOf(name);
        if (position >= 0) {
            if (position <= section) {
                throw SheetUnreadableException.corrupted();
            }
            section = position;
        }
        switch (name) {
            case "sheetFormatPr" -> readDefaults(attributes);
            case "col" -> readColumns(attributes);
            case "row" -> readRow(attributes);
            case "f" -> readFormula(attributes);
            case "mergeCell" -> readMerge(attributes.getValue("ref"));
            case "cfRule" -> conditionalFormats++;
            case "x14:id" -> continuedConditionalFormats++;
            case "x14:cfRule" -> extendedConditionalFormats++;
            case "dataValidation", "x14:dataValidation" -> dataValidations = true;
            default -> { }
        }
    }

    private void readDefaults(Attributes attributes) {
        Double height = parseMeasure(attributes.getValue("defaultRowHeight"));
        // without customHeight Excel ignores the height and takes that of the font
        rows.setAll(isTrue(attributes.getValue("zeroHeight"))
                || (height != null && height <= 0 && isTrue(attributes.getValue("customHeight"))));
        Double width = parseMeasure(attributes.getValue("defaultColWidth"));
        columnsHiddenByDefault = width != null && pixels(width) <= 0;
        columns.setAll(columnsHiddenByDefault);
    }

    private void readColumns(Attributes attributes) {
        int first = parseIndex(attributes.getValue("min"), TabularSheet.MAX_EXCEL_COLUMNS);
        int last = Math.min(parseNumber(attributes.getValue("max")), TabularSheet.MAX_EXCEL_COLUMNS);
        int listed = listedColumns.nextSetBit(first);
        // of two entries for a column, the second could show what the first one hides
        if (last < first || (listed >= 0 && listed <= last)) {
            throw SheetUnreadableException.corrupted();
        }
        listedColumns.set(first, last + 1);
        Double width = parseMeasure(attributes.getValue("width"));
        boolean zeroWidth = width == null ? columnsHiddenByDefault : pixels(width) <= 0;
        boolean hidden = zeroWidth || isTrue(attributes.getValue("hidden"));
        columns.set(first, last, hidden);
        readStyle(attributes.getValue("style"), hidden);
        if (width != null && isTrue(attributes.getValue("customWidth"))) {
            widths.add(new ColumnWidth(first, last, pixels(width)));
        }
    }

    /** Inverse of what {@link ExcelExporter} writes, for the default font (ADR-009). */
    private static int pixels(double width) {
        return (int) Math.floor((256 * width + 18) / 256 * 7);
    }

    private void readRow(Attributes attributes) {
        row = nextRow(row, attributes);
        Double height = parseMeasure(attributes.getValue("ht"));
        // a row that is listed is not subject to the default
        boolean hidden = isTrue(attributes.getValue("hidden")) || (height != null && height <= 0);
        rows.set(row, row, hidden);
        if (isTrue(attributes.getValue("customFormat"))) {
            readStyle(attributes.getValue("s"), hidden);
        }
    }

    private void readStyle(String style, boolean hidden) {
        rowOrColumnStyles |= style != null && !hidden && styles.isVisible(parseNumber(style));
    }

    /**
     * Number of a row that may leave it out. Excel only opens files with ascending rows, and a row listed twice needs
     * no memory to be found this way.
     */
    static int nextRow(int previous, Attributes attributes) {
        String number = attributes.getValue("r");
        int row = number == null ? previous + 1 : parseIndex(number, TabularSheet.MAX_EXCEL_ROWS);
        if (row <= previous || row > TabularSheet.MAX_EXCEL_ROWS) {
            throw SheetUnreadableException.corrupted();
        }
        return row;
    }

    private void readFormula(Attributes attributes) {
        String type = attributes.getValue("t");
        String ref = attributes.getValue("ref");
        // each cell of a shared formula has a formula itself, and others can be in between
        if (ref != null && ("array".equals(type) || "dataTable".equals(type))) {
            formulaRanges.add(CellRange.parse(ref));
        }
    }

    private void readMerge(String ref) {
        if (ref == null) {
            throw SheetUnreadableException.corrupted();
        }
        CellRange range = CellRange.parse(ref);
        if (range.isSingleCell()) {
            // merges nothing
            return;
        }
        TabularMerge merge = new TabularMerge(range.firstRow(), range.lastRow(), range.firstColumn(),
                range.lastColumn());
        if (rows.visibleBetween(merge.firstRow(), merge.lastRow()) == 0
                || columns.visibleBetween(merge.firstColumn(), merge.lastColumn()) == 0) {
            return;
        }
        if (merges.size() == maxMerges) {
            throw new SheetTooLargeException(Limit.MERGES, maxMerges, merge.firstRow(), merge.firstColumn());
        }
        for (TabularMerge other : merges) {
            if (merge.overlaps(other)) {
                throw SheetUnreadableException.corrupted();
            }
        }
        merges.add(merge);
    }
}
