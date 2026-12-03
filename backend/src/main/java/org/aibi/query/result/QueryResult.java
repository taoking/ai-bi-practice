package org.aibi.query.result;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Result of every data endpoint, mirrors {@code QueryResult} in openapi.yaml.
 *
 * <p>Cells hold Java values ({@code String}, {@code Long}, {@code BigDecimal}, {@code Boolean},
 * {@code LocalDate}, {@code LocalDateTime} or {@code null}); their JSON form (US-24, 数据模型 §4.3) is
 * completed by #96.
 *
 * @param rows      one list per row, in the order of {@code columns}; cells may be {@code null}
 * @param truncated more rows than {@code limit} matched (one extra row is fetched to tell, US-25)
 * @param limit     the row limit actually used
 */
public record QueryResult(List<ResultColumn> columns, List<List<Object>> rows, boolean truncated, int limit) {

    public QueryResult {
        columns = List.copyOf(columns);
        if (limit < 0) {
            throw new IllegalArgumentException("limit must not be negative");
        }
        List<List<Object>> copy = new ArrayList<>(rows.size());
        for (List<Object> row : rows) {
            if (row.size() != columns.size()) {
                throw new IllegalArgumentException("row has " + row.size() + " cells, expected " + columns.size());
            }
            // Cells may be null, which List.copyOf rejects.
            copy.add(Collections.unmodifiableList(new ArrayList<>(row)));
        }
        rows = Collections.unmodifiableList(copy);
    }

    /** Length of {@code rows}. */
    public int rowCount() {
        return rows.size();
    }
}
