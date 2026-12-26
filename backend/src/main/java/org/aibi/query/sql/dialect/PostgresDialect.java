package org.aibi.query.sql.dialect;

import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.StringJoiner;

import org.aibi.common.error.ErrorCode;
import org.aibi.common.type.DataType;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.session.ConnectionErrors;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.sql.ast.OrderItem;

/**
 * PostgreSQL (ADR-003). The connection pins {@code search_path = pg_catalog} and {@code standard_conforming_strings
 * = on} (ADR-006 §2 item 3), so the unqualified {@code LOWER} below is always {@code pg_catalog.lower} and
 * {@code '!'} is a plain string literal.
 */
public final class PostgresDialect implements Dialect {

    public static final PostgresDialect INSTANCE = new PostgresDialect();

    /** LIKE escape character. Not a backslash, so the literal reads the same whatever the string settings. */
    static final char ESCAPE = '!';

    private static final DialectCapabilities CAPABILITIES = new DialectCapabilities(true, true, false);

    private PostgresDialect() {
    }

    @Override
    public DatabaseKind kind() {
        return DatabaseKind.POSTGRESQL;
    }

    /** Double quotes; a double quote inside is written twice. */
    @Override
    public String quoteIdentifier(String identifier) {
        Objects.requireNonNull(identifier, "identifier");
        if (identifier.isEmpty()) {
            throw new IllegalArgumentException("identifier must not be empty");
        }
        if (identifier.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("identifier contains NUL");
        }
        return '"' + identifier.replace("\"", "\"\"") + '"';
    }

    @Override
    public String renderLimit(int rows) {
        if (rows < 0) {
            throw new IllegalArgumentException("limit must not be negative: " + rows);
        }
        return "LIMIT " + rows;
    }

    /**
     * PG weeks start on Monday (ADR-003 rule 7). Cast to timestamp without time zone to keep DATE
     * independent of the session zone, even on skipped days (Pacific/Apia, 2011-12-30). Otherwise PG
     * implicitly converts DATE to timestamptz. The cast preserves timestamp and converts timestamptz
     * to the datasource's local time via the session zone (架构 §2.8.1). NULL stays NULL.
     */
    @Override
    public String renderTimeBucket(String expression, TimeGrain grain) {
        Objects.requireNonNull(expression, "expression");
        String date = "CAST(" + expression + " AS date)";
        String field = grain.name().toLowerCase(Locale.ROOT);
        String bucket = "date_trunc('" + field + "', CAST(" + expression + " AS timestamp))::date";

        // DATE reaches 5874897 AD. Even a timestamptz can cross the timestamp limits in local time.
        // Compare as dates first, so the CASE never evaluates a failing cast for those rows.
        // PG's first day (Julian day 0) is a Monday. Its month, quarter and year start before
        // PG's date range: use that first day as their group key. No other bucket shares it.
        String lowerBound = switch (grain) {
            case DAY, WEEK -> "DATE '4714-11-24 BC'";
            case MONTH -> "DATE '4714-12-01 BC'";
            case QUARTER, YEAR -> "DATE '4713-01-01 BC'";
        };
        String firstBucket = switch (grain) {
            case DAY, WEEK -> date; // Only possible for a local date just before Julian day 0.
            case MONTH, QUARTER, YEAR -> "DATE '4714-11-24 BC'";
        };
        return "(CASE WHEN " + date + " BETWEEN " + lowerBound + " AND DATE '294276-12-31' THEN " + bucket
                + " WHEN NOT isfinite(" + date + ") THEN " + date
                + " WHEN " + date + " < " + lowerBound + " THEN " + firstBucket
                + " ELSE " + lateDateBucket(date, grain) + " END)";
    }

    /** Keep distinct group keys above the timestamp range using only DATE operations. */
    private static String lateDateBucket(String date, TimeGrain grain) {
        return switch (grain) {
            case DAY -> date;
            case WEEK -> date + " - (EXTRACT(ISODOW FROM " + date + ")::int - 1)";
            case MONTH -> date + " - (EXTRACT(DAY FROM " + date + ")::int - 1)";
            case QUARTER -> "make_date(EXTRACT(YEAR FROM " + date + ")::int, (EXTRACT(MONTH FROM " + date
                    + ")::int - 1) / 3 * 3 + 1, 1)";
            case YEAR -> date + " - (EXTRACT(DOY FROM " + date + ")::int - 1)";
        };
    }

    @Override
    public String renderAsText(String expression, DataType dataType) {
        Objects.requireNonNull(expression, "expression");
        Objects.requireNonNull(dataType, "dataType");
        return switch (dataType) {
            case STRING -> expression;
            case INTEGER, DECIMAL, DATE -> "CAST(" + expression + " AS text)";
            case DATETIME -> "to_char(" + expression + ", 'YYYY-MM-DD\"T\"HH24:MI:SS')";
            case BOOLEAN -> "(CASE WHEN " + expression + " THEN 'true' ELSE 'false' END)";
            case UNKNOWN -> throw new IllegalArgumentException("cannot render UNKNOWN as text");
        };
    }

    @Override
    public char likeEscape() {
        return ESCAPE;
    }

    @Override
    public String renderNullsLast(String expression, OrderItem.Direction direction) {
        return expression + switch (direction) {
            case ASC -> " ASC NULLS LAST";
            case DESC -> " DESC NULLS LAST";
        };
    }

    /**
     * {@code char(n)} loses its padding, and {@code name} no longer cuts what it is compared with to 63 bytes. The collation
     * stays.
     */
    @Override
    public String renderPlainText(String expression) {
        return "CAST(" + expression + " AS text)";
    }

    /** {@code pg_type.typname} of the case-insensitive type, which is an extension. */
    private static final String CITEXT = "citext";

    /**
     * What makes PostgreSQL see two different texts as equal: the type {@code citext}, and collations that are not
     * deterministic. Everything else has the same, empty rule. In a UNION with {@code text}, {@code citext} becomes
     * {@code text}, and a default collation gives way to another one without a word (架构 §2.6.7).
     *
     * <p>The type and collation of a column are known without a row, so {@code LIMIT 0} reads none. Domains are followed to
     * their base type; a column has the collation of its domain already.
     */
    @Override
    public String renderKeyRules(List<Key> keys) {
        StringJoiner found = new StringJoiner(" UNION ALL ");
        for (int i = 0; i < keys.size(); i++) {
            found.add("SELECT " + i + ", pg_typeof(v)::oid, pg_collation_for(v)::regcollation::oid FROM (SELECT (SELECT "
                    + keys.get(i).column() + keys.get(i).rows() + " LIMIT 0) AS v) AS q");
        }
        return "WITH RECURSIVE f(key_no, typ, coll) AS (" + found + "), base(key_no, typ, coll) AS ("
                + "SELECT key_no, typ, coll FROM f UNION ALL SELECT b.key_no, t.typbasetype, b.coll FROM base AS b"
                + " JOIN pg_type AS t ON t.oid = b.typ AND t.typtype = 'd') "
                + "SELECT b.key_no, concat_ws('/', CASE WHEN t.typname = '" + CITEXT + "' THEN '" + CITEXT + "' END,"
                + " CASE WHEN NOT c.collisdeterministic THEN c.oid::text END) AS rule FROM base AS b"
                + " JOIN pg_type AS t ON t.oid = b.typ AND t.typtype <> 'd'"
                + " LEFT JOIN pg_collation AS c ON c.oid = b.coll ORDER BY b.key_no";
    }

    @Override
    public boolean comparesByType(String rule) {
        return rule.startsWith(CITEXT);
    }

    @Override
    public String renderBoolean(boolean value) {
        return value ? "TRUE" : "FALSE";
    }

    /**
     * ADR-006 §3 for PG: {@link ConnectionErrors#classifyExecution} first (pool wait → {@code QUERY_BUSY},
     * {@code 57014} canceled by the statement timeout → {@code QUERY_TIMEOUT}, class {@code 08} and
     * {@code 57P01}～{@code 57P03} → {@code DATASOURCE_UNAVAILABLE}), everything else {@code QUERY_FAILED}, including
     * {@code 25006} (read-only transaction), whose message the executor replaces.
     */
    @Override
    public ErrorCode mapError(SQLException e) {
        return ConnectionErrors.classifyExecution(e, DatabaseKind.POSTGRESQL).orElse(ErrorCode.QUERY_FAILED);
    }

    @Override
    public DialectCapabilities capabilities() {
        return CAPABILITIES;
    }
}
