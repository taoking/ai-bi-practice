package org.aibi.query.sql.dialect;

import java.sql.SQLException;
import java.util.Objects;

import org.aibi.common.error.ErrorCode;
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

    /** #97 (US-23) adds {@code date_trunc(..., expression)::date} with the US-23 boundary tests. */
    @Override
    public String renderTimeBucket(String expression, TimeGrain grain) {
        Objects.requireNonNull(grain, "grain");
        throw new UnsupportedOperationException("time grains arrive with #97");
    }

    @Override
    public String renderContainsIgnoreCase(String expression) {
        return "LOWER(" + expression + ") LIKE LOWER(?) ESCAPE '" + ESCAPE + "'";
    }

    @Override
    public String containsPattern(String text) {
        return '%' + escapeLike(text) + '%';
    }

    /** The escape character first, so the escapes added for {@code %} and {@code _} are not escaped again. */
    static String escapeLike(String text) {
        String e = String.valueOf(ESCAPE);
        return text.replace(e, e + e).replace("%", e + "%").replace("_", e + "_");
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
     * Connection-level classification of {@link ConnectionErrors#classifyExecution} (busy pool, canceled statement,
     * lost server), everything else {@code QUERY_FAILED}. The executor still calls {@code ConnectionErrors}
     * directly; #95 switches it to this method together with the MySQL codes.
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
