package org.aibi.query.result;

import java.util.List;
import java.util.Objects;

import org.aibi.datasource.api.DatabaseKind;

/**
 * Result of {@code QueryService.inferSqlColumns}: the preprocessed SQL text (trimmed, single trailing semicolon
 * stripped, ready to store in {@code dataset.sql_text}), the datasource's dialect, and the columns inferred from
 * {@code ResultSetMetaData}.
 */
public record InferredSql(String normalizedSql, DatabaseKind kind, List<InferredColumn> columns) {

    public InferredSql {
        Objects.requireNonNull(normalizedSql, "normalizedSql");
        Objects.requireNonNull(kind, "kind");
        columns = List.copyOf(columns);
    }

    /** Leaves SQL text out: it must not reach logs or exception messages (CR-004 §4.3). */
    @Override
    public String toString() {
        return "InferredSql[kind=" + kind + ", sqlLength=" + normalizedSql.length()
                + ", columns=" + columns.size() + "]";
    }
}
