package org.aibi.query.spec;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;

import org.aibi.query.result.Aggregation;
import org.aibi.query.result.TimeGrain;

/**
 * Normalized chart specification (openapi.yaml {@code ChartSpec}, PRD US-40).
 *
 * <p>Produced by {@link ChartSpecParser}: unknown properties are stripped and absent optional arrays are normalized to
 * {@code []}, so serializing any subtype back to JSON yields the normalized spec that the chart service persists.
 */
public sealed interface ChartSpec permits ChartSpec.Table, ChartSpec.Bar, ChartSpec.Line, ChartSpec.Kpi, ChartSpec.Pie,
        ChartSpec.Pivot {

    /** The only spec version defined in v1 (openapi.yaml {@code SpecVersion}). */
    int SPEC_VERSION = 1;

    int specVersion();

    ChartType chartType();

    long datasetId();

    List<Filter> filters();

    Long limit();

    @JsonIgnore
    default List<Column> allColumns() {
        return List.of();
    }

    @JsonIgnore
    default List<Dimension> allDimensions() {
        return List.of();
    }

    @JsonIgnore
    default List<Dimension> allSeries() {
        return List.of();
    }

    @JsonIgnore
    default List<Measure> allMeasures() {
        return List.of();
    }

    @JsonIgnore
    default List<Sort> allSorts() {
        return List.of();
    }

    /**
     * Distinct dataset field IDs referenced anywhere in this spec (channels, filters, sorts), in schema order.
     * Used by the chart service to maintain {@code chart_field_usage} (US-72).
     */
    @JsonIgnore
    default Set<Long> referencedFieldIds() {
        Set<Long> ids = new LinkedHashSet<>();
        allColumns().forEach(c -> ids.add(c.fieldId()));
        allDimensions().forEach(d -> ids.add(d.fieldId()));
        allSeries().forEach(s -> ids.add(s.fieldId()));
        allMeasures().forEach(m -> ids.add(m.fieldId()));
        filters().forEach(f -> ids.add(f.fieldId()));
        allSorts().forEach(s -> ids.add(s.fieldId()));
        return Collections.unmodifiableSet(ids);
    }

    // ---- shared item records --------------------------------------------------------------------

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Dimension(long fieldId, TimeGrain timeGrain) {
    }

    record Measure(long fieldId, Aggregation aggregation) {
        public Measure {
            Objects.requireNonNull(aggregation, "aggregation");
        }
    }

    record Column(long fieldId) {
    }

    record Filter(long fieldId, FilterOperator operator, List<Object> values) {
        public Filter {
            Objects.requireNonNull(operator, "operator");
            values = List.copyOf(values);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Sort(long fieldId, Aggregation aggregation, SortDirection direction) {
        public Sort {
            Objects.requireNonNull(direction, "direction");
        }
    }

    // ---- per-type options -----------------------------------------------------------------------

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record TableOptions(Integer pageSize) {
    }

    enum BarOrientation {
        VERTICAL,
        HORIZONTAL
    }

    enum BarStacking {
        GROUPED,
        STACKED
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record BarOptions(BarOrientation orientation, BarStacking stacking, Boolean showLegend, Boolean showLabels) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record LineOptions(Boolean area, Boolean stacked, Boolean smooth, Boolean showPoints, Boolean showLegend) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record KpiOptions(BigDecimal target) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record PieOptions(Boolean donut, Boolean showPercent) {
    }

    /**
     * Pivot table options (openapi.yaml {@code PivotOptions}). {@code null} means not given: every {@code show*} then
     * defaults to {@code true}. All but {@code pageSize} decide which levels are queried.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record PivotOptions(Boolean showRowTotals, Boolean showColumnTotals, Boolean showGrandTotal,
            Boolean showSubtotals, Integer pageSize) {
    }

    // ---- the six chart spec shapes --------------------------------------------------------------

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Table(
            int specVersion,
            ChartType chartType,
            long datasetId,
            TableMode mode,
            List<Column> columns,
            List<Dimension> dimensions,
            List<Measure> measures,
            List<Filter> filters,
            List<Sort> sorts,
            Long limit,
            TableOptions options) implements ChartSpec {

        public Table {
            if (chartType != ChartType.TABLE) {
                throw new IllegalArgumentException("chartType must be TABLE");
            }
            Objects.requireNonNull(mode, "mode");
            columns = List.copyOf(columns);
            dimensions = List.copyOf(dimensions);
            measures = List.copyOf(measures);
            filters = List.copyOf(filters);
            sorts = List.copyOf(sorts);
        }

        @Override
        @JsonIgnore
        public List<Column> allColumns() {
            return columns;
        }

        @Override
        @JsonIgnore
        public List<Dimension> allDimensions() {
            return dimensions;
        }

        @Override
        @JsonIgnore
        public List<Measure> allMeasures() {
            return measures;
        }

        @Override
        @JsonIgnore
        public List<Sort> allSorts() {
            return sorts;
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Bar(
            int specVersion,
            ChartType chartType,
            long datasetId,
            List<Dimension> dimensions,
            List<Measure> measures,
            List<Dimension> series,
            List<Filter> filters,
            List<Sort> sorts,
            Long limit,
            BarOptions options) implements ChartSpec {

        public Bar {
            if (chartType != ChartType.BAR) {
                throw new IllegalArgumentException("chartType must be BAR");
            }
            dimensions = List.copyOf(dimensions);
            measures = List.copyOf(measures);
            series = List.copyOf(series);
            filters = List.copyOf(filters);
            sorts = List.copyOf(sorts);
        }

        @Override
        @JsonIgnore
        public List<Dimension> allDimensions() {
            return dimensions;
        }

        @Override
        @JsonIgnore
        public List<Dimension> allSeries() {
            return series;
        }

        @Override
        @JsonIgnore
        public List<Measure> allMeasures() {
            return measures;
        }

        @Override
        @JsonIgnore
        public List<Sort> allSorts() {
            return sorts;
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Line(
            int specVersion,
            ChartType chartType,
            long datasetId,
            List<Dimension> dimensions,
            List<Measure> measures,
            List<Dimension> series,
            List<Filter> filters,
            List<Sort> sorts,
            Long limit,
            LineOptions options) implements ChartSpec {

        public Line {
            if (chartType != ChartType.LINE) {
                throw new IllegalArgumentException("chartType must be LINE");
            }
            dimensions = List.copyOf(dimensions);
            measures = List.copyOf(measures);
            series = List.copyOf(series);
            filters = List.copyOf(filters);
            sorts = List.copyOf(sorts);
        }

        @Override
        @JsonIgnore
        public List<Dimension> allDimensions() {
            return dimensions;
        }

        @Override
        @JsonIgnore
        public List<Dimension> allSeries() {
            return series;
        }

        @Override
        @JsonIgnore
        public List<Measure> allMeasures() {
            return measures;
        }

        @Override
        @JsonIgnore
        public List<Sort> allSorts() {
            return sorts;
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Kpi(
            int specVersion,
            ChartType chartType,
            long datasetId,
            List<Measure> measures,
            List<Filter> filters,
            Long limit,
            KpiOptions options) implements ChartSpec {

        public Kpi {
            if (chartType != ChartType.KPI) {
                throw new IllegalArgumentException("chartType must be KPI");
            }
            measures = List.copyOf(measures);
            filters = List.copyOf(filters);
        }

        @Override
        @JsonIgnore
        public List<Measure> allMeasures() {
            return measures;
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Pie(
            int specVersion,
            ChartType chartType,
            long datasetId,
            List<Dimension> dimensions,
            List<Measure> measures,
            List<Filter> filters,
            Long limit,
            PieOptions options) implements ChartSpec {

        public Pie {
            if (chartType != ChartType.PIE) {
                throw new IllegalArgumentException("chartType must be PIE");
            }
            dimensions = List.copyOf(dimensions);
            measures = List.copyOf(measures);
            filters = List.copyOf(filters);
        }

        @Override
        @JsonIgnore
        public List<Dimension> allDimensions() {
            return dimensions;
        }

        @Override
        @JsonIgnore
        public List<Measure> allMeasures() {
            return measures;
        }
    }

    /**
     * Pivot table (US-53): {@code dimensions} are the rows and {@code series} the columns, both outermost first.
     * {@code sorts} is kept as given; it only sets directions, {@code SpecToIr} decides the actual order.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Pivot(
            int specVersion,
            ChartType chartType,
            long datasetId,
            List<Dimension> dimensions,
            List<Measure> measures,
            List<Dimension> series,
            List<Filter> filters,
            List<Sort> sorts,
            Long limit,
            PivotOptions options) implements ChartSpec {

        public Pivot {
            if (chartType != ChartType.PIVOT) {
                throw new IllegalArgumentException("chartType must be PIVOT");
            }
            dimensions = List.copyOf(dimensions);
            measures = List.copyOf(measures);
            series = List.copyOf(series);
            filters = List.copyOf(filters);
            sorts = List.copyOf(sorts);
        }

        @Override
        @JsonIgnore
        public List<Dimension> allDimensions() {
            return dimensions;
        }

        @Override
        @JsonIgnore
        public List<Dimension> allSeries() {
            return series;
        }

        @Override
        @JsonIgnore
        public List<Measure> allMeasures() {
            return measures;
        }

        @Override
        @JsonIgnore
        public List<Sort> allSorts() {
            return sorts;
        }
    }
}
