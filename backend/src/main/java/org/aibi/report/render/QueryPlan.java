package org.aibi.report.render;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;

import org.aibi.query.request.QueryEntry;
import org.aibi.query.request.ReportQuery;
import org.aibi.query.request.ReportSourcesQuery;
import org.aibi.query.request.ReportTimeBudget;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.report.template.LinkedGroup;
import org.aibi.report.template.Parents;
import org.aibi.report.template.ReportTemplate;
import org.aibi.report.template.ReportTemplate.Aggregate;
import org.aibi.report.template.ReportTemplate.Bound;
import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.ReportTemplate.Detail;
import org.aibi.report.template.ReportTemplate.Filter;
import org.aibi.report.template.ReportTemplate.Group;
import org.aibi.report.template.ReportTemplate.Source;
import org.aibi.report.template.ReportTemplate.Value;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.BooleanNode;
import tools.jackson.databind.node.DecimalNode;
import tools.jackson.databind.node.LongNode;
import tools.jackson.databind.node.NullNode;
import tools.jackson.databind.node.StringNode;

/**
 * Turns a validated {@link ReportTemplate} and its {@link Parents} into one {@link ReportSourcesQuery} per datasource, and
 * the level mappings for layout (架构 §2.15.4, §2.15.10).
 *
 * <p>Sources with no bound cells produce no query. Within a source, {@code AGGREGATE} cells sharing the same
 * {@code groupKeys} merge into one {@link ReportQuery.Aggregates} level, each {@code DETAIL} cell produces one
 * {@link ReportQuery.Detail} level (including its child {@code VALUE} cells ordered by template column), each
 * standalone {@code VALUE} cell produces one {@link ReportQuery.UniqueValue} level, and any {@code GROUP} cell whose
 * {@code groupKeys} is not yet covered by an {@code Aggregates} or {@code Detail} level receives a measure-less
 * {@code Aggregates} level (deepest first).
 *
 * <p>A source also has the groups of other sources that repeat its cells, by the field it links to them. Their numbers are
 * matched to those of the owner: within a datasource by its query, otherwise as {@link #valueAlignments} says.
 */
public final class QueryPlan {

    private static final Comparator<Cell> BY_ROW_THEN_COL = Comparator.comparingInt(Cell::row)
            .thenComparingInt(Cell::column);
    private static final Comparator<Cell> BY_COL_THEN_ROW = Comparator.comparingInt(Cell::column)
            .thenComparingInt(Cell::row);

    private final List<SourcePlan> sources;
    private final Map<String, SourcePlan> bySourceId;
    private final List<DatasourcePlan> datasources;
    private final List<ValueAlignment> valueAlignments;
    private final int alignmentQueries;

    private QueryPlan(List<SourcePlan> sources, List<LinkedGroup> linkedGroups,
            Map<Long, DatasetLookup.Dataset> datasets) {
        this.sources = List.copyOf(sources);
        Map<String, SourcePlan> index = new LinkedHashMap<>(sources.size() * 2);
        for (SourcePlan plan : sources) {
            index.put(plan.source().id(), plan);
        }
        this.bySourceId = Map.copyOf(index);
        this.alignmentQueries = LinkedGroup.alignmentQueries(linkedGroups, datasets);

        SortedMap<Long, List<SourcePlan>> byDatasource = new TreeMap<>();
        for (SourcePlan plan : sources) {
            byDatasource.computeIfAbsent(datasets.get(plan.source().datasetId()).datasourceId(),
                    ignored -> new ArrayList<>()).add(plan);
        }
        Map<Long, List<ReportSourcesQuery.Alignment>> alignments = new HashMap<>();
        List<ValueAlignment> byValue = new ArrayList<>();
        for (LinkedGroup group : linkedGroups) {
            List<Source> same = group.linkedInSameDatasource(datasets);
            if (!same.isEmpty()) {
                alignments.computeIfAbsent(datasets.get(group.owner().datasetId()).datasourceId(),
                        ignored -> new ArrayList<>()).add(new ReportSourcesQuery.Alignment(group.cell().id(),
                                group.owner().id(), same.stream().map(Source::id).toList()));
            }
            for (Source linked : group.linked()) {
                if (!same.contains(linked)) {
                    byValue.add(new ValueAlignment(group.cell().id(), group.owner().id(), linked.id(),
                            group.isText(datasets)));
                }
            }
        }
        this.valueAlignments = List.copyOf(byValue);
        this.datasources = byDatasource.entrySet().stream().map(entry -> new DatasourcePlan(entry.getKey(),
                entry.getValue(), alignments.getOrDefault(entry.getKey(), List.of()))).toList();
    }

    /**
     * Plans all queries for a validated template none of whose filters refers to a parameter.
     *
     * @param datasets by ID, those of all sources
     * @throws IllegalArgumentException when one does: leaving it out would silently query unfiltered data
     */
    public static QueryPlan of(ReportTemplate template, Parents parents, Map<Long, DatasetLookup.Dataset> datasets) {
        Map<String, List<ReportQuery.Filter>> fixedFilters = new HashMap<>(template.sources().size() * 2);
        for (int i = 0; i < template.sources().size(); i++) {
            Source source = template.sources().get(i);
            fixedFilters.put(source.id(), toQueryFilters(i, source.filters()));
        }
        return of(template, parents, datasets, fixedFilters);
    }

    /**
     * Plans all queries for a validated template using runtime-resolved source filters (from {@link ParameterResolver}).
     */
    public static QueryPlan of(ReportTemplate template, Parents parents, Map<Long, DatasetLookup.Dataset> datasets,
            Map<String, List<ReportQuery.Filter>> resolvedSourceFilters) {
        Objects.requireNonNull(template, "template");
        Objects.requireNonNull(parents, "parents");
        Objects.requireNonNull(resolvedSourceFilters, "resolvedSourceFilters");

        List<Cell> ordered = template.cells().stream().sorted(BY_ROW_THEN_COL).toList();
        Map<String, List<Cell>> boundBySource = new LinkedHashMap<>();
        for (Cell cell : ordered) {
            if (cell.content() instanceof Bound bound) {
                boundBySource.computeIfAbsent(bound.sourceId(), ignored -> new ArrayList<>()).add(cell);
            }
        }

        List<LinkedGroup> linkedGroups = LinkedGroup.of(template, parents);
        List<SourcePlan> sourcePlans = new ArrayList<>();
        for (Source source : template.sources()) {
            List<Cell> cells = boundBySource.get(source.id());
            if (cells == null || cells.isEmpty()) {
                continue;
            }
            List<ReportQuery.Filter> filters = resolvedSourceFilters.getOrDefault(source.id(), List.of());
            List<LinkedGroup> linkedTo = linkedGroups.stream().filter(group -> group.linked().contains(source)).toList();
            sourcePlans.add(planSource(source, filters, cells, linkedTo, parents));
        }
        return new QueryPlan(sourcePlans, linkedGroups, datasets);
    }

    /** Per-source plans in template order; sources without bound cells are absent. */
    public List<SourcePlan> sources() {
        return sources;
    }

    public SourcePlan source(String sourceId) {
        return bySourceId.get(sourceId);
    }

    /** What to query, by ascending datasource ID; each has at least one source. */
    public List<DatasourcePlan> datasources() {
        return datasources;
    }

    /** What is left to match once everything is read. The order makes no difference. */
    public List<ValueAlignment> valueAlignments() {
        return valueAlignments;
    }

    /** SQL statements of all sources and to match texts between them; same as {@code TemplateValidator.queryCount}. */
    public int totalQueries() {
        return sources.stream().mapToInt(s -> s.levels().size()).sum() + alignmentQueries;
    }

    // ---- per-source planning -----------------------------------------------------------------------

    /** @param linkedTo the groups of other sources that repeat cells of this one */
    private static SourcePlan planSource(Source source, List<ReportQuery.Filter> filters, List<Cell> cells,
            List<LinkedGroup> linkedTo, Parents parents) {
        List<ReportQuery.Group> groups = new ArrayList<>();
        Set<String> linkedGroups = new HashSet<>();
        for (LinkedGroup linked : linkedTo) {
            String groupId = linked.cell().id();
            linkedGroups.add(groupId);
            groups.add(new ReportQuery.Group(groupId, source.linkTo(groupId).fieldId(), linked.group().timeGrain(),
                    linked.group().direction()));
        }
        Map<List<String>, List<Cell>> aggregatesByKeys = new LinkedHashMap<>();
        List<Cell> detailCells = new ArrayList<>();
        Map<String, List<Cell>> valuesUnderDetail = new HashMap<>();
        List<Cell> uniqueValueCells = new ArrayList<>();
        List<GroupSpec> groupSpecs = new ArrayList<>();

        for (Cell cell : cells) {
            List<Cell> anchors = parents.anchors(cell.id());
            List<String> keys = groupKeys(anchors);
            switch (cell.content()) {
                case Group g -> {
                    groups.add(new ReportQuery.Group(cell.id(), g.fieldId(), g.timeGrain(), g.direction()));
                    groupSpecs.add(new GroupSpec(cell.id(), keys));
                }
                case Detail ignored -> detailCells.add(cell);
                case Aggregate ignored -> aggregatesByKeys.computeIfAbsent(keys, ignored2 -> new ArrayList<>()).add(cell);
                case Value ignored -> {
                    Cell detailAnchor = detailAnchor(anchors);
                    if (detailAnchor != null) {
                        valuesUnderDetail.computeIfAbsent(detailAnchor.id(), ignored2 -> new ArrayList<>()).add(cell);
                    } else {
                        uniqueValueCells.add(cell);
                    }
                }
                case ReportTemplate.Text ignored -> {
                    // unreachable for bound cells
                }
                case ReportTemplate.Formula ignored -> {
                    // unreachable for bound cells: a formula queries nothing
                }
            }
        }

        List<ReportQuery.Level> levels = new ArrayList<>();
        List<CoveredLevel> coveredByAggOrDetail = new ArrayList<>();
        Map<String, AggregateBinding> aggregateBindings = new LinkedHashMap<>();
        Map<String, DetailBinding> detailBindings = new LinkedHashMap<>();
        Map<String, Integer> uniqueValueLevels = new LinkedHashMap<>();

        // 1. Aggregates levels (one per distinct groupKeys).
        for (Map.Entry<List<String>, List<Cell>> entry : aggregatesByKeys.entrySet()) {
            List<String> keys = entry.getKey();
            List<Cell> aggCells = entry.getValue();
            List<ReportQuery.Measure> measures = new ArrayList<>(aggCells.size());
            int levelIdx = levels.size();
            for (int m = 0; m < aggCells.size(); m++) {
                Cell cell = aggCells.get(m);
                Aggregate agg = (Aggregate) cell.content();
                measures.add(new ReportQuery.Measure(cell.id(), agg.fieldId(), agg.aggregation()));
                aggregateBindings.put(cell.id(), new AggregateBinding(levelIdx, m));
            }
            levels.add(new ReportQuery.Aggregates(keys, measures));
            coveredByAggOrDetail.add(new CoveredLevel(levelIdx, keys, true));
        }

        // 2. Detail levels (one per DETAIL cell, columns ordered by template column).
        for (Cell detailCell : detailCells) {
            Detail detail = (Detail) detailCell.content();
            List<String> keys = groupKeys(parents.anchors(detailCell.id()));
            List<Cell> colCells = new ArrayList<>();
            colCells.add(detailCell);
            colCells.addAll(valuesUnderDetail.getOrDefault(detailCell.id(), List.of()));
            colCells.sort(BY_COL_THEN_ROW);

            List<ReportQuery.Column> columns = new ArrayList<>(colCells.size());
            Map<String, Integer> colIndex = new LinkedHashMap<>(colCells.size() * 2);
            for (int c = 0; c < colCells.size(); c++) {
                Cell colCell = colCells.get(c);
                Bound bound = (Bound) colCell.content();
                columns.add(new ReportQuery.Column(colCell.id(), bound.fieldId()));
                colIndex.put(colCell.id(), c);
            }
            List<ReportQuery.Sort> sorts = detail.sorts().stream()
                    .map(s -> new ReportQuery.Sort(s.fieldId(), s.direction())).toList();

            int levelIdx = levels.size();
            levels.add(new ReportQuery.Detail(keys, columns, sorts));
            detailBindings.put(detailCell.id(), new DetailBinding(levelIdx, Map.copyOf(colIndex)));
            coveredByAggOrDetail.add(new CoveredLevel(levelIdx, keys, false));
        }

        // 3. Standalone VALUE levels (one UniqueValue per VALUE cell not under DETAIL).
        for (Cell valueCell : uniqueValueCells) {
            Value value = (Value) valueCell.content();
            List<String> keys = groupKeys(parents.anchors(valueCell.id()));
            int levelIdx = levels.size();
            // A combination the owner of a group does not have is not shown, so it may have several values.
            levels.add(new ReportQuery.UniqueValue(keys, valueCell.id(), value.fieldId(),
                    keys.stream().anyMatch(linkedGroups::contains)));
            uniqueValueLevels.put(valueCell.id(), levelIdx);
        }

        // 4. Extra measure-less Aggregates for any GROUP combination not covered by Aggregates or Detail (deepest first).
        List<GroupSpec> byDepthDesc = new ArrayList<>(groupSpecs);
        byDepthDesc.sort(Comparator.comparingInt((GroupSpec g) -> g.groupKeys().size()).reversed());
        for (GroupSpec spec : byDepthDesc) {
            boolean covered = coveredByAggOrDetail.stream().anyMatch(l -> l.groupKeys().containsAll(spec.groupKeys()));
            if (!covered) {
                int levelIdx = levels.size();
                levels.add(new ReportQuery.Aggregates(spec.groupKeys(), List.of()));
                coveredByAggOrDetail.add(new CoveredLevel(levelIdx, spec.groupKeys(), true));
            }
        }

        // 5. Bind every GROUP cell to its best covering Aggregates/Detail level (fewest groups, Aggregates preferred).
        Map<String, GroupBinding> groupBindings = new LinkedHashMap<>(groupSpecs.size() * 2);
        for (GroupSpec spec : groupSpecs) {
            CoveredLevel best = coveredByAggOrDetail.stream()
                    .filter(l -> l.groupKeys().containsAll(spec.groupKeys()))
                    .min(Comparator.comparingInt((CoveredLevel l) -> l.groupKeys().size())
                            .thenComparing(l -> l.aggregates() ? 0 : 1))
                    .orElseThrow();
            List<String> levelKeys = best.groupKeys();
            int parentCount = spec.groupKeys().size() - 1;
            int[] parentPositions = new int[parentCount];
            for (int p = 0; p < parentCount; p++) {
                parentPositions[p] = levelKeys.indexOf(spec.groupKeys().get(p));
            }
            int selfPosition = levelKeys.indexOf(spec.cellId());
            groupBindings.put(spec.cellId(), new GroupBinding(best.levelIndex(), parentPositions, selfPosition));
        }

        return new SourcePlan(source, filters, groups, linkedGroups, levels, groupBindings, detailBindings,
                aggregateBindings, uniqueValueLevels);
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

    private static Cell detailAnchor(List<Cell> anchors) {
        for (Cell anchor : anchors) {
            if (anchor.content() instanceof Detail) {
                return anchor;
            }
        }
        return null;
    }

    private static List<ReportQuery.Filter> toQueryFilters(int sourceIndex, List<Filter> filters) {
        List<ReportQuery.Filter> result = new ArrayList<>(filters.size());
        for (int j = 0; j < filters.size(); j++) {
            Filter f = filters.get(j);
            if (f.parameterId() != null) {
                throw new IllegalArgumentException("unresolved parameter in sources[" + sourceIndex + "].filters[" + j
                        + "]");
            }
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

    private record GroupSpec(String cellId, List<String> groupKeys) {
    }

    private record CoveredLevel(int levelIndex, List<String> groupKeys, boolean aggregates) {
    }

    /** The sources in one datasource, read in one snapshot. */
    public record DatasourcePlan(long datasourceId, List<SourcePlan> sources,
            List<ReportSourcesQuery.Alignment> alignments) {

        public DatasourcePlan {
            sources = List.copyOf(sources);
            alignments = List.copyOf(alignments);
        }

        public ReportSourcesQuery toQuery(QueryEntry entry, boolean genericErrors, ReportTimeBudget budget) {
            return new ReportSourcesQuery(sources.stream().map(source -> new ReportSourcesQuery.SourceQuery(
                    source.source().id(), source.toQuery(entry, genericErrors))).toList(), alignments, budget);
        }
    }

    /**
     * A group whose owner is in another datasource than a source linked to it, for {@code ReportRows.alignedByValue}.
     *
     * @param text whether its values are texts, which have to be the same character by character
     */
    public record ValueAlignment(String groupKey, String ownerId, String linkedId, boolean text) {
    }

    /**
     * Planned query and result bindings for one template source.
     *
     * @param groups       its own and those in {@code linkedGroups}, the latter with the field linked to them
     * @param linkedGroups keys of the groups of other sources that repeat its cells
     */
    public record SourcePlan(
            Source source,
            List<ReportQuery.Filter> filters,
            List<ReportQuery.Group> groups,
            Set<String> linkedGroups,
            List<ReportQuery.Level> levels,
            Map<String, GroupBinding> groupBindings,
            Map<String, DetailBinding> detailBindings,
            Map<String, AggregateBinding> aggregateBindings,
            Map<String, Integer> uniqueValueLevels) {

        public SourcePlan {
            filters = List.copyOf(filters);
            groups = List.copyOf(groups);
            linkedGroups = Set.copyOf(linkedGroups);
            levels = List.copyOf(levels);
            groupBindings = Map.copyOf(groupBindings);
            detailBindings = Map.copyOf(detailBindings);
            aggregateBindings = Map.copyOf(aggregateBindings);
            uniqueValueLevels = Map.copyOf(uniqueValueLevels);
        }

        public ReportQuery toQuery(QueryEntry entry, boolean genericErrors) {
            return new ReportQuery(entry, source.datasetId(), filters, groups, levels, genericErrors);
        }
    }

    /** Where a {@code GROUP} cell reads its child group numbers within a covering level's {@code numbers[]}. */
    public record GroupBinding(int levelIndex, int[] parentPositions, int selfPosition) {
    }

    /** Where a {@code DETAIL} cell and its child {@code VALUE} cells read their column values. */
    public record DetailBinding(int levelIndex, Map<String, Integer> columnIndexByCellId) {
    }

    /** Where an {@code AGGREGATE} cell reads its measure value. */
    public record AggregateBinding(int levelIndex, int measureIndex) {
    }
}
