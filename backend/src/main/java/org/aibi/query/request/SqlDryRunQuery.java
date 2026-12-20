package org.aibi.query.request;

import java.util.Objects;

/**
 * SQL dataset dry-run (PRD US-33, US-34, openapi {@code dryRunSql}): validates the SQL through {@code SqlGuard},
 * wraps it as a subquery and returns the first {@link RowLimits#PREVIEW} rows in database order.
 */
public record SqlDryRunQuery(long datasourceId, String sql) implements QueryRequest {

    public SqlDryRunQuery {
        Objects.requireNonNull(sql, "sql");
    }

    @Override
    public QueryEntry entry() {
        return QueryEntry.SQL_DRY_RUN;
    }

    /** Leaves SQL text out: it must not reach logs or exception messages (CR-004 §4.3). */
    @Override
    public String toString() {
        return "SqlDryRunQuery[datasourceId=" + datasourceId + ", sqlLength=" + sql.length() + "]";
    }
}
