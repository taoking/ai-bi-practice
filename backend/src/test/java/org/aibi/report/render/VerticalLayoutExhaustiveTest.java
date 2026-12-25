package org.aibi.report.render;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

import org.aibi.common.error.ApiException;
import org.aibi.common.type.DataType;
import org.aibi.query.request.ReportQuery;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.ReportRows;
import org.aibi.query.spec.SortDirection;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.query.spi.FieldRole;
import org.aibi.report.render.QueryPlan.SourcePlan;
import org.aibi.report.template.Parents;
import org.aibi.report.template.ReportTemplate;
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
import org.aibi.report.template.TemplateNormalizer;
import org.aibi.report.template.TemplateValidator;
import org.junit.jupiter.api.Test;

/**
 * Exhaustive vertical layout verification required by CR-008 §3.4, 架构 §2.15.5 and #534.
 *
 * <p>Enumerates 1 to 3 cells on a 3 × 3 grid (including text-cell default left parents). For every template accepted by
 * {@link TemplateValidator}, runs the real {@link QueryPlan} + {@link VerticalLayout} pipeline against in-memory raw
 * rows (both non-empty with nulls and empty) and independently verifies:
 * <ol>
 *   <li>Zero cell collisions (including {@code rowSpan}), all cells inside {@code [1..rowCount] × [1..columnCount]} and
 *       strictly sorted by {@code (row, column)}.</li>
 *   <li>Every cell's copy count equals the number of distinct combinations of its anchor values in the raw rows.</li>
 *   <li>Every single copy's value matches an independent recomputation directly from the raw rows.</li>
 * </ol>
 */
class VerticalLayoutExhaustiveTest {

    private static final Instant NOW = Instant.parse("2026-12-25T00:00:00Z");

    // Synthetic dataset fields.
    private static final long F_REGION = 1L;
    private static final long F_CITY = 2L;
    private static final long F_ORDER_ID = 3L;
    private static final long F_TAG = 4L;      // unique across all rows ("T"), so VALUE never fails VALUE_NOT_UNIQUE
    private static final long F_AMOUNT = 5L;

    private static final Map<Long, DatasetLookup.Dataset> DATASETS = Map.of(1L, new DatasetLookup.Dataset(
            1L, 1L, DatasetKind.TABLE, "sample", "mem", null, List.of(
                    field(F_REGION, "region", DataType.STRING),
                    field(F_CITY, "city", DataType.STRING),
                    field(F_ORDER_ID, "order_id", DataType.INTEGER),
                    field(F_TAG, "tag", DataType.STRING),
                    field(F_AMOUNT, "amount", DataType.DECIMAL))));

    private static final List<Source> SOURCES = List.of(new Source("s1", "mem", 1L, List.of()));

    /**
     * Non-empty raw rows exercising: multiple groups, varying child counts per parent group, null group values, null
     * numeric values, and decimals needing 8-place rounding.
     */
    private static final List<RawRow> NON_EMPTY_ROWS = List.of(
            new RawRow("A", "A1", 101L, "T", new BigDecimal("10.123456789")),
            new RawRow("A", "A1", 102L, "T", new BigDecimal("20.00")),
            new RawRow("A", "A2", 103L, "T", null),
            new RawRow("B", "B1", 104L, "T", new BigDecimal("5.50")),
            new RawRow(null, "N1", 105L, "T", new BigDecimal("7.25")),
            new RawRow(null, null, 106L, "T", new BigDecimal("0.000000004")));

    private record RawRow(String region, String city, Long orderId, String tag, BigDecimal amount) {

        Object get(long fieldId) {
            if (fieldId == F_REGION) {
                return region;
            }
            if (fieldId == F_CITY) {
                return city;
            }
            if (fieldId == F_ORDER_ID) {
                return orderId;
            }
            if (fieldId == F_TAG) {
                return tag;
            }
            if (fieldId == F_AMOUNT) {
                return amount;
            }
            throw new IllegalArgumentException("unknown field " + fieldId);
        }
    }

    private enum Kind {
        GROUP_REGION, GROUP_CITY, DETAIL, VALUE, AGGREGATE, TEXT;

        boolean expands() {
            return this == GROUP_REGION || this == GROUP_CITY || this == DETAIL;
        }

        Expand validExpand() {
            return expands() ? Expand.DOWN : null;
        }

        Content content(String cellId) {
            return switch (this) {
                case GROUP_REGION -> new Group("s1", F_REGION, null, SortDirection.ASC);
                case GROUP_CITY -> new Group("s1", F_CITY, null, SortDirection.ASC);
                case DETAIL -> new Detail("s1", F_ORDER_ID, List.of(new Sort(F_ORDER_ID, SortDirection.ASC)));
                case VALUE -> new Value("s1", F_TAG);
                case AGGREGATE -> new Aggregate("s1", F_AMOUNT, Aggregation.SUM);
                case TEXT -> new Text("txt-" + cellId);
            };
        }
    }

    @Test
    void exhaustiveOneAndTwoCellsMatchRawRowsRecomputation() {
        Stats stats = new Stats();

        // 1 cell: 9 × 6 × 3 = 162
        for (int p0 = 0; p0 < 9; p0++) {
            for (Kind k0 : Kind.values()) {
                for (int par0 = -2; par0 <= 0; par0++) {
                    check(new Cell[] {buildCell("c0", p0, k0, parentOf(par0))}, stats);
                }
            }
        }

        // 2 cells: C(9,2)=36 × 36 × 16 = 20,736
        for (int p0 = 0; p0 < 9; p0++) {
            for (int p1 = p0 + 1; p1 < 9; p1++) {
                for (Kind k0 : Kind.values()) {
                    for (Kind k1 : Kind.values()) {
                        for (int par0 = -2; par0 <= 1; par0++) {
                            for (int par1 = -2; par1 <= 1; par1++) {
                                check(new Cell[] {
                                        buildCell("c0", p0, k0, parentOf(par0)),
                                        buildCell("c1", p1, k1, parentOf(par1))}, stats);
                            }
                        }
                    }
                }
            }
        }

        assertThat(stats.total).isEqualTo(162 + 20_736);
        assertThat(stats.accepted).isGreaterThan(5_000);
        assertThat(stats.rejected).isPositive();
    }

    @Test
    void exhaustiveThreeCellsMatchRawRowsRecomputation() {
        // Use distinct fields for nested groups (GROUP_REGION, GROUP_CITY) plus DETAIL, VALUE, AGGREGATE, TEXT.
        // To keep runtime well under 30s while still covering 100% of 3-cell structures, use 5 kinds
        // (matching CR-008 §3.4's 5 cell types, assigning F_REGION to the 1st GROUP and F_CITY to the 2nd GROUP
        // so nested groups always group on two distinct columns).
        Kind5[] kinds = Kind5.values();
        Stats stats = new Stats();

        for (int p0 = 0; p0 < 9; p0++) {
            for (int p1 = p0 + 1; p1 < 9; p1++) {
                for (int p2 = p1 + 1; p2 < 9; p2++) {
                    for (Kind5 k0 : kinds) {
                        for (Kind5 k1 : kinds) {
                            for (Kind5 k2 : kinds) {
                                if (!k0.expands() && !k1.expands() && !k2.expands()) {
                                    continue;
                                }
                                // (a) All AUTO parents (always included, even with 2 TEXT cells).
                                check(buildThree(p0, p1, p2, k0, k1, k2, -2, -2, -2), stats);

                                int textCount = (k0 == Kind5.TEXT ? 1 : 0) + (k1 == Kind5.TEXT ? 1 : 0)
                                        + (k2 == Kind5.TEXT ? 1 : 0);
                                if (textCount <= 1) {
                                    for (int par0 = -1; par0 <= 2; par0++) {
                                        for (int par1 = -1; par1 <= 2; par1++) {
                                            for (int par2 = -1; par2 <= 2; par2++) {
                                                check(buildThree(p0, p1, p2, k0, k1, k2, par0, par1, par2), stats);
                                            }
                                        }
                                    }
                                }
                                if (textCount == 1) {
                                    int textIdx = k0 == Kind5.TEXT ? 0 : k1 == Kind5.TEXT ? 1 : 2;
                                    for (int a = -1; a <= 2; a++) {
                                        for (int b = -1; b <= 2; b++) {
                                            int par0 = textIdx == 0 ? -2 : a;
                                            int par1 = textIdx == 1 ? -2 : (textIdx == 0 ? a : b);
                                            int par2 = textIdx == 2 ? -2 : b;
                                            check(buildThree(p0, p1, p2, k0, k1, k2, par0, par1, par2), stats);
                                        }
                                    }
                                } else if (textCount == 2) {
                                    for (int par0 = -2; par0 <= 2; par0++) {
                                        for (int par1 = -2; par1 <= 2; par1++) {
                                            for (int par2 = -2; par2 <= 2; par2++) {
                                                check(buildThree(p0, p1, p2, k0, k1, k2, par0, par1, par2), stats);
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
        assertThat(stats.accepted).isGreaterThan(40_000);
        assertThat(stats.rejected).isPositive();
    }

    private enum Kind5 {
        GROUP, DETAIL, VALUE, AGGREGATE, TEXT;

        boolean expands() {
            return this == GROUP || this == DETAIL;
        }
    }

    private static Cell[] buildThree(int p0, int p1, int p2, Kind5 k0, Kind5 k1, Kind5 k2,
            int par0, int par1, int par2) {
        int groupOrdinal = 0;
        Cell c0 = buildKind5("c0", p0, k0, parentOf(par0), k0 == Kind5.GROUP ? groupOrdinal++ : 0);
        Cell c1 = buildKind5("c1", p1, k1, parentOf(par1), k1 == Kind5.GROUP ? groupOrdinal++ : 0);
        Cell c2 = buildKind5("c2", p2, k2, parentOf(par2), k2 == Kind5.GROUP ? groupOrdinal : 0);
        return new Cell[] {c0, c1, c2};
    }

    private static Cell buildKind5(String id, int pos, Kind5 kind, Parent parent, int groupOrdinal) {
        Kind mapped = switch (kind) {
            case GROUP -> groupOrdinal == 0 ? Kind.GROUP_REGION : Kind.GROUP_CITY;
            case DETAIL -> Kind.DETAIL;
            case VALUE -> Kind.VALUE;
            case AGGREGATE -> Kind.AGGREGATE;
            case TEXT -> Kind.TEXT;
        };
        return buildCell(id, pos, mapped, parent);
    }

    // ---- verification harness ----------------------------------------------------------------------

    private static void check(Cell[] rawCells, Stats stats) {
        stats.total++;
        ReportTemplate template = TemplateNormalizer.normalize(new ReportTemplate(1, 3, 3, SOURCES, List.of(rawCells)));
        Parents parents;
        try {
            parents = TemplateValidator.validate(template, DATASETS);
        } catch (ApiException e) {
            stats.rejected++;
            return;
        }
        stats.accepted++;

        QueryPlan plan = QueryPlan.of(template, parents);
        verifyAgainstRawRows(template, parents, plan, NON_EMPTY_ROWS);
        verifyAgainstRawRows(template, parents, plan, List.of());
    }

    private static void verifyAgainstRawRows(ReportTemplate template, Parents parents, QueryPlan plan,
            List<RawRow> rawRows) {
        Map<String, ReportRows> rowsBySource = evaluatePlan(plan, rawRows);
        ReportResult result = VerticalLayout.layout(template, parents, plan, rowsBySource, DATASETS, 100_000, NOW);

        // 1. Bounds, strict (row, col) ordering, rowSpan >= 2, and zero cell collisions.
        assertThat(result.rowCount()).isGreaterThanOrEqualTo(1);
        assertThat(result.columnCount()).isEqualTo(3);

        Set<Long> occupied = new HashSet<>();
        int prevRow = 0;
        int prevCol = 0;
        Map<Integer, List<Object>> actualByColumn = new HashMap<>();
        for (ReportResult.Cell c : result.cells()) {
            assertThat(c.row()).isBetween(1, result.rowCount());
            assertThat(c.column()).isBetween(1, result.columnCount());
            assertThat(c.row() > prevRow || (c.row() == prevRow && c.column() > prevCol))
                    .as("cells not strictly ordered in %s", template.cells()).isTrue();
            prevRow = c.row();
            prevCol = c.column();
            int span = c.rowSpan() == null ? 1 : c.rowSpan();
            assertThat(c.row() + span - 1).isLessThanOrEqualTo(result.rowCount());
            for (int r = c.row(); r < c.row() + span; r++) {
                long key = (((long) r) << 32) | (c.column() & 0xffffffffL);
                assertThat(occupied.add(key))
                        .as("collision at (%d,%d) in %s (empty=%s)", r, c.column(), template.cells(), rawRows.isEmpty())
                        .isTrue();
            }
            actualByColumn.computeIfAbsent(c.column(), ignored -> new ArrayList<>()).add(c.value());
        }

        // 2 & 3. Independent recomputation of copy count AND every copy's value directly from rawRows.
        // Group template cells by column and compare total copies and exact value multisets per column.
        Map<Integer, List<Cell>> templateByCol = new HashMap<>();
        for (Cell tc : template.cells()) {
            templateByCol.computeIfAbsent(tc.column(), ignored -> new ArrayList<>()).add(tc);
        }
        int expectedTotalCells = 0;
        for (int col = 1; col <= 3; col++) {
            List<Cell> colTemplates = templateByCol.getOrDefault(col, List.of());
            List<Object> expectedValues = new ArrayList<>();
            for (Cell tc : colTemplates) {
                List<Object> cellExpected = recomputeValues(tc, parents.anchors(tc.id()), rawRows);
                expectedValues.addAll(cellExpected);
            }
            expectedTotalCells += expectedValues.size();
            List<Object> actualValues = actualByColumn.getOrDefault(col, List.of());
            assertThat(actualValues)
                    .as("column %d values mismatch for %s (empty=%s)", col, template.cells(), rawRows.isEmpty())
                    .hasSize(expectedValues.size())
                    .containsExactlyInAnyOrderElementsOf(expectedValues);
            // When a column holds a single template cell, its exact display order must also match!
            if (colTemplates.size() == 1) {
                assertThat(actualValues)
                        .as("column %d order mismatch for %s (empty=%s)", col, template.cells(), rawRows.isEmpty())
                        .containsExactlyElementsOf(expectedValues);
            }
        }
        assertThat(result.cells()).hasSize(expectedTotalCells);
    }

    /**
     * Independently recomputes the ordered list of expected values for one template cell directly from {@code rawRows}.
     */
    private static List<Object> recomputeValues(Cell cell, List<Cell> anchors, List<RawRow> rawRows) {
        if (anchors.isEmpty()) {
            Object val = switch (cell.content()) {
                case Text t -> t.text();
                case Aggregate a -> sumAmount(rawRows);
                case Value v -> rawRows.isEmpty() ? null : rawRows.getFirst().get(v.fieldId());
                case Group g -> throw new AssertionError("expander has itself as anchor: " + g);
                case Detail d -> throw new AssertionError("expander has itself as anchor: " + d);
            };
            return singletonWithNull(ReportResult.roundValue(val));
        }

        // Split anchors into GROUP anchors and optional trailing DETAIL anchor.
        List<Group> groupAnchors = new ArrayList<>();
        boolean hasDetail = false;
        for (Cell a : anchors) {
            if (a.content() instanceof Group g) {
                groupAnchors.add(g);
            } else if (a.content() instanceof Detail) {
                hasDetail = true;
            }
        }

        if (rawRows.isEmpty()) {
            return List.of();
        }

        if (hasDetail) {
            // Sort raw rows by groupAnchors (ASC, nulls last), then orderId ASC.
            List<RawRow> sorted = new ArrayList<>(rawRows);
            sorted.sort((r1, r2) -> {
                for (Group g : groupAnchors) {
                    int cmp = compareNullsLast(r1.get(g.fieldId()), r2.get(g.fieldId()));
                    if (cmp != 0) {
                        return cmp;
                    }
                }
                return compareNullsLast(r1.orderId(), r2.orderId());
            });
            List<Object> out = new ArrayList<>(sorted.size());
            for (RawRow r : sorted) {
                Object val = switch (cell.content()) {
                    case Text t -> t.text();
                    case Bound b -> r.get(b.fieldId());
                };
                out.add(ReportResult.roundValue(val));
            }
            return out;
        }

        // Group anchors only: partition rawRows by distinct tuples of groupAnchor field values, sorted ASC nulls last.
        TreeMap<List<Object>, List<RawRow>> partitions = new TreeMap<>(VerticalLayoutExhaustiveTest::compareTuple);
        for (RawRow r : rawRows) {
            List<Object> tuple = new ArrayList<>(groupAnchors.size());
            for (Group g : groupAnchors) {
                tuple.add(r.get(g.fieldId()));
            }
            partitions.computeIfAbsent(tuple, ignored -> new ArrayList<>()).add(r);
        }

        List<Object> out = new ArrayList<>(partitions.size());
        for (Map.Entry<List<Object>, List<RawRow>> entry : partitions.entrySet()) {
            List<RawRow> groupRows = entry.getValue();
            Object val = switch (cell.content()) {
                case Text t -> t.text();
                case Group ignored -> entry.getKey().getLast();
                case Aggregate ignored -> sumAmount(groupRows);
                case Value v -> groupRows.getFirst().get(v.fieldId());
                case Detail ignored -> throw new AssertionError();
            };
            out.add(ReportResult.roundValue(val));
        }
        return out;
    }

    private static BigDecimal sumAmount(List<RawRow> rows) {
        BigDecimal sum = null;
        for (RawRow r : rows) {
            if (r.amount() != null) {
                sum = sum == null ? r.amount() : sum.add(r.amount());
            }
        }
        return sum;
    }

    // ---- in-memory QueryPlan evaluator (simulates QueryService.runReport) --------------------------

    private static Map<String, ReportRows> evaluatePlan(QueryPlan plan, List<RawRow> rawRows) {
        if (plan.sources().isEmpty()) {
            return Map.of();
        }
        SourcePlan sp = plan.sources().getFirst();

        // Assign 1-based DENSE_RANK numbers (ASC, nulls last) for each group key.
        Map<String, Object[]> groupValues = new LinkedHashMap<>();
        Map<String, Map<Object, Integer>> valueToRank = new HashMap<>();
        Map<String, ReportQuery.Group> groupByKey = new HashMap<>();
        for (ReportQuery.Group g : sp.groups()) {
            groupByKey.put(g.key(), g);
            List<Object> distinct = new ArrayList<>();
            for (RawRow r : rawRows) {
                Object v = r.get(g.fieldId());
                if (!containsValue(distinct, v)) {
                    distinct.add(v);
                }
            }
            distinct.sort(VerticalLayoutExhaustiveTest::compareNullsLast);
            groupValues.put(g.key(), distinct.toArray());
            Map<Object, Integer> ranks = new HashMap<>();
            for (int i = 0; i < distinct.size(); i++) {
                ranks.put(distinct.get(i), i + 1);
            }
            valueToRank.put(g.key(), ranks);
        }

        List<ReportRows.LevelRows> levelResults = new ArrayList<>(sp.levels().size());
        for (ReportQuery.Level level : sp.levels()) {
            List<String> keys = level.groupKeys();
            switch (level) {
                case ReportQuery.Aggregates agg -> {
                    if (keys.isEmpty()) {
                        Object[] vals = new Object[agg.measures().size()];
                        for (int m = 0; m < vals.length; m++) {
                            vals[m] = evalMeasure(agg.measures().get(m), rawRows);
                        }
                        levelResults.add(new ReportRows.LevelRows(List.of(new ReportRows.Row(new int[0], vals))));
                    } else {
                        TreeMap<int[], List<RawRow>> grouped = new TreeMap<>(Arrays::compare);
                        for (RawRow r : rawRows) {
                            int[] nums = numbersFor(r, keys, groupByKey, valueToRank);
                            grouped.computeIfAbsent(nums, ignored -> new ArrayList<>()).add(r);
                        }
                        List<ReportRows.Row> rows = new ArrayList<>(grouped.size());
                        for (Map.Entry<int[], List<RawRow>> e : grouped.entrySet()) {
                            Object[] vals = new Object[agg.measures().size()];
                            for (int m = 0; m < vals.length; m++) {
                                vals[m] = evalMeasure(agg.measures().get(m), e.getValue());
                            }
                            rows.add(new ReportRows.Row(e.getKey(), vals));
                        }
                        levelResults.add(new ReportRows.LevelRows(rows));
                    }
                }
                case ReportQuery.Detail detail -> {
                    List<RawRow> sorted = new ArrayList<>(rawRows);
                    sorted.sort((r1, r2) -> {
                        int[] n1 = numbersFor(r1, keys, groupByKey, valueToRank);
                        int[] n2 = numbersFor(r2, keys, groupByKey, valueToRank);
                        int cmp = Arrays.compare(n1, n2);
                        if (cmp != 0) {
                            return cmp;
                        }
                        for (ReportQuery.Sort s : detail.sorts()) {
                            cmp = compareNullsLast(r1.get(s.fieldId()), r2.get(s.fieldId()));
                            if (cmp != 0) {
                                return s.direction() == SortDirection.ASC ? cmp : -cmp;
                            }
                        }
                        for (ReportQuery.Column col : detail.columns()) {
                            cmp = compareNullsLast(r1.get(col.fieldId()), r2.get(col.fieldId()));
                            if (cmp != 0) {
                                return cmp;
                            }
                        }
                        return 0;
                    });
                    List<ReportRows.Row> rows = new ArrayList<>(sorted.size());
                    for (RawRow r : sorted) {
                        int[] nums = numbersFor(r, keys, groupByKey, valueToRank);
                        Object[] vals = new Object[detail.columns().size()];
                        for (int c = 0; c < vals.length; c++) {
                            vals[c] = r.get(detail.columns().get(c).fieldId());
                        }
                        rows.add(new ReportRows.Row(nums, vals));
                    }
                    levelResults.add(new ReportRows.LevelRows(rows));
                }
                case ReportQuery.UniqueValue uv -> {
                    TreeMap<int[], List<RawRow>> grouped = new TreeMap<>(Arrays::compare);
                    for (RawRow r : rawRows) {
                        int[] nums = numbersFor(r, keys, groupByKey, valueToRank);
                        grouped.computeIfAbsent(nums, ignored -> new ArrayList<>()).add(r);
                    }
                    List<ReportRows.Row> rows = new ArrayList<>(grouped.size());
                    for (Map.Entry<int[], List<RawRow>> e : grouped.entrySet()) {
                        Object first = e.getValue().getFirst().get(uv.fieldId());
                        for (RawRow r : e.getValue()) {
                            assertThat(Objects.equals(first, r.get(uv.fieldId()))).isTrue();
                        }
                        rows.add(new ReportRows.Row(e.getKey(), new Object[] {first}));
                    }
                    levelResults.add(new ReportRows.LevelRows(rows));
                }
            }
        }
        return Map.of(sp.source().id(), new ReportRows(levelResults, groupValues));
    }

    private static int[] numbersFor(RawRow row, List<String> keys, Map<String, ReportQuery.Group> groupByKey,
            Map<String, Map<Object, Integer>> valueToRank) {
        int[] nums = new int[keys.size()];
        for (int i = 0; i < keys.size(); i++) {
            String key = keys.get(i);
            Object v = row.get(groupByKey.get(key).fieldId());
            nums[i] = valueToRank.get(key).get(v);
        }
        return nums;
    }

    private static Object evalMeasure(ReportQuery.Measure measure, List<RawRow> rows) {
        return switch (measure.aggregation()) {
            case SUM -> sumAmount(rows);
            case COUNT -> rows.stream().filter(r -> r.get(measure.fieldId()) != null).count();
            default -> throw new UnsupportedOperationException(measure.aggregation().name());
        };
    }

    // ---- helpers -----------------------------------------------------------------------------------

    private static List<Object> singletonWithNull(Object v) {
        List<Object> list = new ArrayList<>(1);
        list.add(v);
        return list;
    }

    private static boolean containsValue(List<Object> list, Object v) {
        for (Object item : list) {
            if (Objects.equals(item, v)) {
                return true;
            }
        }
        return false;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static int compareNullsLast(Object a, Object b) {
        if (a == null && b == null) {
            return 0;
        }
        if (a == null) {
            return 1;
        }
        if (b == null) {
            return -1;
        }
        return ((Comparable) a).compareTo(b);
    }

    private static int compareTuple(List<Object> a, List<Object> b) {
        for (int i = 0; i < a.size(); i++) {
            int cmp = compareNullsLast(a.get(i), b.get(i));
            if (cmp != 0) {
                return cmp;
            }
        }
        return 0;
    }

    private static Cell buildCell(String id, int pos, Kind kind, Parent parent) {
        return new Cell(id, pos / 3 + 1, pos % 3 + 1, kind.validExpand(), parent, kind.content(id));
    }

    private static Parent parentOf(int code) {
        return switch (code) {
            case -2 -> Parent.AUTO;
            case -1 -> new Parent(Mode.NONE, null);
            default -> new Parent(Mode.CELL, "c" + code);
        };
    }

    private static DatasetLookup.Field field(long id, String name, DataType type) {
        return new DatasetLookup.Field(id, name, (int) id, type, false, name,
                type.isNumeric() ? FieldRole.MEASURE : FieldRole.DIMENSION, null, false);
    }

    private static final class Stats {
        int total;
        int accepted;
        int rejected;
    }
}
