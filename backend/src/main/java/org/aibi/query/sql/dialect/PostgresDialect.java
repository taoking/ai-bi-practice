package org.aibi.query.sql.dialect;

import java.sql.SQLException;
import java.util.Objects;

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

    private static final DialectCapabilities CAPABILITIES = new DialectCapabilities(true, true);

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
     * {@code date_trunc('<grain>', expression)::date} (ADR-003 rule 7). PG's {@code week} is the ISO week, which
     * starts on Monday. A {@code timestamptz} is truncated in the session time zone, which is the datasource zone
     * (架构 §2.8.1); a {@code date} argument goes through {@code timestamptz} in that same zone and comes back as
     * the same date, so DATE columns do not move with the zone. {@code NULL} stays {@code NULL}.
     */
    @Override
    public String renderTimeBucket(String expression, TimeGrain grain) {
        Objects.requireNonNull(expression, "expression");
        String field = switch (grain) {
            case DAY -> "day";
            case WEEK -> "week";
            case MONTH -> "month";
            case QUARTER -> "quarter";
            case YEAR -> "year";
        };
        return "date_trunc('" + field + "', " + expression + ")::date";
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
