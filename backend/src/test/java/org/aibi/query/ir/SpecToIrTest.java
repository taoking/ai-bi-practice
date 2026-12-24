package org.aibi.query.ir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.aibi.common.type.DataType;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.query.plan.AstSqlGenerator;
import org.aibi.query.request.ExtraFilter;
import org.aibi.query.request.ExtraFilterException;
import org.aibi.query.request.RowLimits;
import org.aibi.query.result.Aggregation;
import org.aibi.query.spec.ChartSpec;
import org.aibi.query.spec.ChartSpecErrorReason;
import org.aibi.query.spec.ChartSpecParser;
import org.aibi.query.spec.FilterOperator;
import org.aibi.query.spec.ResolvedSpec;
import org.aibi.query.spec.SpecValidator;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.query.spi.FieldRole;
import org.aibi.query.sqlguard.SqlGuard;
import org.aibi.query.sqlguard.ValidatedSql;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

/**
 * Unit tests for {@link SpecToIr}: default sorting (架构 §2.6.1, openapi.yaml "默认排序"), explicit sorting,
 * AND filter combination + {@link TemporalFilters}, {@link ExtraFilter} validation/merging, and chart-type default
 * limits capped by {@code BI_QUERY_MAX_ROWS}.
 */
class SpecToIrTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int MAX_ROWS = 10000;

    private static final DatasetLookup.Dataset DATASET = new DatasetLookup.Dataset(1L, 42L, DatasetKind.TABLE,
            "sample", "orders", null, List.of(
                    new DatasetLookup.Field(101, "region", 1, DataType.STRING, false, "大区", FieldRole.DIMENSION, null, false),
                    new DatasetLookup.Field(102, "order_date", 2, DataType.DATE, false, "下单日期", FieldRole.DIMENSION, null, false),
                    new DatasetLookup.Field(103, "paid_at", 3, DataType.DATETIME, true, "支付时间", FieldRole.DIMENSION, null, false),
                    new DatasetLookup.Field(104, "amount", 4, DataType.DECIMAL, false, "销售额", FieldRole.MEASURE, Aggregation.SUM, false),
                    new DatasetLookup.Field(105, "quantity", 5, DataType.INTEGER, false, "数量", FieldRole.MEASURE, Aggregation.SUM, false),
                    new DatasetLookup.Field(107, "payload", 6, DataType.UNKNOWN, false, "报文", FieldRole.DIMENSION, null, true),
                    new DatasetLookup.Field(108, "raw_xml", 7, DataType.UNKNOWN, false, "XML", FieldRole.DIMENSION, null, true)));

    private static final DatasetLookup LOOKUP = id -> id == 1L ? Optional.of(DATASET) : Optional.empty();

    private static ResolvedSpec resolve(String raw, int maxRows) {
        ChartSpec parsed = ChartSpecParser.parse(JSON.readTree(raw));
        return SpecValidator.validate(parsed, LOOKUP, maxRows);
    }

    private static QueryIr toIr(String raw) {
        return SpecToIr.toIr(resolve(raw, MAX_ROWS), MAX_ROWS);
    }

    // ---- default sorting (架构 §2.6.1 required cases) -------------------------------------------

    @Test
    void detailDefaultSortSkipsLeadingUnknownColumn() {
        QueryIr ir = toIr("""
                {"specVersion": 1, "datasetId": 1, "chartType": "TABLE", "mode": "DETAIL",
                 "columns": [{"fieldId": 107}, {"fieldId": 101}, {"fieldId": 104}]}
                """);

        assertThat(ir.sorts()).containsExactly(SortKey.asc(1));
    }

    @Test
    void detailDefaultSortLeavesQueryUnsortedWhenAllColumnsAreUnknown() {
        QueryIr ir = toIr("""
                {"specVersion": 1, "datasetId": 1, "chartType": "TABLE", "mode": "DETAIL",
                 "columns": [{"fieldId": 107}, {"fieldId": 108}]}
                """);

        assertThat(ir.sorts()).isEmpty();
    }

    @Test
    void aggregateTableWithOnlyDimensionsDefaultsToFirstDimensionAsc() {
        QueryIr ir = toIr("""
                {"specVersion": 1, "datasetId": 1, "chartType": "TABLE", "mode": "AGGREGATE",
                 "dimensions": [{"fieldId": 101}]}
                """);

        assertThat(ir.sorts()).containsExactly(SortKey.asc(0));
    }

    @Test
    void temporalDimensionWinsOverMeasureForDefaultSort() {
        QueryIr bar = toIr("""
                {"specVersion": 1, "datasetId": 1, "chartType": "BAR",
                 "dimensions": [{"fieldId": 102, "timeGrain": "MONTH"}],
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}]}
                """);
        assertThat(bar.sorts()).containsExactly(SortKey.asc(0));

        QueryIr agg = toIr("""
                {"specVersion": 1, "datasetId": 1, "chartType": "TABLE", "mode": "AGGREGATE",
                 "dimensions": [{"fieldId": 101}, {"fieldId": 103}],
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}]}
                """);
        assertThat(agg.sorts()).containsExactly(SortKey.asc(1));
    }

    @Test
    void withoutTemporalDimensionDefaultsToFirstMeasureDesc() {
        QueryIr bar = toIr("""
                {"specVersion": 1, "datasetId": 1, "chartType": "BAR",
                 "dimensions": [{"fieldId": 101}],
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}, {"fieldId": 105, "aggregation": "AVG"}]}
                """);

        assertThat(bar.sorts()).containsExactly(SortKey.desc(1));
    }

    @Test
    void kpiIsUnsortedAndPieSortsByMeasureDesc() {
        QueryIr kpi = toIr("""
                {"specVersion": 1, "datasetId": 1, "chartType": "KPI",
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}]}
                """);
        assertThat(kpi.sorts()).isEmpty();
        assertThat(kpi.limit()).isEqualTo(RowLimits.KPI);

        QueryIr pie = toIr("""
                {"specVersion": 1, "datasetId": 1, "chartType": "PIE",
                 "dimensions": [{"fieldId": 101}],
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}]}
                """);
        assertThat(pie.sorts()).containsExactly(SortKey.desc(1));
        assertThat(pie.limit()).isEqualTo(RowLimits.PIE);
    }

    // ---- explicit sorts (dimensions, series, measures; up to 3 keys) ----------------------------

    @Test
    void explicitSortsResolveDimensionSeriesAndMeasureOutputs() {
        QueryIr ir = toIr("""
                {"specVersion": 1, "datasetId": 1, "chartType": "LINE",
                 "dimensions": [{"fieldId": 102, "timeGrain": "MONTH"}],
                 "series": [{"fieldId": 101}],
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}],
                 "sorts": [
                   {"fieldId": 102, "direction": "ASC"},
                   {"fieldId": 101, "direction": "DESC"},
                   {"fieldId": 104, "aggregation": "SUM", "direction": "DESC"}
                 ]}
                """);

        assertThat(ir.sorts()).containsExactly(SortKey.asc(0), SortKey.desc(1), SortKey.desc(2));
    }

    // ---- pivot table (openapi.yaml PivotSorts, 架构 §2.6.5) --------------------------------------

    private static QueryIr pivot(String sorts) {
        return toIr("""
                {"specVersion": 1, "datasetId": 1, "chartType": "PIVOT",
                 "dimensions": [{"fieldId": 101}, {"fieldId": 105}],
                 "series": [{"fieldId": 102, "timeGrain": "QUARTER"}, {"fieldId": 103}],
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}, {"fieldId": 104, "aggregation": "AVG"}],
                 "sorts": [%s]}
                """.formatted(sorts));
    }

    @Test
    void pivotWithoutSortsOrdersByAllRowsThenAllColumnsAscending() {
        QueryIr ir = pivot("");

        assertThat(ir.projection().outputs()).extracting(o -> o.column().name())
                .containsExactly("region", "quantity", "order_date", "paid_at", "amount", "amount");
        assertThat(ir.sorts()).containsExactly(SortKey.asc(0), SortKey.asc(1), SortKey.asc(2), SortKey.asc(3));
    }

    @Test
    void pivotSortsOnlySetDirectionsWhateverTheirOrder() {
        List<SortKey> expected = List.of(SortKey.asc(0), SortKey.desc(1), SortKey.desc(2), SortKey.asc(3));

        assertThat(pivot("""
                {"fieldId": 102, "direction": "DESC"}, {"fieldId": 105, "direction": "DESC"}
                """).sorts()).isEqualTo(expected);
        assertThat(pivot("""
                {"fieldId": 105, "direction": "DESC"}, {"fieldId": 101, "direction": "ASC"},
                {"fieldId": 102, "direction": "DESC"}
                """).sorts()).isEqualTo(expected);
    }

    @Test
    void pivotAcceptsOneSortKeyForEachOfItsFiveDimensions() {
        QueryIr ir = toIr("""
                {"specVersion": 1, "datasetId": 1, "chartType": "PIVOT",
                 "dimensions": [{"fieldId": 101}, {"fieldId": 102}, {"fieldId": 103}],
                 "series": [{"fieldId": 104}, {"fieldId": 105}],
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}],
                 "sorts": [
                   {"fieldId": 105, "direction": "DESC"}, {"fieldId": 104, "direction": "DESC"},
                   {"fieldId": 103, "direction": "DESC"}, {"fieldId": 102, "direction": "DESC"},
                   {"fieldId": 101, "direction": "DESC"}
                 ]}
                """);

        assertThat(ir.sorts()).containsExactly(SortKey.desc(0), SortKey.desc(1), SortKey.desc(2), SortKey.desc(3),
                SortKey.desc(4));
    }

    /** Nulls sort last in both directions on every database (US-22); the order of strings depends on the collation. */
    @Test
    void pivotSortsNullsLastInBothDirections() {
        QueryIr ir = toIr("""
                {"specVersion": 1, "datasetId": 1, "chartType": "PIVOT",
                 "dimensions": [{"fieldId": 101}], "series": [{"fieldId": 105}],
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}],
                 "sorts": [{"fieldId": 105, "direction": "DESC"}]}
                """);

        AstSqlGenerator generator = new AstSqlGenerator();
        assertThat(generator.generate(ir, DatabaseKind.POSTGRESQL).sql())
                .containsSubsequence("ORDER BY", " ASC NULLS LAST", " DESC NULLS LAST", "LIMIT");
        for (DatabaseKind kind : List.of(DatabaseKind.MYSQL, DatabaseKind.MARIADB)) {
            assertThat(generator.generate(ir, kind).sql())
                    .containsSubsequence("ORDER BY", " IS NULL", " ASC", " IS NULL", " DESC", "LIMIT");
        }
    }

    @Test
    void pivotLimitDefaultsToMaxRows() {
        assertThat(pivot("").limit()).isEqualTo(MAX_ROWS);
    }

    // ---- filters (AND + TemporalFilters) and ExtraFilter ----------------------------------------

    @Test
    void specFiltersAndExtraFiltersCombineWithAndAndExpandDateOnlyOnDatetime() {
        ResolvedSpec resolved = resolve("""
                {"specVersion": 1, "datasetId": 1, "chartType": "BAR",
                 "dimensions": [{"fieldId": 101}],
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}],
                 "filters": [
                   {"fieldId": 103, "operator": "EQ", "values": ["2026-01-01"]}
                 ]}
                """, MAX_ROWS);
        ExtraFilter extra = new ExtraFilter(101, FilterOperator.IN, List.of("华东", "华北"), 0);

        QueryIr ir = SpecToIr.toIr(resolved, List.of(extra), MAX_ROWS);

        ColumnRef paidAt = new ColumnRef("paid_at", DataType.DATETIME, true);
        ColumnRef region = ColumnRef.of("region", DataType.STRING);
        assertThat(ir.filter()).isEqualTo(new Condition.And(List.of(
                new Condition.And(List.of(
                        new Condition.Compare(paidAt, Condition.Operator.GTE, LocalDateTime.of(2026, 1, 1, 0, 0)),
                        new Condition.Compare(paidAt, Condition.Operator.LT, LocalDateTime.of(2026, 1, 2, 0, 0)))),
                new Condition.In(region, List.of("华东", "华北"), false))));
    }

    @Test
    void invalidExtraFilterThrowsExtraFilterExceptionWithIndicesAndReason() {
        ResolvedSpec resolved = resolve("""
                {"specVersion": 1, "datasetId": 1, "chartType": "BAR",
                 "dimensions": [{"fieldId": 101}],
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}]}
                """, MAX_ROWS);

        assertThatThrownBy(() -> SpecToIr.toIr(resolved,
                List.of(new ExtraFilter(999, FilterOperator.EQ, List.of("x"), 2)), MAX_ROWS))
                .isInstanceOfSatisfying(ExtraFilterException.class, e -> {
                    assertThat(e).hasMessage("字段不属于该数据集");
                    assertThat(e.requestIndex()).isEqualTo(2);
                    assertThat(e.valueIndex()).isNull();
                    assertThat(e.reason()).isEqualTo(ChartSpecErrorReason.FIELD_NOT_FOUND);
                });

        assertThatThrownBy(() -> SpecToIr.toIr(resolved,
                List.of(new ExtraFilter(105, FilterOperator.EQ, List.of("not-an-int"), 1)), MAX_ROWS))
                .isInstanceOfSatisfying(ExtraFilterException.class, e -> {
                    assertThat(e.requestIndex()).isEqualTo(1);
                    assertThat(e.valueIndex()).isEqualTo(0);
                    assertThat(e.reason()).isEqualTo(ChartSpecErrorReason.VALUE_TYPE_MISMATCH);
                });
    }

    /** Dashboard filters and cross filters (#470). */
    @Test
    void nulInAnExtraFilterIsRefusedAtItsValueAndNoOtherCharacter() {
        ResolvedSpec resolved = resolve("""
                {"specVersion": 1, "datasetId": 1, "chartType": "BAR",
                 "dimensions": [{"fieldId": 101}],
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}]}
                """, MAX_ROWS);

        assertThatThrownBy(() -> SpecToIr.toIr(resolved, List.of(
                new ExtraFilter(101, FilterOperator.EQ, List.of("华东"), 0),
                new ExtraFilter(101, FilterOperator.IN, List.of("华东", "华\0北", "\0"), 3)), MAX_ROWS))
                .isInstanceOfSatisfying(ExtraFilterException.class, e -> {
                    assertThat(e).hasMessage("包含不允许的字符");
                    assertThat(e.requestIndex()).isEqualTo(3);
                    assertThat(e.valueIndex()).isEqualTo(1);
                    assertThat(e.reason()).isEqualTo(ChartSpecErrorReason.VALUE_TYPE_MISMATCH);
                });

        List<Object> legal = List.of("a\nb", "a\r\nb", "a\tb", "\u0001", "\uD83D\uDE00", "\\u0000", "\\0", "");
        QueryIr ir = SpecToIr.toIr(resolved, List.of(new ExtraFilter(101, FilterOperator.IN, legal, 0)), MAX_ROWS);
        assertThat(ir.filter()).isEqualTo(new Condition.In(ColumnRef.of("region", DataType.STRING), legal, false));
    }

    // ---- limits ---------------------------------------------------------------------------------

    @Test
    void defaultLimitsFollowChartTypeAndAreCappedByMaxRows() {
        String bar = """
                {"specVersion": 1, "datasetId": 1, "chartType": "BAR",
                 "dimensions": [{"fieldId": 101}],
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}]}
                """;
        assertThat(SpecToIr.toIr(resolve(bar, 10000), 10000).limit()).isEqualTo(RowLimits.CHART);
        assertThat(SpecToIr.toIr(resolve(bar, 500), 500).limit()).isEqualTo(500);
    }

    @Test
    void sqlDatasetUsesValidatedSqlSourceAndRejectsUnvalidatedOverload() {
        DatasetLookup.Dataset sqlDs = new DatasetLookup.Dataset(2L, 42L, DatasetKind.SQL, null, null,
                "SELECT amount FROM \"sample\".\"sales_orders\"", DATASET.fields());
        ChartSpec parsed = ChartSpecParser.parse(JSON.readTree("""
                {"specVersion": 1, "datasetId": 2, "chartType": "KPI",
                 "measures": [{"fieldId": 104, "aggregation": "SUM"}]}
                """));
        ResolvedSpec resolved = SpecValidator.validate(parsed, id -> id == 2L ? Optional.of(sqlDs) : Optional.empty(), MAX_ROWS);

        assertThatThrownBy(() -> SpecToIr.toIr(resolved, MAX_ROWS))
                .isInstanceOf(IllegalArgumentException.class);

        ValidatedSql validated = new SqlGuard().validate(sqlDs.sql(), DatabaseKind.POSTGRESQL);
        QueryIr ir = SpecToIr.toIr(resolved, List.of(), MAX_ROWS, new Source.SqlDataset(validated));
        assertThat(ir.source()).isEqualTo(new Source.SqlDataset(validated));
        assertThat(ir.datasourceId()).isEqualTo(42L);
    }
}
