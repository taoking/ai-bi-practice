package org.aibi.query.spec;

import java.math.BigDecimal;
import java.time.temporal.Temporal;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import org.aibi.common.error.ApiException;
import org.aibi.common.type.DataType;
import org.aibi.query.ir.TemporalFilters;
import org.aibi.query.result.Aggregation;
import org.aibi.query.spi.DatasetLookup;

/**
 * Semantic validator for {@link ChartSpec}, enforcing rules R3～R19 of {@code docs/03-设计/openapi.yaml} in strict
 * rule order (R3 → R19) and reporting the first violation as 422 {@code CHART_SPEC_INVALID} with {@link SpecError}
 * details.
 */
public final class SpecValidator {

    /** R12: maximum number of sort keys, except for the pivot table. */
    public static final int MAX_SORTS = 3;
    /** R12: maximum number of sort keys of a pivot table, one per row or column dimension (US-53). */
    public static final int MAX_PIVOT_SORTS = 5;
    /** R17: maximum number of filter conditions. */
    public static final int MAX_FILTERS = 20;
    /** R17: maximum number of values in an {@code IN} / {@code NOT_IN} filter. */
    public static final int MAX_LIST_VALUES = 1000;
    /** R18: maximum UTF-16 length of a string filter value. */
    public static final int MAX_STRING_VALUE_LENGTH = 1000;

    private static final String NUL_MESSAGE = "包含不允许的字符";

    private static final int TABLE_DETAIL_MAX_COLUMNS = 50;
    private static final int TABLE_AGGREGATE_MAX_DIMENSIONS = 10;
    private static final int TABLE_AGGREGATE_MAX_MEASURES = 20;
    private static final int CARTESIAN_MAX_MEASURES = 5;
    private static final int PIVOT_MAX_ROW_DIMENSIONS = 3;
    private static final int PIVOT_MAX_COLUMN_DIMENSIONS = 2;
    private static final int PIVOT_MAX_MEASURES = 5;

    private SpecValidator() {
    }

    /**
     * Validates {@code spec} against R3～R19 using {@code datasetLookup} and {@code maxRows}
     * ({@code BI_QUERY_MAX_ROWS}).
     *
     * @throws ApiException 422 {@code CHART_SPEC_INVALID} with {@link SpecError} details
     */
    public static ResolvedSpec validate(ChartSpec spec, DatasetLookup datasetLookup, int maxRows) {
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(datasetLookup, "datasetLookup");

        // R3: dataset exists
        DatasetLookup.Dataset dataset = datasetLookup.find(spec.datasetId())
                .orElseThrow(() -> fail("datasetId", ChartSpecErrorReason.DATASET_NOT_FOUND, "数据集不存在"));

        Map<Long, DatasetLookup.Field> fieldsById = new HashMap<>(dataset.fields().size() * 2);
        for (DatasetLookup.Field field : dataset.fields()) {
            fieldsById.put(field.id(), field);
        }

        // R4: every referenced fieldId belongs to the dataset (hidden fields included)
        checkR4FieldsExist(spec, fieldsById);

        // R5: channel counts for non-TABLE charts (TABLE is checked at R15, after R6～R14)
        checkR5ChannelCounts(spec);

        // R6: aggregation compatibility with field type
        checkR6Aggregations(spec, fieldsById);

        // R7: timeGrain only on DATE / DATETIME
        checkR7TimeGrains(spec, fieldsById);

        // R8: filter operator compatibility with field type
        checkR8FilterOperators(spec, fieldsById);

        // R9: filter value count per operator (IN / NOT_IN upper bound is R17)
        checkR9FilterValueCounts(spec);

        // R10: filter value types, NUL characters, calendar dates, and DATETIME BETWEEN consistency
        checkR10FilterValueTypes(spec, fieldsById);

        // R11: limit <= BI_QUERY_MAX_ROWS
        if (spec.limit() != null && spec.limit() > maxRows) {
            throw fail("limit", ChartSpecErrorReason.LIMIT_EXCEEDED, "limit 不能超过 " + maxRows);
        }

        // R12: at most 3 sort keys, each matching a selected item (pivot table: 5, distinct dimensions only)
        checkR12Sorts(spec);

        // R13: no duplicate fields within channels (dimensions + series share a set)
        checkR13Duplicates(spec);

        // R14: UNKNOWN fields only in TABLE DETAIL columns (measures & filters already failed R6 / R8)
        checkR14UnknownDimensions(spec, fieldsById);

        // R15: TABLE channel counts per mode
        checkR15TableChannelCounts(spec);

        // R16: BAR / LINE with series dimension must have exactly 1 measure
        checkR16SeriesSingleMeasure(spec);

        // R17: at most 20 filters; IN / NOT_IN at most 1000 values
        checkR17FilterLimits(spec);

        // R18: string filter value length <= 1000
        checkR18StringLengths(spec, fieldsById);

        // R19: detail-mode sort keys cannot be UNKNOWN fields
        checkR19DetailSortOnUnknown(spec, fieldsById);

        return new ResolvedSpec(spec, dataset, fieldsById);
    }

    // ---- R4 -------------------------------------------------------------------------------------

    private static void checkR4FieldsExist(ChartSpec spec, Map<Long, DatasetLookup.Field> fieldsById) {
        switch (spec) {
            case ChartSpec.Table table -> {
                checkColumnFieldIds(table.columns(), fieldsById);
                checkDimensionFieldIds("dimensions", table.dimensions(), fieldsById);
                checkMeasureFieldIds(table.measures(), fieldsById);
            }
            case ChartSpec.Bar bar -> {
                checkDimensionFieldIds("dimensions", bar.dimensions(), fieldsById);
                checkMeasureFieldIds(bar.measures(), fieldsById);
                checkDimensionFieldIds("series", bar.series(), fieldsById);
            }
            case ChartSpec.Line line -> {
                checkDimensionFieldIds("dimensions", line.dimensions(), fieldsById);
                checkMeasureFieldIds(line.measures(), fieldsById);
                checkDimensionFieldIds("series", line.series(), fieldsById);
            }
            case ChartSpec.Kpi kpi -> checkMeasureFieldIds(kpi.measures(), fieldsById);
            case ChartSpec.Pie pie -> {
                checkDimensionFieldIds("dimensions", pie.dimensions(), fieldsById);
                checkMeasureFieldIds(pie.measures(), fieldsById);
            }
            case ChartSpec.Pivot pivot -> {
                checkDimensionFieldIds("dimensions", pivot.dimensions(), fieldsById);
                checkMeasureFieldIds(pivot.measures(), fieldsById);
                checkDimensionFieldIds("series", pivot.series(), fieldsById);
            }
        }
        List<ChartSpec.Filter> filters = spec.filters();
        for (int i = 0; i < filters.size(); i++) {
            if (!fieldsById.containsKey(filters.get(i).fieldId())) {
                throw fail("filters[" + i + "].fieldId", ChartSpecErrorReason.FIELD_NOT_FOUND, "字段不属于该数据集");
            }
        }
        List<ChartSpec.Sort> sorts = spec.allSorts();
        for (int i = 0; i < sorts.size(); i++) {
            if (!fieldsById.containsKey(sorts.get(i).fieldId())) {
                throw fail("sorts[" + i + "].fieldId", ChartSpecErrorReason.FIELD_NOT_FOUND, "字段不属于该数据集");
            }
        }
    }

    private static void checkColumnFieldIds(List<ChartSpec.Column> columns, Map<Long, DatasetLookup.Field> fieldsById) {
        for (int i = 0; i < columns.size(); i++) {
            if (!fieldsById.containsKey(columns.get(i).fieldId())) {
                throw fail("columns[" + i + "].fieldId", ChartSpecErrorReason.FIELD_NOT_FOUND, "字段不属于该数据集");
            }
        }
    }

    private static void checkDimensionFieldIds(String key, List<ChartSpec.Dimension> dims,
            Map<Long, DatasetLookup.Field> fieldsById) {
        for (int i = 0; i < dims.size(); i++) {
            if (!fieldsById.containsKey(dims.get(i).fieldId())) {
                throw fail(key + "[" + i + "].fieldId", ChartSpecErrorReason.FIELD_NOT_FOUND, "字段不属于该数据集");
            }
        }
    }

    private static void checkMeasureFieldIds(List<ChartSpec.Measure> measures, Map<Long, DatasetLookup.Field> fieldsById) {
        for (int i = 0; i < measures.size(); i++) {
            if (!fieldsById.containsKey(measures.get(i).fieldId())) {
                throw fail("measures[" + i + "].fieldId", ChartSpecErrorReason.FIELD_NOT_FOUND, "字段不属于该数据集");
            }
        }
    }

    // ---- R5 -------------------------------------------------------------------------------------

    private static void checkR5ChannelCounts(ChartSpec spec) {
        switch (spec) {
            case ChartSpec.Table ignored -> {
                // TABLE channel counts are checked at R15 (openapi.yaml ChartSpec R5 & order/r14).
            }
            case ChartSpec.Bar bar -> {
                checkCount("dimensions", bar.dimensions().size(), 1, 1);
                checkCount("measures", bar.measures().size(), 1, CARTESIAN_MAX_MEASURES);
                checkCount("series", bar.series().size(), 0, 1);
            }
            case ChartSpec.Line line -> {
                checkCount("dimensions", line.dimensions().size(), 1, 1);
                checkCount("measures", line.measures().size(), 1, CARTESIAN_MAX_MEASURES);
                checkCount("series", line.series().size(), 0, 1);
            }
            case ChartSpec.Kpi kpi -> checkCount("measures", kpi.measures().size(), 1, 1);
            case ChartSpec.Pie pie -> {
                checkCount("dimensions", pie.dimensions().size(), 1, 1);
                checkCount("measures", pie.measures().size(), 1, 1);
            }
            case ChartSpec.Pivot pivot -> {
                checkCount("dimensions", "行维度", pivot.dimensions().size(), 1, PIVOT_MAX_ROW_DIMENSIONS);
                checkCount("measures", pivot.measures().size(), 1, PIVOT_MAX_MEASURES);
                checkCount("series", "列维度", pivot.series().size(), 0, PIVOT_MAX_COLUMN_DIMENSIONS);
            }
        }
    }

    private static void checkCount(String channel, int actual, int min, int max) {
        checkCount(channel, channelName(channel), actual, min, max);
    }

    private static void checkCount(String channel, String name, int actual, int min, int max) {
        if (actual < min || actual > max) {
            throw fail(channel, ChartSpecErrorReason.CHANNEL_COUNT, countMessage(name, min, max));
        }
    }

    // ---- R6 -------------------------------------------------------------------------------------

    private static void checkR6Aggregations(ChartSpec spec, Map<Long, DatasetLookup.Field> fieldsById) {
        List<ChartSpec.Measure> measures = spec.allMeasures();
        for (int i = 0; i < measures.size(); i++) {
            ChartSpec.Measure m = measures.get(i);
            DataType type = fieldsById.get(m.fieldId()).dataType();
            if (!m.aggregation().accepts(type)) {
                throw fail("measures[" + i + "].aggregation", ChartSpecErrorReason.AGGREGATION_NOT_ALLOWED,
                        type + " 类型的字段不能用 " + m.aggregation());
            }
        }
    }

    // ---- R7 -------------------------------------------------------------------------------------

    private static void checkR7TimeGrains(ChartSpec spec, Map<Long, DatasetLookup.Field> fieldsById) {
        checkDimensionTimeGrains("dimensions", spec.allDimensions(), fieldsById);
        checkDimensionTimeGrains("series", spec.allSeries(), fieldsById);
    }

    private static void checkDimensionTimeGrains(String key, List<ChartSpec.Dimension> dims,
            Map<Long, DatasetLookup.Field> fieldsById) {
        for (int i = 0; i < dims.size(); i++) {
            ChartSpec.Dimension d = dims.get(i);
            if (d.timeGrain() != null && !fieldsById.get(d.fieldId()).dataType().isTemporal()) {
                throw fail(key + "[" + i + "].timeGrain", ChartSpecErrorReason.TIME_GRAIN_NOT_ALLOWED,
                        "只有日期和日期时间字段能选时间粒度");
            }
        }
    }

    // ---- R8, R9, R10 ----------------------------------------------------------------------------

    private static void checkR8FilterOperators(ChartSpec spec, Map<Long, DatasetLookup.Field> fieldsById) {
        List<ChartSpec.Filter> filters = spec.filters();
        for (int i = 0; i < filters.size(); i++) {
            ChartSpec.Filter f = filters.get(i);
            DataType type = fieldsById.get(f.fieldId()).dataType();
            if (!f.operator().accepts(type)) {
                throw fail("filters[" + i + "].operator", ChartSpecErrorReason.OPERATOR_NOT_ALLOWED,
                        type + " 类型的字段不能用 " + f.operator());
            }
        }
    }

    private static void checkR9FilterValueCounts(ChartSpec spec) {
        List<ChartSpec.Filter> filters = spec.filters();
        for (int i = 0; i < filters.size(); i++) {
            ChartSpec.Filter f = filters.get(i);
            int n = f.values().size();
            if (n < f.operator().minValues() || n > f.operator().maxValuesForR9()) {
                throw fail("filters[" + i + "].values", ChartSpecErrorReason.VALUE_COUNT,
                        valueCountMessage(f.operator()));
            }
        }
    }

    private static void checkR10FilterValueTypes(ChartSpec spec, Map<Long, DatasetLookup.Field> fieldsById) {
        List<ChartSpec.Filter> filters = spec.filters();
        for (int i = 0; i < filters.size(); i++) {
            ChartSpec.Filter f = filters.get(i);
            DataType type = fieldsById.get(f.fieldId()).dataType();
            List<Object> values = f.values();
            for (int j = 0; j < values.size(); j++) {
                if (!valueMatchesType(type, values.get(j))) {
                    throw fail("filters[" + i + "].values[" + j + "]", ChartSpecErrorReason.VALUE_TYPE_MISMATCH,
                            valueTypeMessage(type));
                }
                if (containsNul(values.get(j))) {
                    throw fail("filters[" + i + "].values[" + j + "]", ChartSpecErrorReason.VALUE_TYPE_MISMATCH,
                            NUL_MESSAGE);
                }
            }
            if (type == DataType.DATETIME && f.operator() == FilterOperator.BETWEEN && values.size() == 2) {
                if (!sameTemporalKind((String) values.get(0), (String) values.get(1))) {
                    throw fail("filters[" + i + "].values", ChartSpecErrorReason.VALUE_TYPE_MISMATCH,
                            "BETWEEN 的两个值必须同为日期或同为日期时间");
                }
            }
        }
    }

    // ---- R12 ------------------------------------------------------------------------------------

    private static void checkR12Sorts(ChartSpec spec) {
        if (spec instanceof ChartSpec.Pivot pivot) {
            checkR12PivotSorts(pivot);
            return;
        }
        List<ChartSpec.Sort> sorts = spec.allSorts();
        if (sorts.size() > MAX_SORTS) {
            throw fail("sorts", ChartSpecErrorReason.SORT_KEY_INVALID, "排序最多 " + MAX_SORTS + " 个");
        }
        boolean detail = spec instanceof ChartSpec.Table table && table.mode() == TableMode.DETAIL;
        for (int i = 0; i < sorts.size(); i++) {
            ChartSpec.Sort sort = sorts.get(i);
            boolean matched;
            if (detail) {
                matched = sort.aggregation() == null
                        && spec.allColumns().stream().anyMatch(c -> c.fieldId() == sort.fieldId());
            } else if (sort.aggregation() != null) {
                matched = spec.allMeasures().stream()
                        .anyMatch(m -> m.fieldId() == sort.fieldId() && m.aggregation() == sort.aggregation());
            } else {
                matched = spec.allDimensions().stream().anyMatch(d -> d.fieldId() == sort.fieldId())
                        || spec.allSeries().stream().anyMatch(s -> s.fieldId() == sort.fieldId());
            }
            if (!matched) {
                throw fail("sorts[" + i + "]", ChartSpecErrorReason.SORT_KEY_INVALID, "排序键必须是已选的维度、度量或明细列");
            }
        }
    }

    /** Sort keys of a pivot table only set a direction per dimension (openapi.yaml {@code PivotSorts}). */
    private static void checkR12PivotSorts(ChartSpec.Pivot pivot) {
        List<ChartSpec.Sort> sorts = pivot.sorts();
        if (sorts.size() > MAX_PIVOT_SORTS) {
            throw fail("sorts", ChartSpecErrorReason.SORT_KEY_INVALID, "透视表的排序最多 " + MAX_PIVOT_SORTS + " 个");
        }
        Set<Long> selected = new HashSet<>();
        pivot.dimensions().forEach(d -> selected.add(d.fieldId()));
        pivot.series().forEach(s -> selected.add(s.fieldId()));
        Set<Long> seen = new HashSet<>();
        for (int i = 0; i < sorts.size(); i++) {
            ChartSpec.Sort sort = sorts.get(i);
            String path = "sorts[" + i + "]";
            if (sort.aggregation() != null || !selected.contains(sort.fieldId())) {
                throw fail(path, ChartSpecErrorReason.SORT_KEY_INVALID, "透视表只能按已选的行维度、列维度排序");
            }
            if (!seen.add(sort.fieldId())) {
                throw fail(path, ChartSpecErrorReason.SORT_KEY_INVALID, "同一个维度只能设置一次排序");
            }
        }
    }

    // ---- R13 ------------------------------------------------------------------------------------

    private static void checkR13Duplicates(ChartSpec spec) {
        Set<Long> seenColumns = new HashSet<>();
        Set<Long> seenDimensions = new HashSet<>();
        Set<MeasureKey> seenMeasures = new HashSet<>();
        switch (spec) {
            case ChartSpec.Table table -> {
                checkDuplicateColumns(table.columns(), seenColumns);
                checkDuplicateDimensions("dimensions", table.dimensions(), seenDimensions);
                checkDuplicateMeasures(table.measures(), seenMeasures);
            }
            case ChartSpec.Bar bar -> {
                checkDuplicateDimensions("dimensions", bar.dimensions(), seenDimensions);
                checkDuplicateMeasures(bar.measures(), seenMeasures);
                checkDuplicateDimensions("series", bar.series(), seenDimensions);
            }
            case ChartSpec.Line line -> {
                checkDuplicateDimensions("dimensions", line.dimensions(), seenDimensions);
                checkDuplicateMeasures(line.measures(), seenMeasures);
                checkDuplicateDimensions("series", line.series(), seenDimensions);
            }
            case ChartSpec.Kpi kpi -> checkDuplicateMeasures(kpi.measures(), seenMeasures);
            case ChartSpec.Pie pie -> {
                checkDuplicateDimensions("dimensions", pie.dimensions(), seenDimensions);
                checkDuplicateMeasures(pie.measures(), seenMeasures);
            }
            case ChartSpec.Pivot pivot -> {
                checkDuplicateDimensions("dimensions", pivot.dimensions(), seenDimensions);
                checkDuplicateMeasures(pivot.measures(), seenMeasures);
                checkDuplicateDimensions("series", pivot.series(), seenDimensions);
            }
        }
    }

    private static void checkDuplicateColumns(List<ChartSpec.Column> columns, Set<Long> seen) {
        for (int i = 0; i < columns.size(); i++) {
            if (!seen.add(columns.get(i).fieldId())) {
                throw fail("columns[" + i + "]", ChartSpecErrorReason.DUPLICATE_FIELD, "同一个字段重复了");
            }
        }
    }

    private static void checkDuplicateDimensions(String key, List<ChartSpec.Dimension> dims, Set<Long> seen) {
        for (int i = 0; i < dims.size(); i++) {
            if (!seen.add(dims.get(i).fieldId())) {
                throw fail(key + "[" + i + "]", ChartSpecErrorReason.DUPLICATE_FIELD, "同一个字段重复了");
            }
        }
    }

    private static void checkDuplicateMeasures(List<ChartSpec.Measure> measures, Set<MeasureKey> seen) {
        for (int i = 0; i < measures.size(); i++) {
            ChartSpec.Measure m = measures.get(i);
            if (!seen.add(new MeasureKey(m.fieldId(), m.aggregation()))) {
                throw fail("measures[" + i + "]", ChartSpecErrorReason.DUPLICATE_FIELD, "同一个字段重复了");
            }
        }
    }

    private record MeasureKey(long fieldId, Aggregation aggregation) {
    }

    // ---- R14 ------------------------------------------------------------------------------------

    private static void checkR14UnknownDimensions(ChartSpec spec, Map<Long, DatasetLookup.Field> fieldsById) {
        checkUnknownDimensions("dimensions", spec.allDimensions(), fieldsById);
        checkUnknownDimensions("series", spec.allSeries(), fieldsById);
    }

    private static void checkUnknownDimensions(String key, List<ChartSpec.Dimension> dims,
            Map<Long, DatasetLookup.Field> fieldsById) {
        for (int i = 0; i < dims.size(); i++) {
            if (fieldsById.get(dims.get(i).fieldId()).dataType() == DataType.UNKNOWN) {
                throw fail(key + "[" + i + "].fieldId", ChartSpecErrorReason.FIELD_TYPE_UNSUPPORTED,
                        "未知类型的字段只能作为明细列");
            }
        }
    }

    // ---- R15 ------------------------------------------------------------------------------------

    private static void checkR15TableChannelCounts(ChartSpec spec) {
        if (!(spec instanceof ChartSpec.Table table)) {
            return;
        }
        if (table.mode() == TableMode.DETAIL) {
            checkCount("columns", table.columns().size(), 1, TABLE_DETAIL_MAX_COLUMNS);
            checkCount("dimensions", table.dimensions().size(), 0, 0);
            checkCount("measures", table.measures().size(), 0, 0);
        } else {
            checkCount("columns", table.columns().size(), 0, 0);
            checkCount("dimensions", table.dimensions().size(), 0, TABLE_AGGREGATE_MAX_DIMENSIONS);
            checkCount("measures", table.measures().size(), 0, TABLE_AGGREGATE_MAX_MEASURES);
            if (table.dimensions().isEmpty() && table.measures().isEmpty()) {
                throw fail("dimensions", ChartSpecErrorReason.CHANNEL_COUNT, "汇总模式至少要有一个维度或度量");
            }
        }
    }

    // ---- R16 ------------------------------------------------------------------------------------

    private static void checkR16SeriesSingleMeasure(ChartSpec spec) {
        if ((spec instanceof ChartSpec.Bar || spec instanceof ChartSpec.Line)
                && !spec.allSeries().isEmpty()
                && spec.allMeasures().size() != 1) {
            throw fail("measures", ChartSpecErrorReason.CHANNEL_COUNT, "有系列维度时只能有一个度量");
        }
    }

    // ---- R17 ------------------------------------------------------------------------------------

    private static void checkR17FilterLimits(ChartSpec spec) {
        List<ChartSpec.Filter> filters = spec.filters();
        if (filters.size() > MAX_FILTERS) {
            throw fail("filters", ChartSpecErrorReason.VALUE_COUNT, "过滤条件最多 " + MAX_FILTERS + " 个");
        }
        for (int i = 0; i < filters.size(); i++) {
            ChartSpec.Filter f = filters.get(i);
            if (f.operator().isListOperator() && f.values().size() > MAX_LIST_VALUES) {
                throw fail("filters[" + i + "].values", ChartSpecErrorReason.VALUE_COUNT,
                        f.operator() + " 最多 " + MAX_LIST_VALUES + " 个值");
            }
        }
    }

    // ---- R18 ------------------------------------------------------------------------------------

    private static void checkR18StringLengths(ChartSpec spec, Map<Long, DatasetLookup.Field> fieldsById) {
        List<ChartSpec.Filter> filters = spec.filters();
        for (int i = 0; i < filters.size(); i++) {
            ChartSpec.Filter f = filters.get(i);
            if (fieldsById.get(f.fieldId()).dataType() != DataType.STRING) {
                continue;
            }
            List<Object> values = f.values();
            for (int j = 0; j < values.size(); j++) {
                if (values.get(j) instanceof String s && s.length() > MAX_STRING_VALUE_LENGTH) {
                    throw fail("filters[" + i + "].values[" + j + "]", ChartSpecErrorReason.VALUE_TYPE_MISMATCH,
                            "字符串最长 " + MAX_STRING_VALUE_LENGTH + " 个字符");
                }
            }
        }
    }

    // ---- R19 ------------------------------------------------------------------------------------

    private static void checkR19DetailSortOnUnknown(ChartSpec spec, Map<Long, DatasetLookup.Field> fieldsById) {
        if (!(spec instanceof ChartSpec.Table table) || table.mode() != TableMode.DETAIL) {
            return;
        }
        List<ChartSpec.Sort> sorts = table.sorts();
        for (int i = 0; i < sorts.size(); i++) {
            if (fieldsById.get(sorts.get(i).fieldId()).dataType() == DataType.UNKNOWN) {
                throw fail("sorts[" + i + "].fieldId", ChartSpecErrorReason.SORT_FIELD_TYPE_UNSUPPORTED,
                        "未知类型的字段不能用来排序");
            }
        }
    }

    // ---- reusable filter value checks (also used for ExtraFilter in Sprint 4) -------------------

    /**
     * One validation problem found in a standalone filter condition (e.g. an {@code ExtraFilter}).
     *
     * @param valueIndex index inside {@code values}, or {@code null} when the problem is on the filter itself
     */
    public record FilterViolation(Integer valueIndex, ChartSpecErrorReason reason, String message) {
    }

    /**
     * Checks a single filter condition against R8, R9, R10, R17 (list size), and R18 (string length).
     * Used by {@code SpecToIr} to validate dashboard {@code ExtraFilter}s with the exact same rules as chart filters.
     */
    public static Optional<FilterViolation> checkSingleFilter(DataType fieldType, FilterOperator operator,
            List<Object> values) {
        Objects.requireNonNull(fieldType, "fieldType");
        Objects.requireNonNull(operator, "operator");
        Objects.requireNonNull(values, "values");

        if (!operator.accepts(fieldType)) {
            return Optional.of(new FilterViolation(null, ChartSpecErrorReason.OPERATOR_NOT_ALLOWED,
                    fieldType + " 类型的字段不能用 " + operator));
        }
        int n = values.size();
        if (n < operator.minValues() || n > operator.maxValuesForR9()) {
            return Optional.of(new FilterViolation(null, ChartSpecErrorReason.VALUE_COUNT,
                    valueCountMessage(operator)));
        }
        if (operator.isListOperator() && n > MAX_LIST_VALUES) {
            return Optional.of(new FilterViolation(null, ChartSpecErrorReason.VALUE_COUNT,
                    operator + " 最多 " + MAX_LIST_VALUES + " 个值"));
        }
        for (int j = 0; j < n; j++) {
            Object v = values.get(j);
            if (!valueMatchesType(fieldType, v)) {
                return Optional.of(new FilterViolation(j, ChartSpecErrorReason.VALUE_TYPE_MISMATCH,
                        valueTypeMessage(fieldType)));
            }
            if (containsNul(v)) {
                return Optional.of(new FilterViolation(j, ChartSpecErrorReason.VALUE_TYPE_MISMATCH, NUL_MESSAGE));
            }
            if (fieldType == DataType.STRING && v instanceof String s && s.length() > MAX_STRING_VALUE_LENGTH) {
                return Optional.of(new FilterViolation(j, ChartSpecErrorReason.VALUE_TYPE_MISMATCH,
                        "字符串最长 " + MAX_STRING_VALUE_LENGTH + " 个字符"));
            }
        }
        if (fieldType == DataType.DATETIME && operator == FilterOperator.BETWEEN && n == 2
                && !sameTemporalKind((String) values.get(0), (String) values.get(1))) {
            return Optional.of(new FilterViolation(null, ChartSpecErrorReason.VALUE_TYPE_MISMATCH,
                    "BETWEEN 的两个值必须同为日期或同为日期时间"));
        }
        return Optional.empty();
    }

    /**
     * PostgreSQL has no NUL character in text and fails the whole query (SQLSTATE 22021), while MySQL and MariaDB just
     * compare. Refused for all of them (#470), and part of R10. Every other character is fine.
     */
    private static boolean containsNul(Object value) {
        return value instanceof String s && s.indexOf('\u0000') >= 0;
    }

    /** Whether a parsed scalar value matches {@code type} per R10 (without NUL characters and R18 string length). */
    public static boolean valueMatchesType(DataType type, Object value) {
        if (value == null) {
            return false;
        }
        return switch (type) {
            case STRING -> value instanceof String;
            case INTEGER -> value instanceof Long || (value instanceof BigDecimal d && isExactLong(d));
            case DECIMAL -> value instanceof Long || value instanceof BigDecimal;
            case BOOLEAN -> value instanceof Boolean;
            case DATE -> value instanceof String s && TemporalFilters.parse(DataType.DATE, s).isPresent();
            case DATETIME -> value instanceof String s && TemporalFilters.parse(DataType.DATETIME, s).isPresent();
            case UNKNOWN -> false;
        };
    }

    private static boolean isExactLong(BigDecimal value) {
        try {
            value.longValueExact();
            return true;
        } catch (ArithmeticException e) {
            return false;
        }
    }

    private static boolean sameTemporalKind(String first, String second) {
        Optional<Temporal> a = TemporalFilters.parse(DataType.DATETIME, first);
        Optional<Temporal> b = TemporalFilters.parse(DataType.DATETIME, second);
        return a.isPresent() && b.isPresent() && a.get().getClass() == b.get().getClass();
    }

    // ---- client-facing messages (never include user values) -------------------------------------

    private static ApiException fail(String path, ChartSpecErrorReason reason, String message) {
        return new SpecError(path, reason).toException(message);
    }

    private static String channelName(String channel) {
        return switch (channel) {
            case "columns" -> "明细列";
            case "dimensions" -> "维度";
            case "series" -> "系列维度";
            case "measures" -> "度量";
            default -> channel;
        };
    }

    private static String countMessage(String name, int min, int max) {
        if (max == 0) {
            return "不能有" + name;
        }
        if (min == max) {
            return name + "必须恰好 " + min + " 个";
        }
        return name + "应为 " + min + "～" + max + " 个";
    }

    private static String valueCountMessage(FilterOperator op) {
        if (op.maxValuesForR9() == 0) {
            return op + " 不需要值";
        }
        if (op.minValues() == op.maxValuesForR9()) {
            return op + " 需要 " + op.minValues() + " 个值";
        }
        return op + " 至少需要 " + op.minValues() + " 个值";
    }

    private static String valueTypeMessage(DataType type) {
        return "值应为" + switch (type) {
            case STRING -> "字符串";
            case INTEGER -> "整数";
            case DECIMAL -> "数字";
            case BOOLEAN -> "布尔值";
            case DATE -> "YYYY-MM-DD 格式的日期";
            case DATETIME -> "YYYY-MM-DD 或 YYYY-MM-DDTHH:mm:ss";
            case UNKNOWN -> "—";
        };
    }
}
