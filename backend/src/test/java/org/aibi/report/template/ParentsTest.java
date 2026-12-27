package org.aibi.report.template;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.aibi.query.result.Aggregation;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.spec.SortDirection;
import org.aibi.report.template.Parents.Block;
import org.aibi.report.template.ReportTemplate.Aggregate;
import org.aibi.report.template.ReportTemplate.Cell;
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

/** Default left parents (including the CR-008 §3.4 text-cell rules), anchors and blocks. */
class ParentsTest {

    private static final List<Source> ONE_SOURCE = List.of(new Source("s1", "订单", 1L, List.of()));

    private static ReportTemplate template(Cell... cells) {
        return new ReportTemplate(1, 10, 10, ONE_SOURCE, List.of(cells));
    }

    private static Cell group(String id, int row, int col, Parent parent) {
        return new Cell(id, row, col, Expand.DOWN, parent, new Group("s1", 105L, null, SortDirection.ASC));
    }

    private static Cell detail(String id, int row, int col, Parent parent) {
        return new Cell(id, row, col, Expand.DOWN, parent,
                new Detail("s1", 101L, List.of(new Sort(101L, SortDirection.ASC))));
    }

    private static Cell value(String id, int row, int col, Parent parent) {
        return new Cell(id, row, col, null, parent, new Value("s1", 107L));
    }

    private static Cell agg(String id, int row, int col, Parent parent) {
        return new Cell(id, row, col, null, parent, new Aggregate("s1", 110L, Aggregation.SUM));
    }

    private static Cell text(String id, int row, int col, Parent parent) {
        return new Cell(id, row, col, null, parent, new Text("label"));
    }

    @Test
    void autoTakesNearestDownExpanderToTheLeftOnSameRow() {
        ReportTemplate t = template(
                group("a3", 3, 1, Parent.AUTO),
                detail("b3", 3, 2, Parent.AUTO),
                value("c3", 3, 3, Parent.AUTO),
                value("d3", 3, 4, Parent.AUTO),
                group("f3", 3, 6, new Parent(Mode.NONE, null)),
                agg("g3", 3, 7, Parent.AUTO));

        Parents parents = Parents.resolve(t);

        Map<String, String> leftParents = new HashMap<>();
        for (Cell cell : t.cells()) {
            Cell parent = parents.leftParent(cell.id());
            leftParents.put(cell.id(), parent == null ? null : parent.id());
        }
        assertThat(leftParents)
                .containsEntry("a3", null)
                .containsEntry("b3", "a3")
                .containsEntry("c3", "b3")
                .containsEntry("d3", "b3")
                .containsEntry("f3", null)
                .containsEntry("g3", "f3");
    }

    @Test
    void textCellFollowsLeftDownExpanderFirstEvenWhenRightBoundHasAnotherParent() {
        ReportTemplate t = template(
                group("a2", 2, 1, Parent.AUTO),
                group("a3", 3, 1, Parent.AUTO),
                text("b3", 3, 2, Parent.AUTO),
                agg("c3", 3, 3, new Parent(Mode.CELL, "a2")));

        Parents parents = Parents.resolve(t);

        assertThat(parents.leftParent("b3").id()).isEqualTo("a3");
    }

    @Test
    void textCellFollowsNearestRightBoundWhenNothingExpandsToItsLeft() {
        // T1 style: B4 ("小计") follows D4 (parent A3); A4 also skips B4 and follows D4.
        ReportTemplate t = template(
                group("a3", 3, 1, Parent.AUTO),
                text("a4", 4, 1, Parent.AUTO),
                text("b4", 4, 2, Parent.AUTO),
                agg("d4", 4, 4, new Parent(Mode.CELL, "a3")));

        Parents parents = Parents.resolve(t);

        assertThat(parents.leftParent("a4").id()).isEqualTo("a3");
        assertThat(parents.leftParent("b4").id()).isEqualTo("a3");
    }

    /** A formula counts like a bound cell, and has a default parent like one. */
    @Test
    void textCellFollowsAFormulaToItsRight() {
        ReportTemplate t = template(
                group("a3", 3, 1, Parent.AUTO),
                new Cell("c3", 3, 3, null, Parent.AUTO, new Formula("1")),
                text("b4", 4, 2, Parent.AUTO),
                new Cell("c4", 4, 3, null, new Parent(Mode.CELL, "a3"), new Formula("1")),
                agg("d4", 4, 4, new Parent(Mode.NONE, null)));

        Parents parents = Parents.resolve(t);

        assertThat(parents.leftParent("c3").id()).isEqualTo("a3");
        assertThat(parents.leftParent("b4").id()).isEqualTo("a3");
    }

    @Test
    void textCellAdoptsParentInSameColumnAndIgnoresParentToItsRight() {
        // D4 (col 4) follows F4 whose parent is D3 (col 4 -> same column, adopted).
        // C4 (col 3) follows F4 whose parent is D3 (col 4 -> to the right of C4, NOT adopted).
        ReportTemplate t = template(
                group("d3", 3, 4, new Parent(Mode.NONE, null)),
                text("c4", 4, 3, Parent.AUTO),
                text("d4", 4, 4, Parent.AUTO),
                agg("f4", 4, 6, new Parent(Mode.CELL, "d3")));

        Parents parents = Parents.resolve(t);

        assertThat(parents.leftParent("d4").id()).isEqualTo("d3");
        assertThat(parents.leftParent("c4")).isNull();
    }

    @Test
    void textCellBetweenTwoSideBySideSubtotalRowsFollowsRightBlockOnly() {
        // CR-008 §3.4 example: C4 (parent A3) on the left, D4 ("小计"), F4 (parent D3) on the right.
        ReportTemplate t = template(
                group("a3", 3, 1, Parent.AUTO),
                group("d3", 3, 4, new Parent(Mode.NONE, null)),
                agg("c4", 4, 3, new Parent(Mode.CELL, "a3")),
                text("d4", 4, 4, Parent.AUTO),
                agg("f4", 4, 6, new Parent(Mode.CELL, "d3")));

        Parents parents = Parents.resolve(t);

        assertThat(parents.leftParent("d4").id()).isEqualTo("d3");
    }

    @Test
    void textCellSkipsTextCellsToItsRightAndChecksNearestBoundCellOnly() {
        // A4 (AUTO) sees B4 (TEXT, manual parent A3) and C4 (AGG, NONE) -> must skip B4 and take C4's parent (null).
        // F4 (AUTO) has no bound cell to its right -> null.
        ReportTemplate t = template(
                group("a3", 3, 1, Parent.AUTO),
                text("a4", 4, 1, Parent.AUTO),
                text("b4", 4, 2, new Parent(Mode.CELL, "a3")),
                agg("c4", 4, 3, new Parent(Mode.NONE, null)),
                text("f4", 4, 6, Parent.AUTO));

        Parents parents = Parents.resolve(t);

        assertThat(parents.leftParent("a4")).isNull();
        assertThat(parents.leftParent("b4").id()).isEqualTo("a3");
        assertThat(parents.leftParent("f4")).isNull();
    }

    @Test
    void manualParentOnTextCellIsNotOverriddenByDefaultRule() {
        ReportTemplate t = template(
                group("a3", 3, 1, Parent.AUTO),
                text("b3", 3, 2, new Parent(Mode.NONE, null)),
                text("b4", 4, 2, new Parent(Mode.NONE, null)),
                agg("d4", 4, 4, new Parent(Mode.CELL, "a3")));

        Parents parents = Parents.resolve(t);

        assertThat(parents.leftParent("b3")).isNull();
        assertThat(parents.leftParent("b4")).isNull();
    }

    @Test
    void anchorsAndBlocksSpanAllDescendantsIncludingRowsAboveAndTextCells() {
        // A3 (row 3) -> B3 (row 3), D5 (row 5), and a text cell C2 (row 2) manually parented to A3.
        ReportTemplate t = template(
                text("c2", 2, 3, new Parent(Mode.CELL, "a3")),
                group("a3", 3, 1, Parent.AUTO),
                detail("b3", 3, 2, Parent.AUTO),
                value("c3", 3, 3, Parent.AUTO),
                agg("d5", 5, 4, new Parent(Mode.CELL, "a3")),
                agg("d6", 6, 4, Parent.AUTO));

        Parents parents = Parents.resolve(t);

        assertThat(parents.anchors("a3")).extracting(Cell::id).containsExactly("a3");
        assertThat(parents.anchors("b3")).extracting(Cell::id).containsExactly("a3", "b3");
        assertThat(parents.anchors("c3")).extracting(Cell::id).containsExactly("a3", "b3");
        assertThat(parents.anchors("d5")).extracting(Cell::id).containsExactly("a3");
        assertThat(parents.anchors("d6")).isEmpty();

        Block blockA = parents.block(Axis.ROWS, "a3");
        Block blockB = parents.block(Axis.ROWS, "b3");
        assertThat(blockA.first()).isEqualTo(2);
        assertThat(blockA.last()).isEqualTo(5);
        assertThat(blockA.contains(4, 4)).isTrue();
        assertThat(blockB.first()).isEqualTo(3);
        assertThat(blockB.last()).isEqualTo(3);
        assertThat(parents.block(Axis.ROWS, "c3")).isNull();
        assertThat(parents.blocks(Axis.ROWS)).extracting(b -> b.expander().id()).containsExactly("a3", "b3");
    }

    @Test
    void resolveRejectsParentCycleInsteadOfLoopingForever() {
        ReportTemplate selfCycle = template(group("a1", 1, 1, new Parent(Mode.CELL, "a1")));
        assertThatThrownBy(() -> Parents.resolve(selfCycle))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("a1");

        ReportTemplate mutualCycle = template(
                group("a1", 1, 1, new Parent(Mode.CELL, "b1")),
                group("b1", 1, 2, new Parent(Mode.CELL, "a1")));
        assertThatThrownBy(() -> Parents.resolve(mutualCycle))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ---- up parents ---------------------------------------------------------------------------------

    private static Cell right(String id, int row, int col, Parent upParent) {
        return new Cell(id, row, col, null, null, Expand.RIGHT, Parent.AUTO, upParent, null,
                new Group("s1", 102L, TimeGrain.QUARTER, SortDirection.ASC));
    }

    private static String upParent(Parents parents, String id) {
        Cell parent = parents.upParent(id);
        return parent == null ? null : parent.id();
    }

    @Test
    void autoTakesNearestRightExpanderAboveInTheSameColumn() {
        Parents parents = Parents.resolve(template(
                right("c1", 1, 3, Parent.AUTO),
                right("c2", 2, 3, Parent.AUTO),
                agg("c4", 4, 3, Parent.AUTO),
                agg("d4", 4, 4, Parent.AUTO),
                text("c5", 5, 3, Parent.AUTO)));

        assertThat(upParent(parents, "c1")).isNull();
        assertThat(upParent(parents, "c2")).isEqualTo("c1");
        assertThat(upParent(parents, "c4")).isEqualTo("c2");
        assertThat(upParent(parents, "d4")).isNull();
        assertThat(upParent(parents, "c5")).isEqualTo("c2");
        assertThat(parents.anchors("c4")).extracting(Cell::id).containsExactly("c1", "c2");
        assertThat(parents.block(Axis.COLUMNS, "c1").first()).isEqualTo(3);
    }

    @Test
    void textFollowsTheUpParentOfTheNearestBoundCellBelow() {
        Cell d4 = new Cell("d4", 4, 4, null, null, null, Parent.AUTO, new Parent(Mode.CELL, "c2"), null,
                new Aggregate("s1", 110L, Aggregation.SUM));
        Parents parents = Parents.resolve(template(
                text("d1", 1, 4, Parent.AUTO),
                right("c2", 2, 3, Parent.AUTO),
                text("d2", 2, 4, Parent.AUTO),
                text("d3", 3, 4, Parent.AUTO),
                d4,
                text("d5", 5, 4, Parent.AUTO)));

        // d1 is above the parent of d4, d5 has nothing bound below.
        assertThat(upParent(parents, "d1")).isNull();
        assertThat(upParent(parents, "d2")).isEqualTo("c2");
        assertThat(upParent(parents, "d3")).isEqualTo("c2");
        assertThat(upParent(parents, "d5")).isNull();
    }

    @Test
    void downExpandersAndValuesOfDetailsGetNoUpParentByDefault() {
        Parents parents = Parents.resolve(template(
                right("b1", 1, 2, Parent.AUTO),
                right("c1", 1, 3, Parent.AUTO),
                right("d1", 1, 4, Parent.AUTO),
                detail("b3", 3, 2, Parent.AUTO),
                value("c3", 3, 3, Parent.AUTO),
                value("d4", 4, 4, Parent.AUTO)));

        assertThat(upParent(parents, "b3")).isNull();
        assertThat(upParent(parents, "c3")).isNull();
        assertThat(upParent(parents, "d4")).isEqualTo("d1");
        // Nor does a RIGHT expander get a left parent.
        assertThat(parents.leftParent("c1")).isNull();
    }

    /** Only the top left corner of a merged cell counts for the defaults, all of it for the block. */
    @Test
    void mergedCellsWidenTheBlock() {
        Parents parents = Parents.resolve(template(
                new Cell("c1", 1, 3, 1, 2, Expand.RIGHT, Parent.AUTO, Parent.AUTO, null,
                        new Group("s1", 102L, TimeGrain.QUARTER, SortDirection.ASC)),
                agg("c2", 2, 3, Parent.AUTO),
                agg("d2", 2, 4, Parent.AUTO)));

        assertThat(upParent(parents, "c2")).isEqualTo("c1");
        assertThat(upParent(parents, "d2")).isNull();
        assertThat(parents.block(Axis.COLUMNS, "c1").first()).isEqualTo(3);
        assertThat(parents.block(Axis.COLUMNS, "c1").last()).isEqualTo(4);
    }
}
