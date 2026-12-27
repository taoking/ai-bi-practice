package org.aibi.query.sql.render;

import java.util.ArrayList;
import java.util.List;
import java.util.StringJoiner;

import org.aibi.query.sql.ast.Expr;
import org.aibi.query.sql.ast.FromItem;
import org.aibi.query.sql.ast.KeyColumn;
import org.aibi.query.sql.ast.KeyMatch;
import org.aibi.query.sql.ast.KeyRules;
import org.aibi.query.sql.ast.OrderItem;
import org.aibi.query.sql.ast.Param;
import org.aibi.query.sql.ast.Predicate;
import org.aibi.query.sql.ast.Select;
import org.aibi.query.sql.dialect.Dialect;

/**
 * AST + dialect → SQL text and bind values (ADR-003). The only place that writes SQL keywords; the dialect adds
 * the database-specific fragments. Rules it keeps:
 * <ul>
 *   <li>values only as {@code ?} with the value in {@link RenderedSql#params} (rule 1);</li>
 *   <li>identifiers only through {@link Dialect#quoteIdentifier} (rule 2);</li>
 *   <li>one statement, no semicolon (rule 9), and as many {@code ?} as parameters (rule 3), checked on the
 *       output.</li>
 * </ul>
 * GROUP BY and ORDER BY repeat the selected expression rather than an alias or position: PG does not accept an
 * output alias inside an expression, and MySQL's {@code ONLY_FULL_GROUP_BY} matches the text exactly. A sort key
 * that is a GROUP BY expression but not a plain column (a time bucket), of the statement or of a rank, goes through
 * {@link Dialect#renderGroupedNullsLast}, because MySQL rejects such an expression inside a larger one (#97).
 */
public final class SqlRenderer {

    private SqlRenderer() {
    }

    /**
     * @throws UnsupportedOperationException for nodes the dialect does not support
     * @throws IllegalStateException         if the output breaks rule 3 or 9: a bug in the renderer or dialect
     */
    public static RenderedSql render(Select select, Dialect dialect) {
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder("SELECT ");
        sql.append(expressions(select.projections(), !select.groupBy().isEmpty(), dialect));
        sql.append(rows(select.from(), select.where(), dialect, params));
        if (!select.groupBy().isEmpty()) {
            sql.append(" GROUP BY ").append(expressions(select.groupBy(), true, dialect));
        }
        if (!select.orderBy().isEmpty()) {
            StringJoiner order = new StringJoiner(", ", " ORDER BY ", "");
            select.orderBy().forEach(item -> order.add(orderKey(item, select.groupBy().contains(item.expr()), dialect)));
            sql.append(order);
        }
        select.limit().ifPresent(rows -> sql.append(' ').append(dialect.renderLimit(rows)));
        return checked(sql.toString(), params);
    }

    public static RenderedSql render(KeyRules rules, Dialect dialect) {
        List<Object> params = new ArrayList<>();
        List<Dialect.Key> keys = new ArrayList<>();
        for (KeyColumn key : rules.keys()) {
            keys.add(new Dialect.Key(expression(key.column(), dialect), rows(key.from(), key.where(), dialect, params)));
        }
        return checked(dialect.renderKeyRules(keys), params);
    }

    public static RenderedSql render(KeyMatch match, Dialect dialect) {
        List<Object> params = new ArrayList<>();
        String source = dialect.quoteIdentifier("src");
        String value = dialect.quoteIdentifier("v");
        String localNumber = dialect.quoteIdentifier("local_no");
        String number = "DENSE_RANK() OVER (ORDER BY " + dialect.renderNullsLast(value, match.direction()) + ")";
        StringJoiner groups = new StringJoiner(" UNION ALL ");
        for (int i = 0; i < match.keys().size(); i++) {
            KeyColumn key = match.keys().get(i);
            String column = expression(key.column(), dialect);
            groups.add("SELECT " + i + " AS " + source + ", " + (match.asText() ? dialect.renderPlainText(value) : value)
                    + " AS " + value + ", " + number + " AS " + localNumber + " FROM (SELECT " + column + " AS " + value
                    + rows(key.from(), key.where(), dialect, params) + " GROUP BY " + column + ") AS "
                    + dialect.quoteIdentifier("g"));
        }
        return checked("SELECT " + source + ", " + localNumber + ", " + number + " AS " + dialect.quoteIdentifier("no")
                + " FROM (" + groups + ") AS " + dialect.quoteIdentifier("u") + " ORDER BY " + source + ", " + localNumber
                + " " + dialect.renderLimit(match.limit()), params);
    }

    /** {@code  FROM from [WHERE where]}, with a space in front. */
    private static String rows(FromItem from, Predicate where, Dialect dialect, List<Object> params) {
        String rows = " FROM " + from(from, dialect);
        return Predicate.isAlwaysTrue(where) ? rows : rows + " WHERE " + predicate(where, dialect, params);
    }

    /** @param grouped whether the key is one of the GROUP BY expressions; matters if it is more than a plain column */
    private static String orderKey(OrderItem item, boolean grouped, Dialect dialect) {
        String key = expression(item.expr(), dialect);
        return grouped && !(item.expr() instanceof Expr.Column)
                ? dialect.renderGroupedNullsLast(key, item.direction())
                : dialect.renderNullsLast(key, item.direction());
    }

    private static RenderedSql checked(String sql, List<Object> params) {
        if (RenderedSql.countUnquoted(sql, ';') != 0) {
            throw new IllegalStateException("generated SQL contains a semicolon");
        }
        int placeholders = RenderedSql.placeholderCount(sql);
        if (placeholders != params.size()) {
            throw new IllegalStateException(
                    "generated SQL has " + placeholders + " placeholders but " + params.size() + " parameters");
        }
        return new RenderedSql(sql, params);
    }

    private static String expressions(List<Expr> exprs, boolean grouped, Dialect dialect) {
        StringJoiner joined = new StringJoiner(", ");
        exprs.forEach(e -> joined.add(expression(e, grouped, dialect)));
        return joined.toString();
    }

    /** An expression of a statement with GROUP BY; only a rank is written differently without. */
    static String expression(Expr expr, Dialect dialect) {
        return expression(expr, true, dialect);
    }

    /** @param grouped whether the statement has a GROUP BY, which a rank then orders by an expression of */
    private static String expression(Expr expr, boolean grouped, Dialect dialect) {
        return switch (expr) {
            case Expr.Column column -> dialect.quoteIdentifier(column.name());
            case Expr.AllColumns ignored -> "*";
            case Expr.Aggregate aggregate -> {
                String argument = expression(aggregate.argument(), dialect);
                yield switch (aggregate.function()) {
                    case SUM -> "SUM(" + argument + ")";
                    case AVG -> "AVG(" + argument + ")";
                    case MIN -> "MIN(" + argument + ")";
                    case MAX -> "MAX(" + argument + ")";
                    case COUNT -> "COUNT(" + argument + ")";
                    case COUNT_DISTINCT -> "COUNT(DISTINCT " + argument + ")";
                };
            }
            // Select only accepts ranks over a GROUP BY expression if there is one.
            case Expr.DenseRank rank -> "DENSE_RANK() OVER (ORDER BY " + orderKey(rank.key(), grouped, dialect) + ")";
            case Expr.LongTextCount count -> "COUNT(CASE WHEN CHAR_LENGTH(" + expression(count.key(), dialect) + ") > "
                    + count.maxLength() + " THEN 1 END) OVER ()";
            case Expr.TimeBucket bucket -> dialect.renderTimeBucket(expression(bucket.column(), dialect), bucket.grain());
            case Expr.AsText asText -> dialect.renderAsText(expression(asText.column(), dialect), asText.dataType());
        };
    }

    private static String from(FromItem from, Dialect dialect) {
        return switch (from) {
            case FromItem.TableSource table ->
                    dialect.quoteIdentifier(table.schema()) + "." + dialect.quoteIdentifier(table.table());
            case FromItem.SubquerySource subquery -> {
                if (subquery.sql().kind() != dialect.kind()) {
                    throw new IllegalArgumentException("subquery SQL was validated for " + subquery.sql().kind()
                            + " but rendered for " + dialect.kind());
                }
                yield "(" + subquery.sql().sql() + ") AS " + dialect.quoteIdentifier(subquery.alias());
            }
        };
    }

    static String predicate(Predicate predicate, Dialect dialect, List<Object> params) {
        return switch (predicate) {
            case Predicate.Compare compare ->
                    expression(compare.left(), dialect) + " " + comparison(compare.op()) + " " + bind(compare.right(), params);
            case Predicate.Between between -> expression(between.expr(), dialect) + " BETWEEN "
                    + bind(between.low(), params) + " AND " + bind(between.high(), params);
            case Predicate.In in -> {
                StringJoiner values = new StringJoiner(", ", in.negated() ? " NOT IN (" : " IN (", ")");
                in.values().forEach(v -> values.add(bind(v, params)));
                yield expression(in.expr(), dialect) + values;
            }
            case Predicate.Contains contains -> {
                String rendered = dialect.renderContainsIgnoreCase(expression(contains.expr(), dialect));
                // Escaped by the dialect for its ESCAPE clause, still a bound value.
                params.add(dialect.containsPattern((String) contains.text().value()));
                yield rendered;
            }
            case Predicate.IsNull isNull ->
                    expression(isNull.expr(), dialect) + (isNull.negated() ? " IS NOT NULL" : " IS NULL");
            case Predicate.And and -> junction(and.predicates(), " AND ", dialect, params);
            case Predicate.Or or -> junction(or.predicates(), " OR ", dialect, params);
            case Predicate.Not not -> "NOT (" + predicate(not.predicate(), dialect, params) + ")";
        };
    }

    /** One predicate as itself, several in parentheses; an empty AND is {@code TRUE}. */
    private static String junction(List<Predicate> predicates, String operator, Dialect dialect, List<Object> params) {
        if (predicates.isEmpty()) {
            return dialect.renderBoolean(true);
        }
        if (predicates.size() == 1) {
            return predicate(predicates.getFirst(), dialect, params);
        }
        StringJoiner joined = new StringJoiner(operator, "(", ")");
        predicates.forEach(p -> joined.add(predicate(p, dialect, params)));
        return joined.toString();
    }

    private static String bind(Param param, List<Object> params) {
        params.add(param.value());
        return "?";
    }

    private static String comparison(Predicate.Comparison op) {
        return switch (op) {
            case EQ -> "=";
            case NE -> "<>";
            case GT -> ">";
            case GTE -> ">=";
            case LT -> "<";
            case LTE -> "<=";
        };
    }
}
