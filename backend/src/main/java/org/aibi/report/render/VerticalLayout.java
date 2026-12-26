package org.aibi.report.render;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;

import org.aibi.common.type.DataType;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.ReportRows;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.report.render.QueryPlan.AggregateBinding;
import org.aibi.report.render.QueryPlan.DetailBinding;
import org.aibi.report.render.QueryPlan.GroupBinding;
import org.aibi.report.render.QueryPlan.SourcePlan;
import org.aibi.report.render.ReportResult.Style;
import org.aibi.report.template.Parents;
import org.aibi.report.template.Parents.Block;
import org.aibi.report.template.ReportTemplate;
import org.aibi.report.template.ReportTemplate.Aggregate;
import org.aibi.report.template.ReportTemplate.Bound;
import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.ReportTemplate.Detail;
import org.aibi.report.template.ReportTemplate.Expand;
import org.aibi.report.template.ReportTemplate.Group;
import org.aibi.report.template.ReportTemplate.Source;
import org.aibi.report.template.ReportTemplate.Text;
import org.aibi.report.template.ReportTemplate.Value;
import org.aibi.report.template.ReportTooLargeDetails;
import org.aibi.report.template.ReportTooLargeDetails.Limit;

/**
 * Vertical report layout engine (CR-008 §3.4, §5.5.6, §5.6, 架构 §2.15.5).
 *
 * <p>Runs in two phases so oversized results fail before allocating cells:
 * <ol>
 *   <li>Measure: checks {@code RESULT_COLUMNS} ({@value #MAX_RESULT_COLUMNS}) and recursively computes exact row count,
 *       failing fast with 422 {@code REPORT_TOO_LARGE} ({@code RESULT_CELLS}) as soon as {@code rows × columns} exceeds
 *       {@code maxCells}.</li>
 *   <li>Emit: places every cell copy (including {@code null} values), merges sole anchored outer cells across child
 *       segments, aligns unmerged / anchorless outer cells with the first copy of their nearest block, deduplicates
 *       styles, rounds numbers on write into {@link ReportResult}, and sorts cells by {@code (row, column)}. Fails with
 *       422 {@code REPORT_TOO_LARGE} ({@code RESULT_TEXT_LENGTH}) once the interpolated texts placed exceed
 *       {@link ResultTextBudget#MAX}.</li>
 * </ol>
 */
public final class VerticalLayout {

    /** Maximum columns in a rendered report (openapi {@code ReportTooLargeDetails.RESULT_COLUMNS}). */
    public static final int MAX_RESULT_COLUMNS = 200;

    private static final int[] EMPTY_NUMBERS = new int[0];
    private static final Comparator<Cell> BY_ROW_THEN_COL = Comparator.comparingInt(Cell::row)
            .thenComparingInt(Cell::column);
    private static final Comparator<ReportResult.Cell> RESULT_ORDER = Comparator
            .comparingInt(ReportResult.Cell::row)
            .thenComparingInt(ReportResult.Cell::column);

    private VerticalLayout() {
    }

    /** Data read by {@link VerticalLayout}; decoupled from {@code QueryService} so layout can be tested in memory. */
    public interface LayoutData {

        /** Distinct child group numbers (ascending = display order) for {@code groupCellId} under parent group numbers. */
        int[] groupChildren(String groupCellId, int[] parentGroupNumbers);

        /** Display value of {@code groupCellId} for 1-based {@code groupNumber}. */
        Object groupValue(String groupCellId, int groupNumber);

        /** Detail row value arrays for {@code detailCellId} under parent group numbers, in query order. */
        List<Object[]> detailRows(String detailCellId, int[] parentGroupNumbers);

        /** Column value of {@code cellId} ({@code DETAIL} itself or child {@code VALUE}) from one detail row. */
        Object detailColumnValue(String detailCellId, Object[] detailRow, String cellId);

        /** Aggregated value for {@code aggCellId} under {@code groupNumbers}; empty groups give 0 for COUNT/COUNT_DISTINCT. */
        Object aggregateValue(String aggCellId, Aggregation aggregation, int[] groupNumbers);

        /** Unique value for standalone {@code VALUE} cell {@code valueCellId} under {@code groupNumbers}, or {@code null}. */
        Object uniqueValue(String valueCellId, int[] groupNumbers);
    }

    /** Lays out a validated template using fetched {@link ReportRows} indexed by source ID. */
    public static ReportResult layout(ReportTemplate template, Parents parents, QueryPlan plan,
            Map<String, ReportRows> rowsBySource, Map<Long, DatasetLookup.Dataset> datasets, int maxCells,
            Instant generatedAt) {
        return layout(template, parents, plan, rowsBySource, datasets, Map.of(), maxCells, generatedAt);
    }

    /** Lays out a validated template using fetched {@link ReportRows} and resolved interpolated text values. */
    public static ReportResult layout(ReportTemplate template, Parents parents, QueryPlan plan,
            Map<String, ReportRows> rowsBySource, Map<Long, DatasetLookup.Dataset> datasets,
            Map<String, String> textValues, int maxCells, Instant generatedAt) {
        return layout(template, parents, ReportRowsData.from(plan, rowsBySource), datasets, textValues, maxCells,
                generatedAt);
    }

    /** Lays out a validated template against any {@link LayoutData} implementation. */
    public static ReportResult layout(ReportTemplate template, Parents parents, LayoutData data,
            Map<Long, DatasetLookup.Dataset> datasets, int maxCells, Instant generatedAt) {
        return layout(template, parents, data, datasets, Map.of(), maxCells, generatedAt);
    }

    /** Lays out a validated template against any {@link LayoutData} implementation and resolved text values. */
    public static ReportResult layout(ReportTemplate template, Parents parents, LayoutData data,
            Map<Long, DatasetLookup.Dataset> datasets, Map<String, String> textValues, int maxCells,
            Instant generatedAt) {
        Objects.requireNonNull(template, "template");
        Objects.requireNonNull(parents, "parents");
        Objects.requireNonNull(data, "data");
        Objects.requireNonNull(datasets, "datasets");
        Objects.requireNonNull(textValues, "textValues");
        Objects.requireNonNull(generatedAt, "generatedAt");
        if (maxCells < 1) {
            throw new IllegalArgumentException("maxCells must be >= 1");
        }

        int resultColumns = template.columnCount();
        if (resultColumns > MAX_RESULT_COLUMNS) {
            throw ReportTooLargeDetails.exception(Limit.RESULT_COLUMNS, MAX_RESULT_COLUMNS,
                    "报表结果超过 " + MAX_RESULT_COLUMNS + " 列上限，请缩小范围");
        }

        int maxAllowedRows = maxCells / resultColumns;
        if (maxAllowedRows < 1) {
            throw resultCellsTooLarge(maxCells);
        }

        ScopePlan root = buildScopeTree(template, parents);

        // Phase 1: compute total row count and check RESULT_CELLS before allocating output cells.
        int totalRows = measure(root, EMPTY_NUMBERS, List.of(), data, maxAllowedRows, maxCells);

        // Phase 2: emit all cells into the sparse result.
        Map<String, Style> cellStyles = resolveCellStyles(template, datasets);
        Map<Style, Integer> styleIndices = new LinkedHashMap<>();
        List<Style> styles = new ArrayList<>();
        List<ReportResult.Cell> out = new ArrayList<>();

        Emitter emitter = new Emitter(data, textValues, cellStyles, styleIndices, styles, out);
        int emittedRows = emitter.emit(root, 1, EMPTY_NUMBERS, null, null, List.of());
        if (emittedRows != totalRows) {
            throw new IllegalStateException("Measured " + totalRows + " rows but emitted " + emittedRows);
        }

        out.sort(RESULT_ORDER);
        return new ReportResult(totalRows, resultColumns, out, styles, List.of(), generatedAt);
    }

    // ---- Phase 1: measure --------------------------------------------------------------------------

    private static int measure(ScopePlan scope, int[] groupNumbers, List<Cell> carriedCells, LayoutData data,
            int remainingBudget, int maxCells) {
        int totalHeight = 0;
        int row = scope.fromRow;
        int segIdx = 0;

        while (row <= scope.toRow) {
            if (segIdx < scope.segments.size() && scope.segments.get(segIdx).startRow == row) {
                SegmentPlan seg = scope.segments.get(segIdx++);
                Map<ScopePlan, List<Cell>> routedByBlock = routeCells(seg, carriedCells);
                int segHeight = 1;

                for (ScopePlan blockPlan : seg.blocks) {
                    List<Cell> routed = routedByBlock.getOrDefault(blockPlan, List.of());
                    int blockBudget = remainingBudget - totalHeight;
                    int blockHeight;
                    if (blockPlan.detailScope) {
                        int copies = data.detailRows(blockPlan.expander.id(), groupNumbers).size();
                        if (copies == 0) {
                            blockHeight = emptyBlockHeight(seg.startRow, routed);
                        } else {
                            long copySpan = (long) blockPlan.toRow - blockPlan.fromRow + 1;
                            long h = copies * copySpan;
                            if (h > blockBudget) {
                                throw resultCellsTooLarge(maxCells);
                            }
                            blockHeight = (int) h;
                        }
                    } else {
                        int[] children = data.groupChildren(blockPlan.expander.id(), groupNumbers);
                        if (children.length == 0) {
                            blockHeight = emptyBlockHeight(seg.startRow, routed);
                        } else {
                            blockHeight = 0;
                            for (int i = 0; i < children.length; i++) {
                                int[] nextGroups = append(groupNumbers, children[i]);
                                List<Cell> childCarried = i == 0 ? routed : List.of();
                                int copyH = measure(blockPlan, nextGroups, childCarried, data,
                                        blockBudget - blockHeight, maxCells);
                                blockHeight += copyH;
                                if (blockHeight > blockBudget) {
                                    throw resultCellsTooLarge(maxCells);
                                }
                            }
                        }
                    }
                    if (blockHeight > blockBudget) {
                        throw resultCellsTooLarge(maxCells);
                    }
                    segHeight = Math.max(segHeight, blockHeight);
                }

                totalHeight += segHeight;
                if (totalHeight > remainingBudget) {
                    throw resultCellsTooLarge(maxCells);
                }
                row = seg.endRow + 1;
            } else {
                totalHeight++;
                if (totalHeight > remainingBudget) {
                    throw resultCellsTooLarge(maxCells);
                }
                row++;
            }
        }
        return totalHeight;
    }

    private static Map<ScopePlan, List<Cell>> routeCells(SegmentPlan seg, List<Cell> carriedCells) {
        if (seg.unmergedOuterCells.isEmpty() && carriedCells.isEmpty()) {
            return Map.of();
        }
        Map<ScopePlan, List<Cell>> routed = new HashMap<>();
        for (Cell cell : seg.unmergedOuterCells) {
            routed.computeIfAbsent(seg.selectBlock(cell.column()), ignored -> new ArrayList<>()).add(cell);
        }
        for (Cell cell : carriedCells) {
            if (cell.row() >= seg.startRow && cell.row() <= seg.endRow) {
                routed.computeIfAbsent(seg.selectBlock(cell.column()), ignored -> new ArrayList<>()).add(cell);
            }
        }
        return routed;
    }

    private static int emptyBlockHeight(int segStartRow, List<Cell> routed) {
        int height = 1;
        for (Cell cell : routed) {
            height = Math.max(height, cell.row() - segStartRow + 1);
        }
        return height;
    }

    private static RuntimeException resultCellsTooLarge(int maxCells) {
        return ReportTooLargeDetails.exception(Limit.RESULT_CELLS, maxCells,
                "报表结果超过 " + maxCells + " 格上限，请缩小筛选范围");
    }

    // ---- Phase 2: emit -----------------------------------------------------------------------------

    private record CarriedCell(Cell cell, Object value) {
    }

    private static final class Emitter {

        private final LayoutData data;
        private final Map<String, String> textValues;
        private final Map<String, Style> cellStyles;
        private final Map<Style, Integer> styleIndices;
        private final List<Style> styles;
        private final List<ReportResult.Cell> out;
        private final ResultTextBudget textBudget = new ResultTextBudget();

        Emitter(LayoutData data, Map<String, String> textValues, Map<String, Style> cellStyles,
                Map<Style, Integer> styleIndices, List<Style> styles, List<ReportResult.Cell> out) {
            this.data = data;
            this.textValues = textValues;
            this.cellStyles = cellStyles;
            this.styleIndices = styleIndices;
            this.styles = styles;
            this.out = out;
        }

        int emit(ScopePlan scope, int startResultRow, int[] groupNumbers, String detailId, Object[] detailRow,
                List<CarriedCell> carriedCells) {
            int cursorRow = startResultRow;
            int row = scope.fromRow;
            int segIdx = 0;

            while (row <= scope.toRow) {
                if (segIdx < scope.segments.size() && scope.segments.get(segIdx).startRow == row) {
                    SegmentPlan seg = scope.segments.get(segIdx++);
                    Map<ScopePlan, List<CarriedCell>> routedByBlock = routeCarried(seg, carriedCells, groupNumbers,
                            detailId, detailRow);
                    int segHeight = 1;

                    for (ScopePlan blockPlan : seg.blocks) {
                        List<CarriedCell> routed = routedByBlock.getOrDefault(blockPlan, List.of());
                        if (blockPlan.detailScope) {
                            List<Object[]> rows = data.detailRows(blockPlan.expander.id(), groupNumbers);
                            if (rows.isEmpty()) {
                                segHeight = Math.max(segHeight, emitEmptyBlock(cursorRow, seg.startRow, routed));
                            } else {
                                int blockCursor = cursorRow;
                                for (int i = 0; i < rows.size(); i++) {
                                    List<CarriedCell> childCarried = i == 0 ? routed : List.of();
                                    blockCursor += emit(blockPlan, blockCursor, groupNumbers, blockPlan.expander.id(),
                                            rows.get(i), childCarried);
                                }
                                segHeight = Math.max(segHeight, blockCursor - cursorRow);
                            }
                        } else {
                            int[] children = data.groupChildren(blockPlan.expander.id(), groupNumbers);
                            if (children.length == 0) {
                                segHeight = Math.max(segHeight, emitEmptyBlock(cursorRow, seg.startRow, routed));
                            } else {
                                int blockCursor = cursorRow;
                                for (int i = 0; i < children.length; i++) {
                                    int[] nextGroups = append(groupNumbers, children[i]);
                                    List<CarriedCell> childCarried = i == 0 ? routed : List.of();
                                    blockCursor += emit(blockPlan, blockCursor, nextGroups, null, null, childCarried);
                                }
                                segHeight = Math.max(segHeight, blockCursor - cursorRow);
                            }
                        }
                    }

                    Integer rowSpan = segHeight >= 2 ? segHeight : null;
                    for (Cell merged : seg.mergedOuterCells) {
                        Object value = evaluate(merged, groupNumbers, detailId, detailRow);
                        place(merged, cursorRow, rowSpan, value);
                    }

                    cursorRow += segHeight;
                    row = seg.endRow + 1;
                } else {
                    for (Cell cell : scope.plainRowCells.getOrDefault(row, List.of())) {
                        Object value = evaluate(cell, groupNumbers, detailId, detailRow);
                        place(cell, cursorRow, null, value);
                    }
                    for (CarriedCell cc : carriedCells) {
                        if (cc.cell().row() == row) {
                            place(cc.cell(), cursorRow, null, cc.value());
                        }
                    }
                    cursorRow++;
                    row++;
                }
            }
            return cursorRow - startResultRow;
        }

        private Map<ScopePlan, List<CarriedCell>> routeCarried(SegmentPlan seg, List<CarriedCell> carriedCells,
                int[] groupNumbers, String detailId, Object[] detailRow) {
            if (seg.unmergedOuterCells.isEmpty() && carriedCells.isEmpty()) {
                return Map.of();
            }
            Map<ScopePlan, List<CarriedCell>> routed = new HashMap<>();
            for (Cell cell : seg.unmergedOuterCells) {
                Object value = evaluate(cell, groupNumbers, detailId, detailRow);
                routed.computeIfAbsent(seg.selectBlock(cell.column()), ignored -> new ArrayList<>())
                        .add(new CarriedCell(cell, value));
            }
            for (CarriedCell cc : carriedCells) {
                int r = cc.cell().row();
                if (r >= seg.startRow && r <= seg.endRow) {
                    routed.computeIfAbsent(seg.selectBlock(cc.cell().column()), ignored -> new ArrayList<>()).add(cc);
                }
            }
            return routed;
        }

        private int emitEmptyBlock(int segmentStartResultRow, int segStartRow, List<CarriedCell> routed) {
            int height = 1;
            for (CarriedCell cc : routed) {
                int offset = cc.cell().row() - segStartRow;
                height = Math.max(height, offset + 1);
                place(cc.cell(), segmentStartResultRow + offset, null, cc.value());
            }
            return height;
        }

        /** The only way into the result, so that every copy of an interpolated text is counted, a merged cell once. */
        private void place(Cell cell, int resultRow, Integer rowSpan, Object value) {
            if (cell.content() instanceof Text text && !text.parts().isEmpty()) {
                textBudget.add(((String) value).length());
            }
            out.add(new ReportResult.Cell(resultRow, cell.column(), rowSpan, null, value, styleIndex(cell)));
        }

        /** @throws IllegalStateException when the text of a cell with {@code parts} was not interpolated: a bug, 500 */
        private String textOf(Cell cell, Text text) {
            if (text.parts().isEmpty()) {
                return text.text();
            }
            String interpolated = textValues.get(cell.id());
            if (interpolated == null) {
                throw new IllegalStateException("Missing interpolated text of cell " + cell.id());
            }
            return interpolated;
        }

        private Object evaluate(Cell cell, int[] groupNumbers, String detailId, Object[] detailRow) {
            return switch (cell.content()) {
                case Text text -> textOf(cell, text);
                case Group ignored -> data.groupValue(cell.id(), groupNumbers[groupNumbers.length - 1]);
                case Detail ignored -> data.detailColumnValue(detailId, detailRow, cell.id());
                case Value ignored -> detailId != null
                        ? data.detailColumnValue(detailId, detailRow, cell.id())
                        : data.uniqueValue(cell.id(), groupNumbers);
                case Aggregate agg -> data.aggregateValue(cell.id(), agg.aggregation(), groupNumbers);
            };
        }

        private int styleIndex(Cell cell) {
            Style style = cellStyles.get(cell.id());
            return styleIndices.computeIfAbsent(style, s -> {
                styles.add(s);
                return styles.size() - 1;
            });
        }
    }

    // ---- static scope tree construction ------------------------------------------------------------

    private static final class ScopePlan {

        final Cell expander;
        final int fromRow;
        final int toRow;
        final boolean detailScope;
        final List<SegmentPlan> segments;
        final Map<Integer, List<Cell>> plainRowCells;

        ScopePlan(Cell expander, int fromRow, int toRow, boolean detailScope, List<SegmentPlan> segments,
                Map<Integer, List<Cell>> plainRowCells) {
            this.expander = expander;
            this.fromRow = fromRow;
            this.toRow = toRow;
            this.detailScope = detailScope;
            this.segments = List.copyOf(segments);
            this.plainRowCells = plainRowCells;
        }
    }

    private static final class SegmentPlan {

        final int startRow;
        final int endRow;
        final List<ScopePlan> blocks;
        final List<Cell> mergedOuterCells;
        final List<Cell> unmergedOuterCells;

        SegmentPlan(int startRow, int endRow, List<ScopePlan> blocks, List<Cell> mergedOuterCells,
                List<Cell> unmergedOuterCells) {
            this.startRow = startRow;
            this.endRow = endRow;
            this.blocks = List.copyOf(blocks);
            this.mergedOuterCells = List.copyOf(mergedOuterCells);
            this.unmergedOuterCells = List.copyOf(unmergedOuterCells);
        }

        /** Largest expander column to the left of {@code column}; if none, smallest expander column to the right. */
        ScopePlan selectBlock(int column) {
            ScopePlan leftBest = null;
            ScopePlan rightBest = null;
            for (ScopePlan block : blocks) {
                int col = block.expander.column();
                if (col < column) {
                    if (leftBest == null || col > leftBest.expander.column()) {
                        leftBest = block;
                    }
                } else if (col > column) {
                    if (rightBest == null || col < rightBest.expander.column()) {
                        rightBest = block;
                    }
                }
            }
            if (leftBest != null) {
                return leftBest;
            }
            if (rightBest != null) {
                return rightBest;
            }
            return blocks.getFirst();
        }
    }

    private static ScopePlan buildScopeTree(ReportTemplate template, Parents parents) {
        List<Cell> ordered = template.cells().stream().sorted(BY_ROW_THEN_COL).toList();
        return buildScope(null, 1, template.rowCount(), ordered, parents);
    }

    private static ScopePlan buildScope(Cell expander, int fromRow, int toRow, List<Cell> allCells, Parents parents) {
        // Direct child blocks of this scope.
        List<Block> directBlocks = new ArrayList<>();
        for (Block block : parents.blocks()) {
            Cell parent = parents.leftParent(block.expander().id());
            if (sameCell(parent, expander)) {
                directBlocks.add(block);
            }
        }
        // Group parallel blocks with identical [startRow, endRow] into segments sorted by startRow.
        Map<Integer, List<Block>> byStart = new HashMap<>();
        for (Block block : directBlocks) {
            byStart.computeIfAbsent(block.startRow(), ignored -> new ArrayList<>()).add(block);
        }
        List<List<Block>> grouped = byStart.values().stream()
                .sorted(Comparator.comparingInt(list -> list.getFirst().startRow()))
                .toList();

        // Outer cells owned directly by this scope: expander itself (if any) + non-expanding cells with leftParent == expander.
        List<Cell> scopeCells = new ArrayList<>();
        if (expander != null) {
            scopeCells.add(expander);
        }
        for (Cell cell : allCells) {
            if (cell.expand() == Expand.DOWN) {
                continue;
            }
            if (sameCell(parents.leftParent(cell.id()), expander)) {
                scopeCells.add(cell);
            }
        }
        scopeCells.sort(BY_ROW_THEN_COL);

        List<SegmentPlan> segments = new ArrayList<>(grouped.size());
        for (List<Block> segBlocks : grouped) {
            int segStart = segBlocks.getFirst().startRow();
            int segEnd = segBlocks.getFirst().endRow();
            List<ScopePlan> childPlans = segBlocks.stream()
                    .sorted(Comparator.comparingInt(b -> b.expander().column()))
                    .map(b -> buildScope(b.expander(), b.startRow(), b.endRow(), allCells, parents))
                    .toList();

            Map<Integer, List<Cell>> outerByCol = new LinkedHashMap<>();
            for (Cell cell : scopeCells) {
                if (cell.row() >= segStart && cell.row() <= segEnd) {
                    outerByCol.computeIfAbsent(cell.column(), ignored -> new ArrayList<>()).add(cell);
                }
            }
            List<Cell> merged = new ArrayList<>();
            List<Cell> unmerged = new ArrayList<>();
            for (List<Cell> colCells : outerByCol.values()) {
                if (colCells.size() == 1 && !parents.anchors(colCells.getFirst().id()).isEmpty()) {
                    merged.add(colCells.getFirst());
                } else {
                    unmerged.addAll(colCells);
                }
            }
            segments.add(new SegmentPlan(segStart, segEnd, childPlans, merged, unmerged));
        }

        Map<Integer, List<Cell>> plainRowCells = new HashMap<>();
        for (Cell cell : scopeCells) {
            boolean inSegment = false;
            for (SegmentPlan seg : segments) {
                if (cell.row() >= seg.startRow && cell.row() <= seg.endRow) {
                    inSegment = true;
                    break;
                }
            }
            if (!inSegment) {
                plainRowCells.computeIfAbsent(cell.row(), ignored -> new ArrayList<>()).add(cell);
            }
        }
        return new ScopePlan(expander, fromRow, toRow, expander != null && expander.content() instanceof Detail,
                segments, plainRowCells);
    }

    private static Map<String, Style> resolveCellStyles(ReportTemplate template,
            Map<Long, DatasetLookup.Dataset> datasets) {
        Map<String, Map<Long, DatasetLookup.Field>> fieldsBySource = new HashMap<>(template.sources().size() * 2);
        for (Source source : template.sources()) {
            DatasetLookup.Dataset ds = datasets.get(source.datasetId());
            if (ds != null) {
                Map<Long, DatasetLookup.Field> fieldMap = new HashMap<>(ds.fields().size() * 2);
                for (DatasetLookup.Field f : ds.fields()) {
                    fieldMap.put(f.id(), f);
                }
                fieldsBySource.put(source.id(), fieldMap);
            }
        }
        Map<String, Style> result = new HashMap<>(template.cells().size() * 2);
        for (Cell cell : template.cells()) {
            Style style = switch (cell.content()) {
                case Text ignored -> new Style(DataType.STRING, null);
                case Group g -> g.timeGrain() != null
                        ? new Style(DataType.DATE, g.timeGrain())
                        : new Style(fieldType(fieldsBySource, g), null);
                case Detail d -> new Style(fieldType(fieldsBySource, d), null);
                case Value v -> new Style(fieldType(fieldsBySource, v), null);
                case Aggregate a -> new Style(a.aggregation().resultType(fieldType(fieldsBySource, a)), null);
            };
            result.put(cell.id(), style);
        }
        return result;
    }

    private static DataType fieldType(Map<String, Map<Long, DatasetLookup.Field>> fieldsBySource, Bound bound) {
        Map<Long, DatasetLookup.Field> fields = fieldsBySource.get(bound.sourceId());
        DatasetLookup.Field field = fields == null ? null : fields.get(bound.fieldId());
        if (field == null) {
            throw new IllegalArgumentException(
                    "Missing field " + bound.fieldId() + " in source " + bound.sourceId());
        }
        return field.dataType();
    }

    private static boolean sameCell(Cell a, Cell b) {
        if (a == null || b == null) {
            return a == b;
        }
        return a.id().equals(b.id());
    }

    private static int[] append(int[] prefix, int value) {
        int[] copy = Arrays.copyOf(prefix, prefix.length + 1);
        copy[prefix.length] = value;
        return copy;
    }

    // ---- ReportRows adapter ------------------------------------------------------------------------

    /** Indexes {@link ReportRows} produced by {@code QueryService.runReport} for O(1) lookup during layout. */
    static final class ReportRowsData implements LayoutData {

        private static final int[] EMPTY_CHILDREN = new int[0];

        private final Map<String, Map<IntKey, int[]>> groupChildren;
        private final Map<String, Object[]> groupValues;
        private final Map<String, Map<IntKey, List<Object[]>>> detailRows;
        private final Map<String, Map<String, Integer>> detailColumns;
        private final Map<String, Map<IntKey, Object>> aggregateValues;
        private final Map<String, Map<IntKey, Object>> uniqueValues;

        private ReportRowsData(
                Map<String, Map<IntKey, int[]>> groupChildren,
                Map<String, Object[]> groupValues,
                Map<String, Map<IntKey, List<Object[]>>> detailRows,
                Map<String, Map<String, Integer>> detailColumns,
                Map<String, Map<IntKey, Object>> aggregateValues,
                Map<String, Map<IntKey, Object>> uniqueValues) {
            this.groupChildren = groupChildren;
            this.groupValues = groupValues;
            this.detailRows = detailRows;
            this.detailColumns = detailColumns;
            this.aggregateValues = aggregateValues;
            this.uniqueValues = uniqueValues;
        }

        static ReportRowsData from(QueryPlan plan, Map<String, ReportRows> rowsBySource) {
            Map<String, Map<IntKey, int[]>> groupChildren = new HashMap<>();
            Map<String, Object[]> groupValues = new HashMap<>();
            Map<String, Map<IntKey, List<Object[]>>> detailRows = new HashMap<>();
            Map<String, Map<String, Integer>> detailColumns = new HashMap<>();
            Map<String, Map<IntKey, Object>> aggregateValues = new HashMap<>();
            Map<String, Map<IntKey, Object>> uniqueValues = new HashMap<>();

            for (SourcePlan sourcePlan : plan.sources()) {
                ReportRows rows = rowsBySource.get(sourcePlan.source().id());
                if (rows == null) {
                    throw new IllegalArgumentException("Missing ReportRows for source " + sourcePlan.source().id());
                }
                groupValues.putAll(rows.groupValues());

                for (Map.Entry<String, GroupBinding> entry : sourcePlan.groupBindings().entrySet()) {
                    String groupCellId = entry.getKey();
                    GroupBinding binding = entry.getValue();
                    ReportRows.LevelRows levelRows = rows.levels().get(binding.levelIndex());
                    Map<IntKey, TreeSet<Integer>> sets = new HashMap<>();
                    for (ReportRows.Row r : levelRows.rows()) {
                        int[] nums = r.numbers();
                        int[] parent = new int[binding.parentPositions().length];
                        for (int p = 0; p < parent.length; p++) {
                            parent[p] = nums[binding.parentPositions()[p]];
                        }
                        sets.computeIfAbsent(new IntKey(parent), ignored -> new TreeSet<>())
                                .add(nums[binding.selfPosition()]);
                    }
                    Map<IntKey, int[]> indexed = new HashMap<>(sets.size() * 2);
                    for (Map.Entry<IntKey, TreeSet<Integer>> e : sets.entrySet()) {
                        int[] arr = new int[e.getValue().size()];
                        int idx = 0;
                        for (int n : e.getValue()) {
                            arr[idx++] = n;
                        }
                        indexed.put(e.getKey(), arr);
                    }
                    groupChildren.put(groupCellId, indexed);
                }

                for (Map.Entry<String, DetailBinding> entry : sourcePlan.detailBindings().entrySet()) {
                    String detailCellId = entry.getKey();
                    DetailBinding binding = entry.getValue();
                    ReportRows.LevelRows levelRows = rows.levels().get(binding.levelIndex());
                    Map<IntKey, List<Object[]>> byParent = new HashMap<>();
                    for (ReportRows.Row r : levelRows.rows()) {
                        byParent.computeIfAbsent(new IntKey(r.numbers()), ignored -> new ArrayList<>()).add(r.values());
                    }
                    detailRows.put(detailCellId, byParent);
                    detailColumns.put(detailCellId, binding.columnIndexByCellId());
                }

                for (Map.Entry<String, AggregateBinding> entry : sourcePlan.aggregateBindings().entrySet()) {
                    String aggCellId = entry.getKey();
                    AggregateBinding binding = entry.getValue();
                    ReportRows.LevelRows levelRows = rows.levels().get(binding.levelIndex());
                    Map<IntKey, Object> byKey = new HashMap<>(levelRows.rows().size() * 2);
                    for (ReportRows.Row r : levelRows.rows()) {
                        byKey.put(new IntKey(r.numbers()), r.values()[binding.measureIndex()]);
                    }
                    aggregateValues.put(aggCellId, byKey);
                }

                for (Map.Entry<String, Integer> entry : sourcePlan.uniqueValueLevels().entrySet()) {
                    String valueCellId = entry.getKey();
                    ReportRows.LevelRows levelRows = rows.levels().get(entry.getValue());
                    Map<IntKey, Object> byKey = new HashMap<>(levelRows.rows().size() * 2);
                    for (ReportRows.Row r : levelRows.rows()) {
                        byKey.put(new IntKey(r.numbers()), r.values()[0]);
                    }
                    uniqueValues.put(valueCellId, byKey);
                }
            }

            return new ReportRowsData(groupChildren, groupValues, detailRows, detailColumns, aggregateValues,
                    uniqueValues);
        }

        @Override
        public int[] groupChildren(String groupCellId, int[] parentGroupNumbers) {
            Map<IntKey, int[]> map = groupChildren.get(groupCellId);
            if (map == null) {
                return EMPTY_CHILDREN;
            }
            return map.getOrDefault(new IntKey(parentGroupNumbers), EMPTY_CHILDREN);
        }

        @Override
        public Object groupValue(String groupCellId, int groupNumber) {
            Object[] values = groupValues.get(groupCellId);
            if (values == null || groupNumber < 1 || groupNumber > values.length) {
                throw new IllegalStateException("Missing group value for " + groupCellId + " #" + groupNumber);
            }
            return values[groupNumber - 1];
        }

        @Override
        public List<Object[]> detailRows(String detailCellId, int[] parentGroupNumbers) {
            Map<IntKey, List<Object[]>> map = detailRows.get(detailCellId);
            if (map == null) {
                return List.of();
            }
            return map.getOrDefault(new IntKey(parentGroupNumbers), List.of());
        }

        @Override
        public Object detailColumnValue(String detailCellId, Object[] detailRow, String cellId) {
            Integer idx = detailColumns.get(detailCellId).get(cellId);
            if (idx == null) {
                throw new IllegalStateException("Missing detail column " + cellId + " under " + detailCellId);
            }
            return detailRow[idx];
        }

        @Override
        public Object aggregateValue(String aggCellId, Aggregation aggregation, int[] groupNumbers) {
            Map<IntKey, Object> map = aggregateValues.get(aggCellId);
            IntKey key = new IntKey(groupNumbers);
            if (map != null && map.containsKey(key)) {
                return map.get(key);
            }
            return aggregation == Aggregation.COUNT || aggregation == Aggregation.COUNT_DISTINCT ? 0L : null;
        }

        @Override
        public Object uniqueValue(String valueCellId, int[] groupNumbers) {
            Map<IntKey, Object> map = uniqueValues.get(valueCellId);
            return map == null ? null : map.get(new IntKey(groupNumbers));
        }

        private record IntKey(int[] values) {

            @Override
            public boolean equals(Object o) {
                return o instanceof IntKey other && Arrays.equals(values, other.values);
            }

            @Override
            public int hashCode() {
                return Arrays.hashCode(values);
            }
        }
    }
}
