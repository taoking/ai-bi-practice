package org.aibi.query.plan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.OptionalInt;

import org.aibi.common.type.DataType;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.Condition;
import org.aibi.query.ir.MetricRef;
import org.aibi.query.ir.Projection;
import org.aibi.query.ir.QueryIr;
import org.aibi.query.ir.SortKey;
import org.aibi.query.ir.Source;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.sql.ast.Expr;
import org.aibi.query.sql.ast.FromItem;
import org.aibi.query.sql.ast.OrderItem;
import org.aibi.query.sql.ast.Param;
import org.aibi.query.sql.ast.Predicate;
import org.aibi.query.sql.ast.Select;
import org.aibi.query.sql.dialect.PostgresDialect;
import org.aibi.query.sqlguard.SqlGuard;
import org.aibi.query.sqlguard.ValidatedSql;
import org.junit.jupiter.api.Test;

class IrToAstTest {

    static final Source.Table ORDERS = new Source.Table("sample", "sales_orders");
    static final ColumnRef REGION = ColumnRef.of("region", DataType.STRING);
    static final ColumnRef AMOUNT = ColumnRef.of("amount", DataType.DECIMAL);
    static final ColumnRef ORDER_DATE = ColumnRef.of("order_date", DataType.DATE);
    static final Expr.Column REGION_COLUMN = new Expr.Column("region");

    @Test
    void aggregatedProjectionGroupsByItsDimensions() {
        QueryIr ir = new QueryIr(1, ORDERS,
                new Projection.Aggregated(List.of(Projection.Dimension.of(REGION), new Projection.Dimension(ORDER_DATE, TimeGrain.WEEK)),
                        List.of(new Projection.Measure(AMOUNT, Aggregation.AVG))),
                Condition.none(), List.of(SortKey.desc(2), SortKey.asc(1)), 50);

        Select select = IrToAst.convert(ir);

        Expr bucket = new Expr.TimeBucket(new Expr.Column("order_date"), TimeGrain.WEEK);
        Expr avg = new Expr.Aggregate(Aggregation.AVG, new Expr.Column("amount"));
        assertThat(select).isEqualTo(new Select(List.of(REGION_COLUMN, bucket, avg),
                new FromItem.TableSource("sample", "sales_orders"), new Predicate.And(List.of()),
                List.of(REGION_COLUMN, bucket),
                List.of(new OrderItem(avg, OrderItem.Direction.DESC), new OrderItem(bucket, OrderItem.Direction.ASC)),
                OptionalInt.of(51)));
    }

    @Test
    void detailProjectionHasNoGrouping() {
        QueryIr ir = new QueryIr(1, ORDERS, new Projection.Detail(List.of(REGION, AMOUNT)), Condition.none(), List.of(), 0);

        Select select = IrToAst.convert(ir);

        assertThat(select.projections()).containsExactly(REGION_COLUMN, new Expr.Column("amount"));
        assertThat(select.groupBy()).isEmpty();
        assertThat(select.orderBy()).isEmpty();
        assertThat(select.limit()).isEqualTo(OptionalInt.of(1));
    }

    @Test
    void everyConditionBecomesAPredicateWithParams() {
        Condition condition = new Condition.Or(List.of(
                new Condition.Compare(REGION, Condition.Operator.NE, "a"),
                new Condition.Not(new Condition.Contains(REGION, "50%")),
                new Condition.And(List.of(new Condition.In(REGION, List.of("x", "y"), true),
                        new Condition.Between(AMOUNT, 1L, 2L), new Condition.IsNull(AMOUNT, true)))));

        assertThat(IrToAst.predicate(condition)).isEqualTo(new Predicate.Or(List.of(
                new Predicate.Compare(REGION_COLUMN, Predicate.Comparison.NE, new Param("a")),
                new Predicate.Not(new Predicate.Contains(REGION_COLUMN, new Param("50%"))),
                new Predicate.And(List.of(new Predicate.In(REGION_COLUMN, List.of(new Param("x"), new Param("y")), true),
                        new Predicate.Between(new Expr.Column("amount"), new Param(1L), new Param(2L)),
                        new Predicate.IsNull(new Expr.Column("amount"), true))))));
    }

    @Test
    void everyOperatorMapsToItsComparison() {
        for (Condition.Operator op : Condition.Operator.values()) {
            Predicate p = IrToAst.predicate(new Condition.Compare(AMOUNT, op, 1L));
            assertThat(((Predicate.Compare) p).op().name()).isEqualTo(op.name());
        }
    }

    @Test
    void sqlDatasetWrapsValidatedSqlAsSubqueryAndAllColumnsHandlesZeroAndPositiveLimits() {
        SqlGuard guard = new SqlGuard();
        ValidatedSql pgSql = guard.validate("SELECT region, amount FROM \"sample\".\"sales_orders\"", DatabaseKind.POSTGRESQL);
        QueryIr dataset = new QueryIr(1, new Source.SqlDataset(pgSql), new Projection.Detail(List.of(REGION)),
                Condition.none(), List.of(), 10);
        Select select = IrToAst.convert(dataset);

        assertThat(select.from()).isEqualTo(new FromItem.SubquerySource(pgSql, IrToAst.SUBQUERY_ALIAS));
        assertThat(select.limit()).isEqualTo(OptionalInt.of(11));

        // Dry-run: AllColumns with limit 100 -> SELECT * ... LIMIT 101
        QueryIr dryRun = new QueryIr(1, new Source.SqlDataset(pgSql), Projection.AllColumns.INSTANCE,
                Condition.none(), List.of(), 100);
        Select dryRunSelect = IrToAst.convert(dryRun);
        assertThat(dryRunSelect.projections()).containsExactly(Expr.AllColumns.INSTANCE);
        assertThat(dryRunSelect.limit()).isEqualTo(OptionalInt.of(101));

        // Field inference: AllColumns with limit 0 -> SELECT * ... LIMIT 0
        QueryIr inference = new QueryIr(1, new Source.SqlDataset(pgSql), Projection.AllColumns.INSTANCE,
                Condition.none(), List.of(), 0);
        Select inferenceSelect = IrToAst.convert(inference);
        assertThat(inferenceSelect.projections()).containsExactly(Expr.AllColumns.INSTANCE);
        assertThat(inferenceSelect.limit()).isEqualTo(OptionalInt.of(0));

        QueryIr metric = new QueryIr(1, ORDERS, new Projection.Detail(List.of(REGION)), Condition.none(), List.of(), 10,
                new MetricRef("gmv"));
        assertThatThrownBy(() -> IrToAst.convert(metric)).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void textContainsUsesPlainColumnForStringsAndAsTextForOtherTypesOnBothDialects() {
        AstSqlGenerator generator = new AstSqlGenerator();

        assertThat(IrToAst.predicate(new Condition.TextContains(REGION, "50%")))
                .isEqualTo(new Predicate.Contains(REGION_COLUMN, new Param("50%")));
        assertThat(IrToAst.predicate(new Condition.TextContains(AMOUNT, "12.5")))
                .isEqualTo(new Predicate.Contains(new Expr.AsText(new Expr.Column("amount"), DataType.DECIMAL),
                        new Param("12.5")));

        ColumnRef qty = ColumnRef.of("quantity", DataType.INTEGER);
        ColumnRef paidAt = new ColumnRef("paid_at", DataType.DATETIME, true);
        ColumnRef isPaid = ColumnRef.of("is_paid", DataType.BOOLEAN);

        QueryIr intSearch = new QueryIr(1, ORDERS, new Projection.Aggregated(List.of(Projection.Dimension.of(qty)), List.of()),
                Condition.and(new Condition.IsNull(qty, true), new Condition.TextContains(qty, "10")),
                List.of(SortKey.asc(0)), 1000);
        assertThat(generator.generate(intSearch, DatabaseKind.POSTGRESQL).sql())
                .contains("LOWER(CAST(\"quantity\" AS text)) LIKE LOWER(?) ESCAPE '!'");
        assertThat(generator.generate(intSearch, DatabaseKind.MYSQL).sql())
                .contains("LOWER(CAST(`quantity` AS CHAR)) LIKE LOWER(?) ESCAPE '!'");

        QueryIr dtSearch = new QueryIr(1, ORDERS, new Projection.Aggregated(List.of(Projection.Dimension.of(paidAt)), List.of()),
                Condition.and(new Condition.IsNull(paidAt, true), new Condition.TextContains(paidAt, "2026-01")),
                List.of(SortKey.asc(0)), 1000);
        assertThat(generator.generate(dtSearch, DatabaseKind.POSTGRESQL).sql())
                .contains("LOWER(to_char(\"paid_at\", 'YYYY-MM-DD\"T\"HH24:MI:SS')) LIKE LOWER(?) ESCAPE '!'");
        assertThat(generator.generate(dtSearch, DatabaseKind.MYSQL).sql())
                .contains("LOWER(DATE_FORMAT(`paid_at`, '%Y-%m-%dT%H:%i:%s')) LIKE LOWER(?) ESCAPE '!'");

        QueryIr boolSearch = new QueryIr(1, ORDERS, new Projection.Aggregated(List.of(Projection.Dimension.of(isPaid)), List.of()),
                Condition.and(new Condition.IsNull(isPaid, true), new Condition.TextContains(isPaid, "true")),
                List.of(SortKey.asc(0)), 1000);
        assertThat(generator.generate(boolSearch, DatabaseKind.POSTGRESQL).sql())
                .contains("LOWER((CASE WHEN \"is_paid\" THEN 'true' ELSE 'false' END)) LIKE LOWER(?) ESCAPE '!'");
        assertThat(generator.generate(boolSearch, DatabaseKind.MYSQL).sql())
                .contains("LOWER((CASE WHEN `is_paid` THEN 'true' ELSE 'false' END)) LIKE LOWER(?) ESCAPE '!'");
    }

    @Test
    void theGeneratorPicksTheDialect() {
        AstSqlGenerator generator = new AstSqlGenerator();
        QueryIr detail = new QueryIr(1, ORDERS, new Projection.Detail(List.of(REGION)), Condition.none(), List.of(), 10);
        QueryIr weekly = new QueryIr(1, ORDERS,
                new Projection.Aggregated(List.of(new Projection.Dimension(ORDER_DATE, TimeGrain.WEEK)), List.of()),
                Condition.none(), List.of(), 10);

        assertThat(generator.generate(detail, DatabaseKind.POSTGRESQL).sql())
                .isEqualTo("SELECT \"region\" FROM \"sample\".\"sales_orders\" LIMIT 11");
        assertThat(generator.generate(detail, DatabaseKind.MYSQL).sql())
                .isEqualTo("SELECT `region` FROM `sample`.`sales_orders` LIMIT 11");
        String bucket = PostgresDialect.INSTANCE.renderTimeBucket("\"order_date\"", TimeGrain.WEEK);
        assertThat(generator.generate(weekly, DatabaseKind.POSTGRESQL).sql()).isEqualTo(
                "SELECT " + bucket + " FROM \"sample\".\"sales_orders\" GROUP BY " + bucket + " LIMIT 11");
        assertThat(generator.generate(weekly, DatabaseKind.MYSQL).sql()).isEqualTo(
                "SELECT DATE_SUB(DATE(`order_date`), INTERVAL WEEKDAY(`order_date`) DAY) FROM `sample`.`sales_orders`"
                        + " GROUP BY DATE_SUB(DATE(`order_date`), INTERVAL WEEKDAY(`order_date`) DAY) LIMIT 11");
    }
}
