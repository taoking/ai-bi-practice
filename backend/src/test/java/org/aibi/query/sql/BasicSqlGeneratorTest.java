package org.aibi.query.sql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.util.List;

import org.aibi.datasource.api.DatabaseKind;
import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.Condition;
import org.aibi.query.ir.MetricRef;
import org.aibi.query.ir.Projection;
import org.aibi.query.ir.QueryIr;
import org.aibi.query.ir.SortKey;
import org.aibi.query.ir.Source;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.DataType;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.sql.render.RenderedSql;
import org.junit.jupiter.api.Test;

/** The skeleton's PG subset; #94 replaces it together with these tests (golden files, ADR-003). */
class BasicSqlGeneratorTest {

    static final Source.Table ORDERS = new Source.Table("sample", "sales_orders");
    static final ColumnRef REGION = ColumnRef.of("region", DataType.STRING);
    static final ColumnRef QUANTITY = ColumnRef.of("quantity", DataType.INTEGER);
    static final ColumnRef ORDER_DATE = ColumnRef.of("order_date", DataType.DATE);
    static final ColumnRef CITY = ColumnRef.of("city", DataType.STRING);

    BasicSqlGenerator generator = new BasicSqlGenerator();

    @Test
    void detailWithFilterAndSort() {
        QueryIr ir = new QueryIr(1, ORDERS, new Projection.Detail(List.of(REGION, QUANTITY)),
                new Condition.And(List.of(new Condition.Compare(REGION, Condition.Operator.EQ, "' OR 1=1 --"),
                        new Condition.Compare(ORDER_DATE, Condition.Operator.GTE, LocalDate.of(2025, 1, 1)),
                        new Condition.IsNull(CITY, true))),
                List.of(SortKey.desc(1), SortKey.asc(0)), 10);

        RenderedSql sql = generator.generate(ir, DatabaseKind.POSTGRESQL);

        assertThat(sql.sql()).isEqualTo("SELECT \"region\", \"quantity\" FROM \"sample\".\"sales_orders\""
                + " WHERE (\"region\" = ? AND \"order_date\" >= ? AND \"city\" IS NOT NULL)"
                + " ORDER BY \"quantity\" DESC NULLS LAST, \"region\" ASC NULLS LAST");
        // Values only as parameters (ADR-003 rule 1).
        assertThat(sql.params()).containsExactly("' OR 1=1 --", LocalDate.of(2025, 1, 1));
        assertThat(RenderedSql.placeholderCount(sql.sql())).isEqualTo(sql.params().size());
    }

    @Test
    void aggregatedGroupsByTheDimensions() {
        QueryIr ir = new QueryIr(1, ORDERS,
                new Projection.Aggregated(List.of(Projection.Dimension.of(REGION), Projection.Dimension.of(CITY)),
                        List.of(new Projection.Measure(QUANTITY, Aggregation.SUM),
                                new Projection.Measure(QUANTITY, Aggregation.AVG),
                                new Projection.Measure(ORDER_DATE, Aggregation.MIN),
                                new Projection.Measure(ORDER_DATE, Aggregation.MAX),
                                new Projection.Measure(REGION, Aggregation.COUNT),
                                new Projection.Measure(CITY, Aggregation.COUNT_DISTINCT))),
                new Condition.Compare(QUANTITY, Condition.Operator.NE, 0L), List.of(SortKey.desc(2)), 100);

        RenderedSql sql = generator.generate(ir, DatabaseKind.POSTGRESQL);

        assertThat(sql.sql()).isEqualTo("SELECT \"region\", \"city\", SUM(\"quantity\"), AVG(\"quantity\"),"
                + " MIN(\"order_date\"), MAX(\"order_date\"), COUNT(\"region\"), COUNT(DISTINCT \"city\")"
                + " FROM \"sample\".\"sales_orders\" WHERE \"quantity\" <> ? GROUP BY \"region\", \"city\""
                + " ORDER BY SUM(\"quantity\") DESC NULLS LAST");
        assertThat(sql.params()).containsExactly(0L);
    }

    @Test
    void measuresOnlyHaveNoGroupBy() {
        QueryIr ir = new QueryIr(1, ORDERS,
                new Projection.Aggregated(List.of(), List.of(new Projection.Measure(QUANTITY, Aggregation.SUM))),
                Condition.none(), List.of(), 1);

        assertThat(generator.generate(ir, DatabaseKind.POSTGRESQL).sql())
                .isEqualTo("SELECT SUM(\"quantity\") FROM \"sample\".\"sales_orders\"");
    }

    @Test
    void identifiersAreQuotedWithDoubledQuotes() {
        ColumnRef odd = ColumnRef.of("a\"; DROP TABLE x; --", DataType.STRING);
        QueryIr ir = new QueryIr(1, new Source.Table("s\"x", "备注 note"), new Projection.Detail(List.of(odd)),
                Condition.none(), List.of(), 1);

        assertThat(generator.generate(ir, DatabaseKind.POSTGRESQL).sql())
                .isEqualTo("SELECT \"a\"\"; DROP TABLE x; --\" FROM \"s\"\"x\".\"备注 note\"");
        assertThatThrownBy(() -> BasicSqlGenerator.quote("a\0b")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void whatTheSkeletonDoesNotCoverIsRejected() {
        Projection.Detail detail = new Projection.Detail(List.of(REGION));
        List<QueryIr> unsupported = List.of(
                new QueryIr(1, new Source.SqlDataset(5), detail, Condition.none(), List.of(), 1),
                new QueryIr(1, ORDERS, detail, Condition.none(), List.of(), 1, new MetricRef("revenue")),
                new QueryIr(1, ORDERS, new Projection.Aggregated(
                        List.of(new Projection.Dimension(ORDER_DATE, TimeGrain.MONTH)), List.of()),
                        Condition.none(), List.of(), 1),
                new QueryIr(1, ORDERS, detail, new Condition.Contains(REGION, "50%"), List.of(), 1),
                new QueryIr(1, ORDERS, detail, new Condition.In(REGION, List.of("a"), false), List.of(), 1),
                new QueryIr(1, ORDERS, detail, new Condition.Between(QUANTITY, 1L, 2L), List.of(), 1),
                new QueryIr(1, ORDERS, detail, new Condition.Or(List.of(new Condition.IsNull(REGION, false))), List.of(), 1),
                new QueryIr(1, ORDERS, detail, new Condition.Not(new Condition.IsNull(REGION, false)), List.of(), 1));

        for (QueryIr ir : unsupported) {
            assertThatThrownBy(() -> generator.generate(ir, DatabaseKind.POSTGRESQL))
                    .as(ir.toString()).isInstanceOf(UnsupportedOperationException.class);
        }
        QueryIr plain = new QueryIr(1, ORDERS, detail, Condition.none(), List.of(), 1);
        assertThatThrownBy(() -> generator.generate(plain, DatabaseKind.MYSQL))
                .isInstanceOf(UnsupportedOperationException.class);
    }
}
