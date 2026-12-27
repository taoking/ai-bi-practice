package org.aibi.report.render;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.aibi.common.error.ApiException;
import org.aibi.query.result.Aggregation;
import org.aibi.query.spec.SortDirection;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.report.template.Parents;
import org.aibi.report.template.ReportTemplate;
import org.aibi.report.template.ReportTemplate.Aggregate;
import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.ReportTemplate.CellStyle;
import org.aibi.report.template.ReportTemplate.ColumnWidth;
import org.aibi.report.template.ReportTemplate.Content;
import org.aibi.report.template.ReportTemplate.Expand;
import org.aibi.report.template.ReportTemplate.Group;
import org.aibi.report.template.ReportTemplate.LiteralPart;
import org.aibi.report.template.ReportTemplate.NumberFormat;
import org.aibi.report.template.ReportTemplate.NumberFormatType;
import org.aibi.report.template.ReportTemplate.Parent;
import org.aibi.report.template.ReportTemplate.Parent.Mode;
import org.aibi.report.template.ReportTemplate.Source;
import org.aibi.report.template.ReportTemplate.Text;
import org.aibi.report.template.ReportTemplate.TextAlign;
import org.aibi.report.template.ReportTooLargeDetails;
import org.aibi.report.template.ReportTooLargeDetails.Limit;
import org.aibi.report.template.TemplateValidator;
import org.aibi.report.template.Templates;
import org.junit.jupiter.api.Test;

/**
 * Layout to the right, in both directions at once, and of merged cells (架构 §2.15.5). A cell of the result is written
 * {@code <name> <value> <rows>x<columns>}, the name as in a spreadsheet and the size only when there is more than one.
 * Group {@code g} has the values g1, g2, ...; the value of an aggregate are the numbers of its groups, rows first.
 */
class ReportCrossLayoutTest {

    private static final Instant NOW = Instant.parse("2026-12-26T00:00:00Z");
    private static final Map<Long, DatasetLookup.Dataset> DATASETS = Templates.fixtureDatasets();
    private static final Parent NONE = new Parent(Mode.NONE, null);

    @Test
    void crosstabWithSubtotalsAndTotals() {
        // Two regions with 2 and 1 cities, three quarters.
        ReportTemplate t2 = Templates.normalized(Templates.sample("valid", "t2-crosstab.json").template());
        Data data = new Data().group("c-a3", 2).group("c-b3", parents -> parents[0] == 1 ? 2 : 1).group("c-c2", 3);

        ReportResult result = layout(t2, data);

        assertThat(result.rowCount()).isEqualTo(2 + 3 + 2 + 1);
        assertThat(result.columnCount()).isEqualTo(2 + 3 + 1);
        assertThat(describe(result)).containsExactly(
                "A1 各区域、城市分季度销售额 1x6",
                "A2 区域", "B2 城市", "C2 c-c21", "D2 c-c22", "E2 c-c23", "F2 合计",
                "A3 c-a31 2x1", "B3 c-b31", "C3 [1, 1, 1]", "D3 [1, 1, 2]", "E3 [1, 1, 3]", "F3 [1, 1]",
                "B4 c-b32", "C4 [1, 2, 1]", "D4 [1, 2, 2]", "E4 [1, 2, 3]", "F4 [1, 2]",
                "B5 小计", "C5 [1, 1]", "D5 [1, 2]", "E5 [1, 3]", "F5 [1]",
                "A6 c-a32", "B6 c-b31", "C6 [2, 1, 1]", "D6 [2, 1, 2]", "E6 [2, 1, 3]", "F6 [2, 1]",
                "B7 小计", "C7 [2, 1]", "D7 [2, 2]", "E7 [2, 3]", "F7 [2]",
                "A8 总计", "C8 [1]", "D8 [2]", "E8 [3]", "F8 []");
        assertThat(result.columnWidths()).isNull();
    }

    @Test
    void crosstabWithoutDataKeepsOneBlankRowAndColumn() {
        ReportTemplate t2 = Templates.normalized(Templates.sample("valid", "t2-crosstab.json").template());

        ReportResult result = layout(t2, new Data().group("c-a3", 0).group("c-b3", 0).group("c-c2", 0));

        assertThat(result.rowCount()).isEqualTo(4);
        assertThat(result.columnCount()).isEqualTo(4);
        assertThat(describe(result)).containsExactly("A1 各区域、城市分季度销售额 1x4", "A2 区域", "B2 城市", "D2 合计",
                "A4 总计", "D4 []");
    }

    /** D1 and D7 are in the columns of the quarters but of none of them: once, above and below the first "订单数". */
    @Test
    void textsWithoutAnUpParentAppearOnceAndTwoMeasuresRepeatTogether() {
        ReportTemplate template = Templates.normalized(
                Templates.sample("valid", "t2-with-text-and-submetrics.json").template());

        ReportResult result = layout(template, new Data().group("c-a4", 1).group("c-c2", 2));

        assertThat(result.columnCount()).isEqualTo(6);
        assertThat(describe(result)).containsExactly(
                "A1 各区域季度指标 1x2", "D1 单位：元",
                "A2 区域 2x1", "C2 c-c21 1x2", "E2 c-c22 1x2",
                "C3 销售额", "D3 订单数", "E3 销售额", "F3 订单数",
                "A4 c-a41", "C4 [1, 1]", "D4 [1, 1]", "E4 [1, 2]", "F4 [1, 2]",
                "A5 总计", "C5 [1]", "D5 [1]", "E5 [2]", "F5 [2]",
                "D7 制表人：报表组");
    }

    /** The mirror image of a group over its details. */
    @Test
    void outerGroupIsMergedOverTheInnerOneAndItsTotalColumn() {
        ReportResult result = layout(template(3, 3,
                group("y", 1, 1, Expand.RIGHT),
                group("q", 2, 1, Expand.RIGHT),
                child(text("sum", 2, 2), null, "y"),
                child(aggregate("a", 3, 1), null, "q"),
                child(aggregate("b", 3, 2), null, "y"),
                aggregate("c", 3, 3)),
                new Data().group("y", 2).group("q", parents -> 3 - parents[0]));

        assertThat(describe(result)).containsExactly(
                "A1 y1 1x2", "D1 y2",
                "A2 q1", "B2 q2", "C2 sum", "D2 q1", "E2 sum",
                "A3 [1, 1]", "B3 [1, 2]", "C3 [1]", "D3 [2, 1]", "E3 [2]", "F3 []");
    }

    /** A block 2 rows high in each of 2 groups; the merged label goes along with it, the plain one does not. */
    @Test
    void mergedCellStretchesWithTheBlocksInIt() {
        ReportResult result = layout(template(4, 3,
                merged(text("all", 1, 1), 4, 1),
                group("g", 2, 2, Expand.DOWN),
                child(aggregate("a", 2, 3), "g", null),
                child(text("foot", 3, 2), "g", null),
                text("end", 4, 2)),
                new Data().group("g", 3));

        assertThat(describe(result)).containsExactly("A1 all 8x1",
                "B2 g1", "C2 [1]", "B3 foot", "B4 g2", "C4 [2]", "B5 foot", "B6 g3", "C6 [3]", "B7 foot", "B8 end");
    }

    /** Exactly the rows of the block, and no anchor needed although it is not a text. */
    @Test
    void mergedCellAroundABlockIsOneTotalForAllCopies() {
        ReportResult result = layout(template(2, 3,
                group("g", 1, 1, Expand.DOWN),
                child(text("t", 2, 1), "g", null),
                child(merged(aggregate("total", 1, 2), 2, 2), "NONE", null)),
                new Data().group("g", 2));

        assertThat(describe(result)).containsExactly("A1 g1", "B1 [] 4x2", "A2 t", "A3 g2", "A4 t");
    }

    @Test
    void mergedCellOfABlockRepeatsWithItAndStretchesOverTheInnerOne() {
        ReportResult result = layout(template(3, 3,
                merged(group("g", 1, 1, Expand.DOWN), 3, 1),
                child(group("d", 2, 2, Expand.DOWN), "g", null),
                child(merged(text("m", 2, 3), 2, 1), "g", null)),
                new Data().group("g", 2).group("d", parents -> parents[0] + 1));

        assertThat(describe(result)).containsExactly("A1 g1 4x1", "B2 d1", "C2 m 3x1", "B3 d2",
                "A5 g2 5x1", "B6 d1", "C6 m 4x1", "B7 d2", "B8 d3");
    }

    /** A merged text in a block without being of it appears once, in the first copy; the same as one not merged. */
    @Test
    void mergedTextInsideABlockAppearsOnceInTheFirstCopy() {
        Cell[] cells = {
                group("g", 1, 1, Expand.DOWN),
                child(text("t", 3, 1), "g", null),
                child(merged(text("m", 2, 2), 2, 1), "NONE", null)};

        assertThat(describe(layout(template(3, 2, cells), new Data().group("g", 2))))
                .containsExactly("A1 g1", "B2 m 2x1", "A3 t", "A4 g2", "A6 t");
        // Without a copy the block gets as high as needed for it.
        ReportResult empty = layout(template(3, 2, cells), new Data().group("g", 0));
        assertThat(empty.rowCount()).isEqualTo(3);
        assertThat(describe(empty)).containsExactly("B2 m 2x1");
    }

    /**
     * Two blocks side by side: 3 rows a copy, and 5 as the inner group of the second has 3 values. What appears once goes
     * into the first copy of the block before it, merged (m) or not (p); p0 has none before it and takes the next one.
     */
    private static final Cell[] SIDE_BY_SIDE = {
            child(text("p0", 3, 1), "NONE", null),
            group("g", 1, 2, Expand.DOWN),
            child(text("g-second", 2, 2), "g", null),
            child(text("g-third", 3, 2), "g", null),
            child(merged(text("m1", 2, 3), 2, 1), "NONE", null),
            child(text("p1", 2, 4), "NONE", null),
            child(group("h", 1, 5, Expand.DOWN), "NONE", null),
            child(text("h-second", 2, 5), "h", null),
            child(text("h-third", 3, 5), "h", null),
            child(group("d", 1, 6, Expand.DOWN), "h", null),
            child(merged(text("m2", 2, 7), 2, 1), "NONE", null),
            child(text("p2", 2, 8), "NONE", null)};

    @Test
    void whatAppearsOnceGoesIntoTheNearestBlockOnTheLeft() {
        ReportResult result = layout(template(3, 8, SIDE_BY_SIDE),
                new Data().group("g", 2).group("h", 2).group("d", 3));

        assertThat(describe(result)).filteredOn(cell -> cell.matches(".* (p\\d|m\\d|g-second|h-second)( .*)?"))
                .containsExactly("B2 g-second", "C2 m1 2x1", "D2 p1", "A3 p0",
                        "E4 h-second", "G4 m2 2x1", "H4 p2", "B5 g-second", "E9 h-second");
    }

    /** The same with rows and columns swapped. */
    @Test
    void whatAppearsOnceGoesIntoTheNearestBlockAbove() {
        ReportResult result = layout(
                template(8, 3, Arrays.stream(SIDE_BY_SIDE).map(ReportCrossLayoutTest::swapped).toArray(Cell[]::new)),
                new Data().group("g", 2).group("h", 2).group("d", 3));

        assertThat(describe(result)).filteredOn(cell -> cell.matches(".* (p\\d|m\\d|g-second|h-second)( .*)?"))
                .containsExactly("C1 p0", "B2 g-second", "E2 g-second", "B3 m1 1x2", "B4 p1",
                        "D5 h-second", "I5 h-second", "D7 m2 1x2", "D8 p2");
    }

    /** Merged over all copies both ways, "x" and "y" would cover each other. */
    @Test
    void twoCellsOnADiagonalOfTheSameBlocksAreNotMerged() {
        ReportResult result = layout(template(4, 4,
                group("g", 2, 1, Expand.DOWN),
                child(group("d", 2, 2, Expand.DOWN), "g", null),
                child(text("under", 3, 2), "d", null),
                group("r", 1, 3, Expand.RIGHT),
                child(group("q", 4, 3, Expand.RIGHT), null, "r"),
                child(text("right", 4, 4), null, "q"),
                child(aggregate("x", 2, 3), "g", "r"),
                child(aggregate("y", 3, 4), "g", "r")),
                new Data().group("g", 1).group("d", 2).group("r", 1).group("q", 2));

        assertThat(describe(result)).contains("C2 [1, 1]", "D3 [1, 1]", "A2 g1 4x1", "C1 r1 1x4");
    }

    @Test
    void rowsAndColumnsOfAnOuterCellMergeIndependently() {
        ReportResult result = layout(template(3, 3,
                group("g", 2, 1, Expand.DOWN),
                child(group("d", 2, 2, Expand.DOWN), "g", null),
                group("r", 1, 3, Expand.RIGHT),
                child(group("q", 3, 3, Expand.RIGHT), null, "r"),
                child(aggregate("x", 2, 3), "g", "r")),
                new Data().group("g", 2).group("d", 2).group("r", 1).group("q", 3));

        assertThat(describe(result)).contains("C2 [1, 1] 2x3", "C4 [2, 1] 2x3");
    }

    @Test
    void widthsFollowTheirTemplateColumn() {
        ReportTemplate template = withWidths(template(2, 4,
                merged(group("r", 1, 2, Expand.RIGHT), 1, 2),
                child(aggregate("a", 2, 2), null, "r"),
                child(aggregate("b", 2, 3), null, "r"),
                text("t", 2, 4)), new ColumnWidth(1, 90), new ColumnWidth(3, 130));

        assertThat(layout(template, new Data().group("r", 3)).columnWidths())
                .containsExactly(90, null, 130, null, 130, null, 130, null);
        // The one column left for the empty block is its first.
        assertThat(layout(template, new Data().group("r", 0)).columnWidths()).containsExactly(90, null, null);
    }

    /** One above the other in columns B and C: as B, C and as B, B, B, C. The upper one has the say as far as it goes. */
    @Test
    void widthsAreThoseOfTheFirstBlockThatReachesTheColumn() {
        ColumnWidth[] widths = {new ColumnWidth(2, 50), new ColumnWidth(3, 60)};
        Data data = new Data().group("short", 1).group("long", 1).group("inner", 3);

        ReportTemplate shortFirst = template(3, 3,
                merged(group("short", 1, 2, Expand.RIGHT), 1, 2),
                child(group("long", 2, 2, Expand.RIGHT), null, "NONE"),
                child(group("inner", 3, 2, Expand.RIGHT), null, "long"),
                child(text("u", 3, 3), null, "long"));
        assertThat(layout(withWidths(shortFirst, widths), data).columnWidths()).containsExactly(null, 50, 60, 50, 60);

        ReportTemplate longFirst = template(3, 3,
                group("long", 1, 2, Expand.RIGHT),
                child(group("inner", 2, 2, Expand.RIGHT), null, "long"),
                child(text("u", 2, 3), null, "long"),
                child(merged(group("short", 3, 2, Expand.RIGHT), 1, 2), null, "NONE"));
        assertThat(layout(withWidths(longFirst, widths), data).columnWidths()).containsExactly(null, 50, 50, 50, 60);
    }

    @Test
    void stylesOfTheTemplateAreShared() {
        CellStyle percent = new CellStyle(new NumberFormat(NumberFormatType.PERCENT, 1, null), TextAlign.RIGHT);
        ReportResult result = layout(template(1, 3,
                styled(text("a", 1, 1), percent), styled(text("b", 1, 2), percent), text("c", 1, 3)), new Data());

        assertThat(result.cells()).extracting(ReportResult.Cell::style).containsExactly(0, 0, 1);
        assertThat(result.styles().getFirst().numberFormat()).isEqualTo(percent.numberFormat());
        assertThat(result.styles().getFirst().align()).isEqualTo(TextAlign.RIGHT);
        assertThat(result.styles().get(1).numberFormat()).isNull();
    }

    // ---- limits: all of them before a cell is made --------------------------------------------------

    @Test
    void columnsAreCountedBeforeAnyCellAndBeforeTheRows() {
        ReportTemplate template = template(2, 2, text("t", 1, 1), group("r", 1, 2, Expand.RIGHT),
                group("g", 2, 1, Expand.DOWN), child(aggregate("a", 2, 2), "g", "r"));

        assertThat(layout(template, new Data().group("r", 199).group("g", 1)).columnCount()).isEqualTo(200);
        assertTooLarge(template, new Data().group("r", 200).group("g", 1_000_000).failOnValues(), Map.of(),
                Limit.RESULT_COLUMNS, 200);
    }

    /** Each inner group again for each outer one: a million times a million columns would overflow an int. */
    @Test
    void nestedGroupsStopAtTheLimitInsteadOfOverflowing() {
        ReportTemplate template = template(3, 1, group("r", 1, 1, Expand.RIGHT),
                child(group("q", 2, 1, Expand.RIGHT), null, "r"), text("t", 3, 1));

        assertTooLarge(template, new Data().group("r", 1_000_000).group("q", 1_000_000).failOnValues(), Map.of(),
                Limit.RESULT_COLUMNS, 200);
    }

    @Test
    void cellsAreRowsTimesColumns() {
        ReportTemplate template = template(2, 2, group("r", 1, 2, Expand.RIGHT), group("g", 2, 1, Expand.DOWN),
                child(aggregate("a", 2, 2), "g", "r"));

        assertThat(layout(template, new Data().group("r", 99).group("g", 999)).rowCount()).isEqualTo(1000);
        assertTooLarge(template, new Data().group("r", 99).group("g", 1000).failOnValues(), Map.of(),
                Limit.RESULT_CELLS, 100_000);
        assertTooLarge(template, new Data().group("r", 99).group("g", 50_000_000).failOnValues(), Map.of(),
                Limit.RESULT_CELLS, 100_000);
    }

    @Test
    void interpolatedTextCountsForEveryRowAndEveryColumn() {
        ReportTemplate template = template(2, 2, group("r", 1, 2, Expand.RIGHT), group("g", 2, 1, Expand.DOWN),
                child(new Cell("t", 2, 2, null, Parent.AUTO, new Text("", List.of(new LiteralPart("x")))), "g", "r"));
        Data data = new Data().group("r", 10).group("g", 100);

        // 10 × 100 copies of 10,000 characters are exactly the limit.
        assertThat(layout(template, data, Map.of("t", "x".repeat(10_000))).cells()).hasSize(10 + 100 + 1000);
        assertTooLarge(template, data.failOnValues(), Map.of("t", "x".repeat(10_001)), Limit.RESULT_TEXT_LENGTH,
                10_000_000);
        // 199 × 502 × 43,200 characters: more than an int can hold.
        assertTooLarge(template, new Data().group("r", 199).group("g", 499).failOnValues(),
                Map.of("t", "x".repeat(43_200)), Limit.RESULT_TEXT_LENGTH, 10_000_000);
    }

    private static void assertTooLarge(ReportTemplate template, Data data, Map<String, String> texts, Limit limit,
            int max) {
        ApiException refused = catchThrowableOfType(ApiException.class, () -> layout(template, data, texts));
        assertThat(refused).isNotNull();
        assertThat(refused.details()).isEqualTo(new ReportTooLargeDetails(limit, max, null));
    }

    // ---- helpers -----------------------------------------------------------------------------------

    private static ReportResult layout(ReportTemplate template, Data data) {
        return layout(template, data, Map.of());
    }

    private static ReportResult layout(ReportTemplate template, Data data, Map<String, String> texts) {
        Parents parents = TemplateValidator.validate(template, DATASETS);
        return ReportLayout.layout(template, parents, List.of(), data, DATASETS, texts, 100_000, NOW);
    }

    private static List<String> describe(ReportResult result) {
        return result.cells().stream().map(cell -> {
            int rows = cell.rowSpan() == null ? 1 : cell.rowSpan();
            int columns = cell.columnSpan() == null ? 1 : cell.columnSpan();
            return (char) ('A' + cell.column() - 1) + "" + cell.row() + " " + cell.value()
                    + (rows * columns == 1 ? "" : " " + rows + "x" + columns);
        }).collect(Collectors.toList());
    }

    private static ReportTemplate template(int rows, int columns, Cell... cells) {
        return new ReportTemplate(1, rows, columns, List.of(new Source("s1", "订单", 1L, List.of())), List.of(cells));
    }

    private static ReportTemplate withWidths(ReportTemplate t, ColumnWidth... widths) {
        return new ReportTemplate(1, t.rowCount(), t.columnCount(), List.of(), List.of(widths), t.sources(), t.cells());
    }

    private static Cell cell(String id, int row, int column, Expand expand, Content content) {
        return new Cell(id, row, column, expand, Parent.AUTO, content);
    }

    private static Cell group(String id, int row, int column, Expand expand) {
        return cell(id, row, column, expand, new Group("s1", 105L, null, SortDirection.ASC));
    }

    private static Cell text(String id, int row, int column) {
        return cell(id, row, column, null, new Text(id));
    }

    private static Cell aggregate(String id, int row, int column) {
        return cell(id, row, column, null, new Aggregate("s1", 110L, Aggregation.SUM));
    }

    /** With these parents: an ID, {@code "NONE"}, or {@code null} for the default. */
    private static Cell child(Cell c, String left, String up) {
        return new Cell(c.id(), c.row(), c.column(), c.rowSpan(), c.columnSpan(), c.expand(), parent(left), parent(up),
                c.style(), c.content());
    }

    private static Parent parent(String id) {
        return id == null ? Parent.AUTO : id.equals("NONE") ? NONE : new Parent(Mode.CELL, id);
    }

    private static Cell swapped(Cell c) {
        return new Cell(c.id(), c.column(), c.row(), c.columnSpan(), c.rowSpan(),
                c.expand() == null ? null : c.expand() == Expand.DOWN ? Expand.RIGHT : Expand.DOWN, c.upParent(),
                c.leftParent(), c.style(), c.content());
    }

    private static Cell merged(Cell c, int rows, int columns) {
        return new Cell(c.id(), c.row(), c.column(), rows == 1 ? null : rows, columns == 1 ? null : columns, c.expand(),
                c.leftParent(), c.upParent(), c.style(), c.content());
    }

    private static Cell styled(Cell c, CellStyle style) {
        return new Cell(c.id(), c.row(), c.column(), c.rowSpan(), c.columnSpan(), c.expand(), c.leftParent(),
                c.upParent(), style, c.content());
    }

    private interface Children {
        int count(int[] parents);
    }

    private static final class Data implements LayoutData {

        private final Map<String, Children> groups = new HashMap<>();
        private boolean failOnValues;

        Data group(String id, int count) {
            return group(id, parents -> count);
        }

        Data group(String id, Children children) {
            groups.put(id, children);
            return this;
        }

        /** Any value read is a cell of the result being made. */
        Data failOnValues() {
            failOnValues = true;
            return this;
        }

        private Object value(Object value) {
            assertThat(failOnValues).as("must fail before a value is read").isFalse();
            return value;
        }

        @Override
        public int[] groupChildren(String groupCellId, int[] parentGroupNumbers) {
            return IntStream.rangeClosed(1, groups.get(groupCellId).count(parentGroupNumbers)).toArray();
        }

        @Override
        public Object groupValue(String groupCellId, int groupNumber) {
            return value(groupCellId + groupNumber);
        }

        @Override
        public Object aggregateValue(String aggCellId, Aggregation aggregation, int[] groupNumbers) {
            return value(Arrays.toString(groupNumbers));
        }

        @Override
        public List<Object[]> detailRows(String detailCellId, int[] parentGroupNumbers) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Object detailColumnValue(String detailCellId, Object[] detailRow, String cellId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Object uniqueValue(String valueCellId, int[] groupNumbers) {
            throw new UnsupportedOperationException();
        }
    }
}
