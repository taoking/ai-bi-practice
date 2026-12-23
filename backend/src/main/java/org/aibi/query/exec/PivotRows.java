package org.aibi.query.exec;

import java.util.List;

import org.aibi.query.result.PivotTotals;

/**
 * A pivot table as {@link PivotMatcher} puts it together; the ranks are gone.
 *
 * @param rows      the cells: row dimensions, column dimensions, measures; may be fewer than the limit even if
 *                  {@code truncated}, because a row group that was cut off is left out
 * @param truncated the database had more cells than the limit
 * @param totals    the other levels in execution order; empty when {@code rows} is
 */
public record PivotRows(List<List<Object>> rows, boolean truncated, List<PivotTotals> totals) {
}
