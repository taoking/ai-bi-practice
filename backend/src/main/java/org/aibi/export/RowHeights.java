package org.aibi.export;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Heights for rows that would cut off a large font (架构 §2.16.3). Rows normally get none, and the program that opens
 * the file fits them to the largest font, also for a merged cell within one row. A merged cell over several rows is
 * left out of that (seen in LibreOffice), so its rows are made high enough here.
 */
final class RowHeights {

    /** Line height per font size; a bit more than Calibri needs, as Chinese text falls back to other fonts. */
    private static final float LINE_HEIGHT = 1.35f;

    private RowHeights() {
    }

    /**
     * Height in points by 1-based row, only for rows that need one.
     *
     * @param cells sorted by row and column
     */
    static TreeMap<Integer, Float> of(TabularSheet sheet, List<TabularCell> cells) {
        MergeSweep merges = new MergeSweep(sheet.merges());
        Map<Integer, Float> fitted = new HashMap<>();
        Map<TabularMerge, Float> needed = new HashMap<>();
        for (TabularCell cell : cells) {
            Integer size = cell.style().fontSizePt();
            if (size == null || size <= StyleCache.DEFAULT_FONT_SIZE_PT || cell.value() == null) {
                continue;
            }
            TabularMerge merge = merges.at(cell.row(), cell.column());
            if (merge == null || merge.firstRow() == merge.lastRow()) {
                fitted.merge(cell.row(), size * LINE_HEIGHT, Math::max);
            } else if (merge.firstRow() == cell.row() && merge.firstColumn() == cell.column()) {
                needed.put(merge, size * LINE_HEIGHT);
            }
        }

        TreeMap<Integer, Float> heights = new TreeMap<>();
        for (TabularMerge merge : sheet.merges()) {
            Float height = needed.get(merge);
            if (height != null) {
                enlarge(merge, height, fitted, heights);
            }
        }
        return heights;
    }

    /** Spreads what is missing evenly over the rows of the merged cell. */
    private static void enlarge(TabularMerge merge, float needed, Map<Integer, Float> fitted,
            Map<Integer, Float> heights) {
        float available = 0;
        for (int row = merge.firstRow(); row <= merge.lastRow() && available < needed; row++) {
            available += current(row, fitted, heights);
        }
        if (available >= needed) {
            return;
        }
        float extra = (needed - available) / (merge.lastRow() - merge.firstRow() + 1);
        for (int row = merge.firstRow(); row <= merge.lastRow(); row++) {
            heights.put(row, Math.min(PageSetup.MAX_ROW_HEIGHT_PT, current(row, fitted, heights) + extra));
        }
    }

    private static float current(int row, Map<Integer, Float> fitted, Map<Integer, Float> heights) {
        Float height = heights.get(row);
        return height != null ? height : Math.max(PageSetup.LINE_HEIGHT_PT, fitted.getOrDefault(row, 0f));
    }
}
