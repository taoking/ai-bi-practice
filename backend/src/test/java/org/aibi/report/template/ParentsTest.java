package org.aibi.report.template;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.aibi.query.result.Aggregation;
import org.aibi.query.spec.SortDirection;
import org.aibi.report.template.Parents.Block;
import org.aibi.report.template.ReportTemplate.Aggregate;
import org.aibi.report.template.ReportTemplate.Cell;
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

        assertThat(parents.leftParentIds())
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

        Block blockA = parents.block("a3");
        Block blockB = parents.block("b3");
        assertThat(blockA.startRow()).isEqualTo(2);
        assertThat(blockA.endRow()).isEqualTo(5);
        assertThat(blockA.contains(4)).isTrue();
        assertThat(blockB.startRow()).isEqualTo(3);
        assertThat(blockB.endRow()).isEqualTo(3);
        assertThat(parents.block("c3")).isNull();
        assertThat(parents.blocks()).extracting(b -> b.expander().id()).containsExactly("a3", "b3");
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
}
