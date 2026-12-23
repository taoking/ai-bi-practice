package org.aibi.query.result;

import java.util.List;
import java.util.Objects;

/**
 * One subtotal or total statement of a pivot table, mirrors {@code GeneratedSqlStatement} in openapi.yaml (PRD US-53,
 * US-94).
 *
 * @param rowDimensionCount the level, as in {@link PivotTotals#rowDimensionCount()}
 * @param bySeries          the level, as in {@link PivotTotals#bySeries()}
 * @param sql               parameterized SQL, as in {@link GeneratedSql#sql()}
 * @param params            bind values in the order of the {@code ?}
 * @param limit             the row limit of this statement; {@code LIMIT} in {@code sql} is one more
 * @param sqlSha256         the fingerprint logged for the same statement
 */
public record GeneratedSqlStatement(int rowDimensionCount, boolean bySeries, String sql, List<GeneratedSqlParam> params,
        int limit, String sqlSha256) {

    public GeneratedSqlStatement {
        Objects.requireNonNull(sql, "sql");
        params = List.copyOf(params);
        Objects.requireNonNull(sqlSha256, "sqlSha256");
    }

    /** Leaves SQL text and bind values out: neither may reach logs or exception messages (PRD §2.9, CR-004). */
    @Override
    public String toString() {
        return "GeneratedSqlStatement[length=" + sql.length() + ", params=" + params.size() + "]";
    }
}
