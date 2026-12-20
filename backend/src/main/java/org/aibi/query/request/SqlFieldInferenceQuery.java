package org.aibi.query.request;

import java.util.Objects;

/**
 * SQL dataset field inference (PRD US-33, 架构 §2.6.1): validates the SQL through {@code SqlGuard} and runs
 * {@code SELECT * FROM (<sql>) AS t LIMIT 0} to infer column names and types from {@code ResultSetMetaData}.
 */
public record SqlFieldInferenceQuery(long datasourceId, String sql) implements QueryRequest {

    public SqlFieldInferenceQuery {
        Objects.requireNonNull(sql, "sql");
    }

    @Override
    public QueryEntry entry() {
        return QueryEntry.SQL_FIELD_INFERENCE;
    }

    /** Leaves SQL text out: it must not reach logs or exception messages (CR-004 §4.3). */
    @Override
    public String toString() {
        return "SqlFieldInferenceQuery[datasourceId=" + datasourceId + ", sqlLength=" + sql.length() + "]";
    }
}
