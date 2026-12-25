package org.aibi.query.spec;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.aibi.common.error.ApiException;
import org.aibi.common.type.JsonNumbers;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.TimeGrain;

import tools.jackson.databind.JsonNode;

/**
 * Parses a raw JSON tree into a normalized {@link ChartSpec} and enforces rules R1 and R2 (openapi.yaml
 * {@code ChartSpec}, 架构 §2.6.2):
 *
 * <ul>
 *   <li>R1: {@code specVersion} present and not equal to integer {@code 1} (including {@code "1"}, {@code null},
 *       {@code 1.5}) → 422 {@code SPEC_VERSION_UNSUPPORTED} at {@code specVersion}.</li>
 *   <li>R2: structure matches the chart type's schema (required fields including missing {@code specVersion}, types,
 *       enums, positive integer ranges; explicit {@code null} for optional arrays is rejected rather than treated as
 *       {@code []}). Array length limits are NOT checked here (they belong to R5, R9, R12, R15～R17). Unknown
 *       properties are ignored and omitted from the returned model.</li>
 * </ul>
 */
public final class ChartSpecParser {

    private static final Set<ChartType> ALL_CHART_TYPES = EnumSet.allOf(ChartType.class);
    private static final Set<Integer> PAGE_SIZES = Set.of(20, 50, 100);
    private static final String UNSUPPORTED_CHART_TYPE_MESSAGE = "不支持的图表类型";

    private ChartSpecParser() {
    }

    /** Parses a spec of any {@link ChartType}, whether or not {@code QueryService} accepts it yet. */
    public static ChartSpec parse(JsonNode root) {
        return parse(root, ALL_CHART_TYPES);
    }

    /**
     * Parses a spec, accepting only chart types in {@code availableTypes} (types outside it fail at {@code chartType}
     * with {@code INVALID_STRUCTURE}, e.g. {@code PIE} before Sprint 4 per openapi.yaml {@code ChartType}).
     *
     * @throws ApiException 422 {@code CHART_SPEC_INVALID} with {@link SpecError} details
     */
    public static ChartSpec parse(JsonNode root, Set<ChartType> availableTypes) {
        Objects.requireNonNull(availableTypes, "availableTypes");
        if (root == null || !root.isObject()) {
            throw invalidStructure("", "规格必须是一个对象");
        }

        // R1: specVersion present but not integer 1
        if (root.has("specVersion")) {
            if (!isIntegerOne(root.get("specVersion"))) {
                throw new SpecError("specVersion", ChartSpecErrorReason.SPEC_VERSION_UNSUPPORTED)
                        .toException("不支持的规格版本，应为 " + ChartSpec.SPEC_VERSION);
            }
        } else {
            // R2: missing specVersion
            throw invalidStructure("specVersion", "缺少 specVersion");
        }

        // R2: chartType
        ChartType chartType = parseEnum(root.get("chartType"), ChartType.class);
        if (chartType == null || !availableTypes.contains(chartType)) {
            throw invalidStructure("chartType", UNSUPPORTED_CHART_TYPE_MESSAGE);
        }

        // R2: datasetId
        Long datasetId = parsePositiveLong(root.get("datasetId"));
        if (datasetId == null) {
            throw invalidStructure("datasetId", "datasetId 必须是正整数");
        }

        return switch (chartType) {
            case TABLE -> parseTable(root, datasetId);
            case BAR -> parseBar(root, datasetId);
            case LINE -> parseLine(root, datasetId);
            case KPI -> parseKpi(root, datasetId);
            case PIE -> parsePie(root, datasetId);
            case PIVOT -> parsePivot(root, datasetId);
        };
    }

    private static ChartSpec.Table parseTable(JsonNode root, long datasetId) {
        TableMode mode = parseEnum(root.get("mode"), TableMode.class);
        if (mode == null) {
            throw invalidStructure("mode", "mode 必须是 DETAIL 或 AGGREGATE");
        }
        List<ChartSpec.Column> columns = parseColumns(root, "columns", false);
        List<ChartSpec.Dimension> dimensions = parseDimensions(root, "dimensions", false);
        List<ChartSpec.Measure> measures = parseMeasures(root, "measures", false);
        List<ChartSpec.Filter> filters = parseFilters(root);
        List<ChartSpec.Sort> sorts = parseSorts(root);
        Long limit = parseLimit(root);
        ChartSpec.TableOptions options = parseTableOptions(root);
        return new ChartSpec.Table(ChartSpec.SPEC_VERSION, ChartType.TABLE, datasetId, mode, columns, dimensions,
                measures, filters, sorts, limit, options);
    }

    private static ChartSpec.Bar parseBar(JsonNode root, long datasetId) {
        List<ChartSpec.Dimension> dimensions = parseDimensions(root, "dimensions", true);
        List<ChartSpec.Measure> measures = parseMeasures(root, "measures", true);
        List<ChartSpec.Dimension> series = parseDimensions(root, "series", false);
        List<ChartSpec.Filter> filters = parseFilters(root);
        List<ChartSpec.Sort> sorts = parseSorts(root);
        Long limit = parseLimit(root);
        ChartSpec.BarOptions options = parseBarOptions(root);
        return new ChartSpec.Bar(ChartSpec.SPEC_VERSION, ChartType.BAR, datasetId, dimensions, measures, series,
                filters, sorts, limit, options);
    }

    private static ChartSpec.Line parseLine(JsonNode root, long datasetId) {
        List<ChartSpec.Dimension> dimensions = parseDimensions(root, "dimensions", true);
        List<ChartSpec.Measure> measures = parseMeasures(root, "measures", true);
        List<ChartSpec.Dimension> series = parseDimensions(root, "series", false);
        List<ChartSpec.Filter> filters = parseFilters(root);
        List<ChartSpec.Sort> sorts = parseSorts(root);
        Long limit = parseLimit(root);
        ChartSpec.LineOptions options = parseLineOptions(root);
        return new ChartSpec.Line(ChartSpec.SPEC_VERSION, ChartType.LINE, datasetId, dimensions, measures, series,
                filters, sorts, limit, options);
    }

    private static ChartSpec.Kpi parseKpi(JsonNode root, long datasetId) {
        List<ChartSpec.Measure> measures = parseMeasures(root, "measures", true);
        List<ChartSpec.Filter> filters = parseFilters(root);
        Long limit = parseLimit(root);
        ChartSpec.KpiOptions options = parseKpiOptions(root);
        return new ChartSpec.Kpi(ChartSpec.SPEC_VERSION, ChartType.KPI, datasetId, measures, filters, limit, options);
    }

    private static ChartSpec.Pie parsePie(JsonNode root, long datasetId) {
        List<ChartSpec.Dimension> dimensions = parseDimensions(root, "dimensions", true);
        List<ChartSpec.Measure> measures = parseMeasures(root, "measures", true);
        List<ChartSpec.Filter> filters = parseFilters(root);
        Long limit = parseLimit(root);
        ChartSpec.PieOptions options = parsePieOptions(root);
        return new ChartSpec.Pie(ChartSpec.SPEC_VERSION, ChartType.PIE, datasetId, dimensions, measures, filters,
                limit, options);
    }

    private static ChartSpec.Pivot parsePivot(JsonNode root, long datasetId) {
        List<ChartSpec.Dimension> dimensions = parseDimensions(root, "dimensions", true);
        List<ChartSpec.Measure> measures = parseMeasures(root, "measures", true);
        List<ChartSpec.Dimension> series = parseDimensions(root, "series", false);
        List<ChartSpec.Filter> filters = parseFilters(root);
        List<ChartSpec.Sort> sorts = parseSorts(root);
        Long limit = parseLimit(root);
        ChartSpec.PivotOptions options = parsePivotOptions(root);
        return new ChartSpec.Pivot(ChartSpec.SPEC_VERSION, ChartType.PIVOT, datasetId, dimensions, measures, series,
                filters, sorts, limit, options);
    }

    // ---- channel parsers ------------------------------------------------------------------------

    private static List<ChartSpec.Column> parseColumns(JsonNode root, String key, boolean required) {
        JsonNode array = checkArrayField(root, key, required);
        if (array == null) {
            return List.of();
        }
        List<ChartSpec.Column> result = new ArrayList<>(array.size());
        for (int i = 0; i < array.size(); i++) {
            String path = key + "[" + i + "]";
            JsonNode item = requireObject(array.get(i), path);
            long fieldId = requireFieldId(item, path);
            result.add(new ChartSpec.Column(fieldId));
        }
        return result;
    }

    private static List<ChartSpec.Dimension> parseDimensions(JsonNode root, String key, boolean required) {
        JsonNode array = checkArrayField(root, key, required);
        if (array == null) {
            return List.of();
        }
        List<ChartSpec.Dimension> result = new ArrayList<>(array.size());
        for (int i = 0; i < array.size(); i++) {
            String path = key + "[" + i + "]";
            JsonNode item = requireObject(array.get(i), path);
            long fieldId = requireFieldId(item, path);
            TimeGrain grain = null;
            if (item.has("timeGrain")) {
                grain = parseEnum(item.get("timeGrain"), TimeGrain.class);
                if (grain == null) {
                    throw invalidStructure(path + ".timeGrain", "不支持的时间粒度");
                }
            }
            result.add(new ChartSpec.Dimension(fieldId, grain));
        }
        return result;
    }

    private static List<ChartSpec.Measure> parseMeasures(JsonNode root, String key, boolean required) {
        JsonNode array = checkArrayField(root, key, required);
        if (array == null) {
            return List.of();
        }
        List<ChartSpec.Measure> result = new ArrayList<>(array.size());
        for (int i = 0; i < array.size(); i++) {
            String path = key + "[" + i + "]";
            JsonNode item = requireObject(array.get(i), path);
            long fieldId = requireFieldId(item, path);
            Aggregation agg = parseEnum(item.get("aggregation"), Aggregation.class);
            if (agg == null) {
                throw invalidStructure(path + ".aggregation", "不支持的聚合方式");
            }
            result.add(new ChartSpec.Measure(fieldId, agg));
        }
        return result;
    }

    // ---- filters, sorts, limit ------------------------------------------------------------------

    private static List<ChartSpec.Filter> parseFilters(JsonNode root) {
        JsonNode array = checkArrayField(root, "filters", false);
        if (array == null) {
            return List.of();
        }
        List<ChartSpec.Filter> result = new ArrayList<>(array.size());
        for (int i = 0; i < array.size(); i++) {
            String path = "filters[" + i + "]";
            JsonNode item = requireObject(array.get(i), path);
            long fieldId = requireFieldId(item, path);
            FilterOperator operator = parseEnum(item.get("operator"), FilterOperator.class);
            if (operator == null) {
                throw invalidStructure(path + ".operator", "不支持的过滤运算符");
            }
            List<Object> values = parseFilterValues(item, path);
            result.add(new ChartSpec.Filter(fieldId, operator, values));
        }
        return result;
    }

    private static List<Object> parseFilterValues(JsonNode filterNode, String filterPath) {
        if (!filterNode.has("values")) {
            return List.of();
        }
        JsonNode valuesNode = filterNode.get("values");
        if (!valuesNode.isArray()) {
            throw invalidStructure(filterPath + ".values", "values 必须是数组");
        }
        List<Object> values = new ArrayList<>(valuesNode.size());
        for (int j = 0; j < valuesNode.size(); j++) {
            JsonNode v = valuesNode.get(j);
            Object scalar = parseScalar(v);
            if (scalar == null) {
                throw invalidStructure(filterPath + ".values[" + j + "]", "过滤值必须是字符串、数字或布尔值");
            }
            values.add(scalar);
        }
        return values;
    }

    private static List<ChartSpec.Sort> parseSorts(JsonNode root) {
        JsonNode array = checkArrayField(root, "sorts", false);
        if (array == null) {
            return List.of();
        }
        List<ChartSpec.Sort> result = new ArrayList<>(array.size());
        for (int i = 0; i < array.size(); i++) {
            String path = "sorts[" + i + "]";
            JsonNode item = requireObject(array.get(i), path);
            long fieldId = requireFieldId(item, path);
            Aggregation agg = null;
            if (item.has("aggregation")) {
                agg = parseEnum(item.get("aggregation"), Aggregation.class);
                if (agg == null) {
                    throw invalidStructure(path + ".aggregation", "不支持的聚合方式");
                }
            }
            SortDirection direction = parseEnum(item.get("direction"), SortDirection.class);
            if (direction == null) {
                throw invalidStructure(path + ".direction", "direction 必须是 ASC 或 DESC");
            }
            result.add(new ChartSpec.Sort(fieldId, agg, direction));
        }
        return result;
    }

    private static Long parseLimit(JsonNode root) {
        if (!root.has("limit")) {
            return null;
        }
        Long limit = parsePositiveLong(root.get("limit"));
        if (limit == null) {
            throw invalidStructure("limit", "limit 必须是正整数");
        }
        return limit;
    }

    // ---- options parsers ------------------------------------------------------------------------

    private static JsonNode checkOptionsObject(JsonNode root) {
        if (!root.has("options")) {
            return null;
        }
        JsonNode options = root.get("options");
        if (options == null || !options.isObject()) {
            throw invalidStructure("options", "options 必须是对象");
        }
        return options;
    }

    private static ChartSpec.TableOptions parseTableOptions(JsonNode root) {
        JsonNode options = checkOptionsObject(root);
        if (options == null) {
            return null;
        }
        return new ChartSpec.TableOptions(optionalPageSize(options));
    }

    private static ChartSpec.BarOptions parseBarOptions(JsonNode root) {
        JsonNode options = checkOptionsObject(root);
        if (options == null) {
            return null;
        }
        ChartSpec.BarOrientation orientation = optionalEnum(options, "orientation", ChartSpec.BarOrientation.class);
        ChartSpec.BarStacking stacking = optionalEnum(options, "stacking", ChartSpec.BarStacking.class);
        Boolean showLegend = optionalBoolean(options, "showLegend");
        Boolean showLabels = optionalBoolean(options, "showLabels");
        return new ChartSpec.BarOptions(orientation, stacking, showLegend, showLabels);
    }

    private static ChartSpec.LineOptions parseLineOptions(JsonNode root) {
        JsonNode options = checkOptionsObject(root);
        if (options == null) {
            return null;
        }
        Boolean area = optionalBoolean(options, "area");
        Boolean stacked = optionalBoolean(options, "stacked");
        Boolean smooth = optionalBoolean(options, "smooth");
        Boolean showPoints = optionalBoolean(options, "showPoints");
        Boolean showLegend = optionalBoolean(options, "showLegend");
        return new ChartSpec.LineOptions(area, stacked, smooth, showPoints, showLegend);
    }

    private static ChartSpec.KpiOptions parseKpiOptions(JsonNode root) {
        JsonNode options = checkOptionsObject(root);
        if (options == null) {
            return null;
        }
        BigDecimal target = null;
        if (options.has("target")) {
            JsonNode v = options.get("target");
            if (!v.isNull()) {
                if (!JsonNumbers.fitsJsonb(v)) {
                    throw invalidStructure("options.target", "options.target 的取值不对");
                }
                target = v.decimalValue();
            }
        }
        return new ChartSpec.KpiOptions(target);
    }

    private static ChartSpec.PieOptions parsePieOptions(JsonNode root) {
        JsonNode options = checkOptionsObject(root);
        if (options == null) {
            return null;
        }
        Boolean donut = optionalBoolean(options, "donut");
        Boolean showPercent = optionalBoolean(options, "showPercent");
        return new ChartSpec.PieOptions(donut, showPercent);
    }

    private static ChartSpec.PivotOptions parsePivotOptions(JsonNode root) {
        JsonNode options = checkOptionsObject(root);
        if (options == null) {
            return null;
        }
        Boolean showRowTotals = optionalBoolean(options, "showRowTotals");
        Boolean showColumnTotals = optionalBoolean(options, "showColumnTotals");
        Boolean showGrandTotal = optionalBoolean(options, "showGrandTotal");
        Boolean showSubtotals = optionalBoolean(options, "showSubtotals");
        Integer pageSize = optionalPageSize(options);
        return new ChartSpec.PivotOptions(showRowTotals, showColumnTotals, showGrandTotal, showSubtotals, pageSize);
    }

    /** {@code options.pageSize} of the table and the pivot table: one of {@link #PAGE_SIZES}. */
    private static Integer optionalPageSize(JsonNode options) {
        if (!options.has("pageSize")) {
            return null;
        }
        Long parsed = parsePositiveLong(options.get("pageSize"));
        if (parsed == null || parsed > Integer.MAX_VALUE || !PAGE_SIZES.contains(parsed.intValue())) {
            throw invalidStructure("options.pageSize", "options.pageSize 的取值不对");
        }
        return parsed.intValue();
    }

    private static <E extends Enum<E>> E optionalEnum(JsonNode options, String name, Class<E> enumType) {
        if (!options.has(name)) {
            return null;
        }
        E value = parseEnum(options.get(name), enumType);
        if (value == null) {
            throw invalidStructure("options." + name, "options." + name + " 的取值不对");
        }
        return value;
    }

    private static Boolean optionalBoolean(JsonNode options, String name) {
        if (!options.has(name)) {
            return null;
        }
        JsonNode v = options.get(name);
        if (!v.isBoolean()) {
            throw invalidStructure("options." + name, "options." + name + " 的取值不对");
        }
        return v.booleanValue();
    }

    // ---- primitive JSON helpers -----------------------------------------------------------------

    private static JsonNode checkArrayField(JsonNode root, String key, boolean required) {
        if (!root.has(key)) {
            if (required) {
                throw invalidStructure(key, "缺少 " + key);
            }
            return null;
        }
        JsonNode node = root.get(key);
        if (!node.isArray()) {
            throw invalidStructure(key, key + " 必须是数组");
        }
        return node;
    }

    private static JsonNode requireObject(JsonNode node, String path) {
        if (node == null || !node.isObject()) {
            throw invalidStructure(path, "必须是对象");
        }
        return node;
    }

    private static long requireFieldId(JsonNode item, String path) {
        Long id = parsePositiveLong(item.get("fieldId"));
        if (id == null) {
            throw invalidStructure(path + ".fieldId", "fieldId 必须是正整数");
        }
        return id;
    }

    private static boolean isIntegerOne(JsonNode node) {
        if (node == null || !node.isNumber()) {
            return false;
        }
        if (node.isIntegralNumber()) {
            return node.canConvertToInt() && node.intValue() == ChartSpec.SPEC_VERSION;
        }
        if (!JsonNumbers.fitsJsonb(node)) {
            return false;
        }
        try {
            return node.decimalValue().intValueExact() == ChartSpec.SPEC_VERSION;
        } catch (ArithmeticException e) {
            return false;
        }
    }

    private static Long parsePositiveLong(JsonNode node) {
        if (node == null || !node.isNumber()) {
            return null;
        }
        if (node.isIntegralNumber()) {
            if (!node.canConvertToLong()) {
                return null;
            }
            long v = node.longValue();
            return v >= 1 ? v : null;
        }
        if (!JsonNumbers.fitsJsonb(node)) {
            return null;
        }
        try {
            long v = node.decimalValue().longValueExact();
            return v >= 1 ? v : null;
        } catch (ArithmeticException e) {
            return null;
        }
    }

    /**
     * A filter value as a {@code String}, {@code Long}, {@code BigDecimal} or {@code Boolean}; {@code null} for JSON
     * {@code null}, objects, arrays and numbers PostgreSQL's jsonb cannot store.
     */
    public static Object parseScalar(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isString()) {
            return node.asString();
        }
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        if (node.isNumber()) {
            if (!JsonNumbers.fitsJsonb(node)) {
                return null;
            }
            if (node.isIntegralNumber() && node.canConvertToLong()) {
                return node.longValue();
            }
            return node.decimalValue();
        }
        return null;
    }

    private static <E extends Enum<E>> E parseEnum(JsonNode node, Class<E> enumType) {
        if (node == null || !node.isString()) {
            return null;
        }
        try {
            return Enum.valueOf(enumType, node.asString());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static ApiException invalidStructure(String path, String message) {
        return new SpecError(path, ChartSpecErrorReason.INVALID_STRUCTURE).toException(message);
    }
}
