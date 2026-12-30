package org.aibi.report.template;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;

import org.aibi.common.type.DataType;
import org.aibi.query.QueryService;
import org.aibi.query.request.ReportQuery;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.spec.FilterOperator;
import org.aibi.query.spec.SortDirection;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.report.render.ParameterResolver;
import org.aibi.report.template.ReportTemplate.Aggregate;
import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.ReportTemplate.Condition;
import org.aibi.report.template.ReportTemplate.ConditionOperator;
import org.aibi.report.template.ReportTemplate.ConditionStyle;
import org.aibi.report.template.ReportTemplate.Detail;
import org.aibi.report.template.ReportTemplate.Expand;
import org.aibi.report.template.ReportTemplate.Filter;
import org.aibi.report.template.ReportTemplate.Group;
import org.aibi.report.template.ReportTemplate.Parent;
import org.aibi.report.template.ReportTemplate.Parent.Mode;
import org.aibi.report.template.ReportTemplate.Sort;
import org.aibi.report.template.ReportTemplate.Source;
import org.aibi.report.template.ReportTemplate.SourceLink;
import org.aibi.report.template.ReportTemplate.Text;
import org.aibi.report.template.ReportTemplate.Value;
import org.aibi.report.template.ReportTooLargeDetails.Limit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.node.ObjectNode;

/**
 * Unit tests for steps 4 to 7 and 10 of {@link TemplateValidator}: filter delegation, field/type rules, expand/parent/detail
 * rules, block & cell overlap, problem ordering/paths/truncation, and the 30-query limit.
 */
class TemplateValidatorTest {

    private static final Map<Long, DatasetLookup.Dataset> DATASETS = Templates.fixtureDatasets();
    // Dataset 1 fields from dataset-fixture.json:
    // 101 order_id INTEGER, 102 order_date DATE, 103 order_time DATETIME, 104 region STRING,
    // 105 city STRING, 110 amount DECIMAL, 111 is_paid BOOLEAN, 112 raw UNKNOWN.
    private static final long F_INT = 101L;
    private static final long F_DATE = 102L;
    private static final long F_DATETIME = 103L;
    private static final long F_STRING = 104L;
    private static final long F_STRING2 = 105L;
    private static final long F_DECIMAL = 110L;
    private static final long F_BOOL = 111L;
    private static final long F_UNKNOWN = 112L;

    private static ReportTemplate of(List<Filter> filters, Cell... cells) {
        return new ReportTemplate(1, 50, 50, List.of(new Source("s1", "订单", 1L, filters)), List.of(cells));
    }

    private static ReportTemplate ofCells(Cell... cells) {
        return of(List.of(), cells);
    }

    private static Cell group(String id, int row, int col, Parent parent, long fieldId, TimeGrain grain) {
        return new Cell(id, row, col, Expand.DOWN, parent, new Group("s1", fieldId, grain, SortDirection.ASC));
    }

    private static Cell detail(String id, int row, int col, Parent parent, long fieldId, Sort... sorts) {
        return new Cell(id, row, col, Expand.DOWN, parent, new Detail("s1", fieldId, List.of(sorts)));
    }

    private static Cell value(String id, int row, int col, Parent parent, long fieldId) {
        return new Cell(id, row, col, null, parent, new Value("s1", fieldId));
    }

    private static Cell agg(String id, int row, int col, Parent parent, long fieldId, Aggregation aggregation) {
        return new Cell(id, row, col, null, parent, new Aggregate("s1", fieldId, aggregation));
    }

    private static Cell text(String id, int row, int col, Parent parent) {
        return new Cell(id, row, col, null, parent, new Text("x"));
    }

    // ---- step 4: filters (delegated to QueryService.checkFilters) ----------------------------------

    @Test
    void moreThanTwentyFiltersReportsListLevelValueCountAndStillChecksEveryFilter() {
        List<Filter> filters = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            filters.add(new Filter(F_STRING, FilterOperator.EQ, List.of("v" + i)));
        }
        // 21st filter also has a missing field -> both problems must be reported.
        filters.add(new Filter(999L, FilterOperator.EQ, List.of("x")));

        List<ReportProblem> problems = Templates.problems(() -> TemplateValidator.validate(of(filters), DATASETS));

        assertThat(problems)
                .extracting(ReportProblem::path, ReportProblem::sourceId, ReportProblem::cellId, ReportProblem::reason)
                .containsExactly(
                        tuple("sources[0].filters", "s1", null, ReportInvalidReason.VALUE_COUNT),
                        tuple("sources[0].filters[20].fieldId", "s1", null, ReportInvalidReason.FIELD_NOT_FOUND));
    }

    @Test
    void filterChecksReportAllReasonsWithoutLeakingValuesAndComeBeforeCellProblems() {
        List<Filter> filters = List.of(
                new Filter(999L, FilterOperator.EQ, List.of("secret-a")),
                new Filter(F_UNKNOWN, FilterOperator.IS_NULL, List.of()),
                new Filter(F_STRING, FilterOperator.GT, List.of("secret-b")),
                new Filter(F_STRING, FilterOperator.EQ, List.of("a", "b")),
                new Filter(F_DATE, FilterOperator.EQ, List.of("not-a-date-secret")),
                new Filter(F_STRING, FilterOperator.EQ, List.of("bad\u0000secret")),
                new Filter(F_DATETIME, FilterOperator.BETWEEN, List.of("2026-06-01", "2026-06-01T12:00:00")));
        Cell badCell = agg("c-a1", 1, 1, Parent.AUTO, 888L, Aggregation.SUM);

        List<ReportProblem> problems = Templates.problems(
                () -> TemplateValidator.validate(of(filters, badCell), DATASETS));

        assertThat(problems)
                .extracting(ReportProblem::path, ReportProblem::sourceId, ReportProblem::cellId, ReportProblem::reason)
                .containsExactly(
                        tuple("sources[0].filters[0].fieldId", "s1", null, ReportInvalidReason.FIELD_NOT_FOUND),
                        tuple("sources[0].filters[1].fieldId", "s1", null, ReportInvalidReason.FIELD_TYPE_UNSUPPORTED),
                        tuple("sources[0].filters[2].operator", "s1", null, ReportInvalidReason.OPERATOR_NOT_ALLOWED),
                        tuple("sources[0].filters[3].values", "s1", null, ReportInvalidReason.VALUE_COUNT),
                        tuple("sources[0].filters[4].values[0]", "s1", null, ReportInvalidReason.VALUE_TYPE_MISMATCH),
                        tuple("sources[0].filters[5].values[0]", "s1", null, ReportInvalidReason.VALUE_TYPE_MISMATCH),
                        tuple("sources[0].filters[6].values", "s1", null, ReportInvalidReason.VALUE_TYPE_MISMATCH),
                        tuple("cells[0].content.fieldId", null, "c-a1", ReportInvalidReason.FIELD_NOT_FOUND));
        assertThat(problems).allSatisfy(p -> assertThat(p.message()).doesNotContain("secret"));
    }

    @Test
    void filterStringValueOverLimitAndInListOverLimitAreRejected() {
        List<Object> tooMany = new ArrayList<>(1001);
        for (int i = 0; i < 1001; i++) {
            tooMany.add("v" + i);
        }
        List<Filter> filters = List.of(
                new Filter(F_STRING, FilterOperator.IN, tooMany),
                new Filter(F_STRING, FilterOperator.EQ, List.of("x".repeat(1001))));

        List<ReportProblem> problems = Templates.problems(() -> TemplateValidator.validate(of(filters), DATASETS));

        assertThat(problems)
                .extracting(ReportProblem::path, ReportProblem::reason)
                .containsExactly(
                        tuple("sources[0].filters[0].values", ReportInvalidReason.VALUE_COUNT),
                        tuple("sources[0].filters[1].values[0]", ReportInvalidReason.VALUE_TYPE_MISMATCH));
    }

    // ---- step 4: cells (fields, UNKNOWN, timeGrain, aggregation, detail sorts) ---------------------

    @Test
    void unknownFieldTypeIsUnsupportedInEveryBoundRoleAndInDetailSorts() {
        ReportTemplate t = ofCells(
                group("c1", 1, 1, Parent.AUTO, F_UNKNOWN, null),
                detail("c2", 2, 1, new Parent(Mode.NONE, null), F_UNKNOWN, new Sort(F_INT, SortDirection.ASC)),
                detail("c3", 3, 1, new Parent(Mode.NONE, null), F_INT, new Sort(F_UNKNOWN, SortDirection.ASC)),
                value("c4", 4, 1, new Parent(Mode.NONE, null), F_UNKNOWN),
                agg("c5", 5, 1, new Parent(Mode.NONE, null), F_UNKNOWN, Aggregation.COUNT));

        List<ReportProblem> problems = Templates.problems(() -> TemplateValidator.validate(t, DATASETS));

        assertThat(problems)
                .extracting(ReportProblem::path, ReportProblem::cellId, ReportProblem::reason)
                .containsExactly(
                        tuple("cells[0].content.fieldId", "c1", ReportInvalidReason.FIELD_TYPE_UNSUPPORTED),
                        tuple("cells[1].content.fieldId", "c2", ReportInvalidReason.FIELD_TYPE_UNSUPPORTED),
                        tuple("cells[2].content.sorts[0].fieldId", "c3", ReportInvalidReason.FIELD_TYPE_UNSUPPORTED),
                        tuple("cells[3].content.fieldId", "c4", ReportInvalidReason.FIELD_TYPE_UNSUPPORTED),
                        tuple("cells[4].content.fieldId", "c5", ReportInvalidReason.FIELD_TYPE_UNSUPPORTED));
    }

    @Test
    void detailSortFieldNotFoundPointsToSortIndex() {
        ReportTemplate t = ofCells(detail("c1", 1, 1, Parent.AUTO, F_INT,
                new Sort(F_DECIMAL, SortDirection.ASC), new Sort(999L, SortDirection.DESC)));

        List<ReportProblem> problems = Templates.problems(() -> TemplateValidator.validate(t, DATASETS));

        assertThat(problems)
                .extracting(ReportProblem::path, ReportProblem::cellId, ReportProblem::reason)
                .containsExactly(tuple("cells[0].content.sorts[1].fieldId", "c1", ReportInvalidReason.FIELD_NOT_FOUND));
    }

    @ParameterizedTest
    @CsvSource({
            "102, , GRAIN_REQUIRED",
            "103, , GRAIN_REQUIRED",
            "101, DAY, TIME_GRAIN_NOT_ALLOWED",
            "104, MONTH, TIME_GRAIN_NOT_ALLOWED",
            "110, YEAR, TIME_GRAIN_NOT_ALLOWED",
            "111, DAY, TIME_GRAIN_NOT_ALLOWED"
    })
    void groupTimeGrainRules(long fieldId, TimeGrain grain, ReportInvalidReason expected) {
        ReportTemplate t = ofCells(group("c1", 1, 1, Parent.AUTO, fieldId, grain));

        List<ReportProblem> problems = Templates.problems(() -> TemplateValidator.validate(t, DATASETS));

        assertThat(problems)
                .extracting(ReportProblem::path, ReportProblem::cellId, ReportProblem::reason)
                .containsExactly(tuple("cells[0].content.timeGrain", "c1", expected));
    }

    @Test
    void temporalGroupWithDayGrainPasses() {
        ReportTemplate t = ofCells(
                group("c1", 1, 1, Parent.AUTO, F_DATE, TimeGrain.DAY),
                group("c2", 2, 1, new Parent(Mode.NONE, null), F_DATETIME, TimeGrain.MONTH));

        assertThat(TemplateValidator.validate(t, DATASETS).blocks(Axis.ROWS)).hasSize(2);
    }

    @ParameterizedTest
    @EnumSource(Aggregation.class)
    void aggregationCompatibilityMatrixMatchesContract(Aggregation aggregation) {
        Map<Long, DataType> fieldTypes = Map.of(
                F_INT, DataType.INTEGER,
                F_DECIMAL, DataType.DECIMAL,
                F_DATE, DataType.DATE,
                F_DATETIME, DataType.DATETIME,
                F_STRING, DataType.STRING,
                F_BOOL, DataType.BOOLEAN);

        for (Map.Entry<Long, DataType> entry : fieldTypes.entrySet()) {
            ReportTemplate t = ofCells(agg("c1", 1, 1, Parent.AUTO, entry.getKey(), aggregation));
            if (aggregation.accepts(entry.getValue())) {
                TemplateValidator.validate(t, DATASETS);
            } else {
                List<ReportProblem> problems = Templates.problems(() -> TemplateValidator.validate(t, DATASETS));
                assertThat(problems)
                        .extracting(ReportProblem::path, ReportProblem::cellId, ReportProblem::reason)
                        .containsExactly(tuple("cells[0].content.aggregation", "c1",
                                ReportInvalidReason.AGGREGATION_NOT_ALLOWED));
            }
        }
    }

    @Test
    void stepFourStopsBeforeStepFiveAndKeepsOneProblemPerCell() {
        // Missing field AND missing expand direction + missing sort -> only step 4 FIELD_NOT_FOUND is reported.
        Cell bad = new Cell("c1", 1, 1, null, Parent.AUTO, new Detail("s1", 999L, List.of()));
        List<ReportProblem> problems = Templates.problems(() -> TemplateValidator.validate(ofCells(bad), DATASETS));

        assertThat(problems).extracting(ReportProblem::reason).containsExactly(ReportInvalidReason.FIELD_NOT_FOUND);
    }

    // ---- step 5: expand, sort required, parent direction, parent cycle, under detail ---------------

    @Test
    void expandInvalidTakesPrecedenceOverSortRequiredAndParentErrors() {
        ReportTemplate t = ofCells(
                // DETAIL without expand AND without sorts -> EXPAND_INVALID
                new Cell("c1", 1, 1, null, new Parent(Mode.CELL, "c1"), new Detail("s1", F_INT, List.of())),
                // GROUP without expand -> EXPAND_INVALID
                new Cell("c2", 2, 1, null, Parent.AUTO, new Group("s1", F_STRING, null, SortDirection.ASC)),
                // TEXT with expand -> EXPAND_INVALID
                new Cell("c3", 3, 1, Expand.DOWN, Parent.AUTO, new Text("hi")),
                // VALUE with expand -> EXPAND_INVALID
                new Cell("c4", 4, 1, Expand.DOWN, Parent.AUTO, new Value("s1", F_STRING)),
                // AGGREGATE with expand -> EXPAND_INVALID
                new Cell("c5", 5, 1, Expand.DOWN, Parent.AUTO, new Aggregate("s1", F_DECIMAL, Aggregation.SUM)));

        List<ReportProblem> problems = Templates.problems(() -> TemplateValidator.validate(t, DATASETS));

        assertThat(problems)
                .extracting(ReportProblem::path, ReportProblem::cellId, ReportProblem::reason)
                .containsExactly(
                        tuple("cells[0].expand", "c1", ReportInvalidReason.EXPAND_INVALID),
                        tuple("cells[1].expand", "c2", ReportInvalidReason.EXPAND_INVALID),
                        tuple("cells[2].expand", "c3", ReportInvalidReason.EXPAND_INVALID),
                        tuple("cells[3].expand", "c4", ReportInvalidReason.EXPAND_INVALID),
                        tuple("cells[4].expand", "c5", ReportInvalidReason.EXPAND_INVALID));
    }

    @Test
    void parentDirectionAndParentCycleIncludingMultiCellCycleAndExternalChild() {
        // Multi-cell cycle A <-> B, plus an innocent child C pointing to A: only A and B report PARENT_CYCLE.
        ReportTemplate cycle = ofCells(
                group("a", 1, 1, new Parent(Mode.CELL, "b"), F_STRING, null),
                group("b", 1, 2, new Parent(Mode.CELL, "a"), F_STRING2, null),
                value("c", 1, 3, new Parent(Mode.CELL, "a"), F_INT));

        List<ReportProblem> cycleProblems = Templates.problems(() -> TemplateValidator.validate(cycle, DATASETS));

        assertThat(cycleProblems)
                .extracting(ReportProblem::path, ReportProblem::cellId, ReportProblem::relatedCellId,
                        ReportProblem::reason)
                .containsExactly(
                        tuple("cells[0].leftParent", "a", null, ReportInvalidReason.PARENT_CYCLE),
                        tuple("cells[1].leftParent", "b", null, ReportInvalidReason.PARENT_CYCLE));

        // Manual parent pointing to a non-expanding cell reports PARENT_DIRECTION with relatedCellId.
        ReportTemplate direction = ofCells(
                text("t", 1, 1, Parent.AUTO),
                agg("x", 2, 1, new Parent(Mode.CELL, "t"), F_DECIMAL, Aggregation.SUM));

        List<ReportProblem> dirProblems = Templates.problems(() -> TemplateValidator.validate(direction, DATASETS));

        assertThat(dirProblems)
                .extracting(ReportProblem::path, ReportProblem::cellId, ReportProblem::relatedCellId,
                        ReportProblem::reason)
                .containsExactly(tuple("cells[1].leftParent", "x", "t", ReportInvalidReason.PARENT_DIRECTION));
    }

    @Test
    void underDetailReportsFirstDetailAncestorEvenThroughIntermediateGroup() {
        // A(DETAIL) <- B(GROUP) <- C(AGGREGATE)
        // B reports UNDER_DETAIL(related=A), C also walks up through B to A and reports UNDER_DETAIL(related=A).
        ReportTemplate t = ofCells(
                detail("a", 1, 1, Parent.AUTO, F_INT, new Sort(F_INT, SortDirection.ASC)),
                group("b", 1, 2, Parent.AUTO, F_STRING, null),
                agg("c", 1, 3, Parent.AUTO, F_DECIMAL, Aggregation.SUM));

        List<ReportProblem> problems = Templates.problems(() -> TemplateValidator.validate(t, DATASETS));

        assertThat(problems)
                .extracting(ReportProblem::cellId, ReportProblem::relatedCellId, ReportProblem::reason)
                .containsExactly(
                        tuple("b", "a", ReportInvalidReason.UNDER_DETAIL),
                        tuple("c", "a", ReportInvalidReason.UNDER_DETAIL));
    }

    // ---- step 6 & step 7 ---------------------------------------------------------------------------

    @Test
    void pageProblemComesFirstAndUsesTheEarliestExpander() {
        var template = Templates.sample("invalid", "blocks-overlap.json").template();
        template.putObject("page").putObject("headerRows").put("mode", "ROWS").put("from", 3).put("to", 3);
        List<ReportProblem> problems = Templates.problems(() -> Templates.validate(template, DATASETS));
        assertThat(problems).extracting(ReportProblem::cellId).containsExactly("c-a3", "c-f3");
        assertThat(problems).extracting(ReportProblem::reason)
                .containsExactly(ReportInvalidReason.HEADER_ROWS_INVALID, ReportInvalidReason.BLOCKS_OVERLAP);
    }

    @Test
    void parentRequiredPicksEarliestBlockWhenMultipleSideBySideBlocksContainTheRow() {
        // D3 (col 4) and A3 (col 1) both span row 3; E3 (AGG, NONE) must point to A3 (earliest by row, col).
        ReportTemplate t = ofCells(
                group("a3", 3, 1, Parent.AUTO, F_STRING, null),
                group("d3", 3, 4, new Parent(Mode.NONE, null), F_STRING2, null),
                agg("e3", 3, 5, new Parent(Mode.NONE, null), F_DECIMAL, Aggregation.SUM));

        List<ReportProblem> problems = Templates.problems(() -> TemplateValidator.validate(t, DATASETS));

        assertThat(problems)
                .extracting(ReportProblem::path, ReportProblem::cellId, ReportProblem::relatedCellId,
                        ReportProblem::reason)
                .containsExactly(tuple("cells[2].leftParent", "e3", "a3", ReportInvalidReason.PARENT_REQUIRED));
    }

    @Test
    void blocksOverlapWorksForNestedSameParentAndTakesPrecedenceOverCellsOverlap() {
        // Two child blocks under the same outer group A1:
        // B1 spans rows 1..2 (with B2), C1 spans row 1..1 only -> BLOCKS_OVERLAP on C1 related to B1.
        ReportTemplate nested = ofCells(
                group("a1", 1, 1, Parent.AUTO, F_STRING, null),
                group("b1", 1, 2, new Parent(Mode.CELL, "a1"), F_STRING2, null),
                text("b2", 2, 2, new Parent(Mode.CELL, "b1")),
                group("c1", 1, 3, new Parent(Mode.CELL, "a1"), F_INT, null));

        List<ReportProblem> problems = Templates.problems(() -> TemplateValidator.validate(nested, DATASETS));

        assertThat(problems)
                .extracting(ReportProblem::cellId, ReportProblem::relatedCellId, ReportProblem::reason)
                .containsExactly(tuple("c1", "b1", ReportInvalidReason.BLOCKS_OVERLAP));

        // Same column: B1 (block 1..2) and B3 (block 2..3, via B2->B3? No, B2 belongs to B3):
        // Put A1 (block 1..2 with A2) and B2 (block 2..3 with B3, NONE) -> B2 conflicts with A1 (BLOCKS_OVERLAP),
        // AND if B2 is in col 1 (A2 is in col 2), B2 ALSO overlaps A1 by CELLS_OVERLAP -> must report BLOCKS_OVERLAP!
        ReportTemplate both = ofCells(
                group("a1", 1, 1, Parent.AUTO, F_STRING, null),
                text("b2", 2, 2, new Parent(Mode.CELL, "a1")),
                group("a2", 2, 1, new Parent(Mode.NONE, null), F_STRING2, null),
                text("c3", 3, 3, new Parent(Mode.CELL, "a2")));

        List<ReportProblem> bothProblems = Templates.problems(() -> TemplateValidator.validate(both, DATASETS));

        assertThat(bothProblems)
                .extracting(ReportProblem::cellId, ReportProblem::relatedCellId, ReportProblem::reason)
                .containsExactly(tuple("a2", "a1", ReportInvalidReason.BLOCKS_OVERLAP));
    }

    @Test
    void cellsOverlapWhenTwoSideBySideBlocksShareSameRowsAndColumn() {
        // A3 (block 3..4 via A4) and D3 (block 3..4 via B4? B4 is in col 2, same column as B3 under A3!)
        ReportTemplate t = ofCells(
                group("a3", 3, 1, Parent.AUTO, F_STRING, null),
                agg("b3", 3, 2, Parent.AUTO, F_DECIMAL, Aggregation.SUM),
                text("a4", 4, 1, new Parent(Mode.CELL, "a3")),
                group("d3", 3, 4, new Parent(Mode.NONE, null), F_STRING2, null),
                agg("b4", 4, 2, new Parent(Mode.CELL, "d3"), F_DECIMAL, Aggregation.SUM));

        List<ReportProblem> problems = Templates.problems(() -> TemplateValidator.validate(t, DATASETS));

        assertThat(problems)
                .extracting(ReportProblem::cellId, ReportProblem::relatedCellId, ReportProblem::reason)
                .containsExactly(tuple("b4", "b3", ReportInvalidReason.CELLS_OVERLAP));
    }

    @Test
    void originalPreNormalizationCellIndicesAreUsedInPathsAcrossAllSteps() {
        // Cells sent in reverse position order: cells[0] is E4 (row 4, col 5), cells[1] is A3 (row 3, col 1).
        ObjectNode raw = Templates.withCells("""
                {'id':'c-e4','row':4,'column':5,'leftParent':{'mode':'NONE'},
                 'content':{'type':'AGGREGATE','sourceId':'s1','fieldId':110,'aggregation':'SUM'}},
                {'id':'c-a3','row':3,'column':1,'expand':'DOWN',
                 'content':{'type':'GROUP','sourceId':'s1','fieldId':105}},
                {'id':'c-b4','row':4,'column':2,'leftParent':{'mode':'CELL','cellId':'c-a3'},
                 'content':{'type':'TEXT','text':'sub'}}""");

        List<ReportProblem> problems = Templates.problems(() -> Templates.validate(raw, DATASETS));

        assertThat(problems)
                .extracting(ReportProblem::path, ReportProblem::cellId, ReportProblem::relatedCellId,
                        ReportProblem::reason)
                .containsExactly(tuple("cells[0].leftParent", "c-e4", "c-a3", ReportInvalidReason.PARENT_REQUIRED));
    }

    @Test
    void problemsAreCappedAtFiftyInRowColumnOrder() {
        List<Cell> cells = new ArrayList<>();
        for (int row = 1; row <= 6; row++) {
            for (int col = 1; col <= 10; col++) {
                cells.add(agg("c-" + row + "-" + col, row, col, Parent.AUTO, 999L, Aggregation.SUM));
            }
        }
        ReportTemplate t = of(List.of(), cells.toArray(Cell[]::new));

        List<ReportProblem> problems = Templates.problems(() -> TemplateValidator.validate(t, DATASETS));

        assertThat(problems).hasSize(ReportInvalidDetails.MAX_PROBLEMS);
        assertThat(problems.getFirst().cellId()).isEqualTo("c-1-1");
        assertThat(problems.getLast().cellId()).isEqualTo("c-5-10");
    }

    // ---- links (架构 §2.15.10) ----------------------------------------------------------------------

    /** Three groups of s1 inside each other, {@code links} and the cells of s2 on dataset 2. */
    private static ObjectNode linked(String links, String cells) {
        return Templates.withSources("{'id':'s1','name':'订单','datasetId':1},{'id':'s2','name':'区域','datasetId':2,"
                + "'links':[" + links + "]}",
                groupJson("g3", 3, F_INT) + "," + groupJson("g2", 2, F_STRING2) + "," + groupJson("g1", 1, F_STRING)
                        + (cells.isEmpty() ? "" : "," + cells));
    }

    private static String groupJson(String id, int column, long field) {
        return "{'id':'" + id + "','row':1,'column':" + column + ",'expand':'DOWN','content':{'type':'GROUP','sourceId':'s1',"
                + "'fieldId':" + field + ",'direction':'ASC'}}";
    }

    private static String countJson(String id, int row, int column) {
        return "{'id':'" + id + "','row':" + row + ",'column':" + column + ",'content':{'type':'AGGREGATE','sourceId':'s2',"
                + "'fieldId':201,'aggregation':'COUNT'}}";
    }

    /** Though they are sorted by cell before they are checked. */
    @Test
    void linkProblemsAreAtTheIndexAsSentAndInThatOrder() {
        List<ReportProblem> problems = Templates.problems(() -> Templates.validate(linked("{'fieldId':201,'cellId':'g3'},"
                + "{'fieldId':201,'cellId':'g2'},{'fieldId':999,'cellId':'g1'}", ""), DATASETS));

        assertThat(problems).extracting(ReportProblem::path, ReportProblem::reason, ReportProblem::cellId,
                ReportProblem::relatedCellId, ReportProblem::sourceId).containsExactly(
                        tuple("sources[1].links[0].fieldId", ReportInvalidReason.LINK_TYPE_MISMATCH, null, "g3", "s2"),
                        tuple("sources[1].links[2].fieldId", ReportInvalidReason.FIELD_NOT_FOUND, null, null, "s2"));
    }

    @Test
    void linkProblemsComeAfterThoseOfTheFiltersAndBeforeThoseOfTheCells() {
        ObjectNode template = linked("{'fieldId':999,'cellId':'g2'}", "");
        ((ObjectNode) template.at("/sources/1")).set("filters",
                Templates.json("{'x':[{'fieldId':998,'operator':'IS_NULL'}]}").get("x"));
        ((ObjectNode) template.at("/cells/1/content")).put("fieldId", 997);

        assertThat(Templates.problems(() -> Templates.validate(template, DATASETS))).extracting(ReportProblem::path)
                .containsExactly("sources[1].filters[0].fieldId", "sources[1].links[0].fieldId",
                        "cells[1].content.fieldId");
    }

    /** One mistake, one problem: the type of a field that is not there cannot be another one. */
    @Test
    void aLinkToAGroupWithAWrongFieldIsNoProblemOfItsOwn() {
        for (long field : new long[] {999, F_UNKNOWN}) {
            ObjectNode template = linked("{'fieldId':201,'cellId':'g2'}", "");
            ((ObjectNode) template.at("/cells/1/content")).put("fieldId", field);

            assertThat(Templates.problems(() -> Templates.validate(template, DATASETS))).singleElement()
                    .extracting(ReportProblem::path).isEqualTo("cells[1].content.fieldId");
        }
    }

    @Test
    void aLinkByAFieldOfAnUnknownType() {
        ObjectNode template = Templates.withSources("{'id':'s1','name':'区域','datasetId':2},{'id':'s2','name':'订单',"
                + "'datasetId':1,'links':[{'fieldId':" + F_UNKNOWN + ",'cellId':'g'}]}",
                groupJson("g", 1, 201));

        assertThat(Templates.problems(() -> Templates.validate(template, DATASETS))).singleElement()
                .extracting(ReportProblem::path, ReportProblem::reason)
                .containsExactly("sources[1].links[0].fieldId", ReportInvalidReason.FIELD_TYPE_UNSUPPORTED);
    }

    /** One for a cell, naming the first group without a link; the order of the cells is that of the grid. */
    @Test
    void everyGroupThatRepeatsACellNeedsALink() {
        List<ReportProblem> problems = Templates.problems(() -> Templates.validate(linked("{'fieldId':201,'cellId':'g1'}",
                countJson("b", 1, 5) + "," + countJson("a", 1, 4)), DATASETS));

        assertThat(problems).extracting(ReportProblem::path, ReportProblem::reason, ReportProblem::cellId,
                ReportProblem::relatedCellId, ReportProblem::sourceId).containsExactly(
                        tuple("cells[4]", ReportInvalidReason.LINK_MISSING, "a", "g2", "s2"),
                        tuple("cells[3]", ReportInvalidReason.LINK_MISSING, "b", "g2", "s2"));
    }

    /** A cell outside of all groups needs none, and neither does a source without cells. */
    @Test
    void noLinkIsNeededWithoutAGroup() {
        assertThat(Templates.validate(linked("", countJson("total", 2, 4)), DATASETS)).isNotNull();
        assertThat(Templates.validate(linked("", ""), DATASETS)).isNotNull();
    }

    // ---- step 7: query count limit (30) ------------------------------------------------------------

    @Test
    void thirtyQueriesPassAndThirtyOneAreTooLarge() {
        List<Cell> thirty = new ArrayList<>();
        for (int row = 1; row <= 30; row++) {
            thirty.add(value("v" + row, row, 1, Parent.AUTO, F_STRING));
        }
        Parents parents = TemplateValidator.validate(of(List.of(), thirty.toArray(Cell[]::new)), DATASETS);
        assertThat(TemplateValidator.queryCount(of(List.of(), thirty.toArray(Cell[]::new)), parents, DATASETS)).isEqualTo(30);

        List<Cell> thirtyOne = new ArrayList<>(thirty);
        thirtyOne.add(value("v31", 31, 1, Parent.AUTO, F_STRING));
        ReportTooLargeDetails details = Templates.tooLarge(
                () -> TemplateValidator.validate(of(List.of(), thirtyOne.toArray(Cell[]::new)), DATASETS));

        assertThat(details).isEqualTo(new ReportTooLargeDetails(Limit.QUERIES, 30, null));
    }

    @Test
    void queryCountSharesQueriesAcrossAggregatesDetailValuesAndNestedGroups() {
        // Nested groups A1 -> B1 with NO aggregates and NO details: 1 measure-less Aggregates([A1, B1]) covers both.
        ReportTemplate nestedGroupsOnly = ofCells(
                group("a1", 1, 1, Parent.AUTO, F_STRING, null),
                group("b1", 1, 2, Parent.AUTO, F_STRING2, null));
        Parents p1 = TemplateValidator.validate(nestedGroupsOnly, DATASETS);
        assertThat(TemplateValidator.queryCount(nestedGroupsOnly, p1, DATASETS)).isEqualTo(1);

        // Group A1 + Detail B1 + two VALUEs under B1 + two total AGGs: Detail([A1]) covers A1, plus Aggregates([]) -> 2.
        ReportTemplate detailCoversGroup = ofCells(
                group("a1", 1, 1, Parent.AUTO, F_STRING, null),
                detail("b1", 1, 2, Parent.AUTO, F_INT, new Sort(F_INT, SortDirection.ASC)),
                value("c1", 1, 3, Parent.AUTO, F_STRING2),
                value("d1", 1, 4, Parent.AUTO, F_DECIMAL),
                agg("c2", 2, 3, Parent.AUTO, F_INT, Aggregation.COUNT),
                agg("d2", 2, 4, Parent.AUTO, F_DECIMAL, Aggregation.SUM));
        Parents p2 = TemplateValidator.validate(detailCoversGroup, DATASETS);
        assertThat(TemplateValidator.queryCount(detailCoversGroup, p2, DATASETS)).isEqualTo(2);

        // Group A1 + UniqueValue B1 (under GROUP, not DETAIL): UniqueValue(1) + measure-less Aggregates([A1])(1) = 2.
        ReportTemplate groupWithUniqueValue = ofCells(
                group("a1", 1, 1, Parent.AUTO, F_STRING, null),
                value("b1", 1, 2, Parent.AUTO, F_STRING2));
        Parents p3 = TemplateValidator.validate(groupWithUniqueValue, DATASETS);
        assertThat(TemplateValidator.queryCount(groupWithUniqueValue, p3, DATASETS)).isEqualTo(2);
    }

    /** One for each text group with linked sources in its datasource, however many they are. */
    @Test
    void matchingTextsBetweenSourcesCountsAsQueries() {
        for (int rows : new int[] {28, 29}) {
            List<Cell> cells = new ArrayList<>();
            cells.add(group("g", 1, 1, Parent.AUTO, F_STRING, null));
            for (int row = 1; row < rows; row++) {
                cells.add(value("v" + row, 1 + row, 1, Parent.AUTO, F_STRING));
            }
            cells.add(new Cell("n", 1, 2, null, Parent.AUTO, new Aggregate("s2", 201L, Aggregation.COUNT)));
            ReportTemplate template = new ReportTemplate(1, 50, 50, List.of(new Source("s1", "订单", 1L, List.of()),
                    new Source("s2", "区域", 2L, List.of(), List.of(new SourceLink(202L, "g")))), cells);
            // The groups, their count in s2, the values, and matching the groups.
            if (rows == 28) {
                Parents parents = TemplateValidator.validate(template, DATASETS);
                assertThat(TemplateValidator.queryCount(template, parents, DATASETS)).isEqualTo(30);
            } else {
                assertThat(Templates.tooLarge(() -> TemplateValidator.validate(template, DATASETS)).limit())
                        .isEqualTo(Limit.QUERIES);
            }
        }
    }

    // ---- step 4: parameters & parameterized filters ------------------------------------------------

    /** The limit of filter values: UTF-16 characters, of which an emoji has two. Longer ones would fail in the query. */
    @ParameterizedTest
    @CsvSource({"SINGLE_SELECT, EQ", "MULTI_SELECT, IN"})
    void stringDefaultsHaveTheLengthLimitOfFilterValues(String type, FilterOperator operator) {
        String longest = "😀".repeat(500);

        ReportTemplate accepted = TemplateNormalizer.normalize(
                TemplateParser.parse(withStringDefault(type, operator, longest)));
        TemplateValidator.validate(accepted, DATASETS);
        List<ReportQuery.Filter> filters = ParameterResolver.resolve(accepted, DATASETS, null,
                        LocalDate.of(2026, 6, 15))
                .sourceFilters().get("s1");
        assertThat(filters).singleElement().satisfies(filter -> assertThat(filter.values()).isNotEmpty());
        assertThat(QueryService.checkFilters(DATASETS.get(1L).fields(), filters)).isEmpty();

        assertThat(Templates.problems(
                () -> Templates.validate(withStringDefault(type, operator, longest + "a"), DATASETS)))
                .extracting(ReportProblem::path, ReportProblem::reason)
                .containsExactly(tuple("parameters[0].defaultValue.value", ReportInvalidReason.PARAMETER_TYPE_MISMATCH));
    }

    private static ObjectNode withStringDefault(String type, FilterOperator operator, String value) {
        String json = type.equals("MULTI_SELECT") ? "['华东','" + value + "']" : "'" + value + "'";
        return Templates.json("""
                {'templateVersion':1,'rowCount':1,'columnCount':1,
                 'parameters':[{'id':'p1','name':'区域','type':'%s','valueType':'STRING',
                                'defaultValue':{'mode':'FIXED','value':%s}}],
                 'sources':[{'id':'s1','name':'订单','datasetId':1,
                             'filters':[{'fieldId':104,'operator':'%s','parameterId':'p1'}]}],
                 'cells':[]}""".formatted(type, json, operator));
    }

    @Test
    void rejectsInvalidParameterOptionSourceDefaultsAndParameterizedFilters() {
        // MULTI_SELECT with BOOLEAN valueType -> PARAMETER_TYPE_MISMATCH
        assertThat(Templates.problems(() -> Templates.validate(Templates.json("""
                {'templateVersion':1,'rowCount':1,'columnCount':1,
                 'parameters':[{'id':'p1','name':'多选布尔','type':'MULTI_SELECT','valueType':'BOOLEAN'}],
                 'sources':[],'cells':[]}"""), DATASETS)))
                .extracting(ReportProblem::path, ReportProblem::reason)
                .containsExactly(tuple("parameters[0].valueType", ReportInvalidReason.PARAMETER_TYPE_MISMATCH));

        // optionSource pointing to DATE field -> PARAMETER_TYPE_MISMATCH
        assertThat(Templates.problems(() -> Templates.validate(Templates.json("""
                {'templateVersion':1,'rowCount':1,'columnCount':1,
                 'parameters':[{'id':'p1','name':'日期选项','type':'SINGLE_SELECT',
                                'optionSource':{'datasetId':1,'fieldId':102}}],
                 'sources':[],'cells':[]}"""), DATASETS)))
                .extracting(ReportProblem::path, ReportProblem::reason)
                .containsExactly(tuple("parameters[0].optionSource.fieldId", ReportInvalidReason.PARAMETER_TYPE_MISMATCH));

        // optionSource pointing to missing field -> FIELD_NOT_FOUND
        assertThat(Templates.problems(() -> Templates.validate(Templates.json("""
                {'templateVersion':1,'rowCount':1,'columnCount':1,
                 'parameters':[{'id':'p1','name':'缺失字段','type':'SINGLE_SELECT',
                                'optionSource':{'datasetId':1,'fieldId':999}}],
                 'sources':[],'cells':[]}"""), DATASETS)))
                .extracting(ReportProblem::path, ReportProblem::reason)
                .containsExactly(tuple("parameters[0].optionSource.fieldId", ReportInvalidReason.FIELD_NOT_FOUND));

        // MONTH parameter with TODAY relative preset -> PARAMETER_TYPE_MISMATCH
        assertThat(Templates.problems(() -> Templates.validate(Templates.json("""
                {'templateVersion':1,'rowCount':1,'columnCount':1,
                 'parameters':[{'id':'p1','name':'月','type':'MONTH',
                                'defaultValue':{'mode':'RELATIVE','preset':'TODAY'}}],
                 'sources':[],'cells':[]}"""), DATASETS)))
                .extracting(ReportProblem::path, ReportProblem::reason)
                .containsExactly(tuple("parameters[0].defaultValue.preset", ReportInvalidReason.PARAMETER_TYPE_MISMATCH));

        // DATE_RANGE fixed default with invalid calendar date -> PARAMETER_TYPE_MISMATCH
        assertThat(Templates.problems(() -> Templates.validate(Templates.json("""
                {'templateVersion':1,'rowCount':1,'columnCount':1,
                 'parameters':[{'id':'p1','name':'范围','type':'DATE_RANGE',
                                'defaultValue':{'mode':'FIXED','value':['2026-02-30','2026-03-01']}}],
                 'sources':[],'cells':[]}"""), DATASETS)))
                .extracting(ReportProblem::path, ReportProblem::reason)
                .containsExactly(tuple("parameters[0].defaultValue.value", ReportInvalidReason.PARAMETER_TYPE_MISMATCH));

        // MONTH with EQ operator -> OPERATOR_NOT_ALLOWED
        assertThat(Templates.problems(() -> Templates.validate(Templates.json("""
                {'templateVersion':1,'rowCount':1,'columnCount':1,
                 'parameters':[{'id':'p1','name':'月','type':'MONTH'}],
                 'sources':[{'id':'s1','name':'订单','datasetId':1,
                   'filters':[{'fieldId':102,'operator':'EQ','parameterId':'p1'}]}],
                 'cells':[]}"""), DATASETS)))
                .extracting(ReportProblem::path, ReportProblem::sourceId, ReportProblem::reason)
                .containsExactly(tuple("sources[0].filters[0].operator", "s1",
                        ReportInvalidReason.OPERATOR_NOT_ALLOWED));

        // SINGLE_SELECT with dateOffset -> OFFSET_NOT_ALLOWED
        assertThat(Templates.problems(() -> Templates.validate(Templates.json("""
                {'templateVersion':1,'rowCount':1,'columnCount':1,
                 'parameters':[{'id':'p1','name':'区域','type':'SINGLE_SELECT','valueType':'STRING'}],
                 'sources':[{'id':'s1','name':'订单','datasetId':1,
                   'filters':[{'fieldId':104,'operator':'EQ','parameterId':'p1',
                               'dateOffset':{'unit':'DAY','amount':-1}}]}],
                 'cells':[]}"""), DATASETS)))
                .extracting(ReportProblem::path, ReportProblem::sourceId, ReportProblem::reason)
                .containsExactly(tuple("sources[0].filters[0].dateOffset", "s1",
                        ReportInvalidReason.OFFSET_NOT_ALLOWED));

        // Fixed filter with dateOffset -> OFFSET_NOT_ALLOWED
        assertThat(Templates.problems(() -> Templates.validate(Templates.json("""
                {'templateVersion':1,'rowCount':1,'columnCount':1,'parameters':[],
                 'sources':[{'id':'s1','name':'订单','datasetId':1,
                   'filters':[{'fieldId':102,'operator':'EQ','values':['2026-06-01'],
                               'dateOffset':{'unit':'DAY','amount':-1}}]}],
                 'cells':[]}"""), DATASETS)))
                .extracting(ReportProblem::path, ReportProblem::sourceId, ReportProblem::reason)
                .containsExactly(tuple("sources[0].filters[0].dateOffset", "s1",
                        ReportInvalidReason.OFFSET_NOT_ALLOWED));
    }

    @Test
    void infersValueTypeFromOptionSourceFieldWhenOmitted() {
        ReportTemplate parsed = Templates.normalized(Templates.json("""
                {'templateVersion':1,'rowCount':1,'columnCount':1,
                 'parameters':[{'id':'p-qty','name':'数量','type':'SINGLE_SELECT',
                                'optionSource':{'datasetId':1,'fieldId':109}}],
                 'sources':[],'cells':[]}"""));
        TemplateValidator.validate(parsed, DATASETS);
        ReportTemplate resolved = TemplateValidator.resolveParameterValueTypes(parsed, DATASETS);

        assertThat(resolved.parameters().getFirst().valueType())
                .isEqualTo(ReportTemplate.ParameterValueType.INTEGER);
    }

    // ---- both directions and merged cells: paths and messages; the rest is in the samples and the exhaustive test ---

    private static Cell right(String id, int row, int col) {
        return new Cell(id, row, col, Expand.RIGHT, Parent.AUTO,
                new Group("s1", F_STRING, null, SortDirection.ASC));
    }

    private static Cell withUpParent(Cell c, Parent upParent) {
        return new Cell(c.id(), c.row(), c.column(), c.rowSpan(), c.columnSpan(), c.expand(), c.leftParent(), upParent,
                c.style(), c.content());
    }

    private static Cell merged(Cell c, int rows, int columns) {
        return new Cell(c.id(), c.row(), c.column(), rows, columns, c.expand(), c.leftParent(), c.upParent(), c.style(),
                c.content());
    }

    private static ReportProblem onlyProblem(Cell... cells) {
        List<ReportProblem> problems = Templates.problems(() -> TemplateValidator.validate(ofCells(cells), DATASETS));
        assertThat(problems).hasSize(1);
        return problems.getFirst();
    }

    @Test
    void crossParentPointsToTheParentWhenSetAndToTheCellWhenItOnlyStandsThere() {
        ReportProblem set = onlyProblem(right("r", 1, 3),
                withUpParent(group("g", 3, 1, Parent.AUTO, F_STRING2, null), new Parent(Mode.CELL, "r")));
        assertThat(set).extracting(ReportProblem::path, ReportProblem::reason, ReportProblem::relatedCellId)
                .containsExactly("cells[1].upParent", ReportInvalidReason.CROSS_PARENT, "r");
        assertThat(set.message()).startsWith("A3").contains("上父格");

        ReportProblem standing = onlyProblem(right("r", 1, 3), group("g", 3, 3, Parent.AUTO, F_STRING2, null));
        assertThat(standing).extracting(ReportProblem::path, ReportProblem::reason, ReportProblem::relatedCellId)
                .containsExactly("cells[1]", ReportInvalidReason.CROSS_PARENT, "r");
        assertThat(standing.message()).startsWith("C3").contains("C1").contains("列");
    }

    @Test
    void upParentsAreCheckedLikeLeftParents() {
        ReportProblem direction = onlyProblem(group("g", 3, 1, Parent.AUTO, F_STRING2, null),
                withUpParent(agg("a", 3, 2, Parent.AUTO, F_DECIMAL, Aggregation.SUM), new Parent(Mode.CELL, "g")));
        assertThat(direction).extracting(ReportProblem::path, ReportProblem::reason, ReportProblem::relatedCellId)
                .containsExactly("cells[1].upParent", ReportInvalidReason.PARENT_DIRECTION, "g");
        assertThat(direction.message()).contains("上父格").contains("向右");

        assertThat(onlyProblem(withUpParent(right("r", 1, 3), new Parent(Mode.CELL, "r"))))
                .extracting(ReportProblem::path, ReportProblem::reason)
                .containsExactly("cells[0].upParent", ReportInvalidReason.PARENT_CYCLE);

        ReportProblem required = onlyProblem(right("r", 1, 3),
                withUpParent(agg("a", 3, 3, Parent.AUTO, F_DECIMAL, Aggregation.SUM), new Parent(Mode.NONE, null)));
        assertThat(required).extracting(ReportProblem::path, ReportProblem::reason, ReportProblem::relatedCellId)
                .containsExactly("cells[1].upParent", ReportInvalidReason.PARENT_REQUIRED, "r");
    }

    @Test
    void mergedCellMayContainABlockOrBeInItButNotCrossIt() {
        Cell g = group("g", 2, 1, Parent.AUTO, F_STRING, null);
        Cell under = text("under", 3, 1, new Parent(Mode.CELL, "g"));

        ReportProblem crossing = onlyProblem(g, under, merged(text("m", 3, 3, new Parent(Mode.NONE, null)), 2, 1));
        assertThat(crossing).extracting(ReportProblem::path, ReportProblem::reason, ReportProblem::relatedCellId)
                .containsExactly("cells[2]", ReportInvalidReason.MERGE_CROSSES_BLOCK, "g");
        assertThat(crossing.message()).startsWith("C3").contains("A2");

        Cell total = agg("m", 1, 3, new Parent(Mode.NONE, null), F_DECIMAL, Aggregation.SUM);
        TemplateValidator.validate(ofCells(g, under, merged(total, 4, 1)), DATASETS);
        // The same without the merge around the block needs a parent.
        assertThat(onlyProblem(g, under, agg("m", 2, 3, new Parent(Mode.NONE, null), F_DECIMAL, Aggregation.SUM))
                .reason()).isEqualTo(ReportInvalidReason.PARENT_REQUIRED);
    }

    @Test
    void resolvingTheTypesOfParametersKeepsTheColumnWidths() {
        ReportTemplate parsed = Templates.normalized(Templates.json("""
                {'templateVersion':1,'rowCount':1,'columnCount':1,'columnWidths':[{'column':1,'width':90}],
                 'parameters':[{'id':'p','name':'数量','type':'SINGLE_SELECT',
                                'optionSource':{'datasetId':1,'fieldId':109}}],
                 'sources':[],'cells':[]}"""));

        assertThat(TemplateValidator.resolveParameterValueTypes(parsed, DATASETS).columnWidths())
                .containsExactly(new ReportTemplate.ColumnWidth(1, 90));
    }

    // ---- step 10: conditions -----------------------------------------------------------------------

    private static Cell withConditions(Cell c, Condition... conditions) {
        return new Cell(c.id(), c.row(), c.column(), c.rowSpan(), c.columnSpan(), c.expand(), c.leftParent(),
                c.upParent(), c.style(), List.of(conditions), c.content());
    }

    private static Condition when(ConditionOperator operator, Object... values) {
        return new Condition(operator, List.of(values), new ConditionStyle(null, null, true));
    }

    private static Cell number(String id, int row, Condition... conditions) {
        return withConditions(agg(id, row, 1, Parent.AUTO, F_DECIMAL, Aggregation.SUM), conditions);
    }

    private static List<ReportProblem> conditionProblems(Cell... cells) {
        return Templates.problems(() -> TemplateValidator.validate(ofCells(cells), DATASETS));
    }

    /** Every operator on both kinds of cells. */
    @ParameterizedTest
    @EnumSource(ConditionOperator.class)
    void operatorsByTheTypeOfTheCell(ConditionOperator operator) {
        boolean always = operator.valueCount() == 0;
        boolean number = !EnumSet.of(ConditionOperator.CONTAINS, ConditionOperator.NOT_CONTAINS).contains(operator);
        boolean text = always || !number || operator == ConditionOperator.EQ || operator == ConditionOperator.NE;
        Object[] numbers = {new BigDecimal("1"), new BigDecimal("2")};
        for (boolean numeric : new boolean[] {true, false}) {
            Condition condition = when(operator, Arrays.copyOf(numeric ? numbers : new Object[] {"a", "b"},
                    operator.valueCount()));
            Cell cell = numeric ? number("c", 1, condition) : withConditions(text("c", 1, 1, Parent.AUTO), condition);
            if (numeric ? number : text) {
                assertThat(TemplateValidator.validate(ofCells(cell), DATASETS)).isNotNull();
            } else {
                assertThat(conditionProblems(cell)).singleElement()
                        .extracting(ReportProblem::path, ReportProblem::reason, ReportProblem::cellId).containsExactly(
                                "cells[0].conditions[0].operator", ReportInvalidReason.CONDITION_OPERATOR_NOT_ALLOWED, "c");
            }
        }
    }

    @Test
    void cellsThatMayHaveNoConditions() {
        Condition condition = when(ConditionOperator.IS_EMPTY);
        List<ReportProblem> problems = conditionProblems(
                withConditions(agg("date", 1, 1, Parent.AUTO, F_DATE, Aggregation.MAX), condition),
                withConditions(agg("datetime", 2, 1, Parent.AUTO, F_DATETIME, Aggregation.MIN), condition),
                withConditions(group("month", 3, 1, Parent.AUTO, F_DATE, TimeGrain.MONTH), condition),
                withConditions(group("bool", 4, 1, Parent.AUTO, F_BOOL, null), condition),
                withConditions(agg("count", 5, 1, Parent.AUTO, F_DATE, Aggregation.COUNT), condition),
                withConditions(group("text", 6, 1, Parent.AUTO, F_STRING, null), condition));

        assertThat(problems).extracting(ReportProblem::cellId).containsExactly("date", "datetime", "month", "bool");
        assertThat(problems).allMatch(problem -> problem.reason() == ReportInvalidReason.CONDITION_NOT_ALLOWED);
        assertThat(problems.getFirst().path()).isEqualTo("cells[0].conditions");
        assertThat(problems.getFirst().message()).isEqualTo("A1 是日期格，不能设置条件格式，只有数字格和文字格可以");
        assertThat(problems.getLast().message()).startsWith("A4 是布尔格");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-0.00000001", "0.12345678", "0.100000000000", "1234567.12345678", "12345678901234.5",
            "0.000000000", "12345678901234567890", "-9007199254740993", "1E+20", "100.0000000000000000"})
    void numbersThatAConditionMayHave(String number) {
        assertThat(TemplateValidator.validate(ofCells(number("c", 1, when(ConditionOperator.EQ, new BigDecimal(number)))),
                DATASETS)).isNotNull();
    }

    @ParameterizedTest
    @CsvSource({"0.123456789, 8 位小数", "-0.000000001, 8 位小数", "12345678.12345678, 15 位有效数字",
            "123456789012345.6, 15 位有效数字"})
    void numbersWithTooManyDigits(String number, String message) {
        assertThat(conditionProblems(number("c", 1, when(ConditionOperator.EQ, new BigDecimal(number)))))
                .singleElement().satisfies(problem -> {
                    assertThat(problem.reason()).isEqualTo(ReportInvalidReason.CONDITION_VALUE_INVALID);
                    assertThat(problem.path()).isEqualTo("cells[0].conditions[0].values[0]");
                    assertThat(problem.message()).contains(message).doesNotContain(number);
                });
    }

    /** One for each cell: the first condition with a problem, there the operator, the count, the values, their order. */
    @Test
    void theFirstProblemOfEachCell() {
        BigDecimal one = BigDecimal.ONE;
        Condition fine = when(ConditionOperator.GT, one);
        List<ReportProblem> problems = conditionProblems(
                number("a", 1, fine, when(ConditionOperator.CONTAINS), when(ConditionOperator.GT)),
                number("b", 2, when(ConditionOperator.BETWEEN, "x", one, one)),
                number("c", 3, when(ConditionOperator.BETWEEN, BigDecimal.TEN, "x")),
                number("d", 4, fine, fine, when(ConditionOperator.BETWEEN, BigDecimal.TEN, one)),
                number("e", 5, when(ConditionOperator.IS_NOT_EMPTY, one)),
                number("f", 6, when(ConditionOperator.BETWEEN, one, new BigDecimal("1.0"))),
                withConditions(text("g", 7, 1, Parent.AUTO), when(ConditionOperator.EQ, " ")),
                withConditions(text("h", 8, 1, Parent.AUTO), when(ConditionOperator.CONTAINS, "")));

        assertThat(problems).extracting(ReportProblem::path).containsExactly("cells[0].conditions[1].operator",
                "cells[1].conditions[0].values", "cells[2].conditions[0].values[1]", "cells[3].conditions[2].values",
                "cells[4].conditions[0].values", "cells[7].conditions[0].values[0]");
        assertThat(problems).extracting(ReportProblem::message).containsExactly(
                "A1 的第 2 条条件：数字格不能用“包含”，请换一种比较方式",
                "A2 的第 1 条条件：“介于”要填 2 个条件值",
                "A3 的第 1 条条件：数字格的条件值必须是数字",
                "A4 的第 3 条条件：“介于”的第一个值不能大于第二个",
                "A5 的第 1 条条件：“不为空”不能填条件值",
                "A8 的第 1 条条件：条件值不能是空的，要找没有内容的格子请用“为空”");
    }

    /** Problems of the steps before are told alone. */
    @Test
    void conditionsAreCheckedLast() {
        assertThat(conditionProblems(number("a", 1, when(ConditionOperator.GT)),
                new Cell("f", 2, 1, null, Parent.AUTO, new ReportTemplate.Formula("{a} + \"x\""))))
                .extracting(ReportProblem::cellId).containsExactly("f");
    }
}
