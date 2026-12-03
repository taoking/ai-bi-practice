package org.aibi.query.sql.dialect;

import java.sql.SQLException;

import org.aibi.common.error.ErrorCode;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.sql.ast.OrderItem;

/**
 * What differs between the databases (PRD US-22 first item, ADR-003). The renderer builds everything else; a
 * dialect only renders fixed fragments around already rendered sub-expressions and never splices a string from
 * the IR into SQL (ADR-003 rule 4). Implementations are stateless singletons.
 *
 * <p>Arguments named {@code expression} are SQL text the renderer produced from the AST: quoted identifiers,
 * aggregates and the like, never user values.
 */
public interface Dialect {

    /** The dialect for a datasource's database type (架构 §2.2). */
    static Dialect forKind(DatabaseKind kind) {
        return switch (kind) {
            case POSTGRESQL -> PostgresDialect.INSTANCE;
            case MYSQL -> throw new UnsupportedOperationException("the MySQL dialect arrives with #95");
        };
    }

    DatabaseKind kind();

    /**
     * A schema, table or column name as a quoted identifier, with the quote character inside doubled (ADR-003
     * rule 2). Every identifier is quoted, so reserved words, spaces and quotes in names are safe.
     *
     * @throws IllegalArgumentException for an empty name or one containing NUL
     */
    String quoteIdentifier(String identifier);

    /** The clause that returns at most {@code rows} rows, without a leading space, e.g. {@code LIMIT 101}. */
    String renderLimit(int rows);

    /**
     * {@code expression} truncated to the first day of its {@code grain}, as a date (US-23, ADR-003 rule 7; weeks
     * start on Monday).
     */
    String renderTimeBucket(String expression, TimeGrain grain);

    /**
     * Case-insensitive "contains" with exactly one {@code ?} for the pattern (ADR-003 rule 5): both dialects
     * write {@code LOWER(expression) LIKE LOWER(?) ESCAPE '<escape>'}. Bind {@link #containsPattern} to it.
     */
    String renderContainsIgnoreCase(String expression);

    /**
     * The value to bind for {@link #renderContainsIgnoreCase}: {@code text} with {@code %}, {@code _} and the
     * escape character escaped, between two {@code %}, so every character of {@code text} matches literally.
     */
    String containsPattern(String text);

    /** {@code expression} as an ORDER BY key in {@code direction} with nulls last in both directions (US-22). */
    String renderNullsLast(String expression, OrderItem.Direction direction);

    /** A boolean literal, e.g. for an empty AND. Filter values are never literals, they are bound. */
    String renderBoolean(boolean value);

    /**
     * Error code of a database error during execution (ADR-006 §3, 架构 §2.6.3): {@code QUERY_BUSY},
     * {@code QUERY_TIMEOUT}, {@code DATASOURCE_UNAVAILABLE} or {@code QUERY_FAILED}. Connection-level errors are
     * classified by {@code ConnectionErrors} first.
     */
    ErrorCode mapError(SQLException e);

    DialectCapabilities capabilities();
}
