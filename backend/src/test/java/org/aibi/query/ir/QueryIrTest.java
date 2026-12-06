package org.aibi.query.ir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.aibi.common.type.DataType;
import org.aibi.query.ir.Condition.Compare;
import org.aibi.query.ir.Condition.Operator;
import org.aibi.query.ir.Projection.Aggregated;
import org.aibi.query.ir.Projection.Detail;
import org.aibi.query.ir.Projection.Dimension;
import org.aibi.query.ir.Projection.Measure;
import org.aibi.query.ir.Projection.Output;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.ColumnKind;
import org.aibi.query.result.TimeGrain;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class QueryIrTest {

    static final Source.Table ORDERS = new Source.Table("sample", "sales_orders");
    static final ColumnRef REGION = ColumnRef.of("region", DataType.STRING);
    static final ColumnRef QUANTITY = ColumnRef.of("quantity", DataType.INTEGER);
    static final ColumnRef AMOUNT = ColumnRef.of("amount", DataType.DECIMAL);
    static final ColumnRef ORDER_DATE = ColumnRef.of("order_date", DataType.DATE);
    static final ColumnRef ORDER_TIME = ColumnRef.of("order_time", DataType.DATETIME);
    static final ColumnRef PAID_AT = new ColumnRef("paid_at", DataType.DATETIME, true);
    static final ColumnRef IS_PAID = ColumnRef.of("is_paid", DataType.BOOLEAN);
    static final ColumnRef SPEC_JSON = ColumnRef.of("spec_json", DataType.UNKNOWN);

    // ---- column references ---------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(value = DataType.class, names = "DATETIME", mode = EnumSource.Mode.EXCLUDE)
    void onlyDatetimeColumnsCanBeTimeZoneAware(DataType type) {
        assertThatThrownBy(() -> new ColumnRef("c", type, true)).isInstanceOf(IllegalArgumentException.class);
        assertThat(new ColumnRef("c", DataType.DATETIME, true).tzAware()).isTrue();
    }

    @Test
    void columnAndTableNamesMustNotBeEmpty() {
        assertThatThrownBy(() -> ColumnRef.of("", DataType.STRING)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Source.Table("", "t")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Source.Table("s", "")).isInstanceOf(IllegalArgumentException.class);
    }

    // ---- projections ---------------------------------------------------------------------------

    @Test
    void aggregatedOutputsAreDimensionsThenMeasuresWithResultTypes() {
        Aggregated projection = new Aggregated(
                List.of(Dimension.of(REGION), new Dimension(PAID_AT, TimeGrain.MONTH), Dimension.of(PAID_AT)),
                List.of(new Measure(QUANTITY, Aggregation.SUM), new Measure(REGION, Aggregation.COUNT),
                        new Measure(QUANTITY, Aggregation.AVG), new Measure(PAID_AT, Aggregation.MAX)));

        List<Output> outputs = projection.outputs();

        assertThat(outputs).extracting(Output::key).containsExactly("d0", "d1", "d2", "m0", "m1", "m2", "m3");
        assertThat(outputs).extracting(Output::kind).containsExactly(ColumnKind.DIMENSION, ColumnKind.DIMENSION,
                ColumnKind.DIMENSION, ColumnKind.MEASURE, ColumnKind.MEASURE, ColumnKind.MEASURE, ColumnKind.MEASURE);
        // A time bucket is a DATE; COUNT is INTEGER; AVG is DECIMAL; SUM and MAX keep the field type (openapi.yaml).
        assertThat(outputs).extracting(Output::type).containsExactly(DataType.STRING, DataType.DATE,
                DataType.DATETIME, DataType.INTEGER, DataType.INTEGER, DataType.DECIMAL, DataType.DATETIME);
        assertThat(outputs).extracting(Output::tzAware).containsExactly(false, false, true, false, false, false, true);
        assertThat(outputs.get(1).timeGrain()).isEqualTo(TimeGrain.MONTH);
        assertThat(outputs.get(3).aggregation()).isEqualTo(Aggregation.SUM);
    }

    @Test
    void detailOutputsAreTheColumnsInOrder() {
        List<Output> outputs = new Detail(List.of(ORDER_TIME, PAID_AT, SPEC_JSON)).outputs();

        assertThat(outputs).extracting(Output::key).containsExactly("c0", "c1", "c2");
        assertThat(outputs).extracting(Output::kind).containsOnly(ColumnKind.COLUMN);
        assertThat(outputs).extracting(Output::type).containsExactly(DataType.DATETIME, DataType.DATETIME, DataType.UNKNOWN);
        assertThat(outputs).extracting(Output::tzAware).containsExactly(false, true, false);
    }

    @Test
    void emptyProjectionsAreRejected() {
        assertThatThrownBy(() -> new Aggregated(List.of(), List.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Detail(List.of())).isInstanceOf(IllegalArgumentException.class);
        // Dimensions only (field values) and measures only (KPI) are fine.
        assertThat(new Aggregated(List.of(Dimension.of(REGION)), List.of()).outputs()).hasSize(1);
        assertThat(new Aggregated(List.of(), List.of(new Measure(QUANTITY, Aggregation.SUM))).outputs()).hasSize(1);
    }

    @Test
    void timeGrainOnlyOnDatesAndDatetimes() {
        assertThatThrownBy(() -> new Dimension(REGION, TimeGrain.DAY)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Dimension(QUANTITY, TimeGrain.YEAR)).isInstanceOf(IllegalArgumentException.class);
        assertThat(new Dimension(ORDER_DATE, TimeGrain.WEEK).timeGrain()).isEqualTo(TimeGrain.WEEK);
        assertThat(new Dimension(ORDER_TIME, TimeGrain.QUARTER).timeGrain()).isEqualTo(TimeGrain.QUARTER);
    }

    @Test
    void unknownColumnsOnlyInDetail() {
        assertThatThrownBy(() -> Dimension.of(SPEC_JSON)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Measure(SPEC_JSON, Aggregation.COUNT)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Condition.IsNull(SPEC_JSON, false)).isInstanceOf(IllegalArgumentException.class);
        assertThat(new Detail(List.of(SPEC_JSON)).columns()).containsExactly(SPEC_JSON);
    }

    @Test
    void aggregationMustMatchTheColumnType() {
        // SUM and AVG on numbers only; MIN and MAX also on dates; COUNT on anything known (US-40).
        assertThatThrownBy(() -> new Measure(REGION, Aggregation.SUM)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Measure(ORDER_DATE, Aggregation.AVG)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Measure(IS_PAID, Aggregation.MAX)).isInstanceOf(IllegalArgumentException.class);
        assertThat(new Measure(ORDER_DATE, Aggregation.MIN).aggregation()).isEqualTo(Aggregation.MIN);
        assertThat(new Measure(IS_PAID, Aggregation.COUNT_DISTINCT).aggregation()).isEqualTo(Aggregation.COUNT_DISTINCT);
        assertThat(new Measure(AMOUNT, Aggregation.AVG).aggregation()).isEqualTo(Aggregation.AVG);
    }

    // ---- filters -------------------------------------------------------------------------------

    @Test
    void filterValuesMustHaveTheColumnsJavaType() {
        assertThat(new Compare(REGION, Operator.EQ, "华东").value()).isEqualTo("华东");
        assertThat(new Compare(QUANTITY, Operator.GT, 3L).value()).isEqualTo(3L);
        assertThat(new Compare(AMOUNT, Operator.LTE, new BigDecimal("10.5")).value()).isEqualTo(new BigDecimal("10.5"));
        assertThat(new Compare(AMOUNT, Operator.LTE, 10L).value()).isEqualTo(10L);
        assertThat(new Compare(ORDER_DATE, Operator.GTE, LocalDate.of(2025, 1, 1)).value()).isNotNull();
        assertThat(new Compare(PAID_AT, Operator.LT, LocalDateTime.of(2026, 1, 1, 0, 0)).value()).isNotNull();
        assertThat(new Compare(IS_PAID, Operator.EQ, true).value()).isEqualTo(true);

        assertThatThrownBy(() -> new Compare(QUANTITY, Operator.EQ, 3)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Compare(QUANTITY, Operator.EQ, "3")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Compare(REGION, Operator.EQ, 1L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Compare(ORDER_DATE, Operator.EQ, LocalDateTime.of(2025, 1, 1, 0, 0)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Compare(ORDER_TIME, Operator.EQ, LocalDate.of(2025, 1, 1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Compare(IS_PAID, Operator.EQ, "true")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Compare(REGION, Operator.EQ, null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void operatorsMustSuitTheColumnType() {
        assertThatThrownBy(() -> new Compare(REGION, Operator.GT, "a")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Compare(IS_PAID, Operator.LT, true)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Condition.Between(REGION, "a", "b")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Condition.In(ORDER_DATE, List.of(LocalDate.of(2025, 1, 1)), false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Condition.Contains(QUANTITY, "1")).isInstanceOf(IllegalArgumentException.class);
        assertThat(new Condition.Between(QUANTITY, 1L, 5L).high()).isEqualTo(5L);
        assertThat(new Condition.Contains(REGION, "50%").text()).isEqualTo("50%");
        // TextContains supports every non-UNKNOWN column (US-35 field value search q).
        for (ColumnRef col : List.of(REGION, QUANTITY, AMOUNT, ORDER_DATE, ORDER_TIME, PAID_AT, IS_PAID)) {
            assertThat(new Condition.TextContains(col, "2026").text()).isEqualTo("2026");
        }
        assertThatThrownBy(() -> new Condition.TextContains(SPEC_JSON, "x")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Condition.TextContains(REGION, null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void inTakesOneToAThousandValuesOfTheRightType() {
        List<Object> thousand = new ArrayList<>(Collections.nCopies(1000, (Object) "x"));
        assertThat(new Condition.In(REGION, thousand, true).values()).hasSize(1000);
        thousand.add("y");
        assertThatThrownBy(() -> new Condition.In(REGION, thousand, false)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Condition.In(REGION, List.of(), false)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Condition.In(QUANTITY, List.of(1L, "2"), false))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** PR #111 review: the values that were checked are the values that are kept. */
    @Test
    void inChecksTheValuesItKeeps() {
        // Reads "x" the first time and a Long afterwards, like a list another thread changes meanwhile.
        List<Object> shifting = new java.util.AbstractList<>() {
            int reads;

            @Override
            public Object get(int index) {
                return reads++ == 0 ? "x" : (Object) 42L;
            }

            @Override
            public int size() {
                return 1;
            }
        };

        Condition.In in = new Condition.In(REGION, shifting, false);

        assertThat(in.values()).containsExactly("x");
        assertThatThrownBy(() -> in.values().add("y")).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void andWithNoneDropsOut() {
        Condition region = new Compare(REGION, Operator.EQ, "华东");
        assertThat(Condition.none().isNone()).isTrue();
        assertThat(Condition.and(Condition.none(), region)).isSameAs(region);
        assertThat(Condition.and(region, Condition.none())).isSameAs(region);
        Condition paid = new Compare(IS_PAID, Operator.EQ, true);
        assertThat(Condition.and(region, paid)).isEqualTo(new Condition.And(List.of(region, paid)));
        assertThatThrownBy(() -> new Condition.Or(List.of())).isInstanceOf(IllegalArgumentException.class);
    }

    // ---- the IR --------------------------------------------------------------------------------

    @Test
    void sortKeysMustNameAnOutput() {
        Detail detail = new Detail(List.of(REGION, QUANTITY));
        assertThat(new QueryIr(1, ORDERS, detail, Condition.none(), List.of(SortKey.desc(1)), 10).sorts()).hasSize(1);
        assertThatThrownBy(() -> new QueryIr(1, ORDERS, detail, Condition.none(), List.of(SortKey.asc(2)), 10))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SortKey.asc(-1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void limitAndDatasourceMustBeInRange() {
        Detail detail = new Detail(List.of(REGION));
        assertThat(new QueryIr(1, ORDERS, detail, Condition.none(), List.of(), 0).limit()).isZero();
        assertThatThrownBy(() -> new QueryIr(1, ORDERS, detail, Condition.none(), List.of(), -1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new QueryIr(1, ORDERS, detail, Condition.none(), List.of(), Integer.MAX_VALUE))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new QueryIr(0, ORDERS, detail, Condition.none(), List.of(), 1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theIrIsImmutable() {
        List<SortKey> sorts = new ArrayList<>(List.of(SortKey.asc(0)));
        List<ColumnRef> columns = new ArrayList<>(List.of(REGION));
        QueryIr ir = new QueryIr(1, ORDERS, new Detail(columns), Condition.none(), sorts, 10);

        sorts.clear();
        columns.add(QUANTITY);

        assertThat(ir.sorts()).hasSize(1);
        assertThat(((Detail) ir.projection()).columns()).containsExactly(REGION);
        assertThatThrownBy(() -> ir.sorts().add(SortKey.asc(0))).isInstanceOf(UnsupportedOperationException.class);
        assertThat(ir.metric()).isNull();
    }

    @Test
    void addingAFilterKeepsEverythingElse() {
        Condition region = new Compare(REGION, Operator.EQ, "华东");
        QueryIr ir = new QueryIr(7, ORDERS, new Detail(List.of(REGION)), region, List.of(SortKey.asc(0)), 10);
        Condition paid = new Compare(IS_PAID, Operator.EQ, true);

        QueryIr restricted = ir.withAddedFilter(paid);

        assertThat(restricted.filter()).isEqualTo(new Condition.And(List.of(region, paid)));
        assertThat(restricted).isEqualTo(new QueryIr(7, ORDERS, ir.projection(), restricted.filter(), ir.sorts(), 10));
        assertThat(ir.filter()).isSameAs(region);
    }
}
