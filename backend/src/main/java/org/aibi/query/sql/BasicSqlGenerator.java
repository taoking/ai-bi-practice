package org.aibi.query.sql;

import java.util.ArrayList;
import java.util.List;
import java.util.StringJoiner;

import org.aibi.datasource.api.DatabaseKind;
import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.Condition;
import org.aibi.query.ir.Projection;
import org.aibi.query.ir.QueryIr;
import org.aibi.query.ir.SortKey;
import org.aibi.query.ir.Source;
import org.aibi.query.sql.render.RenderedSql;
import org.springframework.stereotype.Component;

/**
 * Minimal SQL generation for the pipeline skeleton (#92), PostgreSQL only: tables, both projections without time
 * grains, {@code Compare} / {@code IsNull} / {@code And} filters, sorting with nulls last. Everything else throws
 * {@link UnsupportedOperationException}. Replaced by the AST, dialects and renderer of ADR-003 in #94.
 *
 * <p>Already follows ADR-003: values only as {@code ?} parameters (rule 1), identifiers only from the IR's
 * metadata and always quoted (rule 2), one statement without a semicolon (rule 9). No {@code LIMIT} clause: the
 * executor caps the rows with {@code setMaxRows(limit + 1)}.
 */
@Component
public class BasicSqlGenerator implements SqlGenerator {

    @Override
    public RenderedSql generate(QueryIr ir, DatabaseKind kind) {
        if (kind != DatabaseKind.POSTGRESQL) {
            throw new UnsupportedOperationException("only PostgreSQL until the dialects of #94/#95");
        }
        if (ir.metric() != null) {
            throw new UnsupportedOperationException("metric references are reserved for v2");
        }
        List<Object> params = new ArrayList<>();
        List<String> outputs = outputExpressions(ir.projection());

        StringBuilder sql = new StringBuilder("SELECT ").append(String.join(", ", outputs));
        sql.append(" FROM ").append(source(ir.source()));
        if (!ir.filter().isNone()) {
            sql.append(" WHERE ").append(condition(ir.filter(), params));
        }
        if (ir.projection() instanceof Projection.Aggregated aggregated && !aggregated.dimensions().isEmpty()) {
            sql.append(" GROUP BY ").append(String.join(", ", outputs.subList(0, aggregated.dimensions().size())));
        }
        if (!ir.sorts().isEmpty()) {
            StringJoiner order = new StringJoiner(", ", " ORDER BY ", "");
            for (SortKey sort : ir.sorts()) {
                order.add(outputs.get(sort.output()) + " " + sort.direction().name() + " NULLS LAST");
            }
            sql.append(order);
        }
        return new RenderedSql(sql.toString(), params);
    }

    private static List<String> outputExpressions(Projection projection) {
        List<String> expressions = new ArrayList<>();
        switch (projection) {
            case Projection.Detail detail -> detail.columns().forEach(c -> expressions.add(quote(c)));
            case Projection.Aggregated aggregated -> {
                for (Projection.Dimension d : aggregated.dimensions()) {
                    if (d.timeGrain() != null) {
                        throw new UnsupportedOperationException("time grains arrive with #94/#97");
                    }
                    expressions.add(quote(d.column()));
                }
                for (Projection.Measure m : aggregated.measures()) {
                    String column = quote(m.column());
                    expressions.add(switch (m.aggregation()) {
                        case SUM -> "SUM(" + column + ")";
                        case AVG -> "AVG(" + column + ")";
                        case MIN -> "MIN(" + column + ")";
                        case MAX -> "MAX(" + column + ")";
                        case COUNT -> "COUNT(" + column + ")";
                        case COUNT_DISTINCT -> "COUNT(DISTINCT " + column + ")";
                    });
                }
            }
        }
        return expressions;
    }

    private static String source(Source source) {
        return switch (source) {
            case Source.Table table -> quote(table.schema()) + "." + quote(table.table());
            case Source.SqlDataset ignored -> throw new UnsupportedOperationException("SQL datasets arrive in Sprint 4");
        };
    }

    private static String condition(Condition condition, List<Object> params) {
        return switch (condition) {
            case Condition.Compare compare -> {
                params.add(compare.value());
                yield quote(compare.column()) + " " + operator(compare.operator()) + " ?";
            }
            case Condition.IsNull isNull -> quote(isNull.column()) + (isNull.negated() ? " IS NOT NULL" : " IS NULL");
            case Condition.And and -> {
                StringJoiner joined = new StringJoiner(" AND ", "(", ")");
                for (Condition c : and.conditions()) {
                    joined.add(condition(c, params));
                }
                yield and.conditions().isEmpty() ? "TRUE" : joined.toString();
            }
            case Condition.Between ignored -> unsupported("BETWEEN");
            case Condition.In ignored -> unsupported("IN");
            case Condition.Contains ignored -> unsupported("CONTAINS");
            case Condition.Or ignored -> unsupported("OR");
            case Condition.Not ignored -> unsupported("NOT");
        };
    }

    private static String unsupported(String what) {
        throw new UnsupportedOperationException(what + " arrives with #94");
    }

    private static String operator(Condition.Operator operator) {
        return switch (operator) {
            case EQ -> "=";
            case NE -> "<>";
            case GT -> ">";
            case GTE -> ">=";
            case LT -> "<";
            case LTE -> "<=";
        };
    }

    private static String quote(ColumnRef column) {
        return quote(column.name());
    }

    /** PG quoted identifier: a double quote inside is written twice (ADR-003 rule 2). */
    static String quote(String identifier) {
        if (identifier.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("identifier contains NUL");
        }
        return '"' + identifier.replace("\"", "\"\"") + '"';
    }
}
