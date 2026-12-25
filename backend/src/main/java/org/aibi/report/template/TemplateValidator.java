package org.aibi.report.template;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.aibi.common.type.DataType;
import org.aibi.query.QueryService;
import org.aibi.query.request.FilterProblem;
import org.aibi.query.request.ReportQuery;
import org.aibi.query.spec.ChartSpecErrorReason;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.report.template.Parents.Block;
import org.aibi.report.template.ReportTemplate.Aggregate;
import org.aibi.report.template.ReportTemplate.Bound;
import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.ReportTemplate.Content;
import org.aibi.report.template.ReportTemplate.Detail;
import org.aibi.report.template.ReportTemplate.Expand;
import org.aibi.report.template.ReportTemplate.Filter;
import org.aibi.report.template.ReportTemplate.Group;
import org.aibi.report.template.ReportTemplate.Sort;
import org.aibi.report.template.ReportTemplate.Source;
import org.aibi.report.template.ReportTooLargeDetails.Limit;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.BooleanNode;
import tools.jackson.databind.node.DecimalNode;
import tools.jackson.databind.node.LongNode;
import tools.jackson.databind.node.NullNode;
import tools.jackson.databind.node.StringNode;

/**
 * Steps 4 to 7 of the template checks (openapi {@code ReportTemplate}, CR-008 §3.4, 架构 §2.15.1), run after the
 * datasets are known to exist and be usable. A step stops as soon as it finds any problem: at most one per cell,
 * source/filter problems first, cell problems ordered by row and column.
 */
public final class TemplateValidator {

    /** Maximum number of SQL queries one report may execute (openapi {@code ReportTooLargeDetails.QUERIES}). */
    public static final int MAX_QUERIES = 30;

    private TemplateValidator() {
    }

    /**
     * Validates a template whose cells are already in their path order (e.g. a stored normal form or a direct test).
     *
     * @return resolved parents, anchors and blocks
     * @throws org.aibi.common.error.ApiException 422 {@code REPORT_INVALID} or {@code REPORT_TOO_LARGE}
     */
    public static Parents validate(ReportTemplate template, Map<Long, DatasetLookup.Dataset> datasets) {
        Map<String, Integer> indices = new HashMap<>(template.cells().size() * 2);
        for (int i = 0; i < template.cells().size(); i++) {
            indices.put(template.cells().get(i).id(), i);
        }
        return validate(template, datasets, indices);
    }

    /**
     * Validates a normalized template while reporting cell {@code path}s using their indices before normalization.
     *
     * @param originalCellIndices cell ID → index in {@code cells[]} as sent by the client
     * @return resolved parents, anchors and blocks
     * @throws org.aibi.common.error.ApiException 422 {@code REPORT_INVALID} or {@code REPORT_TOO_LARGE}
     */
    public static Parents validate(ReportTemplate template, Map<Long, DatasetLookup.Dataset> datasets,
            Map<String, Integer> originalCellIndices) {
        Objects.requireNonNull(template, "template");
        Objects.requireNonNull(datasets, "datasets");
        Objects.requireNonNull(originalCellIndices, "originalCellIndices");

        List<Cell> ordered = Parents.orderedCells(template);
        Map<String, Cell> cellsById = Parents.indexById(ordered);

        // Step 4: fields, aggregations, time grains, filters.
        checkStep4(template, ordered, datasets, originalCellIndices);

        // Step 5: expand direction, detail sort keys, parent direction, parent cycles, under DETAIL.
        Map<String, Cell> directParents = Parents.resolveDirectLeftParents(ordered, cellsById);
        checkStep5(ordered, directParents, originalCellIndices);

        Parents parents = Parents.build(ordered, directParents);

        // Step 6: bound cells inside a block must have at least one anchor.
        checkStep6(ordered, parents, originalCellIndices);

        // Step 7: overlapping blocks, overlapping cells, and query count limit.
        checkStep7(template, ordered, parents, originalCellIndices);

        return parents;
    }

    // ---- step 4 ------------------------------------------------------------------------------------

    private static void checkStep4(ReportTemplate template, List<Cell> ordered,
            Map<Long, DatasetLookup.Dataset> datasets, Map<String, Integer> originalIndices) {
        List<ReportProblem> problems = new ArrayList<>();
        Map<String, Map<Long, DatasetLookup.Field>> fieldsBySource = new HashMap<>(template.sources().size() * 2);

        // Source-level filter checks come first, in source & filter path order.
        for (int i = 0; i < template.sources().size(); i++) {
            Source source = template.sources().get(i);
            DatasetLookup.Dataset dataset = requireDataset(datasets, source);
            Map<Long, DatasetLookup.Field> fieldMap = new HashMap<>(dataset.fields().size() * 2);
            for (DatasetLookup.Field field : dataset.fields()) {
                fieldMap.put(field.id(), field);
            }
            fieldsBySource.put(source.id(), fieldMap);

            if (!source.filters().isEmpty()) {
                List<ReportQuery.Filter> queryFilters = toQueryFilters(i, source.filters());
                for (FilterProblem fp : QueryService.checkFilters(dataset.fields(), queryFilters)) {
                    problems.add(ReportProblem.ofSource(fp.path(), source.id(), mapFilterReason(fp.reason()),
                            "来源“" + source.name() + "”：" + fp.message()));
                }
            }
        }

        // Cell-level checks, ordered by row and column; at most one problem per cell.
        for (Cell cell : ordered) {
            if (!(cell.content() instanceof Bound bound)) {
                continue;
            }
            Map<Long, DatasetLookup.Field> fields = fieldsBySource.get(bound.sourceId());
            ReportProblem problem = checkBoundCellStep4(cell, bound, fields, cellPath(cell, originalIndices));
            if (problem != null) {
                problems.add(problem);
            }
        }

        if (!problems.isEmpty()) {
            throw ReportInvalidDetails.exception(problems);
        }
    }

    private static ReportProblem checkBoundCellStep4(Cell cell, Bound bound, Map<Long, DatasetLookup.Field> fields,
            String basePath) {
        String name = TemplateParser.cellName(cell.row(), cell.column());
        DatasetLookup.Field field = fields.get(bound.fieldId());
        if (field == null) {
            return cellProblem(basePath + ".content.fieldId", cell, null, ReportInvalidReason.FIELD_NOT_FOUND,
                    name + " 使用的字段不属于该数据集，请重新选择");
        }
        if (field.dataType() == DataType.UNKNOWN) {
            return cellProblem(basePath + ".content.fieldId", cell, null, ReportInvalidReason.FIELD_TYPE_UNSUPPORTED,
                    name + " 使用了未知类型的字段，报表不支持未知类型字段");
        }
        return switch (bound) {
            case Group group -> checkGroupStep4(cell, name, field, group, basePath);
            case Aggregate aggregate -> checkAggregateStep4(cell, name, field, aggregate, basePath);
            case Detail detail -> checkDetailSortsStep4(cell, name, fields, detail, basePath);
            case ReportTemplate.Value ignored -> null;
        };
    }

    private static ReportProblem checkGroupStep4(Cell cell, String name, DatasetLookup.Field field, Group group,
            String basePath) {
        boolean temporal = field.dataType().isTemporal();
        if (temporal && group.timeGrain() == null) {
            return cellProblem(basePath + ".content.timeGrain", cell, null, ReportInvalidReason.GRAIN_REQUIRED,
                    name + " 按日期字段分组时必须选择时间粒度，请先选择粒度");
        }
        if (!temporal && group.timeGrain() != null) {
            return cellProblem(basePath + ".content.timeGrain", cell, null, ReportInvalidReason.TIME_GRAIN_NOT_ALLOWED,
                    name + " 不是日期字段，不能设置时间粒度，请清除粒度");
        }
        return null;
    }

    private static ReportProblem checkAggregateStep4(Cell cell, String name, DatasetLookup.Field field,
            Aggregate aggregate, String basePath) {
        if (!aggregate.aggregation().accepts(field.dataType())) {
            return cellProblem(basePath + ".content.aggregation", cell, null,
                    ReportInvalidReason.AGGREGATION_NOT_ALLOWED,
                    name + " 的汇总方式 " + aggregate.aggregation() + " 不适用于 " + field.dataType()
                            + " 类型的字段，请改选其他汇总方式");
        }
        return null;
    }

    private static ReportProblem checkDetailSortsStep4(Cell cell, String name, Map<Long, DatasetLookup.Field> fields,
            Detail detail, String basePath) {
        List<Sort> sorts = detail.sorts();
        for (int i = 0; i < sorts.size(); i++) {
            DatasetLookup.Field sortField = fields.get(sorts.get(i).fieldId());
            if (sortField == null) {
                return cellProblem(basePath + ".content.sorts[" + i + "].fieldId", cell, null,
                        ReportInvalidReason.FIELD_NOT_FOUND, name + " 的排序字段不属于该数据集，请重新选择");
            }
            if (sortField.dataType() == DataType.UNKNOWN) {
                return cellProblem(basePath + ".content.sorts[" + i + "].fieldId", cell, null,
                        ReportInvalidReason.FIELD_TYPE_UNSUPPORTED, name + " 的排序字段是未知类型，报表不支持未知类型字段");
            }
        }
        return null;
    }

    private static List<ReportQuery.Filter> toQueryFilters(int sourceIndex, List<Filter> filters) {
        List<ReportQuery.Filter> result = new ArrayList<>(filters.size());
        for (int j = 0; j < filters.size(); j++) {
            Filter f = filters.get(j);
            List<JsonNode> values = new ArrayList<>(f.values().size());
            for (Object v : f.values()) {
                values.add(toJsonNode(v));
            }
            result.add(new ReportQuery.Filter(f.fieldId(), f.operator(), values,
                    "sources[" + sourceIndex + "].filters[" + j + "]"));
        }
        return result;
    }

    private static JsonNode toJsonNode(Object value) {
        return switch (value) {
            case String s -> StringNode.valueOf(s);
            case Boolean b -> BooleanNode.valueOf(b);
            case Long l -> LongNode.valueOf(l);
            case Integer i -> LongNode.valueOf(i);
            case BigDecimal d -> DecimalNode.valueOf(d);
            case Number n -> DecimalNode.valueOf(new BigDecimal(n.toString()));
            case null, default -> NullNode.getInstance();
        };
    }

    private static ReportInvalidReason mapFilterReason(ChartSpecErrorReason reason) {
        return switch (reason) {
            case FIELD_NOT_FOUND -> ReportInvalidReason.FIELD_NOT_FOUND;
            case FIELD_TYPE_UNSUPPORTED -> ReportInvalidReason.FIELD_TYPE_UNSUPPORTED;
            case OPERATOR_NOT_ALLOWED -> ReportInvalidReason.OPERATOR_NOT_ALLOWED;
            case VALUE_COUNT -> ReportInvalidReason.VALUE_COUNT;
            case VALUE_TYPE_MISMATCH -> ReportInvalidReason.VALUE_TYPE_MISMATCH;
            default -> throw new IllegalStateException("Unexpected filter problem reason: " + reason);
        };
    }

    private static DatasetLookup.Dataset requireDataset(Map<Long, DatasetLookup.Dataset> datasets, Source source) {
        DatasetLookup.Dataset dataset = datasets.get(source.datasetId());
        if (dataset == null) {
            throw new IllegalArgumentException("Missing dataset " + source.datasetId() + " for source " + source.id());
        }
        return dataset;
    }

    // ---- step 5 ------------------------------------------------------------------------------------

    private static void checkStep5(List<Cell> ordered, Map<String, Cell> directParents,
            Map<String, Integer> originalIndices) {
        List<ReportProblem> problems = new ArrayList<>();
        for (Cell cell : ordered) {
            ReportProblem problem = checkCellStep5(cell, directParents, cellPath(cell, originalIndices));
            if (problem != null) {
                problems.add(problem);
            }
        }
        if (!problems.isEmpty()) {
            throw ReportInvalidDetails.exception(problems);
        }
    }

    private static ReportProblem checkCellStep5(Cell cell, Map<String, Cell> directParents, String basePath) {
        String name = TemplateParser.cellName(cell.row(), cell.column());
        Content content = cell.content();

        // 1. EXPAND_INVALID
        boolean mustExpand = Parents.canExpand(content);
        if (mustExpand && cell.expand() != Expand.DOWN) {
            return cellProblem(basePath + ".expand", cell, null, ReportInvalidReason.EXPAND_INVALID,
                    name + " 必须向下扩展，请把扩展方向设为向下");
        }
        if (!mustExpand && cell.expand() != null) {
            return cellProblem(basePath + ".expand", cell, null, ReportInvalidReason.EXPAND_INVALID,
                    name + " 不能扩展，请取消扩展方向");
        }

        // 2. SORT_REQUIRED
        if (content instanceof Detail detail && detail.sorts().isEmpty()) {
            return cellProblem(basePath + ".content.sorts", cell, null, ReportInvalidReason.SORT_REQUIRED,
                    name + " 是明细格，至少需要 1 个排序键，请添加排序键");
        }

        // 3. PARENT_DIRECTION
        Cell parent = directParents.get(cell.id());
        if (parent != null && !Parents.isValidDownExpander(parent)) {
            String parentName = TemplateParser.cellName(parent.row(), parent.column());
            return cellProblem(basePath + ".leftParent", cell, parent.id(), ReportInvalidReason.PARENT_DIRECTION,
                    name + " 的左父格 " + parentName + " 不是向下扩展的格子，请改选向下扩展的格子或设为无");
        }

        // 4. PARENT_CYCLE
        if (parent != null && inCycle(cell, directParents)) {
            return cellProblem(basePath + ".leftParent", cell, null, ReportInvalidReason.PARENT_CYCLE,
                    name + " 的左父格形成了循环引用，请修改左父格");
        }

        // 5. UNDER_DETAIL (GROUP, DETAIL or AGGREGATE with a DETAIL ancestor, excluding self)
        if (content instanceof Group || content instanceof Detail || content instanceof Aggregate) {
            Cell detailAncestor = firstDetailAncestor(cell, directParents);
            if (detailAncestor != null) {
                String detailName = TemplateParser.cellName(detailAncestor.row(), detailAncestor.column());
                String kind = content instanceof Group ? "分组" : content instanceof Detail ? "明细" : "汇总";
                return cellProblem(basePath + ".leftParent", cell, detailAncestor.id(),
                        ReportInvalidReason.UNDER_DETAIL,
                        name + " 在明细格 " + detailName + " 下面，不能放" + kind + "，请修改左父格或改用取值");
            }
        }
        return null;
    }

    private static boolean inCycle(Cell start, Map<String, Cell> directParents) {
        Set<String> visited = new HashSet<>();
        Cell cursor = directParents.get(start.id());
        while (cursor != null && Parents.isValidDownExpander(cursor)) {
            if (cursor.id().equals(start.id())) {
                return true;
            }
            if (!visited.add(cursor.id())) {
                return false;
            }
            cursor = directParents.get(cursor.id());
        }
        return false;
    }

    private static Cell firstDetailAncestor(Cell start, Map<String, Cell> directParents) {
        Set<String> visited = new HashSet<>();
        visited.add(start.id());
        Cell cursor = directParents.get(start.id());
        while (cursor != null && Parents.isValidDownExpander(cursor) && visited.add(cursor.id())) {
            if (cursor.content() instanceof Detail) {
                return cursor;
            }
            cursor = directParents.get(cursor.id());
        }
        return null;
    }

    // ---- step 6 ------------------------------------------------------------------------------------

    private static void checkStep6(List<Cell> ordered, Parents parents, Map<String, Integer> originalIndices) {
        List<ReportProblem> problems = new ArrayList<>();
        List<Block> blocks = parents.blocks();
        for (Cell cell : ordered) {
            if (!(cell.content() instanceof Bound) || !parents.anchors(cell.id()).isEmpty()) {
                continue;
            }
            // blocks is ordered by expander's (row, column), so the first match is the earliest.
            for (Block block : blocks) {
                if (block.contains(cell.row())) {
                    String name = TemplateParser.cellName(cell.row(), cell.column());
                    String blockName = TemplateParser.cellName(block.expander().row(), block.expander().column());
                    problems.add(cellProblem(cellPath(cell, originalIndices) + ".leftParent", cell,
                            block.expander().id(), ReportInvalidReason.PARENT_REQUIRED,
                            name + " 位于 " + blockName + " 展开的行里，必须设置左父格，请把左父格设到该块内或移到块外"));
                    break;
                }
            }
        }
        if (!problems.isEmpty()) {
            throw ReportInvalidDetails.exception(problems);
        }
    }

    // ---- step 7 ------------------------------------------------------------------------------------

    private static void checkStep7(ReportTemplate template, List<Cell> ordered, Parents parents,
            Map<String, Integer> originalIndices) {
        Map<String, ReportProblem> problemsByCell = new HashMap<>();

        // 1. BLOCKS_OVERLAP: two expanders with the same direct left parent whose blocks overlap but are not identical.
        List<Block> blocks = parents.blocks();
        for (int j = 1; j < blocks.size(); j++) {
            Block later = blocks.get(j);
            Cell laterParent = parents.leftParent(later.expander().id());
            for (int i = 0; i < j; i++) {
                Block earlier = blocks.get(i);
                if (!sameCell(laterParent, parents.leftParent(earlier.expander().id()))) {
                    continue;
                }
                if (blocksOverlap(earlier, later)) {
                    String laterName = TemplateParser.cellName(later.expander().row(), later.expander().column());
                    String earlierName = TemplateParser.cellName(earlier.expander().row(), earlier.expander().column());
                    problemsByCell.put(later.expander().id(), cellProblem(cellPath(later.expander(), originalIndices),
                            later.expander(), earlier.expander().id(), ReportInvalidReason.BLOCKS_OVERLAP,
                            laterName + " 和 " + earlierName + " 两个块占的模板行不一致且有重叠，请补齐空文字格使行数相同，或分开放在不同行"));
                    break;
                }
            }
        }

        // 2. CELLS_OVERLAP: two cells in the same column that may expand to the same result row.
        Map<Integer, List<Cell>> byColumn = new LinkedHashMap<>();
        for (Cell cell : ordered) {
            byColumn.computeIfAbsent(cell.column(), ignored -> new ArrayList<>()).add(cell);
        }
        for (List<Cell> columnCells : byColumn.values()) {
            for (int j = 1; j < columnCells.size(); j++) {
                Cell later = columnCells.get(j);
                if (problemsByCell.containsKey(later.id())) {
                    continue;
                }
                for (int i = 0; i < j; i++) {
                    Cell earlier = columnCells.get(i);
                    if (cellsOverlap(earlier, later, parents)) {
                        String laterName = TemplateParser.cellName(later.row(), later.column());
                        String earlierName = TemplateParser.cellName(earlier.row(), earlier.column());
                        problemsByCell.put(later.id(), cellProblem(cellPath(later, originalIndices), later,
                                earlier.id(), ReportInvalidReason.CELLS_OVERLAP,
                                laterName + " 会和 " + earlierName + " 展开的行重叠，请调整左父格或移到其他位置"));
                        break;
                    }
                }
            }
        }

        if (!problemsByCell.isEmpty()) {
            List<ReportProblem> sorted = new ArrayList<>(problemsByCell.size());
            for (Cell cell : ordered) {
                ReportProblem problem = problemsByCell.get(cell.id());
                if (problem != null) {
                    sorted.add(problem);
                }
            }
            throw ReportInvalidDetails.exception(sorted);
        }

        // 3. Query count limit (架构 §2.15.4).
        if (queryCount(template, parents) > MAX_QUERIES) {
            throw ReportTooLargeDetails.exception(Limit.QUERIES, MAX_QUERIES,
                    "报表需要执行的查询超过 " + MAX_QUERIES + " 条，请减少分组层级或独立的汇总块");
        }
    }

    private static boolean blocksOverlap(Block a, Block b) {
        boolean same = a.startRow() == b.startRow() && a.endRow() == b.endRow();
        boolean disjoint = a.endRow() < b.startRow() || b.endRow() < a.startRow();
        return !same && !disjoint;
    }

    private static boolean cellsOverlap(Cell first, Cell second, Parents parents) {
        List<Cell> a1 = parents.anchors(first.id());
        List<Cell> a2 = parents.anchors(second.id());
        int common = 0;
        while (common < a1.size() && common < a2.size() && a1.get(common).id().equals(a2.get(common).id())) {
            common++;
        }
        Cell e1 = common < a1.size() ? a1.get(common) : null;
        Cell e2 = common < a2.size() ? a2.get(common) : null;
        if (e1 == null && e2 == null) {
            return first.row() == second.row();
        }
        if (e1 != null && e2 != null) {
            Block b1 = parents.block(e1.id());
            Block b2 = parents.block(e2.id());
            return b1.startRow() == b2.startRow() && b1.endRow() == b2.endRow();
        }
        if (e1 != null) {
            return parents.block(e1.id()).contains(second.row());
        }
        return parents.block(e2.id()).contains(first.row());
    }

    /**
     * Number of SQL queries this template will execute across all sources (架构 §2.15.4).
     *
     * <p>Per source: one {@code Detail} per {@code DETAIL} cell, one {@code Aggregates} per distinct group-key list of
     * {@code AGGREGATE} cells, one {@code UniqueValue} per {@code VALUE} cell not under any {@code DETAIL}, plus a
     * measure-less {@code Aggregates} for each {@code GROUP} cell whose group-key list is not already covered by an
     * {@code Aggregates} or {@code Detail} query (deepest first).
     */
    static int queryCount(ReportTemplate template, Parents parents) {
        Map<String, List<Cell>> boundBySource = new LinkedHashMap<>();
        for (Cell cell : template.cells()) {
            if (cell.content() instanceof Bound bound) {
                boundBySource.computeIfAbsent(bound.sourceId(), ignored -> new ArrayList<>()).add(cell);
            }
        }
        int total = 0;
        for (List<Cell> cells : boundBySource.values()) {
            total += sourceQueryCount(cells, parents);
        }
        return total;
    }

    private static int sourceQueryCount(List<Cell> cells, Parents parents) {
        int details = 0;
        int uniqueValues = 0;
        Set<List<String>> aggregateKeys = new LinkedHashSet<>();
        List<List<String>> coveredByAggOrDetail = new ArrayList<>();
        List<List<String>> groupKeyLists = new ArrayList<>();

        for (Cell cell : cells) {
            List<Cell> anchors = parents.anchors(cell.id());
            List<String> groupKeys = groupKeys(anchors);
            switch (cell.content()) {
                case Detail ignored -> {
                    details++;
                    coveredByAggOrDetail.add(groupKeys);
                }
                case Aggregate ignored -> {
                    if (aggregateKeys.add(groupKeys)) {
                        coveredByAggOrDetail.add(groupKeys);
                    }
                }
                case ReportTemplate.Value ignored -> {
                    boolean underDetail = anchors.stream().anyMatch(a -> a.content() instanceof Detail);
                    if (!underDetail) {
                        uniqueValues++;
                    }
                }
                case Group ignored -> groupKeyLists.add(groupKeys);
                case ReportTemplate.Text ignored -> {
                    // unreachable for bound cells
                }
            }
        }

        // Deepest GROUP combinations first so an outer group reuses an inner group's measure-less query.
        groupKeyLists.sort(Comparator.comparingInt((List<String> keys) -> keys.size()).reversed());
        int extraGroupQueries = 0;
        for (List<String> keys : groupKeyLists) {
            boolean covered = coveredByAggOrDetail.stream().anyMatch(existing -> existing.containsAll(keys));
            if (!covered) {
                extraGroupQueries++;
                coveredByAggOrDetail.add(keys);
            }
        }
        return details + aggregateKeys.size() + uniqueValues + extraGroupQueries;
    }

    private static List<String> groupKeys(List<Cell> anchors) {
        List<String> keys = new ArrayList<>();
        for (Cell anchor : anchors) {
            if (anchor.content() instanceof Group) {
                keys.add(anchor.id());
            }
        }
        return List.copyOf(keys);
    }

    // ---- helpers -----------------------------------------------------------------------------------

    private static boolean sameCell(Cell a, Cell b) {
        if (a == null || b == null) {
            return a == b;
        }
        return a.id().equals(b.id());
    }

    private static String cellPath(Cell cell, Map<String, Integer> originalIndices) {
        Integer index = originalIndices.get(cell.id());
        if (index == null) {
            throw new IllegalArgumentException("Missing original index for cell " + cell.id());
        }
        return "cells[" + index + "]";
    }

    private static ReportProblem cellProblem(String path, Cell cell, String relatedCellId, ReportInvalidReason reason,
            String message) {
        return new ReportProblem(path, cell.id(), relatedCellId, null, reason, message);
    }
}
