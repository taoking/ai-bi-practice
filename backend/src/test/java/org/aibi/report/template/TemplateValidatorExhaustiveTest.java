package org.aibi.report.template;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.query.result.Aggregation;
import org.aibi.query.spec.SortDirection;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.report.template.ReportTemplate.Aggregate;
import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.ReportTemplate.Content;
import org.aibi.report.template.ReportTemplate.Detail;
import org.aibi.report.template.ReportTemplate.Expand;
import org.aibi.report.template.ReportTemplate.Formula;
import org.aibi.report.template.ReportTemplate.Group;
import org.aibi.report.template.ReportTemplate.Parent;
import org.aibi.report.template.ReportTemplate.Parent.Mode;
import org.aibi.report.template.ReportTemplate.Sort;
import org.aibi.report.template.ReportTemplate.Source;
import org.aibi.report.template.ReportTemplate.Text;
import org.aibi.report.template.ReportTemplate.Value;
import org.junit.jupiter.api.Test;

/**
 * Exhaustive verification of steps 5 to 7 required by CR-008 §3.4:
 * <ol>
 *   <li>Every (content × expand direction × parent) combination against the matrix of the CR.</li>
 *   <li>Small templates, with and without merged cells, against an independent oracle: same cells, reasons and related
 *       cells. That what is accepted can be laid out is checked by {@code ReportLayoutExhaustiveTest}.</li>
 * </ol>
 *
 * <p>What is too many to enumerate on every build is drawn with a fixed seed; {@code -Dreport.exhaustive=<n>} draws
 * {@code n} times as many.
 */
class TemplateValidatorExhaustiveTest {

    private static final Map<Long, DatasetLookup.Dataset> DATASETS = Templates.fixtureDatasets();
    private static final List<Source> SOURCES = List.of(new Source("s1", "订单", 1L, List.of()));
    private static final int FACTOR = Integer.getInteger("report.exhaustive", 1);
    private static final Parent NONE = new Parent(Mode.NONE, null);

    private enum Kind {
        GROUP_DOWN(Expand.DOWN), GROUP_RIGHT(Expand.RIGHT), DETAIL(Expand.DOWN), VALUE(null), AGGREGATE(null), TEXT(null),
        /** Last: three cells are enumerated without it, there it would be like the aggregates. */
        FORMULA(null);

        final Expand expand;

        Kind(Expand expand) {
            this.expand = expand;
        }

        Content content() {
            return switch (this) {
                case GROUP_DOWN, GROUP_RIGHT -> new Group("s1", 105L, null, SortDirection.ASC);
                case DETAIL -> new Detail("s1", 101L, List.of(new Sort(101L, SortDirection.ASC)));
                case VALUE -> new Value("s1", 107L);
                case AGGREGATE -> new Aggregate("s1", 110L, Aggregation.SUM);
                case TEXT -> new Text("t");
                case FORMULA -> new Formula("1 + 1");
            };
        }
    }

    // ---- 1. content × direction × parent matrix (CR-008 §3.4) --------------------------------------

    private enum LeftParent { NONE, GROUP, DETAIL, GROUP_UNDER_DETAIL }

    @Test
    void allContentDirectionParentCombinationsMatchCr34Matrix() {
        int checked = 0;
        for (Kind kind : List.of(Kind.GROUP_DOWN, Kind.DETAIL, Kind.VALUE, Kind.AGGREGATE, Kind.TEXT,
                Kind.FORMULA)) {
            for (Expand expand : new Expand[] {null, Expand.DOWN, Expand.RIGHT}) {
                for (LeftParent left : LeftParent.values()) {
                    for (boolean up : new boolean[] {false, true}) {
                        checked++;
                        checkMatrixCase(kind, expand, left, up);
                    }
                }
            }
        }
        assertThat(checked).isEqualTo(144);
    }

    private static void checkMatrixCase(Kind kind, Expand expand, LeftParent left, boolean up) {
        // The parents are out of the rows and columns of the target, so steps 6 and 7 find nothing else.
        List<Cell> cells = new ArrayList<>();
        cells.add(cell("up", 1, 4, Expand.RIGHT, NONE, null, Kind.GROUP_RIGHT));
        if (left == LeftParent.GROUP) {
            cells.add(cell("left", 2, 1, Expand.DOWN, NONE, null, Kind.GROUP_DOWN));
        } else if (left != LeftParent.NONE) {
            cells.add(cell("detail", 2, 1, Expand.DOWN, NONE, null, Kind.DETAIL));
            if (left == LeftParent.GROUP_UNDER_DETAIL) {
                cells.add(cell("left", 2, 2, Expand.DOWN, new Parent(Mode.CELL, "detail"), null, Kind.GROUP_DOWN));
            }
        }
        Parent leftParent = left == LeftParent.NONE ? NONE
                : new Parent(Mode.CELL, left == LeftParent.DETAIL ? "detail" : "left");
        cells.add(cell("target", 3, 3, expand, leftParent, up ? new Parent(Mode.CELL, "up") : NONE, kind));

        String expected = expectedInMatrix(kind, expand, left, up);
        ApiException refused = catchThrowableOfType(ApiException.class,
                () -> TemplateValidator.validate(new ReportTemplate(1, 4, 5, SOURCES, cells), DATASETS));
        String actual = refused == null ? "ok" : ((ReportInvalidDetails) refused.details()).problems().stream()
                .filter(p -> "target".equals(p.cellId())).findFirst()
                .map(p -> p.reason() + (p.relatedCellId() == null ? "" : " " + p.relatedCellId())).orElse("ok");

        assertThat(actual).as("%s expand=%s left=%s up=%s", kind, expand, left, up).isEqualTo(expected);
        if (left != LeftParent.GROUP_UNDER_DETAIL) {
            assertThat(refused == null).isEqualTo(expected.equals("ok"));
        }
    }

    private static String expectedInMatrix(Kind kind, Expand expand, LeftParent left, boolean up) {
        boolean group = kind == Kind.GROUP_DOWN;
        if (group ? expand == null : expand != kind.expand) {
            return "EXPAND_INVALID";
        }
        boolean underDetail = left == LeftParent.DETAIL || left == LeftParent.GROUP_UNDER_DETAIL;
        if (up && (expand == Expand.DOWN || kind == Kind.VALUE && underDetail)) {
            return "CROSS_PARENT up";
        }
        if (expand == Expand.RIGHT && left != LeftParent.NONE) {
            return "CROSS_PARENT " + (left == LeftParent.DETAIL ? "detail" : "left");
        }
        return underDetail && kind != Kind.VALUE && kind != Kind.TEXT && kind != Kind.FORMULA
                ? "UNDER_DETAIL detail" : "ok";
    }

    // ---- 2. small templates against the oracle -----------------------------------------------------

    /** Also with parents that do not expand, or that are the cell itself. Without merged cells. */
    @Test
    void everyTemplateOfOneOrTwoCells() {
        Stats stats = new Stats();
        for (int p0 = 0; p0 < 9; p0++) {
            for (Kind k0 : Kind.values()) {
                for (int parents = 0; parents < 9; parents++) {
                    verify(3, stats, cell(0, p0, k0, parents % 3 - 2, parents / 3 - 2));
                }
                for (int p1 = p0 + 1; p1 < 9; p1++) {
                    for (Kind k1 : Kind.values()) {
                        for (int parents = 0; parents < 256; parents++) {
                            verify(3, stats,
                                    cell(0, p0, k0, parents % 4 - 2, parents / 4 % 4 - 2),
                                    cell(1, p1, k1, parents / 16 % 4 - 2, parents / 64 - 2));
                        }
                    }
                }
            }
        }

        assertThat(stats.total).isEqualTo(9 * 7 * 9 + 36 * 49 * 256);
        assertThat(stats.accepted).isPositive();
        // Two cells have no two overlapping blocks, and what would overlap otherwise lacks a parent.
        assertThat(stats.reasons.keySet()).containsExactlyInAnyOrder(ReportInvalidReason.CROSS_PARENT,
                ReportInvalidReason.PARENT_DIRECTION, ReportInvalidReason.PARENT_CYCLE,
                ReportInvalidReason.UNDER_DETAIL, ReportInvalidReason.PARENT_REQUIRED);
    }

    /** Every left parent with the default up parent, and the other way round. Without merged cells. */
    @Test
    void everyTemplateOfThreeCellsWithParentsOfOneDirection() {
        Stats stats = new Stats();
        for (int p0 = 0; p0 < 9; p0++) {
            for (int p1 = p0 + 1; p1 < 9; p1++) {
                for (int p2 = p1 + 1; p2 < 9; p2++) {
                    for (int kinds = 0; kinds < 216; kinds++) {
                        Kind k0 = Kind.values()[kinds % 6];
                        Kind k1 = Kind.values()[kinds / 6 % 6];
                        Kind k2 = Kind.values()[kinds / 36];
                        if (k0.expand == null && k1.expand == null && k2.expand == null) {
                            continue;
                        }
                        // -2 (AUTO), -1 (NONE), 0 to 2; a cell as its own parent is covered by two cells.
                        for (int parents = 0; parents < 125; parents++) {
                            int a = parents % 5 - 2;
                            int b = parents / 5 % 5 - 2;
                            int c = parents / 25 - 2;
                            if (a == 0 || b == 1 || c == 2) {
                                continue;
                            }
                            verify(3, stats, cell(0, p0, k0, a, -2), cell(1, p1, k1, b, -2), cell(2, p2, k2, c, -2));
                            verify(3, stats, cell(0, p0, k0, -2, a), cell(1, p1, k1, -2, b), cell(2, p2, k2, -2, c));
                        }
                    }
                }
            }
        }

        assertThat(stats.total).isEqualTo(84 * (216 - 27) * 64 * 2);
        assertThat(stats.accepted).isPositive();
        assertThat(stats.textsFollowing[0]).isPositive();
        assertThat(stats.textsFollowing[1]).isPositive();
        assertThat(stats.reasons.keySet()).contains(ReportInvalidReason.BLOCKS_OVERLAP,
                ReportInvalidReason.CELLS_OVERLAP, ReportInvalidReason.CROSS_PARENT);
    }

    /** 3 to 6 cells on 4 × 4, many of them merged, with every kind of parent. */
    @Test
    void randomTemplatesWithMergedCells() {
        Random random = new Random(563);
        Stats stats = new Stats();
        for (int i = 0; i < 400_000 * FACTOR; i++) {
            verify(4, stats, randomCells(random));
        }

        assertThat(stats.accepted).isGreaterThan(10_000);
        assertThat(stats.reasons.keySet()).containsExactlyInAnyOrder(ReportInvalidReason.CROSS_PARENT,
                ReportInvalidReason.PARENT_DIRECTION, ReportInvalidReason.PARENT_CYCLE,
                ReportInvalidReason.UNDER_DETAIL, ReportInvalidReason.MERGE_CROSSES_BLOCK,
                ReportInvalidReason.PARENT_REQUIRED, ReportInvalidReason.BLOCKS_OVERLAP,
                ReportInvalidReason.CELLS_OVERLAP);
    }

    private static Cell[] randomCells(Random random) {
        boolean[][] taken = new boolean[5][5];
        List<int[]> places = new ArrayList<>();
        int wanted = 3 + random.nextInt(4);
        for (int tries = 0; places.size() < wanted && tries < 30; tries++) {
            int row = 1 + random.nextInt(4);
            int column = 1 + random.nextInt(4);
            int rows = random.nextInt(3) == 0 ? 1 + random.nextInt(5 - row) : 1;
            int columns = random.nextInt(3) == 0 ? 1 + random.nextInt(5 - column) : 1;
            boolean free = true;
            for (int r = row; r < row + rows; r++) {
                for (int c = column; c < column + columns; c++) {
                    free &= !taken[r][c];
                }
            }
            if (free) {
                for (int r = row; r < row + rows; r++) {
                    Arrays.fill(taken[r], column, column + columns, true);
                }
                places.add(new int[] {row, column, rows, columns});
            }
        }
        places.sort(Comparator.comparingInt((int[] place) -> place[0]).thenComparingInt(place -> place[1]));
        Kind[] kinds = new Kind[places.size()];
        Arrays.setAll(kinds, i -> Kind.values()[random.nextInt(7)]);
        Cell[] cells = new Cell[places.size()];
        for (int i = 0; i < cells.length; i++) {
            int[] place = places.get(i);
            cells[i] = new Cell("c" + i, place[0], place[1], place[2] == 1 ? null : place[2],
                    place[3] == 1 ? null : place[3], kinds[i].expand, randomParent(random, kinds, Expand.DOWN),
                    randomParent(random, kinds, Expand.RIGHT), null, kinds[i].content());
        }
        return cells;
    }

    /** Mostly one that expands the right way: most others stop at step 5. */
    private static Parent randomParent(Random random, Kind[] kinds, Expand expand) {
        int choice = random.nextInt(10);
        if (choice < 5) {
            return Parent.AUTO;
        }
        if (choice < 7) {
            return NONE;
        }
        int index = random.nextInt(kinds.length);
        for (int i = 0; choice < 9 && i < kinds.length && kinds[index].expand != expand; i++) {
            index = (index + 1) % kinds.length;
        }
        return choice < 9 && kinds[index].expand != expand ? Parent.AUTO : new Parent(Mode.CELL, "c" + index);
    }

    private static void verify(int size, Stats stats, Cell... cells) {
        stats.total++;
        List<Problem> expected = new Oracle(cells, stats).problems();
        ApiException refused = null;
        try {
            TemplateValidator.validate(new ReportTemplate(1, size, size, SOURCES, List.of(cells)), DATASETS);
        } catch (ApiException e) {
            refused = e;
        }

        List<Problem> actual = List.of();
        if (refused != null) {
            assertThat(refused.code()).isEqualTo(ErrorCode.REPORT_INVALID);
            actual = ((ReportInvalidDetails) refused.details()).problems().stream()
                    .map(p -> new Problem(p.cellId(), p.relatedCellId(), p.reason())).toList();
        }
        if (!actual.equals(expected)) {
            assertThat(actual).as("problems of %s", List.of(cells)).isEqualTo(expected);
        }
        if (expected.isEmpty()) {
            stats.accepted++;
        }
        expected.forEach(p -> stats.reasons.merge(p.reason, 1, Integer::sum));
    }

    private record Problem(String cellId, String relatedCellId, ReportInvalidReason reason) {
    }

    /**
     * First-principles implementation of openapi {@code ReportTemplate} steps 5 to 7. Axis 0 are rows with left parents,
     * axis 1 columns with up parents. Cells are in order of their position, and expand as their content allows.
     */
    private static final class Oracle {

        final Cell[] cells;
        final int n;
        final int[][] from;
        final int[][] to;
        final boolean[][] expands;
        /** -1 for none. */
        final int[][] parent;
        final Stats stats;

        Oracle(Cell[] cells, Stats stats) {
            this.cells = cells;
            this.stats = stats;
            this.n = cells.length;
            from = new int[2][n];
            to = new int[2][n];
            expands = new boolean[2][n];
            parent = new int[2][n];
            for (int i = 0; i < n; i++) {
                Cell c = cells[i];
                from[0][i] = c.row();
                from[1][i] = c.column();
                to[0][i] = c.row() + (c.rowSpan() == null ? 0 : c.rowSpan() - 1);
                to[1][i] = c.column() + (c.columnSpan() == null ? 0 : c.columnSpan() - 1);
                expands[0][i] = c.expand() == Expand.DOWN;
                expands[1][i] = c.expand() == Expand.RIGHT;
            }
            resolveParents(0);
            resolveParents(1);
        }

        void resolveParents(int axis) {
            int across = 1 - axis;
            for (int i = 0; i < n; i++) {
                Parent declared = declared(axis, i);
                parent[axis][i] = -1;
                if (declared.mode() == Mode.CELL) {
                    parent[axis][i] = Integer.parseInt(declared.cellId().substring(1));
                } else if (declared.mode() == Mode.AUTO && !expands[across][i]
                        && !(axis == 1 && cells[i].content() instanceof Value && detailAbove(i) != -1)) {
                    for (int j = 0; j < n; j++) {
                        if (expands[axis][j] && from[axis][j] == from[axis][i] && from[across][j] < from[across][i]
                                && (parent[axis][i] == -1 || from[across][j] > from[across][parent[axis][i]])) {
                            parent[axis][i] = j;
                        }
                    }
                }
            }
            for (int i = 0; i < n; i++) {
                if (!(cells[i].content() instanceof Text) || declared(axis, i).mode() != Mode.AUTO
                        || parent[axis][i] != -1) {
                    continue;
                }
                int bound = -1;
                for (int j = 0; j < n; j++) {
                    if (!(cells[j].content() instanceof Text) && from[axis][j] == from[axis][i]
                            && from[across][j] > from[across][i]
                            && (bound == -1 || from[across][j] < from[across][bound])) {
                        bound = j;
                    }
                }
                int candidate = bound == -1 ? -1 : parent[axis][bound];
                if (candidate != -1 && expands[axis][candidate] && from[across][candidate] <= from[across][i]) {
                    parent[axis][i] = candidate;
                    stats.textsFollowing[axis]++;
                }
            }
        }

        Parent declared(int axis, int i) {
            return axis == 0 ? cells[i].leftParent() : cells[i].upParent();
        }

        /** The first detail cell above {@code start} along the left parents, or -1. */
        int detailAbove(int start) {
            int cursor = parent[0][start];
            for (int steps = 0; steps < n && cursor != -1 && cursor != start && expands[0][cursor]; steps++) {
                if (cells[cursor].content() instanceof Detail) {
                    return cursor;
                }
                cursor = parent[0][cursor];
            }
            return -1;
        }

        boolean inCycle(int axis, int start) {
            int cursor = parent[axis][start];
            for (int steps = 0; steps < n && cursor != -1 && expands[axis][cursor]; steps++) {
                if (cursor == start) {
                    return true;
                }
                cursor = parent[axis][cursor];
            }
            return false;
        }

        /** The axis a cell must stay out of the blocks of, or -1. */
        int forbiddenAxis(int i) {
            boolean rowsOnly = expands[0][i] || cells[i].content() instanceof Value && detailAbove(i) != -1;
            return rowsOnly ? 1 : expands[1][i] ? 0 : -1;
        }

        List<Problem> problems() {
            List<Problem> problems = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                add(problems, step5(i));
            }
            if (!problems.isEmpty()) {
                return problems;
            }
            measureBlocks();
            for (int i = 0; i < n; i++) {
                add(problems, step6(i));
            }
            if (!problems.isEmpty()) {
                return problems;
            }
            for (int i = 0; i < n; i++) {
                add(problems, step7(i));
            }
            return problems;
        }

        static void add(List<Problem> problems, Problem problem) {
            if (problem != null) {
                problems.add(problem);
            }
        }

        Problem problem(int cell, int related, ReportInvalidReason reason) {
            return new Problem(cells[cell].id(), related == -1 ? null : cells[related].id(), reason);
        }

        Problem step5(int i) {
            int forbidden = forbiddenAxis(i);
            if (forbidden != -1 && parent[forbidden][i] != -1) {
                return problem(i, parent[forbidden][i], ReportInvalidReason.CROSS_PARENT);
            }
            for (int axis = 0; axis < 2; axis++) {
                if (parent[axis][i] != -1 && !expands[axis][parent[axis][i]]) {
                    return problem(i, parent[axis][i], ReportInvalidReason.PARENT_DIRECTION);
                }
            }
            if (inCycle(0, i) || inCycle(1, i)) {
                return problem(i, -1, ReportInvalidReason.PARENT_CYCLE);
            }
            Content content = cells[i].content();
            if (detailAbove(i) != -1 && !(content instanceof Text) && !(content instanceof Value)
                    && !(content instanceof Formula)) {
                return problem(i, detailAbove(i), ReportInvalidReason.UNDER_DETAIL);
            }
            return null;
        }

        /** For expanding cells: the lines of their block. */
        int[][] blockFrom;
        int[][] blockTo;

        void measureBlocks() {
            blockFrom = new int[2][n];
            blockTo = new int[2][n];
            for (int axis = 0; axis < 2; axis++) {
                Arrays.fill(blockFrom[axis], 99);
                for (int i = 0; i < n; i++) {
                    for (int e : chain(axis, i)) {
                        blockFrom[axis][e] = Math.min(blockFrom[axis][e], from[axis][i]);
                        blockTo[axis][e] = Math.max(blockTo[axis][e], to[axis][i]);
                    }
                }
            }
        }

        /** Anchors along an axis, innermost first. */
        List<Integer> chain(int axis, int i) {
            List<Integer> chain = new ArrayList<>();
            for (int cursor = expands[axis][i] ? i : parent[axis][i]; cursor != -1; cursor = parent[axis][cursor]) {
                chain.add(cursor);
            }
            return chain;
        }

        Problem step6(int i) {
            int forbidden = forbiddenAxis(i);
            for (int e = 0; e < n; e++) {
                if (forbidden != -1 && expands[forbidden][e] && meetsBlock(forbidden, i, e)) {
                    return problem(i, e, ReportInvalidReason.CROSS_PARENT);
                }
            }
            boolean merged = to[0][i] > from[0][i] || to[1][i] > from[1][i];
            for (int e = 0; e < n; e++) {
                int axis = expands[0][e] ? 0 : 1;
                if (merged && expands[axis][e] && meetsBlock(axis, i, e) && !inBlock(axis, i, e)
                        && !aroundBlock(axis, i, e)) {
                    return problem(i, e, ReportInvalidReason.MERGE_CROSSES_BLOCK);
                }
            }
            for (int e = 0; e < n; e++) {
                int axis = expands[0][e] ? 0 : 1;
                if (!(cells[i].content() instanceof Text) && expands[axis][e] && chain(axis, i).isEmpty()
                        && inBlock(axis, i, e) && !(merged && aroundBlock(axis, i, e))) {
                    return problem(i, e, ReportInvalidReason.PARENT_REQUIRED);
                }
            }
            return null;
        }

        boolean meetsBlock(int axis, int i, int e) {
            return from[axis][i] <= blockTo[axis][e] && to[axis][i] >= blockFrom[axis][e];
        }

        boolean inBlock(int axis, int i, int e) {
            return from[axis][i] >= blockFrom[axis][e] && to[axis][i] <= blockTo[axis][e];
        }

        boolean aroundBlock(int axis, int i, int e) {
            return from[axis][i] <= blockFrom[axis][e] && to[axis][i] >= blockTo[axis][e];
        }

        Problem step7(int j) {
            for (int i = 0; i < j; i++) {
                int axis = expands[0][j] ? 0 : 1;
                if (expands[axis][j] && expands[axis][i] && parent[axis][i] == parent[axis][j]) {
                    boolean same = blockFrom[axis][i] == blockFrom[axis][j] && blockTo[axis][i] == blockTo[axis][j];
                    boolean apart = blockTo[axis][i] < blockFrom[axis][j] || blockTo[axis][j] < blockFrom[axis][i];
                    if (!same && !apart) {
                        return problem(j, i, ReportInvalidReason.BLOCKS_OVERLAP);
                    }
                }
            }
            for (int i = 0; i < j; i++) {
                if (mayMeet(0, i, j) && mayMeet(1, i, j)) {
                    return problem(j, i, ReportInvalidReason.CELLS_OVERLAP);
                }
            }
            return null;
        }

        boolean mayMeet(int axis, int i, int j) {
            List<Integer> a = new ArrayList<>(chain(axis, i));
            List<Integer> b = new ArrayList<>(chain(axis, j));
            while (!a.isEmpty() && !b.isEmpty() && a.getLast().equals(b.getLast())) {
                a.removeLast();
                b.removeLast();
            }
            if (!a.isEmpty() && !b.isEmpty()) {
                return blockFrom[axis][a.getLast()] == blockFrom[axis][b.getLast()]
                        && blockTo[axis][a.getLast()] == blockTo[axis][b.getLast()];
            }
            if (!a.isEmpty()) {
                return meetsBlock(axis, j, a.getLast());
            }
            if (!b.isEmpty()) {
                return meetsBlock(axis, i, b.getLast());
            }
            return from[axis][i] <= to[axis][j] && from[axis][j] <= to[axis][i];
        }
    }

    // ---- builders ----------------------------------------------------------------------------------

    /** On 3 × 3; parents: -2 for {@code AUTO}, -1 for {@code NONE}, otherwise the index of a cell. */
    private static Cell cell(int index, int position, Kind kind, int left, int up) {
        return cell("c" + index, position / 3 + 1, position % 3 + 1, kind.expand, parentOf(left), parentOf(up), kind);
    }

    private static Cell cell(String id, int row, int column, Expand expand, Parent left, Parent up, Kind kind) {
        return new Cell(id, row, column, null, null, expand, left, up, null, kind.content());
    }

    private static Parent parentOf(int code) {
        return code == -2 ? Parent.AUTO : code == -1 ? NONE : new Parent(Mode.CELL, "c" + code);
    }

    private static final class Stats {
        int total;
        int accepted;
        final int[] textsFollowing = new int[2];
        final Map<ReportInvalidReason, Integer> reasons = new EnumMap<>(ReportInvalidReason.class);
    }
}
