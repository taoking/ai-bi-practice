package org.aibi.query.plan;

import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;

import org.aibi.common.type.DataType;
import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.Condition;
import org.aibi.query.ir.Projection;
import org.aibi.query.ir.QueryIr;
import org.aibi.query.ir.SortKey;
import org.aibi.query.ir.Source;
import org.aibi.query.sql.ast.Expr;
import org.aibi.query.sql.ast.FromItem;
import org.aibi.query.sql.ast.OrderItem;
import org.aibi.query.sql.ast.Param;
import org.aibi.query.sql.ast.Predicate;
import org.aibi.query.sql.ast.Select;

/**
 * IR → AST, the "SQL generation" step of ADR-002 (架构 §2.6.2 step 4). Database independent: the dialect only
 * comes in when the AST is rendered. Column, schema and table names are taken from the IR, which holds metadata
 * only (ADR-002 rule 5); filter values become {@link Param}s.
 *
 * <p>The {@code LIMIT} is the IR's limit plus one: the extra row tells the executor that the result was
 * truncated (US-25), which also caps it with {@code setMaxRows(limit + 1)}.
 */
public final class IrToAst {

    /** Fixed alias for SQL dataset subqueries (ADR-003 rule 8, PRD US-33). */
    public static final String SUBQUERY_ALIAS = "t";

    private IrToAst() {
    }

    /**
     * @throws UnsupportedOperationException for a v2 metric reference
     */
    public static Select convert(QueryIr ir) {
        if (ir.metric() != null) {
            throw new UnsupportedOperationException("metric references are reserved for v2");
        }
        List<Expr> projections = new ArrayList<>();
        List<Expr> groupBy = new ArrayList<>();
        switch (ir.projection()) {
            case Projection.Detail detail -> detail.columns().forEach(c -> projections.add(column(c)));
            case Projection.AllColumns ignored -> projections.add(Expr.AllColumns.INSTANCE);
            case Projection.Aggregated aggregated -> addAggregated(aggregated, projections, groupBy);
            case Projection.Numbered numbered -> addNumbered(numbered, projections, groupBy);
            case Projection.Ranked ranked -> {
                addAggregated(ranked.aggregated(), projections, groupBy);
                groupBy.forEach(key -> projections.add(
                        new Expr.DenseRank(new OrderItem(key, OrderItem.Direction.ASC))));
                ranked.textDimensions().forEach(d -> projections.add(
                        new Expr.LongTextCount(groupBy.get(d), Projection.Ranked.MAX_TEXT_LENGTH)));
            }
        }
        List<OrderItem> orderBy = new ArrayList<>();
        for (SortKey sort : ir.sorts()) {
            orderBy.add(new OrderItem(projections.get(sort.output()), direction(sort.direction())));
        }
        // Field inference (AllColumns with limit 0) emits LIMIT 0 so the DB returns only column metadata (PRD US-33).
        int sqlLimit = ir.projection() instanceof Projection.AllColumns && ir.limit() == 0 ? 0 : ir.limit() + 1;
        return new Select(projections, from(ir.source()), predicate(ir.filter()), groupBy, orderBy,
                OptionalInt.of(sqlLimit));
    }

    private static void addAggregated(Projection.Aggregated aggregated, List<Expr> projections, List<Expr> groupBy) {
        for (Projection.Dimension d : aggregated.dimensions()) {
            Expr key = key(d);
            projections.add(key);
            groupBy.add(key);
        }
        aggregated.measures().forEach(m -> projections.add(measure(m)));
    }

    private static void addNumbered(Projection.Numbered numbered, List<Expr> projections, List<Expr> groupBy) {
        List<Expr> groups = numbered.groups().stream().map(g -> key(g.dimension())).toList();
        projections.addAll(groups);
        numbered.columns().forEach(c -> projections.add(column(c)));
        if (numbered.grouped()) {
            // A field may be a group and a column of the same level.
            projections.stream().distinct().forEach(groupBy::add);
        }
        numbered.measures().forEach(m -> projections.add(measure(m)));
        for (int i = 0; i < groups.size(); i++) {
            projections.add(new Expr.DenseRank(
                    new OrderItem(groups.get(i), direction(numbered.groups().get(i).direction()))));
        }
        numbered.textGroups().forEach(i -> projections.add(
                new Expr.LongTextCount(groups.get(i), Projection.Ranked.MAX_TEXT_LENGTH)));
    }

    private static Expr key(Projection.Dimension d) {
        Expr.Column column = column(d.column());
        return d.timeGrain() == null ? column : new Expr.TimeBucket(column, d.timeGrain());
    }

    private static Expr measure(Projection.Measure m) {
        return new Expr.Aggregate(m.aggregation(), column(m.column()));
    }

    private static OrderItem.Direction direction(SortKey.Direction direction) {
        return switch (direction) {
            case ASC -> OrderItem.Direction.ASC;
            case DESC -> OrderItem.Direction.DESC;
        };
    }

    private static FromItem from(Source source) {
        return switch (source) {
            case Source.Table table -> new FromItem.TableSource(table.schema(), table.table());
            case Source.SqlDataset sqlDataset -> new FromItem.SubquerySource(sqlDataset.sql(), SUBQUERY_ALIAS);
        };
    }

    static Predicate predicate(Condition condition) {
        return switch (condition) {
            case Condition.Compare compare ->
                    new Predicate.Compare(column(compare.column()), comparison(compare.operator()), new Param(compare.value()));
            case Condition.Between between ->
                    new Predicate.Between(column(between.column()), new Param(between.low()), new Param(between.high()));
            case Condition.In in ->
                    new Predicate.In(column(in.column()), in.values().stream().map(Param::new).toList(), in.negated());
            case Condition.Contains contains -> new Predicate.Contains(column(contains.column()), new Param(contains.text()));
            case Condition.TextContains contains -> {
                Expr target = contains.column().type() == DataType.STRING
                        ? column(contains.column())
                        : new Expr.AsText(column(contains.column()), contains.column().type());
                yield new Predicate.Contains(target, new Param(contains.text()));
            }
            case Condition.IsNull isNull -> new Predicate.IsNull(column(isNull.column()), isNull.negated());
            case Condition.And and -> new Predicate.And(and.conditions().stream().map(IrToAst::predicate).toList());
            case Condition.Or or -> new Predicate.Or(or.conditions().stream().map(IrToAst::predicate).toList());
            case Condition.Not not -> new Predicate.Not(predicate(not.condition()));
        };
    }

    private static Expr.Column column(ColumnRef column) {
        return new Expr.Column(column.name());
    }

    private static Predicate.Comparison comparison(Condition.Operator operator) {
        return switch (operator) {
            case EQ -> Predicate.Comparison.EQ;
            case NE -> Predicate.Comparison.NE;
            case GT -> Predicate.Comparison.GT;
            case GTE -> Predicate.Comparison.GTE;
            case LT -> Predicate.Comparison.LT;
            case LTE -> Predicate.Comparison.LTE;
        };
    }
}
