package org.aibi.query.result;

import java.util.List;
import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonInclude;

import org.aibi.datasource.api.DatabaseKind;

/**
 * The SQL a chart query would run, generated but not executed (PRD US-94, 架构 §2.6.4); mirrors {@code GeneratedSql}
 * in openapi.yaml.
 *
 * @param sql              parameterized SQL, the same text the database gets when the query runs
 * @param params           bind values in the order of the {@code ?}
 * @param timezone         IANA name of the datasource's time zone
 * @param limit            the row limit used; {@code LIMIT} in {@code sql} is one more (US-25)
 * @param sqlSha256        the fingerprint logged by {@code query.executed} for the same statement
 * @param ignoredFilterIds only for {@code DASHBOARD_CHART_DATA}, added by the dashboard module: the filters sent but not
 *                         applying to the chart; {@code null} for every other entry, and then left out of the JSON
 */
public record GeneratedSql(String sql, List<GeneratedSqlParam> params, DatabaseKind datasourceType, String timezone,
        int limit, String sqlSha256, @JsonInclude(JsonInclude.Include.NON_NULL) List<String> ignoredFilterIds) {

    public GeneratedSql {
        Objects.requireNonNull(sql, "sql");
        params = List.copyOf(params);
        Objects.requireNonNull(datasourceType, "datasourceType");
        Objects.requireNonNull(timezone, "timezone");
        Objects.requireNonNull(sqlSha256, "sqlSha256");
        ignoredFilterIds = ignoredFilterIds == null ? null : List.copyOf(ignoredFilterIds);
    }

    /** Without {@code ignoredFilterIds}. */
    public GeneratedSql(String sql, List<GeneratedSqlParam> params, DatabaseKind datasourceType, String timezone,
            int limit, String sqlSha256) {
        this(sql, params, datasourceType, timezone, limit, sqlSha256, null);
    }

    /** Leaves SQL text and bind values out: neither may reach logs or exception messages (PRD §2.9, CR-004). */
    @Override
    public String toString() {
        return "GeneratedSql[length=" + sql.length() + ", params=" + params.size() + "]";
    }
}
