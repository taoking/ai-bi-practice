package org.aibi.export;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The first visible worksheet of a file, without its hidden rows and columns (架构 §2.16.4).
 *
 * @param rowCount       last row reached by {@code cells}, merged regions included
 * @param columnCount    last column reached by {@code cells}, merged regions included
 * @param columnWidthsPx one element per column, {@code null} for the default width
 * @param cells          at least one, sorted by row and column
 * @param notices        what was left out or changed, at most one per code, in the order of {@link ReadNotice.Code}
 */
public record ReadSheet(int rowCount, int columnCount, List<Integer> columnWidthsPx, List<ReadCell> cells,
        List<ReadNotice> notices) {

    public ReadSheet {
        columnWidthsPx = Collections.unmodifiableList(new ArrayList<>(columnWidthsPx));
        cells = List.copyOf(cells);
        notices = List.copyOf(notices);
    }
}
