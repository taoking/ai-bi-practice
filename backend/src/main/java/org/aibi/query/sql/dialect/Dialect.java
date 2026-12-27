package org.aibi.query.sql.dialect;

import java.sql.SQLException;
import java.util.List;

import org.aibi.common.error.ErrorCode;
import org.aibi.common.type.DataType;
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
            case MYSQL -> MysqlDialect.INSTANCE;
            case MARIADB -> MariaDbDialect.INSTANCE;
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
     *
     * @param expression only a rendered column reference ({@code Expr.TimeBucket.column()}). Dialects may
     *                   repeat it, so bind parameters and arbitrary SQL expressions are unsupported.
     */
    String renderTimeBucket(String expression, TimeGrain grain);

    /**
     * Converts a non-{@code UNKNOWN} column expression to its text representation matching US-24 JSON formatting for
     * field value search (PRD US-35): {@code STRING} unchanged, {@code INTEGER}/{@code DECIMAL}/{@code DATE} cast to
     * text, {@code DATETIME} formatted as {@code YYYY-MM-DDTHH:mm:ss} in the session time zone, and {@code BOOLEAN} as
     * {@code 'true'} / {@code 'false'}.
     */
    String renderAsText(String expression, DataType dataType);

    /**
     * The LIKE escape character of {@link #renderContainsIgnoreCase} and {@link #containsPattern} (ADR-003 rule 5).
     * Both methods take it from here, so the {@code ESCAPE} clause and the escaped pattern cannot disagree (PR #116
     * review). It is written into a string literal, so it must not be a quote, a backslash or a LIKE wildcard; and
     * {@code LOWER} is applied to the pattern but not to the {@code ESCAPE} clause, so it must not be a character
     * that has a case (PR #123 review): an escape {@code 'A'} would be lowered to {@code 'a'} in the pattern and stop
     * escaping, an escape {@code 'a'} would turn every {@code 'A'} of the text into an escape.
     */
    char likeEscape();

    /**
     * Case-insensitive "contains" with exactly one {@code ?} for the pattern (ADR-003 rule 5): both dialects
     * write {@code LOWER(expression) LIKE LOWER(?) ESCAPE '<escape>'}. Bind {@link #containsPattern} to it.
     * Dialects do not override this; they choose {@link #likeEscape()}.
     */
    default String renderContainsIgnoreCase(String expression) {
        return "LOWER(" + expression + ") LIKE LOWER(?) ESCAPE '" + checkedLikeEscape(this) + "'";
    }

    /**
     * The value to bind for {@link #renderContainsIgnoreCase}: {@code text} with {@code %}, {@code _} and the
     * escape character escaped, between two {@code %}, so every character of {@code text} matches literally.
     * Dialects do not override this; they choose {@link #likeEscape()}.
     */
    default String containsPattern(String text) {
        String e = String.valueOf(checkedLikeEscape(this));
        // The escape character first, so the escapes added for % and _ are not escaped again.
        return '%' + text.replace(e, e + e).replace("%", e + "%").replace("_", e + "_") + '%';
    }

    /** {@code expression} as an ORDER BY key in {@code direction} with nulls last in both directions (US-22). */
    String renderNullsLast(String expression, OrderItem.Direction direction);

    /**
     * Like {@link #renderNullsLast}, for an {@code expression} that is one of the GROUP BY keys but not a plain
     * column, such as a time bucket. The renderer repeats it exactly as grouped. By default the same as
     * {@link #renderNullsLast}; MySQL overrides it because {@code ONLY_FULL_GROUP_BY} rejects the grouped expression
     * inside a larger one ({@code expression IS NULL}).
     */
    default String renderGroupedNullsLast(String expression, OrderItem.Direction direction) {
        return renderNullsLast(expression, direction);
    }

    /**
     * {@code expression}, a text of any type the database has for them, as the one that compares characters without
     * padding or folding. Only for databases where texts have several types that do not compare alike.
     */
    default String renderPlainText(String expression) {
        throw new UnsupportedOperationException(kind() + " has no need to convert texts");
    }

    /**
     * A key of {@link #renderKeyRules}.
     *
     * @param column the quoted column
     * @param rows   the FROM and WHERE clauses to read it from, with a space in front
     */
    record Key(String column, String rows) {
    }

    /**
     * The statement of {@code org.aibi.query.sql.ast.KeyRules}. It holds {@code rows} of every key exactly once and in
     * order, because of the parameters in them.
     */
    String renderKeyRules(List<Key> keys);

    /**
     * Whether a rule of {@link #renderKeyRules} belongs to a text type that has its own idea of equality, so that keys
     * with this rule must not go through {@link #renderPlainText}.
     */
    default boolean comparesByType(String rule) {
        return true;
    }

    /** A boolean literal, e.g. for an empty AND. Filter values are never literals, they are bound. */
    String renderBoolean(boolean value);

    /**
     * Error code of a database error during execution (ADR-006 §3, 架构 §2.6.3): {@code QUERY_BUSY},
     * {@code QUERY_TIMEOUT}, {@code DATASOURCE_UNAVAILABLE} or {@code QUERY_FAILED}. Connection-level errors are
     * classified by {@code ConnectionErrors} first.
     */
    ErrorCode mapError(SQLException e);

    DialectCapabilities capabilities();

    /** {@link #likeEscape()} after the checks its contract asks for. */
    private static char checkedLikeEscape(Dialect dialect) {
        char escape = dialect.likeEscape();
        if (escape == '\'' || escape == '\\' || escape == '%' || escape == '_' || escape == '\0'
                || hasCase(escape)) {
            throw new IllegalStateException("unusable LIKE escape character: " + escape);
        }
        return escape;
    }

    /** Whether {@code LOWER} or its inverse could change {@code c} or produce it from another character. */
    private static boolean hasCase(char c) {
        return Character.toLowerCase(c) != c || Character.toUpperCase(c) != c || Character.toTitleCase(c) != c
                || Character.isLetter(c) && (Character.isUpperCase(c) || Character.isLowerCase(c));
    }
}
