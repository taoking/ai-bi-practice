package org.aibi.query.exec;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.aibi.datasource.api.DatabaseKind;
import org.aibi.query.ir.PivotLevel;
import org.aibi.query.result.PivotTotals;
import org.aibi.query.result.RowsSerializer;

/**
 * Puts the levels of a pivot table together (架构 §2.6.5 step 6). Rows of two levels belong together when the ranks of the
 * dimensions they share are equal ({@link org.aibi.query.ir.Projection.Ranked}); the values do not tell, as each statement
 * may return another spelling of the same group. Every level is then written with the same spelling.
 *
 * <p>What does not match although no limit explains it fails the request rather than showing a wrong total.
 */
final class PivotMatcher {

    /**
     * Longest text, in code points, that MariaDB sorts and ranks as a whole (MySQL too, with collations other than the
     * {@code 0900} ones; not refused there yet, 架构 §2.6.5). It only looks at the first 1024 bytes
     * ({@code max_sort_length}): 256 characters of 4 bytes, the most any character set needs. Of longer values with the same
     * beginning, several may share a rank, one may have several, and the rows of a group need not be next to each other, so
     * the end of the last group cannot be told either.
     */
    static final int MAX_RELIABLE_TEXT = 256;

    private final DatabaseKind kind;
    private final List<PivotLevel> levels;
    private final List<LevelRows> results;
    private final PivotLevel finest;
    private final LevelRows finestRows;
    /** Per dimension of the finest level: rank to value, the first one seen. */
    private final List<Map<Object, Object>> values = new ArrayList<>();

    private PivotMatcher(DatabaseKind kind, List<PivotLevel> levels, List<LevelRows> results) {
        if (levels.size() != results.size()) {
            throw new IllegalArgumentException(levels.size() + " levels but " + results.size() + " results");
        }
        this.kind = kind;
        this.levels = levels;
        this.results = results;
        int position = 0;
        while (!levels.get(position).finest()) {
            position++;
        }
        finest = levels.get(position);
        finestRows = results.get(position);
    }

    /**
     * @param kind    the database the results are from
     * @param levels  in execution order, see {@link org.aibi.query.ir.PivotLevels#of}
     * @param results what each of them returned, in the same order; the column totals complete
     * @throws org.aibi.common.error.ApiException 502 {@code QUERY_FAILED} when the levels do not fit together
     */
    static PivotRows match(DatabaseKind kind, List<PivotLevel> levels, List<LevelRows> results) {
        return new PivotMatcher(kind, levels, results).match();
    }

    private PivotRows match() {
        // First: with unreliable ranks not even the shown cells can be told.
        collectValues();
        List<List<Object>> cells = shownCells();
        if (cells.isEmpty()) {
            // Nothing to show totals for. The grand total has a row even without data.
            return new PivotRows(List.of(), finestRows.truncated(), List.of());
        }
        List<List<Object>> cellRanks = cells.stream().map(row -> ranks(finest, row)).toList();
        checkValuesDiffer(cellRanks);
        if (new HashSet<>(cellRanks).size() != cellRanks.size()) {
            throw ExecutionErrors.pivotMismatch();
        }
        List<PivotTotals> totals = new ArrayList<>(levels.size() - 1);
        for (int i = 0; i < levels.size(); i++) {
            if (!levels.get(i).finest()) {
                totals.add(totals(levels.get(i), results.get(i), cellRanks));
            }
        }
        return new PivotRows(cells.stream().map(row -> written(finest, row)).toList(), finestRows.truncated(), totals);
    }

    /**
     * The cells without the last row group if the limit cut it in the middle, that is, if the extra row is in it too.
     * Without column dimensions every row is a group of its own.
     */
    private List<List<Object>> shownCells() {
        List<List<Object>> rows = finestRows.rows();
        if (!finestRows.truncated() || !finest.bySeries()) {
            return rows;
        }
        List<Object> cutGroup = rowGroup(finest, ranks(finest, finestRows.extraRow()));
        int end = rows.size();
        while (end > 0 && rowGroup(finest, ranks(finest, rows.get(end - 1))).equals(cutGroup)) {
            end--;
        }
        return rows.subList(0, end);
    }

    // ---- one value per rank ----------------------------------------------------------------------------------

    /**
     * The value of each rank: the finest level's, else that of the first level that has it (the column totals run first).
     * Looks at every row read, shown or not: a long text makes all ranks of its dimension unreliable.
     */
    private void collectValues() {
        for (int d = 0; d < finest.projection().aggregated().dimensions().size(); d++) {
            values.add(new HashMap<>());
        }
        collectValues(finest, finestRows);
        for (int i = 0; i < levels.size(); i++) {
            if (!levels.get(i).finest()) {
                collectValues(levels.get(i), results.get(i));
            }
        }
    }

    private void collectValues(PivotLevel level, LevelRows result) {
        result.rows().forEach(row -> collectValues(level, row));
        if (result.truncated()) {
            collectValues(level, result.extraRow());
        }
    }

    private void collectValues(PivotLevel level, List<Object> row) {
        List<Object> ranks = ranks(level, row);
        for (int d = 0; d < ranks.size(); d++) {
            Object value = row.get(d);
            if (kind == DatabaseKind.MARIADB && value instanceof String text && isLong(text)) {
                throw ExecutionErrors.pivotLongText();
            }
            Object known = values.get(position(level, d)).putIfAbsent(ranks.get(d), value);
            // For the other databases, in case they do the same. Different short texts are spellings of one group.
            if (known instanceof String a && value instanceof String b && !a.equals(b) && (isLong(a) || isLong(b))) {
                throw ExecutionErrors.pivotLongText();
            }
        }
    }

    /**
     * No two ranks of a dimension may look the same to the client, which has no ranks: it would put the groups together, or
     * one in place of the other. Date-times without their fractions, PostgreSQL's {@code infinity} (shown as null) next to a
     * null, and integers beyond the precision of a JSON number can do that. Only what is returned counts: the cells and all
     * columns.
     */
    private void checkValuesDiffer(List<List<Object>> cellRanks) {
        List<Map<Object, Object>> rankByValue = new ArrayList<>();
        values.forEach(v -> rankByValue.add(new HashMap<>()));
        cellRanks.forEach(ranks -> checkValuesDiffer(finest, ranks, rankByValue));
        for (int i = 0; i < levels.size(); i++) {
            PivotLevel level = levels.get(i);
            if (level.isColumnTotals()) {
                results.get(i).rows().forEach(row -> checkValuesDiffer(level, ranks(level, row), rankByValue));
            }
        }
    }

    private void checkValuesDiffer(PivotLevel level, List<Object> ranks, List<Map<Object, Object>> rankByValue) {
        for (int d = 0; d < ranks.size(); d++) {
            int position = position(level, d);
            Object seen = RowsSerializer.asParsed(values.get(position).get(ranks.get(d)));
            Object known = rankByValue.get(position).putIfAbsent(seen, ranks.get(d));
            if (known != null && !known.equals(ranks.get(d))) {
                throw ExecutionErrors.pivotSameValue();
            }
        }
    }

    private static boolean isLong(String text) {
        return text.length() > MAX_RELIABLE_TEXT && text.codePointCount(0, text.length()) > MAX_RELIABLE_TEXT;
    }

    // ---- matching --------------------------------------------------------------------------------------------

    /** The rows of {@code level} for the shown row groups, all checked against the cells (架构 §2.6.5 "截断"). */
    private PivotTotals totals(PivotLevel level, LevelRows result, List<List<Object>> cellRanks) {
        Set<List<Object>> withCells = new HashSet<>();
        Set<List<Object>> shownGroups = new HashSet<>();
        for (List<Object> cell : cellRanks) {
            withCells.add(shared(level, cell));
            shownGroups.add(rowGroup(level, cell));
        }
        List<Object> cutGroup = finestRows.truncated() ? rowGroup(level, ranks(finest, finestRows.extraRow())) : null;

        List<List<Object>> kept = new ArrayList<>();
        Set<List<Object>> found = new HashSet<>();
        for (List<Object> row : result.rows()) {
            List<Object> ranks = ranks(level, row);
            if (!found.add(ranks)) {
                throw ExecutionErrors.pivotMismatch();
            }
            List<Object> group = rowGroup(level, ranks);
            // A total without a cell: its cells must be among those the limit left out.
            if (!withCells.contains(ranks) && (cutGroup == null || shownGroups.contains(group) && !group.equals(cutGroup))) {
                throw ExecutionErrors.pivotMismatch();
            }
            if (shownGroups.contains(group)) {
                kept.add(written(level, row));
            }
        }
        // A cell without its total: this level has a limit too, and sorted alike it can only have cut the last group.
        List<Object> lastGroup = rowGroup(level, cellRanks.getLast());
        for (List<Object> ranks : withCells) {
            if (!found.contains(ranks) && !(result.truncated() && rowGroup(level, ranks).equals(lastGroup))) {
                throw ExecutionErrors.pivotMismatch();
            }
        }
        return new PivotTotals(level.rowDimensionCount(), level.bySeries(), result.truncated(), kept);
    }

    /** The row as it is returned: dimension values in the common spelling, then the measures; no ranks. */
    private List<Object> written(PivotLevel level, List<Object> row) {
        List<Object> ranks = ranks(level, row);
        List<Object> written = new ArrayList<>(level.projection().valueCount());
        for (int d = 0; d < ranks.size(); d++) {
            written.add(values.get(position(level, d)).get(ranks.get(d)));
        }
        written.addAll(row.subList(ranks.size(), level.projection().valueCount()));
        return written;
    }

    // ---- positions -------------------------------------------------------------------------------------------

    private static List<Object> ranks(PivotLevel level, List<Object> row) {
        return row.subList(level.projection().valueCount(), row.size());
    }

    /** The ranks of the row dimensions of {@code level}, from the ranks of one of its rows or of a cell. */
    private static List<Object> rowGroup(PivotLevel level, List<Object> ranks) {
        return ranks.subList(0, level.rowDimensionCount());
    }

    /** The ranks of a cell that {@code level} has too. */
    private List<Object> shared(PivotLevel level, List<Object> cellRanks) {
        List<Object> shared = new ArrayList<>(rowGroup(level, cellRanks));
        if (level.bySeries()) {
            shared.addAll(cellRanks.subList(finest.rowDimensionCount(), cellRanks.size()));
        }
        return shared;
    }

    /** Which dimension of the finest level is number {@code dimension} of {@code level}. */
    private int position(PivotLevel level, int dimension) {
        int rows = level.rowDimensionCount();
        return dimension < rows ? dimension : finest.rowDimensionCount() + dimension - rows;
    }
}
