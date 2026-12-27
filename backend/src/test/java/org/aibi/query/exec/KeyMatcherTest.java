package org.aibi.query.exec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.type.DataType;
import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.Condition;
import org.aibi.query.ir.KeyAlignment;
import org.aibi.query.ir.Projection;
import org.aibi.query.ir.QueryIr;
import org.aibi.query.ir.SortKey;
import org.aibi.query.ir.Source;
import org.aibi.query.result.ReportKeyDetails;
import org.aibi.query.result.ReportRows;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

/** {@link KeyMatcher} on rows written by hand (架构 §2.6.7). The owner is the second source, s1; s0 and s2 are linked. */
class KeyMatcherTest {

    private static final KeyAlignment ALIGNMENT = new KeyAlignment("a", SortKey.Direction.ASC,
            List.of(member(1), member(0), member(2)));

    private static KeyAlignment.Member member(int source) {
        return new KeyAlignment.Member(source, "s" + source, new QueryIr(1, new Source.Table("s", "t"),
                Projection.AllColumns.INSTANCE, Condition.none(), List.of(), 10), ColumnRef.of("f", DataType.STRING));
    }

    private static ReportRows groups(String... values) {
        List<ReportRows.Row> rows = new ArrayList<>();
        for (int i = 0; i < values.length; i++) {
            rows.add(new ReportRows.Row(new int[] {i + 1}, new Object[] {values[i]}));
        }
        return new ReportRows(List.of(new ReportRows.LevelRows(List.of("a"), rows)), Map.of("a", values));
    }

    /** @param numbers source position in the statement, number there, common number */
    private static LevelRows result(long[]... numbers) {
        return new LevelRows(Arrays.stream(numbers).map(n -> Arrays.<Object>asList(n[0], n[1], n[2])).toList(), null);
    }

    private static long[] row(long source, long number, long common) {
        return new long[] {source, number, common};
    }

    private static void assertMismatch(String sourceKey, ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.code()).isEqualTo(ErrorCode.REPORT_DATA_INVALID);
            assertThat(e.details())
                    .isEqualTo(new ReportKeyDetails(ReportKeyDetails.KEY_COLLATION_MISMATCH, "a", sourceKey));
        });
    }

    @Test
    void theFirstLinkedSourceThatDiffersIsNamed() {
        for (List<String> same : List.<List<String>>of(Arrays.asList("x", "x", "x"), Arrays.asList(null, null, null),
                Arrays.asList("x", null, null), Arrays.asList(null, "x", null), Arrays.asList(null, "x", "x"))) {
            assertThatCode(() -> KeyMatcher.checkRules(ALIGNMENT, same)).doesNotThrowAnyException();
        }
        assertMismatch("s0", () -> KeyMatcher.checkRules(ALIGNMENT, List.of("x", "y", "z")));
        assertMismatch("s2", () -> KeyMatcher.checkRules(ALIGNMENT, List.of("x", "x", "y")));
        assertMismatch("s2", () -> KeyMatcher.checkRules(ALIGNMENT, Arrays.asList("x", null, "y")));
        // The owner has no data: compared with the first that has.
        assertMismatch("s2", () -> KeyMatcher.checkRules(ALIGNMENT, Arrays.asList(null, "x", "y")));
    }

    @Test
    void linkedSourcesGetTheNumbersAndValuesOfTheOwner() {
        ReportRows[] rows = {groups("B", "X"), groups("a", "b"), groups("0")};
        ReportRows owner = rows[1];

        KeyMatcher.align(ALIGNMENT, ALIGNMENT.members(), result(row(0, 1, 2), row(0, 2, 3), row(1, 1, 3), row(1, 2, 4),
                row(2, 1, 1)), rows);

        assertThat(rows[1]).isSameAs(owner);
        assertThat(rows[0].groupValues().get("a")).containsExactly("a", "b", "X");
        assertThat(rows[0].levels().getFirst().rows()).extracting(ReportRows.Row::numbers)
                .containsExactly(new int[] {2}, new int[] {3});
        assertThat(rows[2].groupValues().get("a")).containsExactly("a", "b", "0");
        assertThat(rows[2].levels().getFirst().rows().getFirst().numbers()).containsExactly(3);
    }

    /** They are not in the statement, but get the owner's values all the same. */
    @Test
    void sourcesWithoutDataAreAlignedToo() {
        ReportRows[] rows = {groups(), groups("a"), groups("A")};
        KeyMatcher.align(ALIGNMENT, List.of(member(1), member(2)), result(row(0, 1, 1), row(1, 1, 1)), rows);
        assertThat(rows[0].groupValues().get("a")).containsExactly("a");
        assertThat(rows[2].groupValues().get("a")).containsExactly("a");

        ReportRows[] ownerEmpty = {groups("x"), groups(), groups()};
        KeyMatcher.align(ALIGNMENT, List.of(member(0)), result(row(0, 1, 1)), ownerEmpty);
        assertThat(ownerEmpty[0].groupValues().get("a")).containsExactly("x");
    }

    @Test
    void groupsOtherThanThoseOfTheLevelsAreAMismatch() {
        LevelRows good = result(row(0, 1, 1), row(1, 1, 1), row(2, 1, 1));
        List<LevelRows> bad = List.of(result(row(0, 1, 1), row(1, 1, 1)),
                result(row(0, 1, 1), row(1, 1, 1), row(2, 1, 1), row(2, 2, 2)),
                result(row(0, 1, 1), row(1, 1, 1), row(2, 2, 1)), new LevelRows(good.rows(), good.rows().getFirst()));
        for (LevelRows result : bad) {
            ReportRows[] rows = {groups("a"), groups("a"), groups("a")};
            assertThatThrownBy(() -> KeyMatcher.align(ALIGNMENT, ALIGNMENT.members(), result, rows))
                    .isInstanceOf(ApiException.class).hasMessage("查询期间数据发生了变化，小计对不上，请重试");
        }
    }

    /** The common rule is not the one a source has grouped by. The owner is never the one to name. */
    @Test
    void twoGroupsOfASourceThatBecomeOneAreACollationMismatch() {
        assertMismatch("s2", () -> KeyMatcher.align(ALIGNMENT, ALIGNMENT.members(), result(row(0, 1, 1), row(1, 1, 1),
                row(2, 1, 1), row(2, 2, 1)), new ReportRows[] {groups("a"), groups("a"), groups("a", "A")}));
        assertMismatch("s0", () -> KeyMatcher.align(ALIGNMENT, ALIGNMENT.members(), result(row(0, 1, 1), row(0, 2, 1),
                row(1, 1, 1), row(2, 1, 1)), new ReportRows[] {groups("a"), groups("a", "A"), groups("a")}));
    }
}
