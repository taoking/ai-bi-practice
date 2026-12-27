package org.aibi.export;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Generic 2D tabular sheet input for {@link ExcelExporter} (架构 §2.16.1, §2.16.3, ADR-009).
 *
 * <p>Independent of reports, charts and queries: business modules adapt their own models into a {@code TabularSheet}.
 * Body coordinates are 1-based ({@code 1..rowCount}, {@code 1..columnCount}); an empty sheet may use
 * {@code rowCount = 0} or {@code columnCount = 0} with empty {@code cells} and {@code merges}.
 *
 * @param sheetName      worksheet title (sanitized for Excel illegal characters and 31-char limit on export; empty
 *                       defaults to {@code "Sheet1"})
 * @param rowCount       body row count ({@code >= 0}, at most Excel's 1,048,576 rows)
 * @param columnCount    body column count ({@code >= 0}, at most Excel's 16,384 columns)
 * @param columnWidthsPx optional per-column widths in pixels; {@code null} means default width for all columns;
 *                       otherwise length must equal {@code columnCount} and {@code null} elements use the default width
 * @param cells          sparse body cells, preferably sorted by {@code (row, column)} ascending
 * @param merges         non-overlapping 1-based inclusive merged regions inside the body
 * @param footerLines    optional metadata/notice lines written below the body after one blank row (plain text): in
 *                       column 1, or merged across the table and wrapped when there is a {@code page}
 * @param page           print setup, {@code null} for none
 */
public record TabularSheet(
        String sheetName,
        int rowCount,
        int columnCount,
        List<Integer> columnWidthsPx,
        List<TabularCell> cells,
        List<TabularMerge> merges,
        List<String> footerLines,
        TabularPage page) {

    /** Excel OOXML (.xlsx) hard row limit (2^20). */
    public static final int MAX_EXCEL_ROWS = 1_048_576;
    /** Excel OOXML (.xlsx) hard column limit (2^14). */
    public static final int MAX_EXCEL_COLUMNS = 16_384;

    private static final Comparator<TabularMerge> MERGE_ORDER = Comparator
            .comparingInt(TabularMerge::firstRow)
            .thenComparingInt(TabularMerge::firstColumn);

    public TabularSheet {
        if (rowCount < 0 || rowCount > MAX_EXCEL_ROWS) {
            throw new IllegalArgumentException("rowCount must be between 0 and " + MAX_EXCEL_ROWS);
        }
        if (columnCount < 0 || columnCount > MAX_EXCEL_COLUMNS) {
            throw new IllegalArgumentException("columnCount must be between 0 and " + MAX_EXCEL_COLUMNS);
        }
        if (columnWidthsPx != null) {
            if (columnWidthsPx.size() != columnCount) {
                throw new IllegalArgumentException("columnWidthsPx size must equal columnCount");
            }
            for (Integer width : columnWidthsPx) {
                if (width != null && width <= 0) {
                    throw new IllegalArgumentException("column width must be positive when specified");
                }
            }
            columnWidthsPx = Collections.unmodifiableList(new ArrayList<>(columnWidthsPx));
        }
        cells = cells == null ? List.of() : List.copyOf(cells);
        for (TabularCell cell : cells) {
            if (cell.row() > rowCount || cell.column() > columnCount) {
                throw new IllegalArgumentException("cell (" + cell.row() + ", " + cell.column()
                        + ") is outside sheet bounds (" + rowCount + "x" + columnCount + ")");
            }
        }
        merges = merges == null ? List.of() : List.copyOf(merges);
        validateMerges(merges, rowCount, columnCount);
        footerLines = footerLines == null ? List.of() : List.copyOf(footerLines);
        if (page != null && page.lastHeaderRow() != null && page.lastHeaderRow() > rowCount) {
            throw new IllegalArgumentException("header rows are outside the sheet (" + rowCount + " rows)");
        }
    }

    /** Without print setup. */
    public TabularSheet(String sheetName, int rowCount, int columnCount, List<Integer> columnWidthsPx,
            List<TabularCell> cells, List<TabularMerge> merges, List<String> footerLines) {
        this(sheetName, rowCount, columnCount, columnWidthsPx, cells, merges, footerLines, null);
    }

    private static void validateMerges(List<TabularMerge> merges, int rowCount, int columnCount) {
        for (TabularMerge merge : merges) {
            if (merge.lastRow() > rowCount || merge.lastColumn() > columnCount) {
                throw new IllegalArgumentException("merge " + merge
                        + " is outside sheet bounds (" + rowCount + "x" + columnCount + ")");
            }
        }
        if (merges.size() < 2) {
            return;
        }
        List<TabularMerge> sorted = new ArrayList<>(merges);
        sorted.sort(MERGE_ORDER);
        for (int i = 0; i < sorted.size(); i++) {
            TabularMerge current = sorted.get(i);
            for (int j = i + 1; j < sorted.size(); j++) {
                TabularMerge other = sorted.get(j);
                if (other.firstRow() > current.lastRow()) {
                    break;
                }
                if (current.overlaps(other)) {
                    throw new IllegalArgumentException("merged regions overlap: " + current + " and " + other);
                }
            }
        }
    }
}
