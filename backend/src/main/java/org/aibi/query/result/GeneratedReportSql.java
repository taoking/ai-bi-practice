package org.aibi.query.result;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The SQL that a report would run, generated but not executed (PRD US-94, 架构 §2.6.8). Cells are only known by their keys
 * here; the {@code report} module turns this into {@code ReportSql} of openapi.yaml.
 *
 * @param limit       the most rows a statement may have, also when there is none; {@code LIMIT} in the SQL is one more
 * @param datasources by dataset ID, for every dataset of the request: also those of sources without statements
 * @param statements  by source key, in the order the sources and their statements run; never empty for a source, those that
 *                    no cell uses are not in it
 * @param alignments  the queries that match the groups of several sources, in the order of the request. They would run as
 *                    well, but what they say depends on the results of others, so there is no SQL
 */
public record GeneratedReportSql(int limit, Map<Long, Datasource> datasources, Map<String, List<Statement>> statements,
        List<Alignment> alignments) {

    public GeneratedReportSql {
        datasources = Collections.unmodifiableMap(new LinkedHashMap<>(datasources));
        statements = Collections.unmodifiableMap(new LinkedHashMap<>(statements));
        alignments = List.copyOf(alignments);
    }

    /**
     * @param type     {@code DatasourceType} of openapi.yaml; its name, because {@code report} may not use the enum of the
     *                 {@code datasource} module (架构 §2.3)
     * @param timezone IANA name of the datasource's time zone
     */
    public record Datasource(long id, String type, String timezone) {

        public Datasource {
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(timezone, "timezone");
        }
    }

    /** What a statement reads, see the levels of {@link org.aibi.query.request.ReportQuery}. */
    public enum Kind {
        AGGREGATES, DETAIL, UNIQUE_VALUE
    }

    /**
     * One statement.
     *
     * @param groupKeys what it is grouped by, outermost first
     * @param valueKeys the measures, columns or value it reads, in the order of the request; empty when it only reads what
     *                  groups there are
     * @param sql       parameterized SQL, the same text the database gets when the report runs
     * @param params    bind values in the order of the {@code ?}
     * @param sqlSha256 the fingerprint logged by {@code query.executed} for the same statement
     */
    public record Statement(Kind kind, List<String> groupKeys, List<String> valueKeys, String sql,
            List<GeneratedSqlParam> params, String sqlSha256) {

        public Statement {
            Objects.requireNonNull(kind, "kind");
            groupKeys = List.copyOf(groupKeys);
            valueKeys = List.copyOf(valueKeys);
            Objects.requireNonNull(sql, "sql");
            params = List.copyOf(params);
            Objects.requireNonNull(sqlSha256, "sqlSha256");
        }

        /** How much text it holds: the UTF-16 length of the SQL and of the values. */
        public long textLength() {
            return sql.length() + params.stream().mapToLong(param -> param.value().length()).sum();
        }

        /** Leaves SQL text and bind values out: neither may reach logs or exception messages (PRD §2.9, CR-004). */
        @Override
        public String toString() {
            return "Statement[kind=" + kind + ", length=" + sql.length() + ", params=" + params.size() + "]";
        }
    }

    /**
     * One query that matches the texts of a group.
     *
     * @param sourceKeys the owner of the group first, then the sources linked to it
     */
    public record Alignment(String groupKey, List<String> sourceKeys) {

        public Alignment {
            Objects.requireNonNull(groupKey, "groupKey");
            sourceKeys = List.copyOf(sourceKeys);
        }
    }
}
