package org.aibi.query.ir;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.aibi.query.request.ReportQuery;
import org.aibi.query.spec.SortDirection;
import org.aibi.query.spi.DatasetLookup;

/**
 * The queries of a report's source (PRD US-96, 架构 §2.6.7): one per level. They are all derived from one IR after
 * {@code QueryPolicy} has rewritten it, so whatever the policy added to the filter applies to every level.
 */
public final class ReportLevels {

    private final Map<Long, DatasetLookup.Field> fieldsById;
    private final Map<String, ReportQuery.Group> groupsByKey = new HashMap<>();
    private final QueryIr base;
    private final boolean countLongTexts;

    private ReportLevels(ReportQuery request, Collection<DatasetLookup.Field> fields, QueryIr base,
            boolean countLongTexts) {
        this.fieldsById = ReportFilters.byId(fields);
        this.base = base;
        this.countLongTexts = countLongTexts;
        for (ReportQuery.Group group : request.groups()) {
            if (groupsByKey.put(group.key(), group) != null) {
                throw new IllegalArgumentException("duplicate group " + group.key());
            }
        }
    }

    /**
     * The IR that the policy gets to see: the source and the filters, no particular columns yet.
     *
     * @throws IllegalStateException when the filters have not been checked, see {@link ReportFilters#condition}
     */
    public static QueryIr base(ReportQuery request, DatasetLookup.Dataset dataset, Source source, int maxRows) {
        return new QueryIr(dataset.datasourceId(), source, Projection.AllColumns.INSTANCE,
                ReportFilters.condition(dataset.fields(), request.filters()), List.of(), maxRows);
    }

    /**
     * The levels in execution order: {@link ReportQuery.Aggregates} with fewer groups first, then the
     * {@link ReportQuery.Detail}s, then the {@link ReportQuery.UniqueValue}s; otherwise as in the request.
     *
     * @param fields         of the dataset
     * @param base           {@link #base} after the policy; its limit is that of every level
     * @param countLongTexts whether every level also counts texts too long to be ranked, see {@link Projection.Ranked}
     * @throws IllegalArgumentException when the request does not make sense: no levels, unknown or unused groups,
     *                                  unknown fields, or fields that cannot be used like this. Templates have been
     *                                  checked before
     */
    public static List<ReportLevel> of(ReportQuery request, Collection<DatasetLookup.Field> fields, QueryIr base,
            boolean countLongTexts) {
        if (request.levels().isEmpty()) {
            throw new IllegalArgumentException("a report query needs a level");
        }
        ReportLevels levels = new ReportLevels(request, fields, base, countLongTexts);
        List<ReportLevel> result = new ArrayList<>(request.levels().size());
        Set<String> used = new HashSet<>();
        for (ReportQuery.Level level : request.levels()) {
            result.add(new ReportLevel(result.size(), level, levels.ir(level)));
            used.addAll(level.groupKeys());
        }
        if (!used.equals(levels.groupsByKey.keySet())) {
            throw new IllegalArgumentException("groups that no level uses");
        }
        result.sort(Comparator.comparingInt(ReportLevels::kind).thenComparingInt(ReportLevels::groupCountOfAggregates));
        return List.copyOf(result);
    }

    private static int kind(ReportLevel level) {
        return switch (level.level()) {
            case ReportQuery.Aggregates ignored -> 0;
            case ReportQuery.Detail ignored -> 1;
            case ReportQuery.UniqueValue ignored -> 2;
        };
    }

    private static int groupCountOfAggregates(ReportLevel level) {
        return level.level() instanceof ReportQuery.Aggregates aggregates ? aggregates.groupKeys().size() : 0;
    }

    private QueryIr ir(ReportQuery.Level level) {
        List<Projection.Numbered.Group> groups = groups(level);
        List<SortKey> sorts = new ArrayList<>();
        // The same order as that of the numbers.
        groups.forEach(g -> sorts.add(new SortKey(sorts.size(), g.direction())));
        Projection.Numbered projection = switch (level) {
            case ReportQuery.Aggregates aggregates -> new Projection.Numbered(groups, List.of(),
                    aggregates.measures().stream().map(m -> new Projection.Measure(column(m.fieldId()), m.aggregation()))
                            .toList(), true, countLongTexts);
            case ReportQuery.UniqueValue unique -> new Projection.Numbered(groups, List.of(column(unique.fieldId())),
                    List.of(), true, countLongTexts);
            case ReportQuery.Detail detail -> new Projection.Numbered(groups, detailColumns(detail, sorts), List.of(),
                    false, countLongTexts);
        };
        return new QueryIr(base.datasourceId(), base.source(), projection, base.filter(), sorts, base.limit(),
                base.metric());
    }

    private List<Projection.Numbered.Group> groups(ReportQuery.Level level) {
        if (new HashSet<>(level.groupKeys()).size() != level.groupKeys().size()) {
            throw new IllegalArgumentException("a level names a group twice");
        }
        return level.groupKeys().stream().map(key -> {
            ReportQuery.Group group = groupsByKey.get(key);
            if (group == null) {
                throw new IllegalArgumentException("unknown group " + key);
            }
            return new Projection.Numbered.Group(new Projection.Dimension(column(group.fieldId()), group.grain()),
                    direction(group.direction()));
        }).toList();
    }

    /**
     * The columns of a detail level, then the fields that are only sorted by. After its groups the level is sorted by its
     * sort keys, then by its columns in order, so that rows with equal sort keys come in the same order every time.
     *
     * @param sorts those of the groups; the others are added
     */
    private List<ColumnRef> detailColumns(ReportQuery.Detail detail, List<SortKey> sorts) {
        int offset = sorts.size();
        List<Long> fieldIds = new ArrayList<>(detail.columns().stream().map(ReportQuery.Column::fieldId).toList());
        Map<Long, SortKey.Direction> directions = new HashMap<>();
        List<Long> sorted = new ArrayList<>();
        for (ReportQuery.Sort sort : detail.sorts()) {
            if (directions.putIfAbsent(sort.fieldId(), direction(sort.direction())) == null) {
                sorted.add(sort.fieldId());
            }
        }
        for (long fieldId : List.copyOf(fieldIds)) {
            if (directions.putIfAbsent(fieldId, SortKey.Direction.ASC) == null) {
                sorted.add(fieldId);
            }
        }
        for (long fieldId : sorted) {
            if (!fieldIds.contains(fieldId)) {
                fieldIds.add(fieldId);
            }
            sorts.add(new SortKey(offset + fieldIds.indexOf(fieldId), directions.get(fieldId)));
        }
        return fieldIds.stream().map(this::column).toList();
    }

    private ColumnRef column(long fieldId) {
        DatasetLookup.Field field = fieldsById.get(fieldId);
        if (field == null) {
            throw new IllegalArgumentException("field " + fieldId + " is not in the dataset");
        }
        return SpecToIr.columnRef(field);
    }

    private static SortKey.Direction direction(SortDirection direction) {
        return direction == SortDirection.ASC ? SortKey.Direction.ASC : SortKey.Direction.DESC;
    }
}
