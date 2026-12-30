package org.aibi.query.result;

import java.util.List;
import java.util.Objects;

import org.aibi.datasource.api.DatabaseKind;

/**
 * The SQL that a report would run in one datasource, generated but not executed (PRD US-94, 架构 §2.6.8). Cells are only
 * known by their keys here; the {@code report} module turns this into {@code ReportSql} of openapi.yaml.
 *
 * @param timezone   IANA name of the datasource's time zone
 * @param sources    in the order they run, each with at least one statement
 * @param alignments the queries that match the groups of several sources, in the order of the request. They would run as
 *                   well, but what they say depends on the results of others, so there is no SQL
 */
public record GeneratedReportSql(long datasourceId, DatabaseKind datasourceType, String timezone, List<Source> sources,
        List<Alignment> alignments) {

    public GeneratedReportSql {
        Objects.requireNonNull(datasourceType, "datasourceType");
        Objects.requireNonNull(timezone, "timezone");
        sources = List.copyOf(sources);
        alignments = List.copyOf(alignments);
    }

    /**
     * @param key        of the request: the ID of the source in the template
     * @param statements in the order they run
     */
    public record Source(String key, List<Statement> statements) {

        public Source {
            Objects.requireNonNull(key, "key");
            statements = List.copyOf(statements);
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
     * @param limit     the most rows it may have; {@code LIMIT} in {@code sql} is one more
     * @param sqlSha256 the fingerprint logged by {@code query.executed} for the same statement
     */
    public record Statement(Kind kind, List<String> groupKeys, List<String> valueKeys, String sql,
            List<GeneratedSqlParam> params, int limit, String sqlSha256) {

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
