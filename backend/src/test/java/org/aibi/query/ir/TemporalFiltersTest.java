package org.aibi.query.ir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import org.aibi.query.ir.Condition.Compare;
import org.aibi.query.ir.Condition.Operator;
import org.aibi.query.result.DataType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Date and date-time filter values (openapi.yaml {@code Filter}, PRD US-24). */
class TemporalFiltersTest {

    static final ColumnRef DAY = ColumnRef.of("order_date", DataType.DATE);
    static final ColumnRef TIME = ColumnRef.of("order_time", DataType.DATETIME);
    static final ColumnRef PAID = new ColumnRef("paid_at", DataType.DATETIME, true);

    static final LocalDate D = LocalDate.of(2025, 12, 31);
    static final LocalDateTime START = LocalDateTime.of(2025, 12, 31, 0, 0);
    static final LocalDateTime NEXT = LocalDateTime.of(2026, 1, 1, 0, 0);

    static Condition of(ColumnRef column, TemporalFilters.Operator op, String... values) {
        return TemporalFilters.condition(column, op, List.of(values));
    }

    static Condition range(ColumnRef column, LocalDateTime from, LocalDateTime to) {
        return new Condition.And(List.of(new Compare(column, Operator.GTE, from), new Compare(column, Operator.LT, to)));
    }

    // ---- parse -------------------------------------------------------------------------------------

    @Test
    void parsesDatesAndOnDateTimeColumnsDateTimes() {
        assertThat(TemporalFilters.parse(DataType.DATE, "2026-02-28")).contains(LocalDate.of(2026, 2, 28));
        assertThat(TemporalFilters.parse(DataType.DATETIME, "2026-02-28")).contains(LocalDate.of(2026, 2, 28));
        assertThat(TemporalFilters.parse(DataType.DATETIME, "2025-12-31T23:59:59"))
                .contains(LocalDateTime.of(2025, 12, 31, 23, 59, 59));
        assertThat(TemporalFilters.parse(DataType.DATE, "2024-02-29")).isPresent();
        assertThat(TemporalFilters.parse(DataType.DATE, "0001-01-01")).isPresent();
        assertThat(TemporalFilters.parse(DataType.DATE, "9999-12-31")).isPresent();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " 2026-01-01", "2026-01-01 ", "2026-1-1", "20260101", "2026/01/01", "2026-02-30",
            "2025-02-29", "2026-13-01", "2026-00-10", "0000-01-01", "+2026-01-01", "12026-01-01", "-001-01-01",
            "2026-01-01T00:00:00", "２０２６-01-01"})
    void rejectsAnythingButARealDateOnADateColumn(String text) {
        assertThat(TemporalFilters.parse(DataType.DATE, text)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"2026-01-01T24:00:00", "2026-01-01T23:60:00", "2026-01-01T23:59:60", "2026-01-01T00:00",
            "2026-01-01T00:00:00.5", "2026-01-01T00:00:00Z", "2026-01-01T00:00:00+08:00", "2026-01-01 00:00:00",
            "2026-01-01t00:00:00", "2026-02-30T00:00:00", "0000-12-31T00:00:00", "2026-01-01T1:00:00"})
    void rejectsAnythingButARealDateTimeOnADateTimeColumn(String text) {
        assertThat(TemporalFilters.parse(DataType.DATETIME, text)).isEmpty();
    }

    @Test
    void parseIsOnlyForDateColumns() {
        assertThatThrownBy(() -> TemporalFilters.parse(DataType.STRING, "2026-01-01"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ---- DATE columns and date-time values: literal ------------------------------------------------

    @Test
    void onADateColumnEveryOperatorIsLiteral() {
        assertThat(of(DAY, TemporalFilters.Operator.EQ, "2025-12-31")).isEqualTo(new Compare(DAY, Operator.EQ, D));
        assertThat(of(DAY, TemporalFilters.Operator.GT, "2025-12-31")).isEqualTo(new Compare(DAY, Operator.GT, D));
        assertThat(of(DAY, TemporalFilters.Operator.GTE, "2025-12-31")).isEqualTo(new Compare(DAY, Operator.GTE, D));
        assertThat(of(DAY, TemporalFilters.Operator.LT, "2025-12-31")).isEqualTo(new Compare(DAY, Operator.LT, D));
        assertThat(of(DAY, TemporalFilters.Operator.LTE, "2025-12-31")).isEqualTo(new Compare(DAY, Operator.LTE, D));
        assertThat(of(DAY, TemporalFilters.Operator.BETWEEN, "2025-12-29", "2026-01-04"))
                .isEqualTo(new Condition.Between(DAY, LocalDate.of(2025, 12, 29), LocalDate.of(2026, 1, 4)));
    }

    @Test
    void aDateTimeValueIsComparedLiterallyAndBetweenIncludesBothEnds() {
        LocalDateTime last = LocalDateTime.of(2025, 12, 31, 23, 59, 59);
        for (ColumnRef column : List.of(TIME, PAID)) {
            assertThat(of(column, TemporalFilters.Operator.EQ, "2025-12-31T23:59:59"))
                    .isEqualTo(new Compare(column, Operator.EQ, last));
            assertThat(of(column, TemporalFilters.Operator.GT, "2025-12-31T23:59:59"))
                    .isEqualTo(new Compare(column, Operator.GT, last));
            assertThat(of(column, TemporalFilters.Operator.GTE, "2026-01-01T00:00:00"))
                    .isEqualTo(new Compare(column, Operator.GTE, NEXT));
            assertThat(of(column, TemporalFilters.Operator.LT, "2025-12-31T23:59:59"))
                    .isEqualTo(new Compare(column, Operator.LT, last));
            assertThat(of(column, TemporalFilters.Operator.LTE, "2025-12-31T23:59:59"))
                    .isEqualTo(new Compare(column, Operator.LTE, last));
            assertThat(of(column, TemporalFilters.Operator.BETWEEN, "2025-12-31T23:59:59", "2026-01-01T00:00:00"))
                    .isEqualTo(new Condition.Between(column, last, NEXT));
        }
    }

    // ---- date-only values on DATETIME: the whole day ---------------------------------------------

    @Test
    void aDateOnADateTimeColumnMeansTheWholeDay() {
        for (ColumnRef column : List.of(TIME, PAID)) {
            assertThat(of(column, TemporalFilters.Operator.EQ, "2025-12-31")).isEqualTo(range(column, START, NEXT));
            assertThat(of(column, TemporalFilters.Operator.GT, "2025-12-31"))
                    .isEqualTo(new Compare(column, Operator.GTE, NEXT));
            assertThat(of(column, TemporalFilters.Operator.GTE, "2025-12-31"))
                    .isEqualTo(new Compare(column, Operator.GTE, START));
            assertThat(of(column, TemporalFilters.Operator.LT, "2025-12-31"))
                    .isEqualTo(new Compare(column, Operator.LT, START));
            assertThat(of(column, TemporalFilters.Operator.LTE, "2025-12-31"))
                    .isEqualTo(new Compare(column, Operator.LT, NEXT));
        }
    }

    @Test
    void aDateRangeOnADateTimeColumnEndsBeforeTheNextDay() {
        assertThat(of(TIME, TemporalFilters.Operator.BETWEEN, "2025-12-29", "2026-01-04"))
                .isEqualTo(range(TIME, LocalDateTime.of(2025, 12, 29, 0, 0), LocalDateTime.of(2026, 1, 5, 0, 0)));
        // One day; across a month end and a leap day.
        assertThat(of(TIME, TemporalFilters.Operator.BETWEEN, "2025-12-31", "2025-12-31"))
                .isEqualTo(range(TIME, START, NEXT));
        assertThat(of(PAID, TemporalFilters.Operator.BETWEEN, "2024-02-28", "2024-02-29"))
                .isEqualTo(range(PAID, LocalDateTime.of(2024, 2, 28, 0, 0), LocalDateTime.of(2024, 3, 1, 0, 0)));
    }

    /** Year 10000 is not a MySQL date-time, so the day after 9999-12-31 is not used (TimeZoneQueryIT runs these). */
    @Test
    void theLastDayEndsAtItsLastMicrosecond() {
        LocalDateTime last = LocalDateTime.of(9999, 12, 31, 23, 59, 59, 999_999_000);
        LocalDateTime start = LocalDateTime.of(9999, 12, 31, 0, 0);

        assertThat(of(TIME, TemporalFilters.Operator.LTE, "9999-12-31")).isEqualTo(new Compare(TIME, Operator.LTE, last));
        assertThat(of(TIME, TemporalFilters.Operator.GT, "9999-12-31")).isEqualTo(new Compare(TIME, Operator.GT, last));
        assertThat(of(TIME, TemporalFilters.Operator.EQ, "9999-12-31")).isEqualTo(new Condition.And(List.of(
                new Compare(TIME, Operator.GTE, start), new Compare(TIME, Operator.LTE, last))));
        assertThat(of(PAID, TemporalFilters.Operator.BETWEEN, "2026-01-01", "9999-12-31")).isEqualTo(new Condition.And(
                List.of(new Compare(PAID, Operator.GTE, NEXT), new Compare(PAID, Operator.LTE, last))));
        // The day before still uses the next day.
        assertThat(of(TIME, TemporalFilters.Operator.LTE, "9999-12-30")).isEqualTo(new Compare(TIME, Operator.LT, start));
        assertThat(of(DAY, TemporalFilters.Operator.GT, "9999-12-31"))
                .isEqualTo(new Compare(DAY, Operator.GT, LocalDate.of(9999, 12, 31)));
    }

    // ---- invalid input -----------------------------------------------------------------------------

    @Test
    void betweenNeedsTwoValuesOfTheSameKind() {
        assertThatThrownBy(() -> of(TIME, TemporalFilters.Operator.BETWEEN, "2025-12-31", "2026-01-01T00:00:00"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not one of each")
                .hasMessageNotContaining("2025-12-31");
        assertThatThrownBy(() -> of(TIME, TemporalFilters.Operator.BETWEEN, "2026-01-01T00:00:00", "2025-12-31"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theNumberOfValuesMustFitTheOperator() {
        assertThatThrownBy(() -> of(DAY, TemporalFilters.Operator.BETWEEN, "2025-12-31"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> of(DAY, TemporalFilters.Operator.EQ, "2025-12-31", "2026-01-01"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> of(DAY, TemporalFilters.Operator.EQ)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void invalidValuesAreRejectedWithoutEchoingThem() {
        assertThatThrownBy(() -> of(DAY, TemporalFilters.Operator.EQ, "2026-01-01T00:00:00"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("order_date")
                .hasMessageNotContaining("2026-01-01");
        assertThatThrownBy(() -> of(TIME, TemporalFilters.Operator.GT, "' OR 1=1 --"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageNotContaining("OR 1=1");
        assertThatThrownBy(() -> TemporalFilters.condition(TIME, TemporalFilters.Operator.EQ,
                java.util.Arrays.asList((String) null))).isInstanceOf(NullPointerException.class);
    }

    @Test
    void onlyDateColumns() {
        ColumnRef region = ColumnRef.of("region", DataType.STRING);

        assertThatThrownBy(() -> of(region, TemporalFilters.Operator.EQ, "2026-01-01"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void valueCountsFollowR9() {
        for (TemporalFilters.Operator op : TemporalFilters.Operator.values()) {
            assertThat(op.valueCount()).isEqualTo(op == TemporalFilters.Operator.BETWEEN ? 2 : 1);
        }
    }
}
