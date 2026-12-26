package org.aibi.query.result;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.query.result.ReportRows.LevelRows;
import org.aibi.query.result.ReportRows.Row;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

/** What {@link ReportRows} refuses, so that a number is never taken for one of another group (架构 §2.6.7). */
class ReportRowsTest {

    @Test
    void aRowHasANumberForEachGroupOfItsLevel() {
        LevelRows level = new LevelRows(List.of("a3", "c2"), List.of(new Row(new int[] {2, 1}, new Object[] {5L})));

        assertThat(level.groupKeys()).containsExactly("a3", "c2");
        assertThat(level.rows().getFirst().notUnique()).isFalse();
        for (List<String> groupKeys : List.of(List.<String>of(), List.of("a3"), List.of("a3", "b3", "c2"))) {
            assertThatThrownBy(() -> new LevelRows(groupKeys, level.rows())).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void aRowThatIsNotUniqueHasNoValueThatCouldBeShown() {
        assertThat(new Row(new int[] {1}, new Object[0], true).notUnique()).isTrue();
        assertThatThrownBy(() -> new Row(new int[] {1}, new Object[] {"x"}, true))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ---- the numbers of another source ------------------------------------------------------------------------------

    /** Rows whose only value tells where they were before. */
    private static LevelRows level(List<String> groupKeys, int[]... numbers) {
        List<Row> rows = new ArrayList<>();
        for (int[] of : numbers) {
            rows.add(new Row(of, new Object[] {Arrays.toString(of) + "#" + rows.size()}));
        }
        return new LevelRows(groupKeys, rows);
    }

    private static List<String> lines(LevelRows level) {
        return level.rows().stream().map(r -> Arrays.toString(r.numbers()) + " " + Arrays.toString(r.values())
                + (r.notUnique() ? " not unique" : "")).toList();
    }

    /** A cross table: on one level the group is the second one, on the other the first. */
    @Test
    void aGroupIsRenumberedWhereverItIsOnALevel() {
        ReportRows rows = new ReportRows(List.of(level(List.of("a3", "c2"), new int[] {1, 1}, new int[] {1, 2},
                new int[] {2, 1}), level(List.of("c2"), new int[] {1}, new int[] {2}), level(List.of("a3"), new int[] {1},
                        new int[] {2}), level(List.of(), new int[] {})),
                Map.of("a3", new Object[] {"n", "s"}, "c2", new Object[] {"mail", "web"}));

        ReportRows aligned = rows.alignedByValue("c2", new Object[] {"web", "shop", "mail"}, "s2");

        assertThat(lines(aligned.levels().get(0))).containsExactly("[1, 1] [[1, 2]#1]", "[1, 3] [[1, 1]#0]",
                "[2, 3] [[2, 1]#2]");
        assertThat(lines(aligned.levels().get(1))).containsExactly("[1] [[2]#1]", "[3] [[1]#0]");
        assertThat(aligned.levels().subList(2, 4)).isEqualTo(rows.levels().subList(2, 4));
        assertThat(aligned.groupValues().get("c2")).containsExactly("web", "shop", "mail");
        assertThat(aligned.groupValues().get("a3")).containsExactly("n", "s");
        assertThat(rows.groupValues().get("c2")).containsExactly("mail", "web");

        // And then the other one; the order does not matter.
        Object[] regions = {"s", "n"};
        ReportRows both = aligned.alignedByValue("a3", regions, "s2");
        assertThat(lines(both.levels().get(0))).containsExactly("[1, 3] [[2, 1]#2]", "[2, 1] [[1, 2]#1]",
                "[2, 3] [[1, 1]#0]");
        ReportRows reversed = rows.alignedByValue("a3", regions, "s2")
                .alignedByValue("c2", new Object[] {"web", "shop", "mail"}, "s2");
        assertThat(reversed.levels().stream().map(ReportRowsTest::lines).toList())
                .isEqualTo(both.levels().stream().map(ReportRowsTest::lines).toList());
    }

    @Test
    void groupsTheOwnerDoesNotHaveComeAfterItsOwnInTheirOrder() {
        ReportRows rows = new ReportRows(List.of(level(List.of("a"), new int[] {1}, new int[] {2}, new int[] {3},
                new int[] {4})), Map.of("a", new Object[] {"w", "x", "y", null}));

        ReportRows aligned = rows.alignedByValue("a", new Object[] {"y", "z"}, "s2");

        assertThat(lines(aligned.levels().getFirst())).containsExactly("[1] [[3]#2]", "[3] [[1]#0]", "[4] [[2]#1]",
                "[5] [[4]#3]");
        assertThat(aligned.groupValues().get("a")).containsExactly("y", "z", "w", "x", null);
        assertThat(rows.alignedByValue("a", new Object[0], "s2").groupValues().get("a"))
                .containsExactly("w", "x", "y", null);
    }

    @Test
    void rowsOfOneGroupKeepTheirOrderAndMarksStayWithTheirRow() {
        Row marked = new Row(new int[] {1}, new Object[0], true);
        ReportRows rows = new ReportRows(List.of(level(List.of("a"), new int[] {1}, new int[] {1}, new int[] {2},
                new int[] {2}), new LevelRows(List.of("a"), List.of(marked, new Row(new int[] {2}, new Object[] {"v"})))),
                Map.of("a", new Object[] {"x", "y"}));

        ReportRows aligned = rows.alignedByValue("a", new Object[] {"y"}, "s2");

        assertThat(lines(aligned.levels().get(0))).containsExactly("[1] [[2]#2]", "[1] [[2]#3]", "[2] [[1]#0]",
                "[2] [[1]#1]");
        assertThat(lines(aligned.levels().get(1))).containsExactly("[1] [v]", "[2] [] not unique");
    }

    private static ReportRows ofValues(Object... values) {
        int[][] numbers = new int[values.length][];
        Arrays.setAll(numbers, i -> new int[] {i + 1});
        Map<String, Object[]> groupValues = new HashMap<>();
        groupValues.put("a", values);
        return new ReportRows(List.of(level(List.of("a"), numbers)), groupValues);
    }

    private static int[] numbers(Object[] ownerValues, Object... values) {
        ReportRows aligned = ofValues(values).alignedByValue("a", ownerValues, "s2");
        return IntStream.range(0, values.length).map(i -> aligned.levels().getFirst().rows().stream()
                .filter(r -> r.values()[0].equals("[" + (i + 1) + "]#" + i)).findFirst().orElseThrow().numbers()[0])
                .toArray();
    }

    @Test
    void valuesAreEqualByWhatTheyMean() {
        assertThat(numbers(new Object[] {new BigDecimal("1.00"), 20L, BigInteger.TWO.pow(70), new BigDecimal("0.00"), null},
                0L, 1L, new BigDecimal("2E+1"), new BigDecimal(BigInteger.TWO.pow(70)), null))
                .containsExactly(4, 1, 2, 3, 5);
        assertThat(numbers(new Object[] {"East", "east", "", null, "ab"}, "", "EAST", "ab ", null, "east"))
                .containsExactly(3, 6, 7, 4, 2);
        assertThat(numbers(new Object[] {LocalDate.of(2026, 6, 1), null}, LocalDate.of(2026, 5, 1),
                LocalDate.of(2026, 6, 1))).containsExactly(3, 1);
        assertThat(numbers(new Object[] {false, true}, true, null)).containsExactly(2, 3);
        // A number is no text.
        assertThat(numbers(new Object[] {"1"}, 1L)).containsExactly(2);
    }

    @Test
    void aValueThatTwoGroupsShowIsAmbiguous() {
        assertAmbiguous("s2", () -> ofValues("x", null, null).alignedByValue("a", new Object[] {"x"}, "s2"));
        assertAmbiguous("s2", () -> ofValues(1L, new BigDecimal("1.0")).alignedByValue("a", new Object[0], "s2"));
        assertAmbiguous(null, () -> ofValues("x").alignedByValue("a", new Object[] {"y", "y"}, "s2"));
    }

    private static void assertAmbiguous(String sourceKey, ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.code()).isEqualTo(ErrorCode.REPORT_DATA_INVALID);
            assertThat(e.details()).isEqualTo(new ReportKeyDetails(ReportKeyDetails.KEY_AMBIGUOUS, "a", sourceKey));
        });
    }

    @Test
    void numbersThatMakeNoSenseAreRefused() {
        Object[] owner = {"x", "y"};
        assertThatThrownBy(() -> ofValues("x").alignedByValue("b", owner, "s2")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ofValues("x").renumbered("a", new int[] {1, 2}, owner))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ofValues("x", "X").renumbered("a", new int[] {1, 1}, owner))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ofValues("x").renumbered("a", new int[] {3}, owner))
                .isInstanceOf(IndexOutOfBoundsException.class);
    }
}
