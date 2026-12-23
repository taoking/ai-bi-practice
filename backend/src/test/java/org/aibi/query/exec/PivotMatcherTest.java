package org.aibi.query.exec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.type.DataType;
import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.Condition;
import org.aibi.query.ir.PivotLevel;
import org.aibi.query.ir.PivotLevels;
import org.aibi.query.ir.Projection;
import org.aibi.query.ir.QueryIr;
import org.aibi.query.ir.SortKey;
import org.aibi.query.ir.Source;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.PivotTotals;
import org.aibi.query.spec.ChartSpec;
import org.aibi.query.spec.ChartType;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

/**
 * How the levels of a pivot table are put together (架构 §2.6.5), on levels computed here the way a database does:
 * grouped, ranked before the limit, sorted, cut. The databases themselves are in {@code PivotQueryIT}.
 */
class PivotMatcherTest {

    static final String MISMATCH = "查询期间数据发生了变化，小计对不上，请重试";

    /** One source row: the values of all dimensions (rows, then columns) and an amount. */
    record Fact(List<Object> keys, long amount) {
    }

    static Fact fact(long amount, Object... keys) {
        return new Fact(Arrays.asList(keys), amount);
    }

    /** Two row dimensions and one column dimension. In group C the second city has a column (q1) the first one lacks. */
    static final List<Fact> SALES = List.of(
            fact(1, "A", "a1", "q1"), fact(2, "A", "a1", "q2"), fact(4, "A", "a2", "q3"),
            fact(8, "B", "b1", "q1"), fact(16, "B", null, "q3"),
            fact(32, "C", "c1", "q2"), fact(64, "C", "c1", "q3"), fact(128, "C", "c1", "q4"),
            fact(256, "C", "c2", "q1"), fact(512, null, "d1", null));

    // ---- a database in Java ------------------------------------------------------------------------------------

    static List<PivotLevel> levels(int rows, int columns, int limit) {
        return levels(rows, columns, limit, 1, false);
    }

    static List<PivotLevel> levels(int rows, int columns, int limit, int measures, boolean countLongTexts) {
        List<Projection.Dimension> dimensions = IntStream.range(0, rows + columns)
                .mapToObj(i -> Projection.Dimension.of(ColumnRef.of("d" + i, DataType.STRING))).toList();
        List<ChartSpec.Dimension> spec = Collections.nCopies(rows + columns, new ChartSpec.Dimension(1, null));
        ChartSpec.Pivot pivot = new ChartSpec.Pivot(1, ChartType.PIVOT, 1, spec.subList(0, rows),
                Collections.nCopies(measures, new ChartSpec.Measure(1, Aggregation.SUM)), spec.subList(rows, rows + columns), List.of(),
                List.of(), null, null);
        return PivotLevels.of(pivot, new QueryIr(1, new Source.Table("sample", "t"),
                new Projection.Aggregated(dimensions, Collections.nCopies(measures, new Projection.Measure(
                        ColumnRef.of("amount", DataType.INTEGER), Aggregation.SUM))),
                Condition.none(), IntStream.range(0, rows + columns).mapToObj(SortKey::asc).toList(), limit), countLongTexts);
    }

    /** All groups of a level, sorted: dimension values, sum, ranks. */
    static List<List<Object>> groups(PivotLevel level, int rows, List<Fact> facts) {
        int dimensions = facts.isEmpty() ? 0 : facts.getFirst().keys().size();
        List<Integer> shared = IntStream.range(0, dimensions)
                .filter(i -> i < rows ? i < level.rowDimensionCount() : level.bySeries()).boxed().toList();
        Map<List<Object>, Long> sums = new LinkedHashMap<>();
        facts.forEach(f -> sums.merge(shared.stream().map(f.keys()::get).collect(ArrayList::new, List::add, List::addAll),
                f.amount(), Long::sum));
        if (sums.isEmpty() && level.rowDimensionCount() == 0 && !level.bySeries()) {
            return List.of(Collections.singletonList(null));
        }
        List<List<Object>> result = new ArrayList<>();
        sums.forEach((keys, sum) -> {
            List<Object> row = new ArrayList<>(keys);
            row.add(sum);
            for (int i = 0; i < shared.size(); i++) {
                int dimension = shared.get(i);
                List<String> values = facts.stream().map(f -> (String) f.keys().get(dimension)).distinct()
                        .sorted(Comparator.nullsLast(Comparator.naturalOrder())).toList();
                row.add((long) values.indexOf(keys.get(i)) + 1);
            }
            result.add(row);
        });
        result.sort((a, b) -> {
            for (int i = shared.size() + 1; i < a.size(); i++) {
                int comparison = Long.compare((Long) a.get(i), (Long) b.get(i));
                if (comparison != 0) {
                    return comparison;
                }
            }
            return 0;
        });
        return result;
    }

    static LevelRows limited(PivotLevel level, List<List<Object>> groups) {
        int limit = level.ir().limit();
        boolean truncated = groups.size() > limit;
        return new LevelRows(truncated ? groups.subList(0, limit) : groups, truncated ? groups.get(limit) : null);
    }

    static List<LevelRows> query(List<PivotLevel> levels, int rows, List<Fact> facts) {
        return new ArrayList<>(levels.stream().map(level -> limited(level, groups(level, rows, facts))).toList());
    }

    static PivotRows pivot(int rows, int columns, int limit, List<Fact> facts) {
        List<PivotLevel> levels = levels(rows, columns, limit);
        return PivotMatcher.match(levels, query(levels, rows, facts));
    }

    static PivotTotals totals(PivotRows result, int rowDimensionCount, boolean bySeries) {
        return result.totals().stream()
                .filter(t -> t.rowDimensionCount() == rowDimensionCount && t.bySeries() == bySeries).findFirst().orElseThrow();
    }

    static List<Object> row(Object... values) {
        return Arrays.asList(values);
    }

    // ---- everything fits ---------------------------------------------------------------------------------------

    @Test
    void levelsComeInExecutionOrderWithoutTheirRanks() {
        PivotRows result = pivot(2, 1, 100, SALES);

        assertThat(result.truncated()).isFalse();
        assertThat(result.rows()).hasSize(10).startsWith(row("A", "a1", "q1", 1L), row("A", "a1", "q2", 2L))
                .endsWith(row(null, "d1", null, 512L));
        assertThat(result.totals()).extracting(t -> t.rowDimensionCount() + "/" + t.bySeries())
                .containsExactly("0/true", "2/false", "1/true", "1/false", "0/false");
        assertThat(result.totals()).noneMatch(PivotTotals::truncated);
        assertThat(totals(result, 0, true).rows()).containsExactly(row("q1", 265L), row("q2", 34L), row("q3", 84L),
                row("q4", 128L), row(null, 512L));
        assertThat(totals(result, 1, false).rows())
                .containsExactly(row("A", 7L), row("B", 24L), row("C", 480L), row(null, 512L));
        assertThat(totals(result, 0, false).rows()).containsExactly(row(1023L));
    }

    @Test
    void noDataMeansNoTotalsEither() {
        PivotRows result = pivot(2, 1, 100, List.of());

        assertThat(result.rows()).isEmpty();
        assertThat(result.truncated()).isFalse();
        // The database did return a grand total.
        assertThat(result.totals()).isEmpty();
    }

    // ---- limits --------------------------------------------------------------------------------------------------

    /** Whatever the limit: whole row groups only, and every total shown is right, complete and accounted for. */
    @Test
    void everyLimitGivesWholeRowGroupsAndTheTotalsOfThoseShown() {
        PivotRows all = pivot(2, 1, 100, SALES);
        Set<String> seen = new HashSet<>();
        for (int limit = 1; limit <= SALES.size(); limit++) {
            PivotRows result = pivot(2, 1, limit, SALES);
            String what = "limit " + limit;

            int shown = result.rows().size();
            assertThat(result.truncated()).as(what).isEqualTo(limit < all.rows().size());
            assertThat(result.rows()).as(what).isEqualTo(all.rows().subList(0, shown));
            if (shown < limit) {
                seen.add("cut group left out");
                assertThat(all.rows().get(shown).subList(0, 2)).as(what).isEqualTo(all.rows().get(limit).subList(0, 2));
            }
            assertThat(shown == 0 || shown == all.rows().size()
                    || !all.rows().get(shown - 1).subList(0, 2).equals(all.rows().get(shown).subList(0, 2))).as(what).isTrue();
            if (shown == 0) {
                seen.add("nothing left");
                assertThat(result.totals()).as(what).isEmpty();
                continue;
            }
            assertThat(totals(result, 0, true)).as(what).isEqualTo(totals(all, 0, true));
            assertThat(totals(result, 0, false)).as(what).isEqualTo(totals(all, 0, false));
            for (PivotTotals level : result.totals()) {
                int k = level.rowDimensionCount();
                if (k == 0) {
                    continue;
                }
                Set<List<Object>> groups = new HashSet<>(result.rows().stream().map(r -> r.subList(0, k)).toList());
                List<List<Object>> expected = totals(all, k, level.bySeries()).rows().stream()
                        .filter(r -> groups.contains(r.subList(0, k))).toList();
                assertThat(level.rows()).as(what).isEqualTo(expected.subList(0, level.rows().size()));
                List<List<Object>> missing = expected.subList(level.rows().size(), expected.size());
                if (!missing.isEmpty()) {
                    seen.add("subtotal not returned");
                    assertThat(level.truncated()).as(what).isTrue();
                    assertThat(missing).as(what)
                            .allMatch(r -> r.subList(0, k).equals(result.rows().getLast().subList(0, k)));
                }
            }
        }
        assertThat(seen).containsExactlyInAnyOrder("cut group left out", "nothing left", "subtotal not returned");
    }

    /** Group C is shown up to its first city; q1 only has a cell in the second one, but C's subtotal of q1 is known. */
    @Test
    void aSubtotalOfAShownGroupStaysEvenIfItsOnlyCellsWereCut() {
        PivotRows result = pivot(2, 1, 8, SALES);

        assertThat(result.rows()).hasSize(8).endsWith(row("C", "c1", "q4", 128L));
        assertThat(totals(result, 1, true).rows()).contains(row("C", "q1", 256L));
        assertThat(totals(result, 1, false).rows()).containsExactly(row("A", 7L), row("B", 24L), row("C", 480L));
        // Of the group that is not shown nothing is left but its column.
        assertThat(totals(result, 0, true).rows()).contains(row(null, 512L));
        assertThat(totals(result, 2, false).rows()).doesNotContain(row("C", "c2", 256L));
    }

    @Test
    void withoutColumnDimensionsEveryRowIsAWholeGroup() {
        List<Fact> facts = List.of(fact(1, "A", "a1"), fact(2, "A", "a2"), fact(4, "B", "b1"));

        PivotRows result = pivot(2, 0, 1, facts);

        assertThat(result.truncated()).isTrue();
        assertThat(result.rows()).containsExactly(row("A", "a1", 1L));
        assertThat(result.totals()).containsExactly(new PivotTotals(1, false, true, List.of(row("A", 3L))),
                new PivotTotals(0, false, false, List.of(row(7L))));
    }

    // ---- levels that do not fit -------------------------------------------------------------------------------------

    static int position(List<PivotLevel> levels, int rowDimensionCount, boolean bySeries) {
        return IntStream.range(0, levels.size()).filter(i -> levels.get(i).rowDimensionCount() == rowDimensionCount
                && levels.get(i).bySeries() == bySeries).findFirst().orElseThrow();
    }

    /** What matching says once the groups of one level (before its limit) are changed. */
    static void assertMismatch(int limit, int rowDimensionCount, boolean bySeries, UnaryOperator<List<List<Object>>> change) {
        List<PivotLevel> levels = levels(2, 1, limit);
        List<LevelRows> results = query(levels, 2, SALES);
        PivotMatcher.match(levels, results);
        int position = position(levels, rowDimensionCount, bySeries);
        PivotLevel level = levels.get(position);
        results.set(position, limited(level, change.apply(new ArrayList<>(groups(level, 2, SALES)))));

        assertFails(levels, results, MISMATCH);
    }

    static void assertFails(List<PivotLevel> levels, List<LevelRows> results, String message) {
        assertFails(() -> PivotMatcher.match(levels, results), message);
    }

    static void assertFails(ThrowingCallable call, String message) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.code()).isEqualTo(ErrorCode.QUERY_FAILED);
            assertThat(e.getMessage()).isEqualTo(message);
            assertThat(e.details()).isNull();
        });
    }

    static UnaryOperator<List<List<Object>>> without(int row) {
        return groups -> {
            groups.remove(row);
            return groups;
        };
    }

    static UnaryOperator<List<List<Object>>> with(int position, List<Object> row) {
        return groups -> {
            groups.add(position, row);
            return groups;
        };
    }

    @Test
    void aCellWithoutItsTotalIsAMismatch() {
        assertMismatch(100, 1, false, without(1));
        assertMismatch(100, 1, false, without(3));
        assertMismatch(100, 1, true, without(0));
        assertMismatch(100, 2, false, without(2));
        assertMismatch(100, 0, true, without(0));
        assertMismatch(100, 0, false, without(0));
        // Cells are cut, this level is not.
        assertMismatch(5, 1, false, without(0));
        assertMismatch(9, 0, true, without(0));
        // This level is cut too, but not in this group.
        assertMismatch(8, 1, true, without(3));
        assertMismatch(8, 1, true, without(0));
    }

    @Test
    void aTotalWithoutACellIsAMismatchUnlessCellsWereCut() {
        assertMismatch(100, 1, false, with(4, row("X", 1L, 9L)));
        assertMismatch(100, 1, true, with(0, row("A", "q4", 1L, 1L, 4L)));
        assertMismatch(100, 0, true, with(5, row("q9", 1L, 9L)));
        // Some cells were cut, but group A is shown to its end and has no such column.
        assertMismatch(8, 1, true, with(0, row("A", "q4", 1L, 1L, 4L)));
    }

    @Test
    void twoRowsWithTheSameRanksAreAMismatch() {
        assertMismatch(100, 2, true, with(1, row("A", "a1", "q1", 5L, 1L, 1L, 1L)));
        assertMismatch(100, 1, false, with(1, row("A", 5L, 1L)));
        assertMismatch(100, 0, true, with(1, row("q1", 5L, 1L)));
        assertMismatch(100, 0, false, with(1, row(5L)));
    }

    // ---- one value per rank -----------------------------------------------------------------------------------------

    /** Changes the text at {@code column} of the first row that has {@code rank} there. */
    static void respell(List<PivotLevel> levels, List<LevelRows> results, int position, int column, Object rank, Object text) {
        LevelRows level = results.get(position);
        int ranks = levels.get(position).projection().valueCount();
        List<List<Object>> rows = new ArrayList<>(level.rows());
        for (int i = 0; i < rows.size(); i++) {
            if (Objects.equals(rows.get(i).get(ranks + column), rank)) {
                List<Object> row = new ArrayList<>(rows.get(i));
                row.set(column, text);
                rows.set(i, row);
                results.set(position, new LevelRows(rows, level.extraRow()));
                return;
            }
        }
        throw new AssertionError("no row with rank " + rank);
    }

    @Test
    void everyLevelUsesTheSpellingOfTheFirstCellAndElseOfTheColumnTotals() {
        List<PivotLevel> levels = levels(2, 1, 8);
        List<LevelRows> results = query(levels, 2, SALES);
        int cells = position(levels, 2, true);
        respell(levels, results, cells, 0, 1L, "Aa");
        respell(levels, results, cells, 2, 2L, "Q2");
        // The cell of the last column was cut.
        respell(levels, results, position(levels, 0, true), 0, 5L, "null column");
        respell(levels, results, position(levels, 1, true), 1, 1L, "Q1");

        PivotRows result = PivotMatcher.match(levels, results);

        assertThat(result.rows()).startsWith(row("Aa", "a1", "q1", 1L), row("Aa", "a1", "Q2", 2L), row("Aa", "a2", "q3", 4L));
        assertThat(totals(result, 0, true).rows()).containsExactly(row("q1", 265L), row("Q2", 34L), row("q3", 84L),
                row("q4", 128L), row("null column", 512L));
        assertThat(totals(result, 1, true).rows()).startsWith(row("Aa", "q1", 1L), row("Aa", "Q2", 2L));
        assertThat(totals(result, 1, false).rows()).startsWith(row("Aa", 7L));
        assertThat(totals(result, 2, false).rows()).startsWith(row("Aa", "a1", 3L), row("Aa", "a2", 4L));
    }

    static final String LONG_TEXT = "维度里有超过 256 个字符的长文本，数据库无法可靠地区分和排序，不能画成透视表。请换用较短的字段做维度，或把这类值筛选掉";

    /** Long texts of different regions that share a rank: no level has the same ranks twice. */
    static List<LevelRows> sharedRank(List<PivotLevel> levels, String east, String west) {
        List<Fact> facts = List.of(fact(1, "east", "note", "web"), fact(2, "west", "note", "web"));
        List<LevelRows> results = query(levels, 2, facts);
        for (boolean bySeries : List.of(true, false)) {
            List<List<Object>> changed = new ArrayList<>();
            for (List<Object> row : results.get(position(levels, 2, bySeries)).rows()) {
                List<Object> copy = new ArrayList<>(row);
                copy.set(1, row.getFirst().equals("east") ? east : west);
                changed.add(copy);
            }
            results.set(position(levels, 2, bySeries), new LevelRows(changed, null));
        }
        return results;
    }

    @Test
    void differentLongTextsWithOneRankFailInsteadOfShowingOneOfThem() {
        List<PivotLevel> levels = levels(2, 1, 100);
        String prefix = "a".repeat(1100);

        assertFails(levels, sharedRank(levels, prefix + "X", prefix + "Y"), LONG_TEXT);
        // 257 characters are enough, on either side.
        assertFails(levels, sharedRank(levels, "a".repeat(257), "short"), LONG_TEXT);
        assertFails(levels, sharedRank(levels, "short", "a".repeat(257)), LONG_TEXT);
        assertFails(levels, sharedRank(levels, "\uD83D\uDE00".repeat(256) + "X", "\uD83D\uDE00".repeat(256) + "Y"), LONG_TEXT);
        // The same long text is no problem.
        PivotMatcher.match(levels, sharedRank(levels, prefix, prefix));
    }

    /** Up to 256 characters it is another spelling: counted in code points, not in {@code char}s. */
    @Test
    void differentTextsUpTo256CharactersAreSpellings() {
        List<PivotLevel> levels = levels(2, 1, 100);
        String emoji = "\uD83D\uDE00".repeat(255);

        PivotRows result = PivotMatcher.match(levels, sharedRank(levels, emoji + "x", emoji + "X"));

        assertThat(result.rows()).extracting(r -> r.get(1)).containsOnly(emoji + "x");
    }

    /** The other text is only in the row that tells that there is more. */
    @Test
    void theRowAfterTheLimitIsLookedAtToo() {
        List<PivotLevel> levels = levels(2, 0, 1);
        String prefix = "a".repeat(1100);
        List<LevelRows> results = query(levels, 2, List.of(fact(1, "east", "note"), fact(2, "west", "note")));
        int cells = position(levels, 2, false);
        results.set(cells, new LevelRows(List.of(row("east", prefix + "X", 1L, 1L, 1L)),
                row("west", prefix + "Y", 2L, 2L, 1L)));

        assertFails(levels, results, LONG_TEXT);
    }

    /** What the database counted decides, whether the long text was read or not. */
    @Test
    void aStatementWithLongTextsIsRefused() {
        PivotLevel cells = levels(1, 1, 1, 1, true).get(1);
        List<Object> fits = row("a", "b", 1L, 1L, 1L, 0L, 0L);

        PivotMatcher.checkNoLongTexts(cells, new LevelRows(List.of(fits), fits));
        PivotMatcher.checkNoLongTexts(cells, new LevelRows(List.of(), null));
        for (List<Object> tooLong : List.of(row("a", "b", 1L, 1L, 1L, 1L, 0L), row(null, "b", 1L, 1L, 1L, 0L, 7L))) {
            assertFails(() -> PivotMatcher.checkNoLongTexts(cells, new LevelRows(List.of(tooLong), null)), LONG_TEXT);
            assertFails(() -> PivotMatcher.checkNoLongTexts(cells, new LevelRows(List.of(), tooLong)), LONG_TEXT);
        }
        // A database that sorts whole texts counts none: whatever the ranks and measures are, they are no counts.
        PivotMatcher.checkNoLongTexts(levels(1, 1, 1).get(1), new LevelRows(List.of(row("a", "b", 9L, 9L, 9L)), null));
    }

    @Test
    void countsOfLongTextsAreNeitherMatchedNorReturned() {
        List<PivotLevel> plain = levels(2, 1, 4);
        List<PivotLevel> counting = levels(2, 1, 4, 1, true);
        List<LevelRows> results = query(plain, 2, SALES);
        List<LevelRows> withCounts = IntStream.range(0, plain.size()).mapToObj(i -> {
            UnaryOperator<List<Object>> count = r -> {
                List<Object> copy = new ArrayList<>(r);
                // Not the same on every level: only the ranks are matched.
                copy.addAll(Collections.nCopies(counting.get(i).projection().textDimensions().size(), (long) i));
                return copy;
            };
            LevelRows result = results.get(i);
            return new LevelRows(result.rows().stream().map(count).toList(),
                    result.truncated() ? count.apply(result.extraRow()) : null);
        }).toList();

        assertThat(withCounts.get(1).rows().getFirst()).hasSize(10);
        assertThat(PivotMatcher.match(counting, withCounts)).isEqualTo(PivotMatcher.match(plain, results));
    }

    // ---- one rank per value -----------------------------------------------------------------------------------------

    static final String SAME_VALUE = "维度里有多个分组显示为同一个值，不能画成透视表。请换一个字段做维度；日期时间字段可以加上时间粒度";

    /** The results with the values of one dimension (position in the finest level) replaced by rank, on every level. */
    static List<LevelRows> revalued(List<PivotLevel> levels, List<LevelRows> results, int rows, int dimension,
            Map<Long, Object> values) {
        List<LevelRows> changed = new ArrayList<>();
        for (int i = 0; i < levels.size(); i++) {
            PivotLevel level = levels.get(i);
            int column = dimension < rows ? dimension : level.rowDimensionCount() + dimension - rows;
            boolean has = dimension < rows ? dimension < level.rowDimensionCount() : level.bySeries();
            UnaryOperator<List<Object>> change = row -> {
                Object rank = row.get(level.projection().valueCount() + column);
                List<Object> copy = new ArrayList<>(row);
                if (values.containsKey(rank)) {
                    copy.set(column, values.get(rank));
                }
                return copy;
            };
            LevelRows result = results.get(i);
            changed.add(!has ? result : new LevelRows(result.rows().stream().map(change).toList(),
                    result.truncated() ? change.apply(result.extraRow()) : null));
        }
        return changed;
    }

    static Map<Long, Object> ranked(Object first, Object second) {
        Map<Long, Object> values = new HashMap<>();
        values.put(1L, first);
        values.put(2L, second);
        return values;
    }

    @Test
    void groupsTheClientCannotTellApartAreRefused() {
        List<PivotLevel> levels = levels(2, 1, 100);
        List<LevelRows> results = query(levels, 2, SALES);
        LocalDateTime time = LocalDateTime.of(2026, 1, 1, 10, 0);
        BigDecimal tenth = new BigDecimal("0.1");
        List<Map<Long, Object>> same = List.of(ranked(null, null), ranked(time, time), ranked("x", "x"),
                ranked(9007199254740992L, 9007199254740993L),
                ranked(new BigInteger("18446744073709551614"), new BigInteger("18446744073709551615")),
                ranked(tenth, tenth.add(new BigDecimal("1e-30"))));
        List<Map<Long, Object>> different = List.of(ranked("", "null"), ranked(time, time.plusSeconds(1)), ranked("x", "X"),
                ranked(9007199254740991L, 9007199254740992L), ranked(tenth, new BigDecimal("0.2")), ranked("1", 1L));

        for (int dimension : List.of(0, 1, 2)) {
            same.forEach(v -> assertFails(levels, revalued(levels, results, 2, dimension, v), SAME_VALUE));
            different.forEach(v -> PivotMatcher.match(levels, revalued(levels, results, 2, dimension, v)));
        }
    }

    /** Groups that are not returned do no harm, but every column is, whether it has a cell or not. */
    @Test
    void onlyWhatIsReturnedHasToDiffer() {
        List<PivotLevel> levels = levels(2, 1, 3);
        List<LevelRows> results = query(levels, 2, SALES);
        Map<Long, Object> lastOnes = new HashMap<>();
        lastOnes.put(4L, "same");
        lastOnes.put(5L, "same");

        // Row group A alone is shown; B and C, ranks 2 and 3, are not.
        Map<Long, Object> cutRegions = Map.of(2L, "same", 3L, "same");
        assertThat(PivotMatcher.match(levels, revalued(levels, results, 2, 0, cutRegions)).rows())
                .hasSize(3);
        // Columns 4 and 5 only have a total.
        assertFails(levels, revalued(levels, results, 2, 2, lastOnes), SAME_VALUE);
    }

    /** What is wrong with the values explains a mismatch better than "try again". */
    @Test
    void theValuesAreCheckedBeforeTheLevelsAreMatched() {
        List<PivotLevel> levels = levels(2, 1, 100);
        List<LevelRows> results = query(levels, 2, SALES);
        LevelRows regions = results.get(position(levels, 1, false));
        results.set(position(levels, 1, false), new LevelRows(regions.rows().subList(1, regions.rows().size()), null));
        assertFails(levels, results, MISMATCH);

        assertFails(levels, revalued(levels, results, 2, 1, ranked("x", "x")), SAME_VALUE);
        // Two long texts with one rank come first of all.
        List<LevelRows> longTexts = revalued(levels, results, 2, 1, ranked("a".repeat(300), "a".repeat(300)));
        int cities = position(levels, 2, false);
        longTexts.set(cities, revalued(levels, results, 2, 1, ranked("b".repeat(300), "b".repeat(300))).get(cities));
        assertFails(levels, longTexts, LONG_TEXT);
    }
}
