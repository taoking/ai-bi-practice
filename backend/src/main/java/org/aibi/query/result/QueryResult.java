package org.aibi.query.result;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;

import tools.jackson.databind.annotation.JsonSerialize;

/**
 * Result of every data endpoint, mirrors {@code QueryResult} in openapi.yaml.
 *
 * <p>Cells hold Java values ({@code String}, {@code Long} or {@code BigInteger}, {@code BigDecimal},
 * {@code Boolean}, {@code LocalDate}, {@code LocalDateTime} or {@code null}); {@link RowsSerializer} writes their
 * JSON form (US-24, 数据模型 §4.3). {@code rowCount} is written too (openapi.yaml marks it required).
 *
 * @param rows      one list per row, in the order of {@code columns}; cells may be {@code null}
 * @param truncated more rows than {@code limit} matched (one extra row is fetched to tell, US-25)
 * @param limit     the row limit actually used
 * @param ignoredFilterIds only for dashboard chart data ({@code DASHBOARD_CHART_DATA}): the dashboard filters sent but
 *                  not applying to the chart (openapi.yaml {@code QueryResult.ignoredFilterIds}); {@code null} for
 *                  every other entry, and then left out of the JSON
 */
@JsonPropertyOrder({"columns", "rows", "rowCount", "truncated", "limit", "ignoredFilterIds"})
public record QueryResult(List<ResultColumn> columns, @JsonSerialize(using = RowsSerializer.class) List<List<Object>> rows,
        boolean truncated, int limit, @JsonInclude(JsonInclude.Include.NON_NULL) List<String> ignoredFilterIds) {

    public QueryResult {
        columns = List.copyOf(columns);
        ignoredFilterIds = ignoredFilterIds == null ? null : List.copyOf(ignoredFilterIds);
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

    /** A result of any entry but dashboard chart data: no {@code ignoredFilterIds}. */
    public QueryResult(List<ResultColumn> columns, List<List<Object>> rows, boolean truncated, int limit) {
        this(columns, rows, truncated, limit, null);
    }

    /** Length of {@code rows}. */
    @JsonProperty("rowCount")
    public int rowCount() {
        return rows.size();
    }
}
