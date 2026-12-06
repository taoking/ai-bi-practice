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

    /**
     * The MySQL forms of ADR-003 rule 7, each a {@code DATE}:
     * <ul>
     *   <li>day: {@code DATE(e)};</li>
     *   <li>week: {@code DATE_SUB(DATE(e), INTERVAL WEEKDAY(e) DAY)}; {@code WEEKDAY} is 0 on Monday;</li>
     *   <li>month: {@code CAST(DATE_FORMAT(e, '%Y-%m-01') AS DATE)};</li>
     *   <li>quarter: {@code DATE_ADD(MAKEDATE(YEAR(e), 1), INTERVAL (QUARTER(e) - 1) QUARTER)}, the function form of
     *       ADR-003's {@code MAKEDATE(...) + INTERVAL ... QUARTER}, so the bucket is a single term wherever the
     *       renderer puts it (e.g. before {@code IS NULL} in ORDER BY);</li>
     *   <li>year: {@code MAKEDATE(YEAR(e), 1)}.</li>
     * </ul>
     * A {@code TIMESTAMP} value is converted to the session time zone, the datasource zone, before these functions
     * see it (架构 §2.8.1); {@code DATE} and {@code DATETIME} are taken as stored. {@code NULL} stays {@code NULL}.
     */
    @Override
    public String renderTimeBucket(String expression, TimeGrain grain) {
        Objects.requireNonNull(expression, "expression");
        return switch (grain) {
            case DAY -> "DATE(" + expression + ")";
            case WEEK -> "DATE_SUB(DATE(" + expression + "), INTERVAL WEEKDAY(" + expression + ") DAY)";
            case MONTH -> "CAST(DATE_FORMAT(" + expression + ", '%Y-%m-01') AS DATE)";
            case QUARTER -> "DATE_ADD(MAKEDATE(YEAR(" + expression + "), 1), INTERVAL (QUARTER(" + expression
                    + ") - 1) QUARTER)";
            case YEAR -> "MAKEDATE(YEAR(" + expression + "), 1)";
        };
    }

    @Override
    public String renderAsText(String expression, DataType dataType) {
        Objects.requireNonNull(expression, "expression");
        Objects.requireNonNull(dataType, "dataType");
        return switch (dataType) {
            case STRING -> expression;
            case INTEGER, DECIMAL, DATE -> "CAST(" + expression + " AS CHAR)";
            case DATETIME -> "DATE_FORMAT(" + expression + ", '%Y-%m-%dT%H:%i:%s')";
            case BOOLEAN -> "(CASE WHEN " + expression + " THEN 'true' ELSE 'false' END)";
            case UNKNOWN -> throw new IllegalArgumentException("cannot render UNKNOWN as text");
        };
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

    /**
     * Under {@code ONLY_FULL_GROUP_BY} MySQL accepts a grouped expression such as {@code DATE(`d`)} in ORDER BY only
     * as a whole: {@code DATE(`d`) IS NULL} fails with 1055, since {@code `d`} itself is not grouped. The null flag
     * therefore wraps it in {@code ANY_VALUE}, which only lifts that check (within a group the expression has one
     * value) and does not aggregate: {@code ANY_VALUE(expression) IS NULL, expression ASC|DESC}.
     */
    @Override
    public String renderGroupedNullsLast(String expression, OrderItem.Direction direction) {
        return "ANY_VALUE(" + expression + ") IS NULL, " + expression + switch (direction) {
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
