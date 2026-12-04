package org.aibi.query;

import static org.aibi.query.CrossDbAssert.Mode.EXACT;
import static org.aibi.query.CrossDbAssert.Mode.NUMERIC;
import static org.aibi.query.CrossDbAssert.Mode.RELATIVE;
import static org.aibi.query.CrossDbAssert.row;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import org.aibi.query.CrossDbAssert.Mode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** ADR-007 T6: the comparator catches MySQL's default AVG precision and accepts what US-24 calls equal. */
class CrossDbAssertTest {

    static BigDecimal d(String value) {
        return new BigDecimal(value);
    }

    // ---- T6 as ADR-007 lists it ------------------------------------------------------------------

    @Test
    void relativeCatchesTheFourDigitAverageOfMysqlsDefault() {
        assertThat(CrossDbAssert.matches(d("3.3204"), d("3.3203529053848494"), RELATIVE)).isFalse();
        assertThat(CrossDbAssert.matches(d("701.3158823529411765"), d("701.315882352941176470588235294118"), RELATIVE))
                .isTrue();
        assertThat(CrossDbAssert.matches(d("0"), d("0"), RELATIVE)).isTrue();
        assertThat(CrossDbAssert.matches(d("0.000"), BigDecimal.ZERO, RELATIVE)).isTrue();
    }

    @Test
    void numericIgnoresScaleButHasNoTolerance() {
        assertThat(CrossDbAssert.matches(d("7.50"), d("7.5"), NUMERIC)).isTrue();
        assertThat(CrossDbAssert.matches(d("7802233.50"), d("7802233.51"), NUMERIC)).isFalse();
        // Why exact decimals get no tolerance: one cent on a large total is within 1e-9 relative.
        assertThat(CrossDbAssert.matches(d("78022335.00"), d("78022335.01"), RELATIVE)).isTrue();
        assertThat(CrossDbAssert.matches(d("78022335.00"), d("78022335.01"), NUMERIC)).isFalse();
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void nullEqualsOnlyNull(Mode mode) {
        Object zero = mode == EXACT ? (Object) 0L : BigDecimal.ZERO;

        assertThat(CrossDbAssert.matches(null, null, mode)).isTrue();
        assertThat(CrossDbAssert.matches(null, zero, mode)).isFalse();
        assertThat(CrossDbAssert.matches(zero, null, mode)).isFalse();
    }

    // ---- the boundary of 1e-9 ------------------------------------------------------------------

    @Test
    void relativeToleranceIsOneBillionthOfTheLargerValue() {
        assertThat(CrossDbAssert.matches(d("1000000000"), d("1000000001"), RELATIVE)).isTrue();
        assertThat(CrossDbAssert.matches(d("1000000000"), d("1000000001.01"), RELATIVE)).isFalse();
        assertThat(CrossDbAssert.matches(d("-3.3721694668"), d("-3.37216946680000001"), RELATIVE)).isTrue();
        assertThat(CrossDbAssert.matches(d("3.37"), d("-3.37"), RELATIVE)).isFalse();
        assertThat(CrossDbAssert.matches(d("0"), d("1e-30"), RELATIVE)).isFalse();
    }

    @Test
    void exactComparesTypeAndValue() {
        assertThat(CrossDbAssert.matches(10914L, 10914L, EXACT)).isTrue();
        assertThat(CrossDbAssert.matches(10914L, 10915L, EXACT)).isFalse();
        assertThat(CrossDbAssert.matches(10914L, "10914", EXACT)).isFalse();
        assertThat(CrossDbAssert.matches("华东", "华东", EXACT)).isTrue();
        assertThat(CrossDbAssert.matches(LocalDate.of(2025, 12, 29), LocalDate.of(2025, 12, 29), EXACT)).isTrue();
        assertThat(CrossDbAssert.matches(true, false, EXACT)).isFalse();
    }

    @Test
    void numbersInOtherJavaTypesCompareAsDecimals() {
        assertThat(CrossDbAssert.matches(3L, d("3.000"), NUMERIC)).isTrue();
        assertThat(CrossDbAssert.matches("712.4026205259", d("712.40262052590000"), RELATIVE)).isTrue();
        assertThatThrownBy(() -> CrossDbAssert.matches(true, d("1"), NUMERIC)).isInstanceOf(IllegalArgumentException.class);
    }

    // ---- rows ----------------------------------------------------------------------------------

    static final List<Mode> REGION_MODES = List.of(EXACT, EXACT, NUMERIC, RELATIVE);

    @Test
    void rowsArePairedByKeyNotByPosition() {
        List<List<Object>> pg = List.of(row("华东", 3287L, d("2357311.40"), d("3.3203529053848494")),
                row("华北", 2000L, d("10.00"), d("3.5")));
        List<List<Object>> mysql = List.of(row("华北", 2000L, d("10"), d("3.500000000000000000000000000000")),
                row("华东", 3287L, d("2357311.4"), d("3.320352905384849406753878916946")));

        CrossDbAssert.assertSameRows("by region", pg, mysql, 1, REGION_MODES);
    }

    @Test
    void aNullKeyIsAKeyLikeAnyOther() {
        List<List<Object>> pg = List.of(row(null, 557L, d("1.0"), null), row("线上", 5970L, d("2"), d("1")));
        List<List<Object>> mysql = List.of(row("线上", 5970L, d("2.00"), d("1")), row(null, 557L, d("1"), null));

        CrossDbAssert.assertSameRows("by channel", pg, mysql, 1, REGION_MODES);
    }

    @Test
    void everyDifferenceIsReported() {
        List<List<Object>> pg = List.of(row("华东", 3287L, d("1.00"), d("3.3203529053848494")),
                row("华北", 1L, d("1"), d("1")));
        List<List<Object>> mysql = List.of(row("华东", 3287L, d("1.01"), d("3.3204")), row("华南", 1L, d("1"), d("1")));

        assertThatThrownBy(() -> CrossDbAssert.assertSameRows("by region", pg, mysql, 1, REGION_MODES))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("column 2 (NUMERIC)")
                .hasMessageContaining("column 3 (RELATIVE)")
                .hasMessageContaining("missing row [华北")
                .hasMessageContaining("unexpected row [华南");
    }

    @Test
    void duplicateKeysAndNonExactKeysAreRejected() {
        List<List<Object>> twice = List.of(row("华东", 1L, d("1"), d("1")), row("华东", 2L, d("1"), d("1")));

        assertThatThrownBy(() -> CrossDbAssert.assertSameRows("dup", twice, twice, 1, REGION_MODES))
                .isInstanceOf(AssertionError.class).hasMessageContaining("appears twice");
        assertThatThrownBy(() -> CrossDbAssert.assertSameRows("key", twice, twice, 1, List.of(NUMERIC, EXACT, EXACT, EXACT)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void orderedComparisonChecksPositions() {
        List<List<Object>> desc = List.of(row("华南", d("3.45")), row("华东", d("3.32")));
        List<List<Object>> asc = List.of(row("华东", d("3.32")), row("华南", d("3.45")));
        List<Mode> modes = List.of(EXACT, RELATIVE);

        CrossDbAssert.assertSameRowsInOrder("top", desc, List.of(row("华南", d("3.450")), row("华东", d("3.32"))), modes);
        assertThatThrownBy(() -> CrossDbAssert.assertSameRowsInOrder("top", desc, asc, modes))
                .isInstanceOf(AssertionError.class).hasMessageContaining("row 0");
        assertThatThrownBy(() -> CrossDbAssert.assertSameRowsInOrder("top", desc, desc.subList(0, 1), modes))
                .isInstanceOf(AssertionError.class).hasMessageContaining("expected 2 rows, got 1");
    }
}
