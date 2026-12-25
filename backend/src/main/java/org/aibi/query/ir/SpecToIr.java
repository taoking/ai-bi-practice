package org.aibi.query.ir;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.aibi.common.type.DataType;
import org.aibi.query.request.ExtraFilter;
import org.aibi.query.request.ExtraFilterException;
import org.aibi.query.request.RowLimits;
import org.aibi.query.spec.ChartSpec;
import org.aibi.query.spec.ChartSpecErrorReason;
import org.aibi.query.spec.ChartType;
import org.aibi.query.spec.FilterOperator;
import org.aibi.query.spec.ResolvedSpec;
import org.aibi.query.spec.SortDirection;
import org.aibi.query.spec.SpecValidator;
import org.aibi.query.spec.TableMode;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;

/**
 * Translates a validated {@link ResolvedSpec} (and optional dashboard {@link ExtraFilter}s) into a {@link QueryIr}
 * (PRD US-20, US-52, openapi.yaml {@code ChartSpec} "默认排序", 架构 §2.6.1).
 */
public final class SpecToIr {

    private SpecToIr() {
    }

    /** Translates {@code resolved} with no extra filters. */
    public static QueryIr toIr(ResolvedSpec resolved, int maxRows) {
        return toIr(resolved, List.of(), maxRows);
    }

    /**
     * Translates {@code resolved} and {@code extraFilters} for a single-table dataset into an executable
     * {@link QueryIr}.
     *
     * @param maxRows {@code BI_QUERY_MAX_ROWS}: caps chart-type default limits; an explicit spec {@code limit} above it
     *                is already rejected by R11
     * @throws ExtraFilterException     when an {@link ExtraFilter} fails R4 / R8～R10 / R17 / R18
     * @throws IllegalArgumentException for SQL datasets (pass a validated {@link Source.SqlDataset} via the 4-arg
     *                                  overload)
     */
    public static QueryIr toIr(ResolvedSpec resolved, List<ExtraFilter> extraFilters, int maxRows) {
        Objects.requireNonNull(resolved, "resolved");
        return toIr(resolved, extraFilters, maxRows, tableSource(resolved.dataset()));
    }

    /**
     * Translates {@code resolved} and {@code extraFilters} using the resolved {@link Source} (either
     * {@link Source.Table} or a freshly validated {@link Source.SqlDataset}, ADR-006 §4 rule 9).
     */
    public static QueryIr toIr(ResolvedSpec resolved, List<ExtraFilter> extraFilters, int maxRows, Source source) {
        Objects.requireNonNull(resolved, "resolved");
        Objects.requireNonNull(extraFilters, "extraFilters");
        Objects.requireNonNull(source, "source");

        ChartSpec spec = resolved.spec();
        DatasetLookup.Dataset dataset = resolved.dataset();
        Projection projection = toProjection(resolved);
        Condition filter = toFilter(resolved, extraFilters);
        List<SortKey> sorts = toSorts(resolved);
        int limit = toLimit(spec, maxRows);

        return new QueryIr(dataset.datasourceId(), source, projection, filter, sorts, limit);
    }

    private static Source tableSource(DatasetLookup.Dataset dataset) {
        if (dataset.kind() != DatasetKind.TABLE) {
            throw new IllegalArgumentException("SQL dataset requires a validated Source.SqlDataset");
        }
        return new Source.Table(dataset.schema(), dataset.table());
    }

    private static Projection toProjection(ResolvedSpec resolved) {
        ChartSpec spec = resolved.spec();
        if (isDetailTable(spec)) {
            List<ColumnRef> columns = spec.allColumns().stream()
                    .map(c -> columnRef(resolved.field(c.fieldId())))
                    .toList();
            return new Projection.Detail(columns);
        }
        List<Projection.Dimension> dims = new ArrayList<>(spec.allDimensions().size() + spec.allSeries().size());
        for (ChartSpec.Dimension d : spec.allDimensions()) {
            dims.add(new Projection.Dimension(columnRef(resolved.field(d.fieldId())), d.timeGrain()));
        }
        for (ChartSpec.Dimension s : spec.allSeries()) {
            dims.add(new Projection.Dimension(columnRef(resolved.field(s.fieldId())), s.timeGrain()));
        }
        List<Projection.Measure> measures = spec.allMeasures().stream()
                .map(m -> new Projection.Measure(columnRef(resolved.field(m.fieldId())), m.aggregation()))
                .toList();
        return new Projection.Aggregated(dims, measures);
    }

    // ---- filters (AND) + ExtraFilter ------------------------------------------------------------

    private static Condition toFilter(ResolvedSpec resolved, List<ExtraFilter> extraFilters) {
        ChartSpec spec = resolved.spec();
        List<Condition> conditions = new ArrayList<>(spec.filters().size() + extraFilters.size());
        for (ChartSpec.Filter filter : spec.filters()) {
            DatasetLookup.Field field = resolved.field(filter.fieldId());
            conditions.add(toCondition(field, filter.operator(), filter.values()));
        }
        for (ExtraFilter extra : extraFilters) {
            DatasetLookup.Field field = resolved.fieldsById().get(extra.fieldId());
            if (field == null) {
                throw new ExtraFilterException(extra.requestIndex(), null,
                        ChartSpecErrorReason.FIELD_NOT_FOUND, "字段不属于该数据集");
            }
            SpecValidator.checkSingleFilter(field.dataType(), extra.operator(), extra.values())
                    .ifPresent(v -> {
                        throw new ExtraFilterException(extra.requestIndex(), v.valueIndex(), v.reason(), v.message());
                    });
            conditions.add(toCondition(field, extra.operator(), extra.values()));
        }
        if (conditions.isEmpty()) {
            return Condition.none();
        }
        if (conditions.size() == 1) {
            return conditions.getFirst();
        }
        return new Condition.And(conditions);
    }

    /** @param values checked by {@link SpecValidator#checkSingleFilter} or its equivalent for charts */
    static Condition toCondition(DatasetLookup.Field field, FilterOperator operator, List<Object> values) {
        ColumnRef col = columnRef(field);
        if (operator == FilterOperator.IS_NULL) {
            return new Condition.IsNull(col, false);
        }
        if (operator == FilterOperator.IS_NOT_NULL) {
            return new Condition.IsNull(col, true);
        }
        if (field.dataType().isTemporal()) {
            List<String> texts = values.stream().map(v -> (String) v).toList();
            return TemporalFilters.condition(col, toTemporalOperator(operator), texts);
        }
        return switch (operator) {
            case EQ -> new Condition.Compare(col, Condition.Operator.EQ, normalizeValue(field.dataType(), values.get(0)));
            case NE -> new Condition.Compare(col, Condition.Operator.NE, normalizeValue(field.dataType(), values.get(0)));
            case GT -> new Condition.Compare(col, Condition.Operator.GT, normalizeValue(field.dataType(), values.get(0)));
            case GTE -> new Condition.Compare(col, Condition.Operator.GTE, normalizeValue(field.dataType(), values.get(0)));
            case LT -> new Condition.Compare(col, Condition.Operator.LT, normalizeValue(field.dataType(), values.get(0)));
            case LTE -> new Condition.Compare(col, Condition.Operator.LTE, normalizeValue(field.dataType(), values.get(0)));
            case BETWEEN -> new Condition.Between(col, normalizeValue(field.dataType(), values.get(0)),
                    normalizeValue(field.dataType(), values.get(1)));
            case IN -> new Condition.In(col, normalizeValues(field.dataType(), values), false);
            case NOT_IN -> new Condition.In(col, normalizeValues(field.dataType(), values), true);
            case CONTAINS -> new Condition.Contains(col, (String) values.get(0));
            case IS_NULL, IS_NOT_NULL -> throw new AssertionError("handled above");
        };
    }

    private static TemporalFilters.Operator toTemporalOperator(FilterOperator operator) {
        return switch (operator) {
            case EQ -> TemporalFilters.Operator.EQ;
            case GT -> TemporalFilters.Operator.GT;
            case GTE -> TemporalFilters.Operator.GTE;
            case LT -> TemporalFilters.Operator.LT;
            case LTE -> TemporalFilters.Operator.LTE;
            case BETWEEN -> TemporalFilters.Operator.BETWEEN;
            default -> throw new IllegalArgumentException("unsupported temporal operator: " + operator);
        };
    }

    private static List<Object> normalizeValues(DataType type, List<Object> values) {
        List<Object> result = new ArrayList<>(values.size());
        for (Object v : values) {
            result.add(normalizeValue(type, v));
        }
        return result;
    }

    private static Object normalizeValue(DataType type, Object value) {
        return switch (type) {
            case STRING -> (String) value;
            case INTEGER -> value instanceof Long l ? l : ((BigDecimal) value).longValueExact();
            case DECIMAL -> value instanceof BigDecimal d ? d : (Long) value;
            case BOOLEAN -> (Boolean) value;
            case DATE, DATETIME, UNKNOWN ->
                    throw new IllegalArgumentException("unexpected value normalization for " + type);
        };
    }

    // ---- explicit and default sorts (openapi.yaml "默认排序", 架构 §2.6.1) ------------------------

    private static List<SortKey> toSorts(ResolvedSpec resolved) {
        ChartSpec spec = resolved.spec();
        if (spec instanceof ChartSpec.Pivot pivot) {
            return pivotSorts(pivot);
        }
        List<ChartSpec.Sort> explicit = spec.allSorts();
        if (!explicit.isEmpty()) {
            if (explicit.size() > SpecValidator.MAX_SORTS) {
                throw new IllegalArgumentException("at most " + SpecValidator.MAX_SORTS + " sort keys allowed");
            }
            return explicitSorts(spec, explicit);
        }
        return defaultSorts(resolved);
    }

    private static List<SortKey> explicitSorts(ChartSpec spec, List<ChartSpec.Sort> sorts) {
        boolean detail = isDetailTable(spec);
        List<ChartSpec.Column> columns = spec.allColumns();
        List<ChartSpec.Dimension> dims = spec.allDimensions();
        List<ChartSpec.Dimension> series = spec.allSeries();
        List<ChartSpec.Measure> measures = spec.allMeasures();
        int measureOffset = dims.size() + series.size();

        List<SortKey> keys = new ArrayList<>(sorts.size());
        for (ChartSpec.Sort sort : sorts) {
            int outputIndex;
            if (detail) {
                outputIndex = indexOfColumn(columns, sort.fieldId());
            } else if (sort.aggregation() != null) {
                int m = indexOfMeasure(measures, sort.fieldId(), sort.aggregation());
                outputIndex = m >= 0 ? measureOffset + m : -1;
            } else {
                int d = indexOfDimension(dims, sort.fieldId());
                if (d >= 0) {
                    outputIndex = d;
                } else {
                    int s = indexOfDimension(series, sort.fieldId());
                    outputIndex = s >= 0 ? dims.size() + s : -1;
                }
            }
            if (outputIndex < 0) {
                throw new IllegalArgumentException("sort key not found in projection: " + sort);
            }
            keys.add(new SortKey(outputIndex, toDirection(sort.direction())));
        }
        return keys;
    }

    /**
     * Pivot table (openapi.yaml {@code PivotSorts}, 架构 §2.6.5): always every row dimension, then every column
     * dimension, in channel order. {@code sorts} only sets the direction of the dimensions it names, whatever its own
     * order; the others are ascending. Matching subtotals to cells relies on this order.
     */
    private static List<SortKey> pivotSorts(ChartSpec.Pivot pivot) {
        Map<Long, SortKey.Direction> directions = new HashMap<>();
        for (ChartSpec.Sort sort : pivot.sorts()) {
            directions.put(sort.fieldId(), toDirection(sort.direction()));
        }
        List<SortKey> keys = new ArrayList<>(pivot.dimensions().size() + pivot.series().size());
        for (ChartSpec.Dimension row : pivot.dimensions()) {
            keys.add(new SortKey(keys.size(), directions.getOrDefault(row.fieldId(), SortKey.Direction.ASC)));
        }
        for (ChartSpec.Dimension column : pivot.series()) {
            keys.add(new SortKey(keys.size(), directions.getOrDefault(column.fieldId(), SortKey.Direction.ASC)));
        }
        return keys;
    }

    private static List<SortKey> defaultSorts(ResolvedSpec resolved) {
        ChartSpec spec = resolved.spec();
        if (spec.chartType() == ChartType.KPI) {
            return List.of();
        }
        if (spec.chartType() == ChartType.PIE) {
            int measureOffset = spec.allDimensions().size() + spec.allSeries().size();
            return List.of(SortKey.desc(measureOffset));
        }
        if (isDetailTable(spec)) {
            List<ChartSpec.Column> columns = spec.allColumns();
            for (int i = 0; i < columns.size(); i++) {
                if (resolved.dataType(columns.get(i).fieldId()) != DataType.UNKNOWN) {
                    return List.of(SortKey.asc(i));
                }
            }
            // All detail columns are UNKNOWN: leave unsorted (openapi.yaml "默认排序", PRD §12.2 #15).
            return List.of();
        }
        // BAR, LINE, TABLE AGGREGATE:
        // 1) first DATE / DATETIME dimension ASC
        List<ChartSpec.Dimension> dims = spec.allDimensions();
        for (int i = 0; i < dims.size(); i++) {
            if (resolved.dataType(dims.get(i).fieldId()).isTemporal()) {
                return List.of(SortKey.asc(i));
            }
        }
        List<ChartSpec.Dimension> series = spec.allSeries();
        for (int i = 0; i < series.size(); i++) {
            if (resolved.dataType(series.get(i).fieldId()).isTemporal()) {
                return List.of(SortKey.asc(dims.size() + i));
            }
        }
        // 2) otherwise first measure DESC
        if (!spec.allMeasures().isEmpty()) {
            return List.of(SortKey.desc(dims.size() + series.size()));
        }
        // 3) otherwise (dimension-only aggregate table) first dimension ASC
        if (!dims.isEmpty()) {
            return List.of(SortKey.asc(0));
        }
        return List.of();
    }

    private static SortKey.Direction toDirection(SortDirection direction) {
        return direction == SortDirection.ASC ? SortKey.Direction.ASC : SortKey.Direction.DESC;
    }

    private static int indexOfColumn(List<ChartSpec.Column> columns, long fieldId) {
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).fieldId() == fieldId) {
                return i;
            }
        }
        return -1;
    }

    private static int indexOfDimension(List<ChartSpec.Dimension> dims, long fieldId) {
        for (int i = 0; i < dims.size(); i++) {
            if (dims.get(i).fieldId() == fieldId) {
                return i;
            }
        }
        return -1;
    }

    private static int indexOfMeasure(List<ChartSpec.Measure> measures, long fieldId,
            org.aibi.query.result.Aggregation aggregation) {
        for (int i = 0; i < measures.size(); i++) {
            ChartSpec.Measure m = measures.get(i);
            if (m.fieldId() == fieldId && m.aggregation() == aggregation) {
                return i;
            }
        }
        return -1;
    }

    // ---- limit ----------------------------------------------------------------------------------

    private static int toLimit(ChartSpec spec, int maxRows) {
        if (spec.limit() != null) {
            if (spec.limit() > maxRows) {
                throw new IllegalArgumentException("limit " + spec.limit() + " above maxRows " + maxRows);
            }
            return Math.toIntExact(spec.limit());
        }
        int defaultLimit = switch (spec.chartType()) {
            case TABLE, BAR, LINE -> RowLimits.CHART;
            case PIE -> RowLimits.PIE;
            case KPI -> RowLimits.KPI;
            case PIVOT -> maxRows;
        };
        return RowLimits.capped(defaultLimit, maxRows);
    }

    private static boolean isDetailTable(ChartSpec spec) {
        return spec instanceof ChartSpec.Table table && table.mode() == TableMode.DETAIL;
    }

    static ColumnRef columnRef(DatasetLookup.Field field) {
        return new ColumnRef(field.columnName(), field.dataType(), field.tzAware());
    }
}
