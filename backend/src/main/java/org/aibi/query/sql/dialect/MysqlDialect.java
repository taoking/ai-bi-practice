package org.aibi.query.sql.dialect;

import java.sql.SQLException;
import java.util.Objects;

import org.aibi.common.error.ErrorCode;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.session.ConnectionErrors;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.sql.ast.OrderItem;

/**
 * MySQL 8 (ADR-003). The connection pins a fixed {@code sql_mode} without {@code ANSI_QUOTES} and
 * {@code NO_BACKSLASH_ESCAPES} (ADR-006 §2 item 3), so backticks quote identifiers, double quotes would be strings,
 * and {@code '!'} is a plain string literal. Values are bound, never written as literals.
 *
 * <p>Differences from PG that tests have to keep in mind: the default collation {@code utf8mb4_0900_ai_ci} compares
 * case- and accent-insensitively (the sample data has no values differing only so, sample-data/README.md), and
 * {@code AVG} / {@code /} precision comes from the session's {@code div_precision_increment = 30} (ADR-007), not
 * from anything written here.
 */
public final class MysqlDialect implements Dialect {

    public static final MysqlDialect INSTANCE = new MysqlDialect();

    /** LIKE escape character, the same as PG's. Not MySQL's default backslash, which string parsing also uses. */
    static final char ESCAPE = '!';

    private static final DialectCapabilities CAPABILITIES = new DialectCapabilities(false, false);

    private MysqlDialect() {
    }

    @Override
    public DatabaseKind kind() {
        return DatabaseKind.MYSQL;
    }

    /** Backticks; a backtick inside is written twice. */
    @Override
    public String quoteIdentifier(String identifier) {
        Objects.requireNonNull(identifier, "identifier");
        if (identifier.isEmpty()) {
            throw new IllegalArgumentException("identifier must not be empty");
        }
        if (identifier.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("identifier contains NUL");
        }
        return '`' + identifier.replace("`", "``") + '`';
    }

    @Override
    public String renderLimit(int rows) {
        if (rows < 0) {
            throw new IllegalArgumentException("limit must not be negative: " + rows);
        }
        return "LIMIT " + rows;
    }

    /** #97 (US-23) adds the MySQL forms of ADR-003 rule 7 with the US-23 boundary tests. */
    @Override
    public String renderTimeBucket(String expression, TimeGrain grain) {
        Objects.requireNonNull(grain, "grain");
        throw new UnsupportedOperationException("time grains arrive with #97");
    }

    @Override
    public char likeEscape() {
        return ESCAPE;
    }

    /**
     * MySQL has no {@code NULLS LAST}: ascending puts nulls first. An extra key {@code expression IS NULL} (0 before
     * 1) moves them last in both directions (ADR-003 rule 6).
     */
    @Override
    public String renderNullsLast(String expression, OrderItem.Direction direction) {
        return expression + " IS NULL, " + expression + switch (direction) {
            case ASC -> " ASC";
            case DESC -> " DESC";
        };
    }

    /** {@code TRUE} / {@code FALSE} are MySQL keywords for 1 / 0. */
    @Override
    public String renderBoolean(boolean value) {
        return value ? "TRUE" : "FALSE";
    }

    /**
     * ADR-006 §3 for MySQL: {@link ConnectionErrors#classifyExecution} first (pool wait → {@code QUERY_BUSY};
     * {@code 3024} {@code max_execution_time} exceeded, {@code 1317} interrupted by {@code KILL QUERY} or the driver's
     * own timeout → {@code QUERY_TIMEOUT}; SQLSTATE class {@code 08} → {@code DATASOURCE_UNAVAILABLE}), everything else
     * {@code QUERY_FAILED}, including {@code 1792} (read-only transaction), whose message the executor replaces.
     */
    @Override
    public ErrorCode mapError(SQLException e) {
        return ConnectionErrors.classifyExecution(e, DatabaseKind.MYSQL).orElse(ErrorCode.QUERY_FAILED);
    }

    @Override
    public DialectCapabilities capabilities() {
        return CAPABILITIES;
    }
}
