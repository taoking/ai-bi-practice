package org.aibi.report.template;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.query.result.Aggregation;
import org.aibi.query.spec.SortDirection;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.report.template.ReportTemplate.Aggregate;
import org.aibi.report.template.ReportTemplate.Bound;
import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.ReportTemplate.Content;
import org.aibi.report.template.ReportTemplate.Detail;
import org.aibi.report.template.ReportTemplate.Expand;
import org.aibi.report.template.ReportTemplate.Group;
import org.aibi.report.template.ReportTemplate.Parent;
import org.aibi.report.template.ReportTemplate.Parent.Mode;
import org.aibi.report.template.ReportTemplate.Sort;
import org.aibi.report.template.ReportTemplate.Source;
import org.aibi.report.template.ReportTemplate.Text;
import org.aibi.report.template.ReportTemplate.Value;
import org.junit.jupiter.api.Test;

/**
 * Exhaustive verification required by CR-008 §3.4 and #533:
 * <ol>
 *   <li>Every (content × expand direction × vertical parent) combination against the CR §3.4 matrix.</li>
 *   <li>Enumeration of 1 to 3 cells on a 3 × 3 grid (including text-cell default left parents), checking every refusal's
 *       reason codes / {@code cellId} / {@code relatedCellId} against an independent oracle AND simulating vertical
 *       expansion on every accepted template to confirm zero cell collisions and exact copy counts.</li>
 * </ol>
 */
class TemplateValidatorExhaustiveTest {

    private static final Map<Long, DatasetLookup.Dataset> DATASETS = Templates.fixtureDatasets();
    private static final List<Source> SOURCES = List.of(new Source("s1", "订单", 1L, List.of()));

    private enum Kind {
        GROUP, DETAIL, VALUE, AGGREGATE, TEXT;

        boolean expands() {
            return this == GROUP || this == DETAIL;
        }

        Content content() {
            return switch (this) {
                case GROUP -> new Group("s1", 105L, null, SortDirection.ASC);
                case DETAIL -> new Detail("s1", 101L, List.of(new Sort(101L, SortDirection.ASC)));
                case VALUE -> new Value("s1", 107L);
                case AGGREGATE -> new Aggregate("s1", 110L, Aggregation.SUM);
                case TEXT -> new Text("t");
            };
        }

        Expand validExpand() {
            return expands() ? Expand.DOWN : null;
        }
    }

    private enum MatrixParent { NONE, LEFT_GROUP, LEFT_DETAIL, LEFT_GROUP_UNDER_DETAIL }

    // ---- 1. content × direction × parent matrix (CR-008 §3.4 vertical slice) -----------------------

    @Test
    void allContentDirectionParentCombinationsMatchCr34Matrix() {
        int checked = 0;
        for (Kind kind : Kind.values()) {
            for (Expand expand : new Expand[] {null, Expand.DOWN}) {
                for (MatrixParent parentCase : MatrixParent.values()) {
                    checked++;
                    List<Cell> cells = new ArrayList<>();
                    Parent targetParent;
                    String expectedDetailId = null;
                    switch (parentCase) {
                        case NONE -> targetParent = new Parent(Mode.NONE, null);
                        case LEFT_GROUP -> {
                            cells.add(cell("p-g", 1, 1, Kind.GROUP, Expand.DOWN, new Parent(Mode.NONE, null)));
                            targetParent = new Parent(Mode.CELL, "p-g");
                        }
                        case LEFT_DETAIL -> {
                            cells.add(cell("p-d", 1, 1, Kind.DETAIL, Expand.DOWN, new Parent(Mode.NONE, null)));
                            targetParent = new Parent(Mode.CELL, "p-d");
                            expectedDetailId = "p-d";
                        }
                        case LEFT_GROUP_UNDER_DETAIL -> {
                            // Indirect chain: p-d (DETAIL) -> p-g (GROUP) -> target.
                            // p-g itself reports UNDER_DETAIL too, so we verify target's problem specifically.
                            cells.add(cell("p-d", 1, 1, Kind.DETAIL, Expand.DOWN, new Parent(Mode.NONE, null)));
                            cells.add(cell("p-g", 1, 2, Kind.GROUP, Expand.DOWN, new Parent(Mode.CELL, "p-d")));
                            targetParent = new Parent(Mode.CELL, "p-g");
                            expectedDetailId = "p-d";
                        }
                        default -> throw new AssertionError();
                    }
                    // Place target on row 2 col 2 (outside row 1's block unless parented to it) so step 6/7 don't interfere.
                    cells.add(cell("target", 2, 2, kind, expand, targetParent));
                    ReportTemplate template = new ReportTemplate(1, 3, 3, SOURCES, cells);

                    ReportInvalidReason expected = expectedMatrixReason(kind, expand, parentCase);
                    ApiException refused = catchThrowableOfType(ApiException.class,
                            () -> TemplateValidator.validate(template, DATASETS));

                    if (expected == null && parentCase != MatrixParent.LEFT_GROUP_UNDER_DETAIL) {
                        assertThat(refused).as("%s expand=%s parent=%s", kind, expand, parentCase).isNull();
                    } else {
                        assertThat(refused).as("%s expand=%s parent=%s", kind, expand, parentCase).isNotNull();
                        assertThat(refused.code()).isEqualTo(ErrorCode.REPORT_INVALID);
                        List<ReportProblem> problems = ((ReportInvalidDetails) refused.details()).problems();
                        ReportProblem targetProblem = problems.stream()
                                .filter(p -> "target".equals(p.cellId())).findFirst().orElse(null);
                        if (expected == null) {
                            assertThat(targetProblem).as("%s expand=%s parent=%s", kind, expand, parentCase).isNull();
                        } else {
                            assertThat(targetProblem).as("%s expand=%s parent=%s", kind, expand, parentCase).isNotNull();
                            assertThat(targetProblem.reason()).isEqualTo(expected);
                            if (expected == ReportInvalidReason.UNDER_DETAIL) {
                                assertThat(targetProblem.relatedCellId()).isEqualTo(expectedDetailId);
                            }
                        }
                    }
                }
            }
        }
        assertThat(checked).isEqualTo(40);
    }

    private static ReportInvalidReason expectedMatrixReason(Kind kind, Expand expand, MatrixParent parentCase) {
        if (kind.validExpand() != expand) {
            return ReportInvalidReason.EXPAND_INVALID;
        }
        boolean underDetail = parentCase == MatrixParent.LEFT_DETAIL
                || parentCase == MatrixParent.LEFT_GROUP_UNDER_DETAIL;
        if (underDetail && (kind == Kind.GROUP || kind == Kind.DETAIL || kind == Kind.AGGREGATE)) {
            return ReportInvalidReason.UNDER_DETAIL;
        }
        return null;
    }

    // ---- 2. 1 to 3 cells on a 3 × 3 grid -----------------------------------------------------------

    @Test
    void exhaustiveOneAndTwoCellsOn3x3Grid() {
        Stats stats = new Stats();

        // 1 cell: 9 positions × 5 kinds × 3 parent choices (AUTO, NONE, CELL(0)) = 135
        for (int p0 = 0; p0 < 9; p0++) {
            for (Kind k0 : Kind.values()) {
                for (int par0 = -2; par0 <= 0; par0++) {
                    Cell[] cells = {buildCell("c0", p0, k0, parentOf(par0))};
                    verifyEnumerated(cells, stats);
                }
            }
        }

        // 2 cells: C(9,2)=36 positions × 25 kinds × 16 parent choices = 14,400
        for (int p0 = 0; p0 < 9; p0++) {
            for (int p1 = p0 + 1; p1 < 9; p1++) {
                for (Kind k0 : Kind.values()) {
                    for (Kind k1 : Kind.values()) {
                        for (int par0 = -2; par0 <= 1; par0++) {
                            for (int par1 = -2; par1 <= 1; par1++) {
                                Cell[] cells = {
                                        buildCell("c0", p0, k0, parentOf(par0)),
                                        buildCell("c1", p1, k1, parentOf(par1))};
                                verifyEnumerated(cells, stats);
                            }
                        }
                    }
                }
            }
        }

        assertThat(stats.total).isEqualTo(135 + 14_400);
        assertThat(stats.accepted).isPositive();
        assertThat(stats.rejected).isPositive();
        // With at most 2 cells, blocks always span 1 row unless the second cell is under the first, so
        // BLOCKS_OVERLAP and CELLS_OVERLAP require >= 3 cells and are asserted in the 3-cell test.
        assertThat(stats.reasons.keySet()).containsExactlyInAnyOrder(
                ReportInvalidReason.PARENT_DIRECTION,
                ReportInvalidReason.PARENT_CYCLE,
                ReportInvalidReason.UNDER_DETAIL,
                ReportInvalidReason.PARENT_REQUIRED);
    }

    /**
     * 3 cells on a 3 × 3 grid (84 position triples). Covers:
     * <ul>
     *   <li>All templates with at least one expanding cell under all-AUTO parents (incl. text-cell right-following).</li>
     *   <li>All templates with at least one expanding cell and at most one TEXT cell under every manual parent choice
     *       (matching CR-008 §3.4's enumeration scope).</li>
     *   <li>Mixed AUTO + manual parents whenever a TEXT cell is AUTO and the other two cells take every manual parent,
     *       specifically stressing CR-008 §3.4's text-cell default left parent rule in 3-cell layouts.</li>
     * </ul>
     */
    @Test
    void exhaustiveThreeCellsOn3x3Grid() {
        Stats stats = new Stats();

        for (int p0 = 0; p0 < 9; p0++) {
            for (int p1 = p0 + 1; p1 < 9; p1++) {
                for (int p2 = p1 + 1; p2 < 9; p2++) {
                    for (Kind k0 : Kind.values()) {
                        for (Kind k1 : Kind.values()) {
                            for (Kind k2 : Kind.values()) {
                                if (!k0.expands() && !k1.expands() && !k2.expands()) {
                                    continue;
                                }
                                // (a) All AUTO parents (always included, even with 2 TEXT cells).
                                verifyEnumerated(new Cell[] {
                                        buildCell("c0", p0, k0, Parent.AUTO),
                                        buildCell("c1", p1, k1, Parent.AUTO),
                                        buildCell("c2", p2, k2, Parent.AUTO)}, stats);

                                int textCount = (k0 == Kind.TEXT ? 1 : 0) + (k1 == Kind.TEXT ? 1 : 0)
                                        + (k2 == Kind.TEXT ? 1 : 0);
                                if (textCount <= 1) {
                                    // (b) Every manual parent combination (NONE, CELL(0), CELL(1), CELL(2)).
                                    for (int par0 = -1; par0 <= 2; par0++) {
                                        for (int par1 = -1; par1 <= 2; par1++) {
                                            for (int par2 = -1; par2 <= 2; par2++) {
                                                verifyEnumerated(new Cell[] {
                                                        buildCell("c0", p0, k0, parentOf(par0)),
                                                        buildCell("c1", p1, k1, parentOf(par1)),
                                                        buildCell("c2", p2, k2, parentOf(par2))}, stats);
                                            }
                                        }
                                    }
                                }

                                // (c) Mixed: each TEXT cell stays AUTO while the other two cells try every manual parent;
                                // also covers two TEXT cells (one AUTO, one manual) + one expander.
                                if (textCount == 1) {
                                    int textIdx = k0 == Kind.TEXT ? 0 : k1 == Kind.TEXT ? 1 : 2;
                                    for (int a = -1; a <= 2; a++) {
                                        for (int b = -1; b <= 2; b++) {
                                            int par0 = textIdx == 0 ? -2 : a;
                                            int par1 = textIdx == 1 ? -2 : (textIdx == 0 ? a : b);
                                            int par2 = textIdx == 2 ? -2 : b;
                                            verifyEnumerated(new Cell[] {
                                                    buildCell("c0", p0, k0, parentOf(par0)),
                                                    buildCell("c1", p1, k1, parentOf(par1)),
                                                    buildCell("c2", p2, k2, parentOf(par2))}, stats);
                                        }
                                    }
                                } else if (textCount == 2) {
                                    for (int par0 = -2; par0 <= 2; par0++) {
                                        for (int par1 = -2; par1 <= 2; par1++) {
                                            for (int par2 = -2; par2 <= 2; par2++) {
                                                verifyEnumerated(new Cell[] {
                                                        buildCell("c0", p0, k0, parentOf(par0)),
                                                        buildCell("c1", p1, k1, parentOf(par1)),
                                                        buildCell("c2", p2, k2, parentOf(par2))}, stats);
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        assertThat(stats.total).isGreaterThan(400_000);
        assertThat(stats.accepted).isPositive();
        assertThat(stats.rejected).isPositive();
        assertThat(stats.textFollowedRight).isPositive();
        assertThat(stats.reasons.keySet()).containsAll(List.of(
                ReportInvalidReason.PARENT_DIRECTION,
                ReportInvalidReason.PARENT_CYCLE,
                ReportInvalidReason.UNDER_DETAIL,
                ReportInvalidReason.PARENT_REQUIRED,
                ReportInvalidReason.BLOCKS_OVERLAP,
                ReportInvalidReason.CELLS_OVERLAP));
    }

    // ---- verification harness: independent oracle + vertical layout collision check ----------------

    private static void verifyEnumerated(Cell[] cells, Stats stats) {
        stats.total++;
        ReportTemplate template = new ReportTemplate(1, 3, 3, SOURCES, List.of(cells));
        List<ExpectedProblem> expected = oracle(cells, stats);

        ApiException refused = null;
        Parents parents = null;
        try {
            parents = TemplateValidator.validate(template, DATASETS);
        } catch (ApiException e) {
            refused = e;
        }

        if (expected.isEmpty()) {
            assertThat(refused).as("Expected valid template: %s", List.of(cells)).isNull();
            stats.accepted++;
            simulateAndCheckZeroCollisions(cells, parents, 2);
            simulateAndCheckZeroCollisions(cells, parents, 0);
        } else {
            assertThat(refused).as("Expected invalid template %s -> %s", List.of(cells), expected).isNotNull();
            assertThat(refused.code()).isEqualTo(ErrorCode.REPORT_INVALID);
            List<ReportProblem> actual = ((ReportInvalidDetails) refused.details()).problems();
            assertThat(actual).as("Problems for %s", List.of(cells)).hasSize(expected.size());
            for (int i = 0; i < expected.size(); i++) {
                ReportProblem a = actual.get(i);
                ExpectedProblem e = expected.get(i);
                assertThat(a.cellId()).as("cellId for %s", List.of(cells)).isEqualTo(e.cellId);
                assertThat(a.relatedCellId()).as("relatedCellId for %s", List.of(cells)).isEqualTo(e.relatedCellId);
                assertThat(a.reason()).as("reason for %s", List.of(cells)).isEqualTo(e.reason);
                stats.reasons.merge(a.reason(), 1, Integer::sum);
            }
            stats.rejected++;
        }
    }

    private record ExpectedProblem(String cellId, String relatedCellId, ReportInvalidReason reason) {
    }

    /** Independent first-principles implementation of CR-008 §3.4 / openapi steps 5-7 for 1..3 cells. */
    private static List<ExpectedProblem> oracle(Cell[] cells, Stats stats) {
        int n = cells.length;
        // Direct parent index: -1 means none.
        int[] parent = new int[n];
        for (int i = 0; i < n; i++) {
            Parent lp = cells[i].leftParent();
            if (lp.mode() == Mode.NONE) {
                parent[i] = -1;
            } else if (lp.mode() == Mode.CELL) {
                parent[i] = indexOf(cells, lp.cellId());
            } else {
                // AUTO: nearest left downward expander on same row.
                int best = -1;
                for (int j = 0; j < n; j++) {
                    if (cells[j].row() == cells[i].row() && cells[j].column() < cells[i].column()
                            && cells[j].expand() == Expand.DOWN) {
                        if (best == -1 || cells[j].column() > cells[best].column()) {
                            best = j;
                        }
                    }
                }
                parent[i] = best;
            }
        }
        // Pass 2: AUTO text cells without a left expander follow the nearest right bound cell's left parent.
        for (int i = 0; i < n; i++) {
            if (cells[i].content() instanceof Text && cells[i].leftParent().mode() == Mode.AUTO && parent[i] == -1) {
                int rightBound = -1;
                for (int j = 0; j < n; j++) {
                    if (cells[j].row() == cells[i].row() && cells[j].column() > cells[i].column()
                            && cells[j].content() instanceof Bound) {
                        if (rightBound == -1 || cells[j].column() < cells[rightBound].column()) {
                            rightBound = j;
                        }
                    }
                }
                if (rightBound != -1) {
                    int cand = parent[rightBound];
                    if (cand != -1 && cells[cand].expand() == Expand.DOWN && cells[cand].column() <= cells[i].column()) {
                        parent[i] = cand;
                        stats.textFollowedRight++;
                    }
                }
            }
        }

        // Step 5: PARENT_DIRECTION, PARENT_CYCLE, UNDER_DETAIL (valid expand & sorts already guaranteed by builder).
        List<ExpectedProblem> step5 = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            int p = parent[i];
            if (p != -1 && cells[p].expand() != Expand.DOWN) {
                step5.add(new ExpectedProblem(cells[i].id(), cells[p].id(), ReportInvalidReason.PARENT_DIRECTION));
                continue;
            }
            if (p != -1 && reachesSelf(i, parent, cells)) {
                step5.add(new ExpectedProblem(cells[i].id(), null, ReportInvalidReason.PARENT_CYCLE));
                continue;
            }
            Content c = cells[i].content();
            if (c instanceof Group || c instanceof Detail || c instanceof Aggregate) {
                int detailAnc = findDetailAncestor(i, parent, cells);
                if (detailAnc != -1) {
                    step5.add(new ExpectedProblem(cells[i].id(), cells[detailAnc].id(),
                            ReportInvalidReason.UNDER_DETAIL));
                }
            }
        }
        if (!step5.isEmpty()) {
            return step5;
        }

        // Build anchors and blocks [minRow, maxRow] for each expander.
        int[][] anchors = new int[n][];
        int[] minRow = new int[n];
        int[] maxRow = new int[n];
        for (int i = 0; i < n; i++) {
            minRow[i] = Integer.MAX_VALUE;
            maxRow[i] = Integer.MIN_VALUE;
        }
        for (int i = 0; i < n; i++) {
            List<Integer> chain = new ArrayList<>();
            if (cells[i].expand() == Expand.DOWN) {
                chain.add(i);
            }
            for (int cur = parent[i]; cur != -1; cur = parent[cur]) {
                chain.add(cur);
            }
            anchors[i] = new int[chain.size()];
            for (int k = 0; k < chain.size(); k++) {
                int anc = chain.get(chain.size() - 1 - k);
                anchors[i][k] = anc;
                minRow[anc] = Math.min(minRow[anc], cells[i].row());
                maxRow[anc] = Math.max(maxRow[anc], cells[i].row());
            }
        }

        // Step 6: PARENT_REQUIRED.
        List<ExpectedProblem> step6 = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (cells[i].content() instanceof Bound && anchors[i].length == 0) {
                for (int e = 0; e < n; e++) {
                    if (cells[e].expand() == Expand.DOWN && cells[i].row() >= minRow[e] && cells[i].row() <= maxRow[e]) {
                        step6.add(new ExpectedProblem(cells[i].id(), cells[e].id(), ReportInvalidReason.PARENT_REQUIRED));
                        break;
                    }
                }
            }
        }
        if (!step6.isEmpty()) {
            return step6;
        }

        // Step 7: BLOCKS_OVERLAP then CELLS_OVERLAP.
        ExpectedProblem[] step7 = new ExpectedProblem[n];
        for (int j = 0; j < n; j++) {
            if (cells[j].expand() != Expand.DOWN) {
                continue;
            }
            for (int i = 0; i < j; i++) {
                if (cells[i].expand() != Expand.DOWN || parent[i] != parent[j]) {
                    continue;
                }
                boolean same = minRow[i] == minRow[j] && maxRow[i] == maxRow[j];
                boolean disjoint = maxRow[i] < minRow[j] || maxRow[j] < minRow[i];
                if (!same && !disjoint) {
                    step7[j] = new ExpectedProblem(cells[j].id(), cells[i].id(), ReportInvalidReason.BLOCKS_OVERLAP);
                    break;
                }
            }
        }
        for (int j = 0; j < n; j++) {
            if (step7[j] != null) {
                continue;
            }
            for (int i = 0; i < j; i++) {
                if (cells[i].column() != cells[j].column()) {
                    continue;
                }
                int[] a1 = anchors[i];
                int[] a2 = anchors[j];
                int k = 0;
                while (k < a1.length && k < a2.length && a1[k] == a2[k]) {
                    k++;
                }
                int e1 = k < a1.length ? a1[k] : -1;
                int e2 = k < a2.length ? a2[k] : -1;
                boolean overlap;
                if (e1 == -1 && e2 == -1) {
                    overlap = cells[i].row() == cells[j].row();
                } else if (e1 != -1 && e2 != -1) {
                    overlap = minRow[e1] == minRow[e2] && maxRow[e1] == maxRow[e2];
                } else if (e1 != -1) {
                    overlap = cells[j].row() >= minRow[e1] && cells[j].row() <= maxRow[e1];
                } else {
                    overlap = cells[i].row() >= minRow[e2] && cells[i].row() <= maxRow[e2];
                }
                if (overlap) {
                    step7[j] = new ExpectedProblem(cells[j].id(), cells[i].id(), ReportInvalidReason.CELLS_OVERLAP);
                    break;
                }
            }
        }
        List<ExpectedProblem> result = new ArrayList<>();
        for (ExpectedProblem p : step7) {
            if (p != null) {
                result.add(p);
            }
        }
        return result;
    }

    private static boolean reachesSelf(int start, int[] parent, Cell[] cells) {
        int seen = 0;
        int cur = parent[start];
        while (cur != -1 && cells[cur].expand() == Expand.DOWN) {
            if (cur == start) {
                return true;
            }
            int bit = 1 << cur;
            if ((seen & bit) != 0) {
                return false;
            }
            seen |= bit;
            cur = parent[cur];
        }
        return false;
    }

    private static int findDetailAncestor(int start, int[] parent, Cell[] cells) {
        int seen = 1 << start;
        int cur = parent[start];
        while (cur != -1 && cells[cur].expand() == Expand.DOWN) {
            if (cells[cur].content() instanceof Detail) {
                return cur;
            }
            int bit = 1 << cur;
            if ((seen & bit) != 0) {
                return -1;
            }
            seen |= bit;
            cur = parent[cur];
        }
        return -1;
    }

    // ---- vertical layout simulator (架构 §2.15.5) to confirm zero collisions -----------------------

    /** Simulates vertical expansion when every expander has {@code copiesPerExpander} values and asserts zero collisions. */
    private static void simulateAndCheckZeroCollisions(Cell[] cells, Parents parents, int copiesPerExpander) {
        Set<Long> occupied = new HashSet<>();
        Map<String, Integer> copies = new HashMap<>();
        layoutScope(null, 1, 3, 1, cells, parents, copiesPerExpander, occupied, copies);

        if (copiesPerExpander > 0) {
            for (Cell cell : cells) {
                int expectedCopies = 1;
                for (int k = 0; k < parents.anchors(cell.id()).size(); k++) {
                    expectedCopies *= copiesPerExpander;
                }
                assertThat(copies.getOrDefault(cell.id(), 0))
                        .as("copy count of %s in %s", cell.id(), List.of(cells))
                        .isEqualTo(expectedCopies);
            }
        }
    }

    /**
     * Lays out template rows {@code [fromRow, toRow]} for one copy of {@code scopeParent} (null = root).
     *
     * @return the number of result rows occupied by this scope
     */
    private static int layoutScope(Cell scopeParent, int fromRow, int toRow, int startResultRow, Cell[] cells,
            Parents parents, int copiesPerExpander, Set<Long> occupied, Map<String, Integer> copyCounts) {
        // Direct child blocks of scopeParent, grouped into segments by their [startRow, endRow] (disjoint by BLOCKS_OVERLAP).
        List<Parents.Block> directBlocks = new ArrayList<>();
        for (Parents.Block b : parents.blocks()) {
            Cell p = parents.leftParent(b.expander().id());
            boolean sameScope = scopeParent == null ? p == null : (p != null && p.id().equals(scopeParent.id()));
            if (sameScope) {
                directBlocks.add(b);
            }
        }
        // Group blocks with identical [startRow, endRow] into segments sorted by startRow.
        Map<Integer, List<Parents.Block>> segmentsByStart = new HashMap<>();
        for (Parents.Block b : directBlocks) {
            segmentsByStart.computeIfAbsent(b.startRow(), ignored -> new ArrayList<>()).add(b);
        }
        List<List<Parents.Block>> segments = segmentsByStart.values().stream()
                .sorted(Comparator.comparingInt(list -> list.getFirst().startRow()))
                .toList();

        // Outer cells belonging directly to this scope: cells whose leftParent is scopeParent and are NOT expanders,
        // plus scopeParent itself (if non-null).
        List<Cell> scopeCells = new ArrayList<>();
        if (scopeParent != null) {
            scopeCells.add(scopeParent);
        }
        for (Cell c : cells) {
            if (c.expand() == Expand.DOWN) {
                continue;
            }
            Cell p = parents.leftParent(c.id());
            boolean sameScope = scopeParent == null ? p == null : (p != null && p.id().equals(scopeParent.id()));
            if (sameScope) {
                scopeCells.add(c);
            }
        }

        int cursorResultRow = startResultRow;
        int row = fromRow;
        int segIdx = 0;
        while (row <= toRow) {
            if (segIdx < segments.size() && segments.get(segIdx).getFirst().startRow() == row) {
                List<Parents.Block> segBlocks = segments.get(segIdx++);
                int segStart = segBlocks.getFirst().startRow();
                int segEnd = segBlocks.getFirst().endRow();

                int maxHeight = 1;
                // Expand each parallel block in this segment.
                for (Parents.Block b : segBlocks) {
                    if (copiesPerExpander == 0) {
                        maxHeight = Math.max(maxHeight, 1);
                    } else {
                        int blockCursor = cursorResultRow;
                        for (int copy = 0; copy < copiesPerExpander; copy++) {
                            int h = layoutScope(b.expander(), segStart, segEnd, blockCursor, cells, parents,
                                    copiesPerExpander, occupied, copyCounts);
                            blockCursor += h;
                        }
                        maxHeight = Math.max(maxHeight, blockCursor - cursorResultRow);
                    }
                }

                // Place outer cells whose template row falls inside [segStart, segEnd].
                Map<Integer, List<Cell>> outerByCol = new HashMap<>();
                for (Cell c : scopeCells) {
                    if (c.row() >= segStart && c.row() <= segEnd) {
                        outerByCol.computeIfAbsent(c.column(), ignored -> new ArrayList<>()).add(c);
                    }
                }
                for (List<Cell> colCells : outerByCol.values()) {
                    if (colCells.size() == 1 && !parents.anchors(colCells.getFirst().id()).isEmpty()) {
                        // Single anchored outer cell merges the entire segment height.
                        Cell c = colCells.getFirst();
                        for (int r = cursorResultRow; r < cursorResultRow + maxHeight; r++) {
                            claim(occupied, r, c.column(), c, cells);
                        }
                        copyCounts.merge(c.id(), 1, Integer::sum);
                    } else {
                        // Unmerged (multiple outer cells in column, or anchorless text cell): placed by template row
                        // offset inside the first copy (exact alignment row when copies=0 needs height >= offset+1).
                        for (Cell c : colCells) {
                            int offset = c.row() - segStart;
                            maxHeight = Math.max(maxHeight, offset + 1);
                            claim(occupied, cursorResultRow + offset, c.column(), c, cells);
                            copyCounts.merge(c.id(), 1, Integer::sum);
                        }
                    }
                }
                cursorResultRow += maxHeight;
                row = segEnd + 1;
            } else {
                // Template row outside any child segment occupies 1 result row.
                for (Cell c : scopeCells) {
                    if (c.row() == row) {
                        claim(occupied, cursorResultRow, c.column(), c, cells);
                        copyCounts.merge(c.id(), 1, Integer::sum);
                    }
                }
                cursorResultRow++;
                row++;
            }
        }
        return cursorResultRow - startResultRow;
    }

    private static void claim(Set<Long> occupied, int resultRow, int col, Cell cell, Cell[] templateCells) {
        long key = (((long) resultRow) << 32) | (col & 0xffffffffL);
        assertThat(occupied.add(key))
                .as("Collision at result row %d col %d placing %s in template %s",
                        resultRow, col, cell.id(), List.of(templateCells))
                .isTrue();
    }

    // ---- builders ----------------------------------------------------------------------------------

    private static Cell buildCell(String id, int pos, Kind kind, Parent parent) {
        return cell(id, pos / 3 + 1, pos % 3 + 1, kind, kind.validExpand(), parent);
    }

    private static Cell cell(String id, int row, int col, Kind kind, Expand expand, Parent parent) {
        return new Cell(id, row, col, expand, parent, kind.content());
    }

    private static Parent parentOf(int code) {
        return switch (code) {
            case -2 -> Parent.AUTO;
            case -1 -> new Parent(Mode.NONE, null);
            default -> new Parent(Mode.CELL, "c" + code);
        };
    }

    private static int indexOf(Cell[] cells, String id) {
        for (int i = 0; i < cells.length; i++) {
            if (cells[i].id().equals(id)) {
                return i;
            }
        }
        throw new AssertionError("Unknown cell id " + id);
    }

    private static final class Stats {
        int total;
        int accepted;
        int rejected;
        int textFollowedRight;
        final Map<ReportInvalidReason, Integer> reasons = new EnumMap<>(ReportInvalidReason.class);
    }
}
