package org.aibi.query.exec;

import java.util.List;

/**
 * Rows of one statement as read, before {@link PivotMatcher} matches them.
 *
 * @param rows     at most {@code limit} rows, cells in output order; cells may be {@code null}
 * @param extraRow the row after them, which shows where the result was cut off; {@code null} when there is none
 */
record LevelRows(List<List<Object>> rows, List<Object> extraRow) {

    boolean truncated() {
        return extraRow != null;
    }
}
