package org.aibi.query.result;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import tools.jackson.databind.annotation.JsonSerialize;

/**
 * One level of subtotals or totals of a pivot table, mirrors {@code PivotTotals} in openapi.yaml (PRD US-53).
 *
 * @param rowDimensionCount grouped by the first so many row dimensions; 0 is not split by row
 * @param bySeries          whether also grouped by all column dimensions
 * @param truncated         whether this level itself was cut off by the row limit
 * @param rows              the row dimension values, the column dimension values (only if {@code bySeries}) and the
 *                          measures; cells as in {@link QueryResult#rows()}
 */
public record PivotTotals(int rowDimensionCount, boolean bySeries, boolean truncated,
        @JsonSerialize(using = RowsSerializer.class) List<List<Object>> rows) {

    public PivotTotals {
        List<List<Object>> copy = new ArrayList<>(rows.size());
        for (List<Object> row : rows) {
            // Cells may be null, which List.copyOf rejects.
            copy.add(Collections.unmodifiableList(new ArrayList<>(row)));
        }
        rows = Collections.unmodifiableList(copy);
    }
}
