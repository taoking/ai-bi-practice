package org.aibi.query.exec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.type.DataType;
import org.aibi.query.ir.ReportLevel;
import org.aibi.query.ir.ReportLevels;
import org.aibi.query.ir.Source;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.request.ReportQuery;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.QueryRowsLimitDetails;
import org.aibi.query.result.ReportRows;
import org.aibi.query.result.ValueNotUniqueDetails;
import org.aibi.query.spec.SortDirection;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.query.spi.FieldRole;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

/** {@link ReportMatcher} on rows written by hand (架构 §2.6.7 steps 6 to 8). */
class ReportMatcherTest {

    private static final String LONG_TEXT = "分组字段里有超过 256 个字符的长文本，数据库无法可靠地区分和排序，不能出报表。请换用较短的字段分组，或把这类值筛选掉";
    private static final String MISMATCH = "查询期间数据发生了变化，小计对不上，请重试";

    private static final long A = 1;
    private static final long B = 2;
    private static final long C = 3;
    private static final long N = 4;

    private static final DatasetLookup.Dataset DATASET = new DatasetLookup.Dataset(9, 42, DatasetKind.TABLE, "s", "t", null,
            List.of(field(A, DataType.STRING), field(B, DataType.STRING), field(C, DataType.STRING),
                    field(N, DataType.INTEGER)));

    private static final ReportQuery.Aggregates TOTAL = aggregates();
    private static final ReportQuery.Aggregates BY_A = aggregates("a");
    private static final ReportQuery.Aggregates BY_AB = aggregates("a", "b");
    private static final ReportQuery.Detail ROWS_OF_A = new ReportQuery.Detail(List.of("a"),
            List.of(new ReportQuery.Column("n", N)), List.of(new ReportQuery.Sort(B, SortDirection.ASC)));
    private static final ReportQuery.UniqueValue C_OF_A = new ReportQuery.UniqueValue(List.of("a"), "cell-c", C);

    private static DatasetLookup.Field field(long id, DataType type) {
        return new DatasetLookup.Field(id, "f" + id, (int) id, type, false, "f" + id, FieldRole.DIMENSION, null, false);
    }

    private static ReportQuery.Aggregates aggregates(String... groups) {
        return new ReportQuery.Aggregates(List.of(groups), List.of(new ReportQuery.Measure("sum", N, Aggregation.SUM)));
    }

    private static List<Object> row(Object... values) {
        return Arrays.asList(values);
    }

    /** Levels with their rows, in the order of the request; the matcher gets them in execution order. */
    private static final class Run {
        final int limit;
        final boolean countLongTexts;
        final List<ReportQuery.Level> levels = new ArrayList<>();
        final List<List<List<Object>>> rows = new ArrayList<>();

        Run(int limit, boolean countLongTexts) {
            this.limit = limit;
            this.countLongTexts = countLongTexts;
        }

        Run with(ReportQuery.Level level, List<?>... rowsOfLevel) {
            levels.add(level);
            List<List<Object>> copy = new ArrayList<>();
            for (List<?> row : rowsOfLevel) {
                copy.add(new ArrayList<>(row));
            }
            rows.add(copy);
            return this;
        }

        ReportRows match() {
            List<ReportQuery.Group> groups = List.of("a", "b", "c").stream()
                    .filter(key -> levels.stream().anyMatch(l -> l.groupKeys().contains(key)))
                    .map(key -> new ReportQuery.Group(key, "abc".indexOf(key) + 1, null, SortDirection.ASC)).toList();
            ReportQuery request = new ReportQuery(QueryEntry.REPORT_DATA, 9, List.of(), groups, levels, false);
            ReportMatcher matcher = new ReportMatcher(null);
            for (ReportLevel level : ReportLevels.of(request, DATASET.fields(),
                    ReportLevels.base(request, DATASET, new Source.Table("s", "t"), limit), countLongTexts)) {
                List<List<Object>> all = rows.get(level.index());
                matcher.add(level, new LevelRows(all.subList(0, Math.min(limit, all.size())),
                        all.size() > limit ? all.get(limit) : null));
            }
            return matcher.match(groups);
        }
    }

    private static Run run() {
        return new Run(100, false);
    }

    private static void assertFails(ErrorCode code, String message, Object details, ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.code()).isEqualTo(code);
            assertThat(e.getMessage()).isEqualTo(message);
            assertThat(e.details()).isEqualTo(details);
        });
    }

    private static void assertMismatch(Run run) {
        assertFails(ErrorCode.QUERY_FAILED, MISMATCH, null, run::match);
    }

    // ---- everything fits -----------------------------------------------------------------------------------------------

    /** Columns: the groups, the values (for rows also the sort field), the numbers. */
    @Test
    void levelsComeInTheOrderOfTheRequestWithValuesAndNumbersOnly() {
        ReportRows result = run()
                .with(ROWS_OF_A, row("x", 1L, "s", 1L), row("x", 2L, "t", 1L), row(null, 4L, "s", 2L))
                .with(C_OF_A, row("x", "red", 1L), row(null, null, 2L))
                .with(BY_A, row("x", new BigDecimal("3"), 1L), row(null, new BigDecimal("4"), 2L))
                .with(TOTAL, row(7L)).match();

        assertThat(result.levels()).hasSize(4);
        assertThat(result.levels()).extracting(ReportRows.LevelRows::groupKeys)
                .containsExactly(List.of("a"), List.of("a"), List.of("a"), List.of());
        assertThat(result.levels().get(0).rows()).extracting(ReportRows.Row::numbers)
                .containsExactly(new int[] {1}, new int[] {1}, new int[] {2});
        assertThat(result.levels().get(0).rows()).extracting(ReportRows.Row::values)
                .containsExactly(new Object[] {1L}, new Object[] {2L}, new Object[] {4L});
        assertThat(result.levels().get(1).rows()).extracting(ReportRows.Row::values)
                .containsExactly(new Object[] {"red"}, new Object[] {null});
        assertThat(result.levels().get(2).rows()).extracting(ReportRows.Row::values)
                .containsExactly(new Object[] {new BigDecimal("3")}, new Object[] {new BigDecimal("4")});
        assertThat(result.levels().get(3).rows()).singleElement().satisfies(row -> {
            assertThat(row.numbers()).isEmpty();
            assertThat(row.values()).containsExactly(7L);
        });
        assertThat(result.groupValues()).containsOnlyKeys("a");
        assertThat(result.groupValues().get("a")).containsExactly("x", null);
    }

    /** The first one read: the totals run before the rows. */
    @Test
    void theFirstSpellingOfAGroupIsUsed() {
        ReportRows result = run().with(ROWS_OF_A, row("EAST", 1L, "s", 1L), row("east", 2L, "t", 1L))
                .with(BY_A, row("East", 3L, 1L)).match();

        assertThat(result.groupValues().get("a")).containsExactly("East");
    }

    /** Totals have a row without data, the other levels do not. That is no mismatch. */
    @Test
    void noDataIsNoMismatch() {
        ReportRows result = run().with(ROWS_OF_A).with(BY_A).with(BY_AB).with(C_OF_A)
                .with(TOTAL, row((Object) null)).match();

        assertThat(result.levels()).extracting(l -> l.rows().size()).containsExactly(0, 0, 0, 0, 1);
        assertThat(result.groupValues().get("a")).isEmpty();
        assertThat(result.groupValues().get("b")).isEmpty();
    }

    @Test
    void groupsMayBeNamedInAnotherOrder() {
        Run run = run().with(BY_AB, row("x", "p", 1L, 1L, 1L), row("x", "q", 2L, 1L, 2L), row("y", "q", 4L, 2L, 2L));

        assertThat(run.with(aggregates("b", "a"), row("p", "x", 1L, 1L, 1L), row("q", "x", 2L, 2L, 1L),
                row("q", "y", 4L, 2L, 2L)).match().groupValues().get("b")).containsExactly("p", "q");
    }

    /** {@code groupKeys} tells which number is of which group: here "b" is the second one, then the first. */
    @Test
    void aLevelKeepsTheOrderOfItsOwnGroups() {
        ReportRows result = run().with(BY_AB, row("x", "p", 1L, 1L, 1L), row("x", "q", 2L, 1L, 2L))
                .with(aggregates("b"), row("p", 1L, 1L), row("q", 2L, 2L)).match();

        assertThat(result.levels()).extracting(ReportRows.LevelRows::groupKeys)
                .containsExactly(List.of("a", "b"), List.of("b"));
        assertThat(result.levels().get(0).rows().get(1).numbers()).containsExactly(1, 2);
        assertThat(result.levels().get(1).rows().get(1).numbers()).containsExactly(2);
    }

    // ---- levels that do not fit ------------------------------------------------------------------------------------------

    @Test
    void aGroupThatIsOnlyOnOneLevelIsAMismatch() {
        assertMismatch(run().with(BY_A, row("x", 1L, 1L)).with(ROWS_OF_A, row("x", 1L, "s", 1L), row("y", 1L, "s", 2L)));
        assertMismatch(run().with(BY_A, row("x", 1L, 1L), row("y", 1L, 2L)).with(ROWS_OF_A, row("x", 1L, "s", 1L)));
        assertMismatch(run().with(BY_A, row("x", 1L, 1L), row("y", 1L, 2L)).with(C_OF_A, row("x", "c", 1L)));
        assertMismatch(run().with(BY_A).with(ROWS_OF_A, row("x", 1L, "s", 1L)));
        assertMismatch(run().with(BY_A, row("x", 1L, 1L)).with(BY_AB));
    }

    /** Every a and every b is on both levels, but not with each other. */
    @Test
    void groupsAreComparedAsCombinations() {
        ReportQuery.UniqueValue unique = new ReportQuery.UniqueValue(List.of("a", "b"), "v", C);

        assertMismatch(run().with(BY_AB, row("x", "p", 1L, 1L, 1L), row("y", "q", 1L, 2L, 2L))
                .with(unique, row("x", "q", "c", 1L, 2L), row("y", "p", "c", 2L, 1L)));
    }

    /** Neither level has all groups of the other: two blocks inside the same outer group. */
    @Test
    void levelsThatOnlyShareAnOuterGroupMustHaveTheSameOnes() {
        ReportQuery.Aggregates byAc = aggregates("a", "c");
        Run fits = run().with(BY_AB, row("x", "p", 1L, 1L, 1L), row("y", "p", 1L, 2L, 1L))
                .with(byAc, row("x", "q", 1L, 1L, 1L), row("y", "q", 1L, 2L, 1L));

        assertThat(fits.match().groupValues().get("a")).containsExactly("x", "y");
        assertMismatch(run().with(BY_AB, row("x", "p", 1L, 1L, 1L), row("y", "p", 1L, 2L, 1L))
                .with(byAc, row("w", "q", 1L, 1L, 1L), row("x", "q", 1L, 2L, 1L), row("y", "q", 1L, 3L, 1L)));
    }

    @Test
    void aCombinationThatComesTwiceIsAMismatchExceptAmongRows() {
        assertMismatch(run().with(BY_A, row("x", 1L, 1L), row("x", 2L, 1L)));
        assertThat(run().with(ROWS_OF_A, row("x", 1L, "s", 1L), row("x", 1L, "s", 1L)).match().levels().getFirst().rows())
                .hasSize(2);
    }

    @Test
    void numbersWithAGapAreAMismatch() {
        assertMismatch(run().with(BY_A, row("x", 1L, 1L), row("y", 1L, 3L)));
        assertMismatch(run().with(BY_A, row("x", 1L, 0L)));
    }

    // ---- one level -------------------------------------------------------------------------------------------------------

    private static void assertNotUnique(Run run) {
        assertFails(ErrorCode.REPORT_DATA_INVALID, "报表需要所有者处理", new ValueNotUniqueDetails("cell-c"), run::match);
    }

    @Test
    void aSecondValueIsNotUniqueAndNullIsAValue() {
        assertNotUnique(run().with(C_OF_A, row("x", "red", 1L), row("x", "blue", 1L)));
        assertNotUnique(run().with(C_OF_A, row("x", "red", 1L), row("x", null, 1L)));
        ReportQuery.UniqueValue everywhere = new ReportQuery.UniqueValue(List.of(), "cell-c", C);
        assertNotUnique(run().with(everywhere, row("red"), row((Object) null)));
        assertThat(run().with(everywhere, row((Object) null)).match().levels().getFirst().rows()).hasSize(1);
        assertThat(run().with(everywhere).match().levels().getFirst().rows()).isEmpty();
    }

    /** One row more than the limit is read to tell; there is no truncated report. */
    @Test
    void moreRowsThanTheLimitAreTooMany() {
        assertThat(new Run(2, false).with(BY_A, row("x", 1L, 1L), row("y", 1L, 2L)).match().levels().getFirst().rows())
                .hasSize(2);
        assertFails(ErrorCode.REPORT_TOO_LARGE, "数据太多，请缩小参数范围", new QueryRowsLimitDetails(2), new Run(2, false)
                .with(BY_A, row("x", 1L, 1L), row("y", 1L, 2L), row("z", 1L, 3L))::match);
        assertFails(ErrorCode.REPORT_TOO_LARGE, "数据太多，请缩小参数范围", new QueryRowsLimitDetails(2), new Run(2, false)
                .with(C_OF_A, row("x", "c", 1L), row("y", "c", 2L), row("z", "c", 3L))::match);
    }

    /** A field that is not unique often has many values: that is the more useful thing to say. The extra row counts. */
    @Test
    void notUniqueComesBeforeTooMany() {
        assertNotUnique(new Run(1, false).with(C_OF_A, row("x", "red", 1L), row("x", "blue", 1L)));
        assertNotUnique(new Run(2, false).with(C_OF_A, row("w", "c", 1L), row("x", "red", 2L), row("x", "blue", 2L)));
    }

    /** Which combinations the report shows is not known here, so none may fail. The row stays: it may be one without a match. */
    @Test
    void aCombinationToBeMarkedIsKeptWithoutItsValues() {
        ReportQuery.UniqueValue marked = new ReportQuery.UniqueValue(List.of("a", "b"), "cell-c", C, true);
        ReportRows result = run().with(BY_AB, row("x", "p", 1L, 1L, 1L), row("x", "q", 2L, 1L, 2L), row("y", "p", 4L, 2L, 1L))
                .with(marked, row("x", "p", "red", 1L, 1L), row("x", "q", "blue", 1L, 2L), row("x", "q", "red", 1L, 2L),
                        row("x", "q", null, 1L, 2L), row("y", "p", null, 2L, 1L)).match();

        List<ReportRows.Row> rows = result.levels().get(1).rows();
        assertThat(rows).extracting(ReportRows.Row::notUnique).containsExactly(false, true, false);
        assertThat(rows).extracting(ReportRows.Row::numbers)
                .containsExactly(new int[] {1, 1}, new int[] {1, 2}, new int[] {2, 1});
        assertThat(rows).extracting(ReportRows.Row::values)
                .containsExactly(new Object[] {"red"}, new Object[0], new Object[] {null});
    }

    /** What was not read might be about a combination that is shown. */
    @Test
    void tooManyRowsAreTooManyWhetherMarkedOrNot() {
        ReportQuery.UniqueValue marked = new ReportQuery.UniqueValue(List.of("a"), "cell-c", C, true);
        for (List<Object> second : List.of(row("x", "blue", 1L), row("y", "blue", 2L))) {
            assertFails(ErrorCode.REPORT_TOO_LARGE, "数据太多，请缩小参数范围", new QueryRowsLimitDetails(1),
                    new Run(1, false).with(marked, row("x", "red", 1L), second)::match);
        }
    }

    /** The counts come after the numbers; the database has the same in every row. */
    @Test
    void longTextsComeBeforeEverythingElse() {
        assertThat(new Run(1, true).with(C_OF_A, row("x", "red", 1L, 0L)).match().groupValues().get("a"))
                .containsExactly("x");
        assertFails(ErrorCode.QUERY_FAILED, LONG_TEXT, null,
                new Run(1, true).with(C_OF_A, row("x", "red", 1L, 1L), row("x", "blue", 1L, 1L))::match);
    }

    /** For databases without counts, and should they have missed it. In code points: an emoji is one. */
    @Test
    void differentTextsWithOneNumberAreRefusedIfOneOfThemIsLong() {
        String emoji = "\uD83D\uDE00";
        assertFails(ErrorCode.QUERY_FAILED, LONG_TEXT, null, run().with(BY_A, row("a".repeat(257), 1L, 1L))
                .with(ROWS_OF_A, row("a".repeat(256) + "b", 1L, "s", 1L))::match);
        assertThat(run().with(BY_A, row(emoji.repeat(255) + "a", 1L, 1L))
                .with(ROWS_OF_A, row(emoji.repeat(255) + "A", 1L, "s", 1L)).match().groupValues())
                .hasEntrySatisfying("a", v -> assertThat(v).hasSize(1));
        // The same long text everywhere is fine.
        assertThat(run().with(BY_A, row("a".repeat(300), 1L, 1L)).with(ROWS_OF_A, row("a".repeat(300), 1L, "s", 1L))
                .match().groupValues()).isInstanceOf(Map.class);
    }
}
