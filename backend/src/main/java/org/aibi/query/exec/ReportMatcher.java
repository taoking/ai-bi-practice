package org.aibi.query.exec;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.aibi.query.ir.Projection;
import org.aibi.query.ir.ReportLevel;
import org.aibi.query.request.ReportQuery;
import org.aibi.query.result.ReportRows;

/**
 * Checks the levels of a report as they are read and puts them together (架构 §2.6.7 steps 6 to 8). Rows of two levels
 * belong together when the numbers of the groups they share are equal ({@link Projection.Numbered}); the values do not
 * tell, as each statement may return another spelling of the same group.
 *
 * <p>Nothing is cut off: a level with more rows than its limit fails the request, and so do levels that do not fit
 * together.
 */
final class ReportMatcher {

    private final String sourceKey;
    /** In execution order. */
    private final List<ReportLevel> levels = new ArrayList<>();
    private final List<LevelRows> results = new ArrayList<>();
    /** Per group key: number to value, the first one read. */
    private final Map<String, Map<Object, Object>> values = new LinkedHashMap<>();

    /** @param sourceKey for the details of errors; {@code null} when there is only one source, which is not named */
    ReportMatcher(String sourceKey) {
        this.sourceKey = sourceKey;
    }

    /**
     * Takes what the next level returned, unless it cannot be shown.
     *
     * @throws org.aibi.common.error.ApiException in this order: 502 {@code QUERY_FAILED} for long texts among its groups,
     *                                            422 {@code REPORT_DATA_INVALID} for a unique value that is not, 422
     *                                            {@code REPORT_TOO_LARGE} for more rows than the limit. A unique value that is
     *                                            to be marked never fails for not being unique
     */
    void add(ReportLevel level, LevelRows result) {
        // First: with unreliable numbers it cannot be told which values belong to one group.
        checkNoLongTexts(level, result);
        if (level.level() instanceof ReportQuery.UniqueValue unique && !unique.markNotUnique()) {
            // Before the limit: a field that is not unique often has many values, and fewer rows would not help.
            checkUnique(level, result, unique.key());
        }
        if (result.truncated()) {
            throw ExecutionErrors.reportTooLarge(level.ir().limit(), sourceKey);
        }
        levels.add(level);
        results.add(result);
    }

    // ---- one level -------------------------------------------------------------------------------------------

    private void checkNoLongTexts(ReportLevel level, LevelRows result) {
        List<List<Object>> rows = allRows(result);
        if (rows.isEmpty()) {
            return;
        }
        // The database has counted them among all groups, so every row has the same counts.
        List<Object> first = rows.getFirst();
        for (Object count : first.subList(level.projection().firstLongTextOutput(), first.size())) {
            if (((Number) count).longValue() > 0) {
                throw ExecutionErrors.reportLongText();
            }
        }
        List<String> keys = level.level().groupKeys();
        for (List<Object> row : rows) {
            List<Object> numbers = numbers(level, row);
            for (int g = 0; g < keys.size(); g++) {
                Object value = row.get(g);
                Object known = values.computeIfAbsent(keys.get(g), k -> new HashMap<>())
                        .putIfAbsent(numbers.get(g), value);
                // For all databases, should the counts have missed it. Different short texts are spellings of a group.
                if (known instanceof String a && value instanceof String b && !a.equals(b)
                        && (Projection.Ranked.isLongText(a) || Projection.Ranked.isLongText(b))) {
                    throw ExecutionErrors.reportLongText();
                }
            }
        }
    }

    private static void checkUnique(ReportLevel level, LevelRows result, String key) {
        Set<List<Object>> seen = new HashSet<>();
        for (List<Object> row : allRows(result)) {
            if (!seen.add(numbers(level, row))) {
                throw ExecutionErrors.valueNotUnique(key);
            }
        }
    }

    // ---- all levels ------------------------------------------------------------------------------------------

    /**
     * @param groups of the request
     * @throws org.aibi.common.error.ApiException 502 {@code QUERY_FAILED} when the levels do not fit together
     */
    ReportRows match(List<ReportQuery.Group> groups) {
        checkCombinations();
        ReportRows.LevelRows[] rows = new ReportRows.LevelRows[levels.size()];
        for (int i = 0; i < levels.size(); i++) {
            rows[levels.get(i).index()] = rows(levels.get(i), results.get(i));
        }
        Map<String, Object[]> groupValues = new LinkedHashMap<>();
        groups.forEach(g -> groupValues.put(g.key(), groupValues(values.getOrDefault(g.key(), Map.of()))));
        return new ReportRows(Arrays.asList(rows), groupValues);
    }

    /**
     * Two levels must have the same combinations of the groups they share: usually one has all groups of the other, but
     * the levels of two blocks may only have an outer group in common. Levels without groups are left out: totals have a
     * row even without data.
     */
    private void checkCombinations() {
        // One level for each set of groups; many levels may have the same.
        Map<Set<String>, Combinations> bySet = new LinkedHashMap<>();
        for (int i = 0; i < levels.size(); i++) {
            List<String> keys = levels.get(i).level().groupKeys();
            Combinations own = new Combinations(keys, combinations(levels.get(i), results.get(i)));
            if (keys.isEmpty()) {
                continue;
            }
            Combinations known = bySet.putIfAbsent(Set.copyOf(keys), own);
            if (known != null) {
                checkShared(known, own);
            }
        }
        List<Combinations> distinct = List.copyOf(bySet.values());
        for (int i = 0; i < distinct.size(); i++) {
            for (int j = 0; j < i; j++) {
                checkShared(distinct.get(j), distinct.get(i));
            }
        }
    }

    private static void checkShared(Combinations a, Combinations b) {
        List<String> shared = a.keys().stream().filter(b.keys()::contains).toList();
        if (!shared.isEmpty() && !a.of(shared).equals(b.of(shared))) {
            throw ExecutionErrors.pivotMismatch();
        }
    }

    /** Which combinations of the groups {@code keys} there are, by number and in this order. */
    private record Combinations(List<String> keys, Set<List<Object>> numbers) {

        /** Those of only some of the groups, or of the same ones in another order. */
        Set<List<Object>> of(List<String> some) {
            if (some.equals(keys)) {
                return numbers;
            }
            int[] positions = some.stream().mapToInt(keys::indexOf).toArray();
            Set<List<Object>> result = new HashSet<>();
            for (List<Object> row : numbers) {
                result.add(Arrays.stream(positions).mapToObj(row::get).toList());
            }
            return result;
        }
    }

    private static boolean marksNotUnique(ReportLevel level) {
        return level.level() instanceof ReportQuery.UniqueValue unique && unique.markNotUnique();
    }

    /**
     * The combinations of groups that a level has; only a detail level may have one more than once, or a unique value that is
     * to be marked.
     */
    private static Set<List<Object>> combinations(ReportLevel level, LevelRows result) {
        boolean once = !(level.level() instanceof ReportQuery.Detail) && !marksNotUnique(level);
        Set<List<Object>> combinations = new HashSet<>();
        for (List<Object> row : result.rows()) {
            if (!combinations.add(numbers(level, row)) && once) {
                throw ExecutionErrors.pivotMismatch();
            }
        }
        return combinations;
    }

    /** By number. They are dense, so with all rows read there is a value for each. */
    private static Object[] groupValues(Map<Object, Object> byNumber) {
        Object[] result = new Object[byNumber.size()];
        byNumber.forEach((number, value) -> {
            long n = ((Number) number).longValue();
            if (n < 1 || n > result.length) {
                throw ExecutionErrors.pivotMismatch();
            }
            result[(int) n - 1] = value;
        });
        return result;
    }

    private static ReportRows.LevelRows rows(ReportLevel level, LevelRows result) {
        int first = level.projection().firstValueOutput();
        List<ReportRows.Row> rows = result.rows().stream().map(row -> new ReportRows.Row(
                numbers(level, row).stream().mapToInt(n -> ((Number) n).intValue()).toArray(),
                row.subList(first, first + level.valueCount()).toArray())).toList();
        return new ReportRows.LevelRows(level.level().groupKeys(), marksNotUnique(level) ? marked(rows) : rows);
    }

    /** One row for each combination, without a value if there are several. Those of one combination come together. */
    private static List<ReportRows.Row> marked(List<ReportRows.Row> rows) {
        List<ReportRows.Row> result = new ArrayList<>();
        for (ReportRows.Row row : rows) {
            if (!result.isEmpty() && Arrays.equals(result.getLast().numbers(), row.numbers())) {
                result.set(result.size() - 1, new ReportRows.Row(row.numbers(), new Object[0], true));
            } else {
                result.add(row);
            }
        }
        return result;
    }

    private static List<List<Object>> allRows(LevelRows result) {
        if (!result.truncated()) {
            return result.rows();
        }
        List<List<Object>> rows = new ArrayList<>(result.rows());
        rows.add(result.extraRow());
        return rows;
    }

    private static List<Object> numbers(ReportLevel level, List<Object> row) {
        return row.subList(level.projection().firstNumberOutput(), level.projection().firstLongTextOutput());
    }
}
