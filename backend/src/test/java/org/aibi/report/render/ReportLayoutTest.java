package org.aibi.report.render;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.type.DataType;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.ReportRows;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.spec.SortDirection;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.report.render.ReportResult.Cell;
import org.aibi.report.render.ReportResult.Style;
import org.aibi.report.template.Parents;
import org.aibi.report.template.ReportTemplate;
import org.aibi.report.template.ReportTemplate.Aggregate;
import org.aibi.report.template.ReportTemplate.Detail;
import org.aibi.report.template.ReportTemplate.Expand;
import org.aibi.report.template.ReportTemplate.Group;
import org.aibi.report.template.ReportTemplate.Parent;
import org.aibi.report.template.ReportTemplate.Parent.Mode;
import org.aibi.report.template.ReportTemplate.Sort;
import org.aibi.report.template.ReportTemplate.Source;
import org.aibi.report.template.ReportTemplate.Text;
import org.aibi.report.template.ReportTemplate.Value;
import org.aibi.report.template.ReportTooLargeDetails;
import org.aibi.report.template.TemplateNormalizer;
import org.aibi.report.template.TemplateParser;
import org.aibi.report.template.TemplateValidator;
import org.aibi.report.template.Templates;
import org.aibi.report.template.Templates.Sample;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link ReportLayout}: samples, F4 alignment, empty blocks, outer cells, styles and size limits. */
class ReportLayoutTest {

    private static final Instant NOW = Instant.parse("2026-12-25T00:00:00Z");
    private static final Map<Long, DatasetLookup.Dataset> DATASETS = Templates.fixtureDatasets();

    @Test
    void f4TextOnceAlignsWithFirstCitySubtotalNotTemplateRowFour() {
        Sample sample = sample("t1-text-once.json");
        ReportTemplate template = TemplateNormalizer.normalize(TemplateParser.parse(sample.template()));
        Parents parents = TemplateValidator.validate(template, DATASETS);
        QueryPlan plan = QueryPlan.of(template, parents, DATASETS);

        // Two cities: "上海" with 3 detail rows, null city with 1 detail row.
        ReportRows rows = buildT1Rows(plan,
                new Object[] {"上海", null},
                List.of(
                        new ReportRows.Row(new int[] {1}, new Object[] {2L, new BigDecimal("100.50")}),
                        new ReportRows.Row(new int[] {2}, new Object[] {1L, new BigDecimal("20.00")})),
                new ReportRows.Row(new int[0], new Object[] {3L, new BigDecimal("120.50")}),
                List.of(
                        new ReportRows.Row(new int[] {1}, new Object[] {1001L, "2026-06-01", "A", new BigDecimal("30.00")}),
                        new ReportRows.Row(new int[] {1}, new Object[] {1002L, "2026-06-02", "B", new BigDecimal("40.50")}),
                        new ReportRows.Row(new int[] {1}, new Object[] {1003L, "2026-06-03", "A", new BigDecimal("30.00")}),
                        new ReportRows.Row(new int[] {2}, new Object[] {1004L, "2026-06-04", "C", new BigDecimal("20.00")})));

        ReportResult result = ReportLayout.layout(template, parents, List.of(), plan, Map.of("s1", rows), DATASETS,
                Map.of(), 100_000, false, NOW);

        // Rows: 1 title + 1 header + (3 details + 1 subtotal) + (1 detail + 1 subtotal) + 1 total = 9 rows.
        assertThat(result.rowCount()).isEqualTo(9);
        assertThat(result.columnCount()).isEqualTo(6);

        // "上海" merges rows 3..5 (rowSpan=3); null city has 1 detail row (rowSpan=null at row 7).
        Cell shanghai = cellAt(result, 3, 1);
        assertThat(shanghai.value()).isEqualTo("上海");
        assertThat(shanghai.rowSpan()).isEqualTo(3);

        Cell nullCity = cellAt(result, 7, 1);
        assertThat(nullCity.value()).isNull();
        assertThat(nullCity.rowSpan()).isNull();

        // First "小计" is at row 6 col 2; second "小计" is at row 8 col 2.
        assertThat(cellAt(result, 6, 2).value()).isEqualTo("小计");
        assertThat(cellAt(result, 8, 2).value()).isEqualTo("小计");

        // F4 ("含税") appears ONCE, at row 6 col 6 — right next to the FIRST subtotal, NOT at row 4!
        List<Cell> f4Cells = result.cells().stream().filter(c -> c.column() == 6).toList();
        assertThat(f4Cells).hasSize(1);
        assertThat(f4Cells.getFirst().row()).isEqualTo(6);
        assertThat(f4Cells.getFirst().rowSpan()).isNull();
        assertThat(f4Cells.getFirst().value()).isEqualTo("含税");
    }

    @Test
    void t1NoDataLeavesOneBlankRowAndKeepsZeroCountAndNullSum() {
        Sample sample = sample("t1-no-data.json");
        ReportTemplate template = TemplateNormalizer.normalize(TemplateParser.parse(sample.template()));
        Parents parents = TemplateValidator.validate(template, DATASETS);
        QueryPlan plan = QueryPlan.of(template, parents, DATASETS);

        ReportRows rows = buildT1Rows(plan,
                new Object[0],
                List.of(),
                new ReportRows.Row(new int[0], new Object[] {0L, null}),
                List.of());

        ReportResult result = ReportLayout.layout(template, parents, List.of(), plan, Map.of("s1", rows), DATASETS,
                Map.of(), 100_000, false, NOW);

        assertThat(result.rowCount()).isEqualTo(4);
        assertThat(result.columnCount()).isEqualTo(5);
        // Row 3 has no cells at all.
        assertThat(result.cells().stream().filter(c -> c.row() == 3)).isEmpty();
        // Row 4 is total: A5="总计", D5=0, E5=null.
        assertThat(cellAt(result, 4, 1).value()).isEqualTo("总计");
        assertThat(cellAt(result, 4, 4).value()).isEqualTo(0L);
        assertThat(cellAt(result, 4, 5).value()).isNull();
    }

    @Test
    void emptyBlockRaisesHeightForMultipleAnchorlessTextCells() {
        // Block A2..A3 (group at row 2 + subtotal at row 3), anchorless texts at C2 and C3, footer at A4.
        ReportTemplate template = new ReportTemplate(1, 4, 3,
                List.of(new Source("s1", "订单", 1L, List.of())),
                List.of(
                        new ReportTemplate.Cell("a1", 1, 1, null, Parent.AUTO, new Text("头")),
                        new ReportTemplate.Cell("a2", 2, 1, Expand.DOWN, Parent.AUTO,
                                new Group("s1", 105L, null, SortDirection.ASC)),
                        new ReportTemplate.Cell("b3", 3, 2, null, new Parent(Mode.CELL, "a2"),
                                new Aggregate("s1", 110L, Aggregation.SUM)),
                        new ReportTemplate.Cell("c2", 2, 3, null, new Parent(Mode.NONE, null), new Text("注1")),
                        new ReportTemplate.Cell("c3", 3, 3, null, new Parent(Mode.NONE, null), new Text("注2")),
                        new ReportTemplate.Cell("a4", 4, 1, null, Parent.AUTO, new Text("尾"))));
        Parents parents = TemplateValidator.validate(template, DATASETS);
        QueryPlan plan = QueryPlan.of(template, parents, DATASETS);

        ReportRows empty = new ReportRows(List.of(new ReportRows.LevelRows(List.of("a2"), List.of())), Map.of("a2", new Object[0]));
        ReportResult result = ReportLayout.layout(template, parents, List.of(), plan, Map.of("s1", empty), DATASETS,
                Map.of(), 100_000, false, NOW);

        // Segment [2..3] is empty (1 row initially) but raised to 2 rows so c2 (row 2) and c3 (row 3) don't collide.
        assertThat(result.rowCount()).isEqualTo(4);
        assertThat(cellAt(result, 1, 1).value()).isEqualTo("头");
        assertThat(cellAt(result, 2, 3).value()).isEqualTo("注1");
        assertThat(cellAt(result, 3, 3).value()).isEqualTo("注2");
        assertThat(cellAt(result, 4, 1).value()).isEqualTo("尾");
    }

    @Test
    void twoOuterCellsInSameColumnDoNotMergeAndAlignToFirstCopy() {
        // A1=GROUP(city), A2=AGGREGATE(SUM) under A1; B1=DETAIL(order_id) under A1, C2=VALUE(amount) under B1.
        // Block B1 spans rows [1..2]. In A1's scope, col 1 has TWO outer cells (A1, A2) in segment [1..2] -> no merge!
        ReportTemplate template = new ReportTemplate(1, 2, 3,
                List.of(new Source("s1", "订单", 1L, List.of())),
                List.of(
                        new ReportTemplate.Cell("a1", 1, 1, Expand.DOWN, Parent.AUTO,
                                new Group("s1", 105L, null, SortDirection.ASC)),
                        new ReportTemplate.Cell("a2", 2, 1, null, new Parent(Mode.CELL, "a1"),
                                new Aggregate("s1", 110L, Aggregation.SUM)),
                        new ReportTemplate.Cell("b1", 1, 2, Expand.DOWN, new Parent(Mode.CELL, "a1"),
                                new Detail("s1", 101L, List.of(new Sort(101L, SortDirection.ASC)))),
                        new ReportTemplate.Cell("c2", 2, 3, null, new Parent(Mode.CELL, "b1"),
                                new Value("s1", 110L))));
        Parents parents = TemplateValidator.validate(template, DATASETS);
        QueryPlan plan = QueryPlan.of(template, parents, DATASETS);

        // City "上海" has 2 detail rows (each 2 template rows tall -> 4 result rows).
        ReportRows rows = new ReportRows(List.of(
                new ReportRows.LevelRows(List.of("a1"),
                        List.of(new ReportRows.Row(new int[] {1}, new Object[] {new BigDecimal("30")}))),
                new ReportRows.LevelRows(List.of("a1"), List.of(
                        new ReportRows.Row(new int[] {1}, new Object[] {101L, new BigDecimal("10")}),
                        new ReportRows.Row(new int[] {1}, new Object[] {102L, new BigDecimal("20")})))),
                Map.of("a1", new Object[] {"上海"}));

        ReportResult result = ReportLayout.layout(template, parents, List.of(), plan, Map.of("s1", rows), DATASETS,
                Map.of(), 100_000, false, NOW);

        assertThat(result.rowCount()).isEqualTo(4);
        assertThat(cellAt(result, 1, 1).value()).isEqualTo("上海");
        assertThat(cellAt(result, 1, 1).rowSpan()).isNull();
        assertThat(cellAt(result, 2, 1).value()).isEqualTo(new BigDecimal("30"));
        assertThat(cellAt(result, 2, 1).rowSpan()).isNull();
        assertThat(cellAt(result, 1, 2).value()).isEqualTo(101L);
        assertThat(cellAt(result, 2, 3).value()).isEqualTo(new BigDecimal("10"));
        assertThat(cellAt(result, 3, 2).value()).isEqualTo(102L);
        assertThat(cellAt(result, 4, 3).value()).isEqualTo(new BigDecimal("20"));
    }

    @Test
    void checksResultCellsBeforeReadingAnyCellValues() {
        ReportTemplate template = new ReportTemplate(1, 1, 5,
                List.of(new Source("s1", "订单", 1L, List.of())),
                List.of(new ReportTemplate.Cell("g", 1, 1, Expand.DOWN, Parent.AUTO,
                        new Group("s1", 105L, null, SortDirection.ASC))));
        Parents parents = TemplateValidator.validate(template, DATASETS);

        // 10 rows × 5 cols = 50 cells > maxCells=40. groupValue() must NEVER be called!
        LayoutData data = new LayoutData() {
            @Override
            public int[] groupChildren(String groupCellId, int[] parentGroupNumbers) {
                return new int[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10};
            }

            @Override
            public Object groupValue(String groupCellId, int groupNumber) {
                throw new AssertionError("Should fail in measure phase before evaluating values");
            }

            @Override
            public List<Object[]> detailRows(String detailCellId, int[] parentGroupNumbers) {
                return List.of();
            }

            @Override
            public Object detailColumnValue(String detailCellId, Object[] detailRow, String cellId) {
                throw new AssertionError();
            }

            @Override
            public Object aggregateValue(String aggCellId, Aggregation aggregation, int[] groupNumbers) {
                throw new AssertionError();
            }

            @Override
            public Object uniqueValue(String valueCellId, int[] groupNumbers) {
                throw new AssertionError();
            }
        };

        ApiException refused = catchThrowableOfType(ApiException.class,
                () -> ReportLayout.layout(template, parents, List.of(), data, DATASETS, Map.of(), 40, NOW));

        assertThat(refused).isNotNull();
        assertThat(refused.code()).isEqualTo(ErrorCode.REPORT_TOO_LARGE);
        assertThat(refused.details()).isEqualTo(new ReportTooLargeDetails(ReportTooLargeDetails.Limit.RESULT_CELLS, 40, null));
    }

    @Test
    void rejectsMoreThanTwoHundredResultColumns() {
        ReportTemplate wide = new ReportTemplate(1, 1, 201, List.of(), List.of());
        Parents parents = Parents.resolve(wide);

        ApiException refused = catchThrowableOfType(ApiException.class,
                () -> ReportLayout.layout(wide, parents, List.of(), QueryPlan.of(wide, parents, DATASETS), Map.of(), DATASETS,
                        Map.of(), 100_000, false, NOW));

        assertThat(refused).isNotNull();
        assertThat(refused.code()).isEqualTo(ErrorCode.REPORT_TOO_LARGE);
        assertThat(refused.details())
                .isEqualTo(new ReportTooLargeDetails(ReportTooLargeDetails.Limit.RESULT_COLUMNS, 200, null));
    }

    @Test
    void stylesFollowContractDataTypesAndTimeGrain() {
        // DATETIME field (103 created_at) grouped by MONTH -> style must be DATE + MONTH;
        // COUNT -> INTEGER; AVG -> DECIMAL; TEXT -> STRING.
        ReportTemplate template = new ReportTemplate(1, 2, 4,
                List.of(new Source("s1", "订单", 1L, List.of())),
                List.of(
                        new ReportTemplate.Cell("t", 1, 1, null, Parent.AUTO, new Text("月")),
                        new ReportTemplate.Cell("g", 2, 1, Expand.DOWN, Parent.AUTO,
                                new Group("s1", 103L, TimeGrain.MONTH, SortDirection.ASC)),
                        new ReportTemplate.Cell("cnt", 2, 2, null, Parent.AUTO,
                                new Aggregate("s1", 107L, Aggregation.COUNT)),
                        new ReportTemplate.Cell("avg", 2, 3, null, Parent.AUTO,
                                new Aggregate("s1", 109L, Aggregation.AVG))));
        Parents parents = TemplateValidator.validate(template, DATASETS);
        QueryPlan plan = QueryPlan.of(template, parents, DATASETS);

        ReportRows rows = new ReportRows(List.of(new ReportRows.LevelRows(List.of("g"), List.of(
                new ReportRows.Row(new int[] {1}, new Object[] {5L, new BigDecimal("3.333333333333")})))),
                Map.of("g", new Object[] {"2026-06-01"}));

        ReportResult result = ReportLayout.layout(template, parents, List.of(), plan, Map.of("s1", rows), DATASETS,
                Map.of(), 100_000, false, NOW);

        assertThat(result.styles().get(cellAt(result, 1, 1).style())).isEqualTo(new Style(DataType.STRING, null));
        assertThat(result.styles().get(cellAt(result, 2, 1).style())).isEqualTo(new Style(DataType.DATE, TimeGrain.MONTH));
        assertThat(result.styles().get(cellAt(result, 2, 2).style())).isEqualTo(new Style(DataType.INTEGER, null));
        assertThat(result.styles().get(cellAt(result, 2, 3).style())).isEqualTo(new Style(DataType.DECIMAL, null));
        assertThat(cellAt(result, 2, 3).value()).isEqualTo(new BigDecimal("3.33333333"));
    }

    @Test
    void textOnlySampleRendersExactGrid() {
        Sample sample = sample("text-only.json");
        ReportTemplate template = TemplateNormalizer.normalize(TemplateParser.parse(sample.template()));
        Parents parents = TemplateValidator.validate(template, DATASETS);

        ReportResult result = ReportLayout.layout(template, parents, List.of(), QueryPlan.of(template, parents, DATASETS), Map.of(),
                DATASETS, Map.of(), 100_000, false, NOW);

        assertThat(result.rowCount()).isEqualTo(3);
        assertThat(result.columnCount()).isEqualTo(2);
        assertThat(result.cells()).hasSize(1);
        assertThat(cellAt(result, 1, 1).value()).isEqualTo("只有文字，没有来源");
    }

    /** Of {@code g} × 5: {@code m} is merged over the copies, {@code n} is not, {@code plain} has no parts. */
    @Test
    void countsInterpolatedTextOncePerCopyPlacedAndAMergedCellOnce() {
        List<ReportTemplate.TextPart> parts = List.of(new ReportTemplate.LiteralPart("x"));
        ReportTemplate template = new ReportTemplate(1, 2, 4,
                List.of(new Source("s1", "订单", 1L, List.of())),
                List.of(
                        new ReportTemplate.Cell("g", 1, 1, Expand.DOWN, Parent.AUTO,
                                new Group("s1", 105L, null, SortDirection.ASC)),
                        new ReportTemplate.Cell("d", 1, 2, Expand.DOWN, new Parent(Mode.CELL, "g"),
                                new Detail("s1", 101L, List.of(new Sort(101L, SortDirection.ASC)))),
                        new ReportTemplate.Cell("m", 1, 3, null, new Parent(Mode.CELL, "g"), new Text("", parts)),
                        new ReportTemplate.Cell("n", 1, 4, null, new Parent(Mode.CELL, "d"), new Text("", parts)),
                        new ReportTemplate.Cell("plain", 2, 1, null, new Parent(Mode.NONE, null),
                                new Text("不计入".repeat(300)))));
        Parents parents = TemplateValidator.validate(template, DATASETS);
        QueryPlan plan = QueryPlan.of(template, parents, DATASETS);
        ReportRows rows = new ReportRows(List.of(new ReportRows.LevelRows(List.of("g"), List.of(
                new ReportRows.Row(new int[] {1}, new Object[] {1L}), new ReportRows.Row(new int[] {1}, new Object[] {2L}),
                new ReportRows.Row(new int[] {1}, new Object[] {3L}),
                new ReportRows.Row(new int[] {1}, new Object[] {4L})))), Map.of("g", new Object[] {"上海"}));
        assertThat(plan.sources().getFirst().levels()).hasSize(1);

        // m once + n four times: 2,000,000 + 4 × 2,000,000 is exactly the limit. One string, shared by all copies.
        String text = "x".repeat(2_000_000);
        ReportResult result = ReportLayout.layout(template, parents, List.of(), plan, Map.of("s1", rows), DATASETS,
                Map.of("m", text, "n", text), 100_000, false, NOW);
        assertThat(result.rowCount()).isEqualTo(5);
        assertThat(cellAt(result, 1, 3).rowSpan()).isEqualTo(4);
        assertThat(result.cells()).filteredOn(c -> c.value() == text).hasSize(5);

        ApiException refused = catchThrowableOfType(ApiException.class,
                () -> ReportLayout.layout(template, parents, List.of(), plan, Map.of("s1", rows), DATASETS,
                        Map.of("m", text + "x", "n", text), 100_000, false, NOW));
        assertThat(refused).isNotNull();
        assertThat(refused.code()).isEqualTo(ErrorCode.REPORT_TOO_LARGE);
        assertThat(refused.details()).isEqualTo(
                new ReportTooLargeDetails(ReportTooLargeDetails.Limit.RESULT_TEXT_LENGTH, 10_000_000, null));
    }

    @Test
    void refusesToLayOutPartsThatWereNotInterpolated() {
        ReportTemplate template = new ReportTemplate(1, 1, 1, List.of(),
                List.of(new ReportTemplate.Cell("c1", 1, 1, null, Parent.AUTO,
                        new Text("旧标题", List.of(new ReportTemplate.LiteralPart("新标题"))))));
        Parents parents = TemplateValidator.validate(template, DATASETS);

        assertThatThrownBy(() -> ReportLayout.layout(template, parents, List.of(), QueryPlan.of(template, parents, DATASETS), Map.of(),
                DATASETS, Map.of(), 100_000, false, NOW)).isInstanceOf(IllegalStateException.class).hasMessageContaining("c1");
    }

    // ---- helpers -----------------------------------------------------------------------------------

    private static Sample sample(String fileName) {
        return Templates.samples("valid").stream()
                .filter(s -> s.name().endsWith(fileName)).findFirst().orElseThrow();
    }

    private static Cell cellAt(ReportResult result, int row, int col) {
        return result.cells().stream().filter(c -> c.row() == row && c.column() == col).findFirst()
                .orElseThrow(() -> new AssertionError("No cell at (" + row + "," + col + ") in " + result.cells()));
    }

    private static ReportRows buildT1Rows(QueryPlan plan, Object[] cities, List<ReportRows.Row> subtotalRows,
            ReportRows.Row totalRow, List<ReportRows.Row> detailRows) {
        QueryPlan.SourcePlan sp = plan.sources().getFirst();
        ReportRows.LevelRows[] levels = new ReportRows.LevelRows[sp.levels().size()];
        for (int i = 0; i < sp.levels().size(); i++) {
            var level = sp.levels().get(i);
            if (level instanceof org.aibi.query.request.ReportQuery.Detail) {
                levels[i] = new ReportRows.LevelRows(level.groupKeys(), detailRows);
            } else if (level.groupKeys().isEmpty()) {
                levels[i] = new ReportRows.LevelRows(level.groupKeys(), List.of(totalRow));
            } else {
                levels[i] = new ReportRows.LevelRows(level.groupKeys(), subtotalRows);
            }
        }
        return new ReportRows(List.of(levels), Map.of("c-a3", cities));
    }
}
