package org.aibi.dashboard;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.aibi.chart.api.ChartDirectory;
import org.aibi.chart.api.ChartSummary;
import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.common.reference.ResourceType;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.aibi.common.type.DataType;
import org.aibi.common.type.JsonNumbers;
import org.aibi.dataset.api.DatasetDirectory;
import org.aibi.query.spec.ChartSpec;
import org.aibi.query.spec.SpecValidator;
import org.aibi.query.spi.DatasetLookup;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;

/**
 * Business validator and normaliser for dashboard {@code layout} and {@code filters} on create and update (openapi.yaml
 * {@code DashboardWriteFields}, {@code DashboardLayoutItem}, {@code DashboardFilter}, 数据模型 §5.2, §5.3).
 *
 * <p>Runs inside the service after role, 404, ownership, and optimistic-lock version checks (架构 §2.5.1, PRD §2.5).
 *
 * <p>Also refuses filters and cross filters that open new data of a datasource the EDITOR may not use (PRD US-95, 架构
 * §2.14.4), as {@code NOT_GRANTED}. That item then gets no other error: its other errors would tell which fields the
 * dataset has and of what type.
 *
 * <p>Charts the user cannot see (PRD US-98, 架构 §2.18.3) are refused as {@code NOT_VISIBLE} when they are new on the
 * dashboard or configured as a cross filter source. Those that were on it already may be moved or taken off.
 */
@Component
class DashboardValidator {

    private static final Logger log = LoggerFactory.getLogger(DashboardValidator.class);

    static final int GRID_COLUMNS = 12;
    static final String DUPLICATE = "DUPLICATE";
    static final String NOT_FOUND = "NOT_FOUND";

    private final ChartDirectory charts;
    private final DatasetLookup datasets;
    private final DatasetDirectory datasetDirectory;
    private final CrossFilterFields crossFilterFields;

    DashboardValidator(ChartDirectory charts, DatasetLookup datasets, DatasetDirectory datasetDirectory,
            CrossFilterFields crossFilterFields) {
        this.charts = charts;
        this.datasets = datasets;
        this.datasetDirectory = datasetDirectory;
        this.crossFilterFields = crossFilterFields;
    }

    /**
     * Validated and normalised layout, filters, and what was loaded to check them, for response assembly.
     *
     * @param visibleChartIds    the charts of {@code layout} the user may see; the others were on it before
     * @param crossFilterSources the charts with a {@code crossFilter} in {@code layout}
     */
    record Validated(
            List<DashboardLayoutItem> layout,
            List<DashboardFilter> filters,
            Map<Long, ChartSummary> chartSummaries,
            Set<Long> visibleChartIds,
            Map<Long, CrossFilterFields.Source> crossFilterSources) {
    }

    /**
     * @param storedLayout  the layout being replaced, whose {@code crossFilter.fields} may be kept although the chart
     *                      has changed since, and whose charts may stay although the user cannot see them; empty for a
     *                      new dashboard
     * @param storedFilters the filters being replaced; empty for a new dashboard
     * @param user          who saves
     */
    Validated validate(List<DashboardRequests.LayoutItemInput> layoutInput,
            List<DashboardRequests.FilterInput> filtersInput, List<DashboardLayoutItem> storedLayout,
            List<DashboardFilter> storedFilters, CurrentUser user) {
        List<DashboardRequests.LayoutItemInput> rawLayout = layoutInput == null ? List.of() : layoutInput;
        List<DashboardRequests.FilterInput> rawFilters = filtersInput == null ? List.of() : filtersInput;

        List<FieldErrorItem> errors = new ArrayList<>();

        // ---- 1. Layout validation ----
        List<DashboardLayoutItem> normalizedLayout = new ArrayList<>(rawLayout.size());
        Set<Long> layoutChartIds = new LinkedHashSet<>();
        for (int i = 0; i < rawLayout.size(); i++) {
            DashboardRequests.LayoutItemInput item = rawLayout.get(i);
            int x = item.x();
            int y = item.y();
            int w = item.w();
            int h = item.h();
            long chartId = item.chartId();
            if (x + w > GRID_COLUMNS) {
                errors.add(new FieldErrorItem("layout[" + i + "].w", FieldErrorItem.RANGE, "x + w 不能超过 12"));
            }
            if (!layoutChartIds.add(chartId)) {
                errors.add(new FieldErrorItem("layout[" + i + "].chartId", DUPLICATE, "同一张图表不能重复添加到仪表盘"));
            }
            normalizedLayout.add(new DashboardLayoutItem(chartId, x, y, w, h, normalize(item.crossFilter())));
        }

        Map<Long, ChartSummary> chartSummaries = layoutChartIds.isEmpty()
                ? Map.of()
                : charts.findSummaries(layoutChartIds);
        for (int i = 0; i < rawLayout.size(); i++) {
            long chartId = rawLayout.get(i).chartId();
            if (!chartSummaries.containsKey(chartId)) {
                errors.add(new FieldErrorItem("layout[" + i + "].chartId", NOT_FOUND, "图表不存在"));
            }
        }

        // Nothing is loaded or checked of a chart the user cannot see: any other error next to NOT_VISIBLE could tell
        // its dataset or its fields (按人可见范围设计 §6.1).
        Set<Long> visibleChartIds = chartSummaries.isEmpty()
                ? Set.of()
                : charts.findVisibleIds(user, chartSummaries.keySet());
        Set<Long> storedChartIds = new HashSet<>();
        storedLayout.forEach(item -> storedChartIds.add(item.chartId()));
        Set<Long> refusedCharts = new LinkedHashSet<>();
        for (int i = 0; i < rawLayout.size(); i++) {
            long chartId = rawLayout.get(i).chartId();
            if (!chartSummaries.containsKey(chartId) || visibleChartIds.contains(chartId)) {
                continue;
            }
            if (!storedChartIds.contains(chartId)) {
                errors.add(new FieldErrorItem("layout[" + i + "].chartId", FieldErrorItem.NOT_VISIBLE,
                        "你无权查看这张图表，不能添加到仪表盘"));
                refusedCharts.add(chartId);
            } else if (rawLayout.get(i).crossFilter() != null) {
                errors.add(new FieldErrorItem("layout[" + i + "].crossFilter", FieldErrorItem.NOT_VISIBLE,
                        "你无权查看这张图表，不能为其配置联动"));
                refusedCharts.add(chartId);
            }
        }

        Map<Long, CrossFilterFields.Source> crossFilterSources = crossFilterFields.load(
                CrossFilterFields.sourceIds(normalizedLayout).stream()
                        .filter(visibleChartIds::contains).distinct().toList());

        // What exists comes first, then the grant, and only then the fields.
        Map<Long, DatasetLookup.Dataset> datasetCache = new HashMap<>();
        for (DashboardRequests.FilterInput f : rawFilters) {
            datasetCache.computeIfAbsent(f.datasetId(), id -> datasets.find(id).orElse(null));
        }
        Set<Long> usedDatasets = new HashSet<>(datasetCache.keySet());
        crossFilterSources.values().forEach(source -> usedDatasets.add(source.datasetId()));
        Set<Long> closedDatasets = withoutGrant(user, usedDatasets);
        Set<Long> refusedDatasets = new LinkedHashSet<>();
        StoredConditions stored = new StoredConditions(storedLayout, storedFilters);
        // Of the charts the user cannot see only the stored ones, and nothing about their datasets.
        Map<Long, Long> datasetByChart = new HashMap<>();
        Set<Long> storedHiddenCharts = new HashSet<>();
        for (long chartId : layoutChartIds) {
            if (visibleChartIds.contains(chartId)) {
                datasetByChart.put(chartId, chartSummaries.get(chartId).datasetId());
            } else if (chartSummaries.containsKey(chartId) && storedChartIds.contains(chartId)) {
                storedHiddenCharts.add(chartId);
            }
        }
        StoredConditions.Reach reach = new StoredConditions.Reach(datasetByChart, storedHiddenCharts);

        for (int i = 0; i < rawLayout.size(); i++) {
            DashboardRequests.LayoutItemInput item = rawLayout.get(i);
            if (item.crossFilter() == null
                    || (chartSummaries.containsKey(item.chartId()) && !visibleChartIds.contains(item.chartId()))) {
                continue;
            }
            String path = "layout[" + i + "].crossFilter";
            // A missing chart is reported on chartId already.
            CrossFilterFields.Source source = crossFilterSources.get(item.chartId());
            if (source != null && closedDatasets.contains(source.datasetId())) {
                FieldErrorItem refusal = stored.refuseCrossFilter(path, item.chartId(), source.datasetId(),
                        Set.copyOf(dimensions(item.crossFilter())), item.crossFilter().excludedChartIds(), reach);
                if (refusal != null) {
                    errors.add(refusal);
                    refusedDatasets.add(source.datasetId());
                    continue;
                }
            }
            checkCrossFilter(path, item, layoutChartIds, source, stored, errors);
        }

        // ---- 2. Filters validation ----
        List<DashboardFilter> normalizedFilters = new ArrayList<>(rawFilters.size());
        Set<String> seenFilterIds = new HashSet<>();

        for (int i = 0; i < rawFilters.size(); i++) {
            DashboardRequests.FilterInput f = rawFilters.get(i);
            String prefix = "filters[" + i + "]";

            boolean duplicateId = !seenFilterIds.add(f.id());

            DatasetLookup.Dataset dataset = datasetCache.get(f.datasetId());
            if (dataset != null && closedDatasets.contains(dataset.id())) {
                FieldErrorItem refusal = stored.refuseFilter(prefix, f, reach);
                if (refusal != null) {
                    errors.add(refusal);
                    refusedDatasets.add(dataset.id());
                    continue;
                }
            }

            if (duplicateId) {
                errors.add(new FieldErrorItem(prefix + ".id", DUPLICATE, "筛选器 ID 不能重复"));
            }

            // Excluded charts must all be present in the dashboard layout.
            List<Long> rawExcluded = f.excludedChartIds() == null ? List.of() : f.excludedChartIds();
            Set<Long> normalizedExcluded = new LinkedHashSet<>(rawExcluded.size());
            for (int j = 0; j < rawExcluded.size(); j++) {
                long excludedId = rawExcluded.get(j);
                if (!layoutChartIds.contains(excludedId)) {
                    errors.add(new FieldErrorItem(prefix + ".excludedChartIds[" + j + "]", NOT_FOUND,
                            "排除的图表不在当前布局中"));
                } else {
                    normalizedExcluded.add(excludedId);
                }
            }

            if (dataset == null) {
                errors.add(new FieldErrorItem(prefix + ".datasetId", NOT_FOUND, "数据集不存在"));
                continue;
            }
            DatasetLookup.Field field = dataset.field(f.fieldId()).orElse(null);
            if (field == null) {
                errors.add(new FieldErrorItem(prefix + ".fieldId", NOT_FOUND, "字段不属于该数据集"));
                continue;
            }

            DataType dataType = field.dataType();
            if (dataType == DataType.UNKNOWN) {
                errors.add(new FieldErrorItem(prefix + ".fieldId", FieldErrorItem.TYPE_MISMATCH,
                        "不支持为未知类型的字段创建筛选器"));
                continue;
            }

            boolean multiple = f.type() == DashboardFilterType.SELECT && Boolean.TRUE.equals(f.multiple());
            if (!checkFilterTypeCompatibility(prefix, f.type(), multiple, dataType, errors)) {
                continue;
            }

            List<Object> normalizedDefaults = validateDefaultValues(prefix, f.type(), multiple, dataType,
                    f.defaultValues(), errors);

            normalizedFilters.add(new DashboardFilter(
                    f.id(),
                    f.name().strip(),
                    f.type(),
                    multiple,
                    f.datasetId(),
                    f.fieldId(),
                    List.copyOf(normalizedExcluded),
                    normalizedDefaults));
        }

        logRefusals(refusedDatasets);
        refusedCharts.forEach(id -> DashboardAccess.logDenied(ResourceType.CHART, id, null));
        if (!errors.isEmpty()) {
            throw new ValidationFailedException(errors);
        }
        return new Validated(List.copyOf(normalizedLayout), List.copyOf(normalizedFilters), chartSummaries,
                visibleChartIds, crossFilterSources);
    }

    /** Those of {@code datasetIds} the user may not use; none for an ADMIN. */
    private Set<Long> withoutGrant(CurrentUser user, Collection<Long> datasetIds) {
        if (user.role() == Role.ADMIN || datasetIds.isEmpty()) {
            return Set.of();
        }
        Set<Long> closed = new HashSet<>(datasetIds);
        closed.removeAll(datasetDirectory.findUsable(user, datasetIds));
        return closed;
    }

    /** One line per datasource, in the format of the other modules (架构 §2.14.6); who: the userId of the MDC. */
    private void logRefusals(Set<Long> datasetIds) {
        datasetIds.stream()
                .flatMap(id -> datasets.find(id).stream())
                .map(DatasetLookup.Dataset::datasourceId)
                .distinct()
                .forEach(id -> log.info("datasource.access_denied datasourceId={} entry=-", id));
    }

    /** {@code stale} is computed when reading and never stored. */
    private static DashboardLayoutItem.CrossFilter normalize(DashboardRequests.LayoutCrossFilterInput input) {
        if (input == null) {
            return null;
        }
        return new DashboardLayoutItem.CrossFilter(dimensions(input), input.excludedChartIds() == null
                ? List.of()
                : input.excludedChartIds().stream().distinct().toList());
    }

    private static List<ChartSpec.Dimension> dimensions(DashboardRequests.LayoutCrossFilterInput input) {
        return input.fields().stream().map(f -> new ChartSpec.Dimension(f.fieldId(), f.timeGrain())).toList();
    }

    /**
     * US-64, 架构 §2.6.6: the fields are either what the owner just saw (the chart's clickable dimensions now) or what
     * the owner confirmed earlier (stored for this chart on this dashboard), so that a card with a suspended cross
     * filter can still be moved. Chart types that cannot be a source have no clickable dimensions.
     *
     * @param source {@code null} when the chart does not exist, which is reported on {@code chartId}
     */
    private static void checkCrossFilter(String path, DashboardRequests.LayoutItemInput item, Set<Long> layoutChartIds,
            CrossFilterFields.Source source, StoredConditions stored, List<FieldErrorItem> errors) {
        long chartId = item.chartId();
        List<ChartSpec.Dimension> fields = dimensions(item.crossFilter());
        Set<ChartSpec.Dimension> distinctFields = new HashSet<>();
        for (int j = 0; j < fields.size(); j++) {
            if (!distinctFields.add(fields.get(j))) {
                errors.add(new FieldErrorItem(path + ".fields[" + j + "]", DUPLICATE, "联动字段不能重复"));
            }
        }
        if (source != null && !source.hasFields(distinctFields) && !stored.hasCrossFilter(chartId, distinctFields)) {
            errors.add(new FieldErrorItem(path + ".fields", FieldErrorItem.INVALID_VALUE,
                    source.fields().isEmpty() ? "这张图表没有可以联动的维度" : "联动字段与图表当前的维度不一致，请重新开启联动"));
        }

        List<Long> excluded = item.crossFilter().excludedChartIds() == null
                ? List.of()
                : item.crossFilter().excludedChartIds();
        for (int k = 0; k < excluded.size(); k++) {
            String field = path + ".excludedChartIds[" + k + "]";
            if (excluded.get(k) == chartId) {
                errors.add(new FieldErrorItem(field, FieldErrorItem.INVALID_VALUE, "不能排除来源图表自己"));
            } else if (!layoutChartIds.contains(excluded.get(k))) {
                errors.add(new FieldErrorItem(field, NOT_FOUND, "排除的图表不在当前布局中"));
            }
        }
    }

    private static boolean checkFilterTypeCompatibility(String prefix, DashboardFilterType filterType, boolean multiple,
            DataType dataType, List<FieldErrorItem> errors) {
        if (filterType == DashboardFilterType.SELECT) {
            if (!isSelectType(dataType)) {
                errors.add(new FieldErrorItem(prefix + ".type", FieldErrorItem.TYPE_MISMATCH,
                        "下拉筛选器仅支持字符串、数值和布尔字段"));
                return false;
            }
            if (dataType == DataType.BOOLEAN && multiple) {
                errors.add(new FieldErrorItem(prefix + ".multiple", FieldErrorItem.TYPE_MISMATCH,
                        "布尔字段的筛选器不支持多选"));
                return false;
            }
            return true;
        }
        // DATE_RANGE
        if (!dataType.isTemporal()) {
            errors.add(new FieldErrorItem(prefix + ".type", FieldErrorItem.TYPE_MISMATCH,
                    "日期范围筛选器仅支持日期和日期时间字段"));
            return false;
        }
        return true;
    }

    private static List<Object> validateDefaultValues(String prefix, DashboardFilterType filterType, boolean multiple,
            DataType dataType, List<JsonNode> rawDefaults, List<FieldErrorItem> errors) {
        if (rawDefaults == null || rawDefaults.isEmpty()) {
            return List.of();
        }
        if (filterType == DashboardFilterType.SELECT) {
            if (!multiple && rawDefaults.size() > 1) {
                errors.add(new FieldErrorItem(prefix + ".defaultValues", FieldErrorItem.SIZE,
                        "单选筛选器默认值最多 1 个"));
                return List.of();
            }
            if (rawDefaults.size() > DashboardRequests.MAX_VALUES) {
                errors.add(new FieldErrorItem(prefix + ".defaultValues", FieldErrorItem.SIZE,
                        "默认值最多 " + DashboardRequests.MAX_VALUES + " 个"));
                return List.of();
            }
            List<Object> values = new ArrayList<>(rawDefaults.size());
            for (int j = 0; j < rawDefaults.size(); j++) {
                JsonNode node = rawDefaults.get(j);
                Object scalar = parseScalar(node);
                if (scalar == null || !SpecValidator.valueMatchesType(dataType, scalar)) {
                    errors.add(new FieldErrorItem(prefix + ".defaultValues[" + j + "]", FieldErrorItem.TYPE_MISMATCH,
                            "默认值类型与字段不匹配"));
                } else if (dataType == DataType.STRING && ((String) scalar).indexOf('\0') >= 0) {
                    errors.add(new FieldErrorItem(prefix + ".defaultValues[" + j + "]", FieldErrorItem.INVALID_VALUE,
                            "默认值不能包含 NUL 字符"));
                } else if (dataType == DataType.STRING
                        && ((String) scalar).length() > SpecValidator.MAX_STRING_VALUE_LENGTH) {
                    errors.add(new FieldErrorItem(prefix + ".defaultValues[" + j + "]", FieldErrorItem.SIZE,
                            "字符串默认值最长 " + SpecValidator.MAX_STRING_VALUE_LENGTH + " 个字符"));
                } else {
                    values.add(scalar);
                }
            }
            return Collections.unmodifiableList(values);
        }

        // DATE_RANGE: empty (handled above) or exactly 2 items [start, end], each YYYY-MM-DD or null.
        if (rawDefaults.size() != 2) {
            errors.add(new FieldErrorItem(prefix + ".defaultValues", FieldErrorItem.SIZE,
                    "日期范围默认值须为空数组或 [开始, 结束] 两个值"));
            return List.of();
        }
        List<Object> bounds = new ArrayList<>(2);
        for (int j = 0; j < 2; j++) {
            JsonNode node = rawDefaults.get(j);
            if (isJsonNull(node)) {
                bounds.add(null);
            } else {
                Object scalar = parseScalar(node);
                if (!SpecValidator.valueMatchesType(DataType.DATE, scalar)) {
                    errors.add(new FieldErrorItem(prefix + ".defaultValues[" + j + "]", FieldErrorItem.TYPE_MISMATCH,
                            "日期默认值格式须为 YYYY-MM-DD"));
                } else {
                    bounds.add(scalar);
                }
            }
        }
        return Collections.unmodifiableList(bounds);
    }

    static boolean isSelectType(DataType dataType) {
        return switch (dataType) {
            case STRING, INTEGER, DECIMAL, BOOLEAN -> true;
            case DATE, DATETIME, UNKNOWN -> false;
        };
    }

    static boolean isJsonNull(JsonNode node) {
        return node == null || node.isNull();
    }

    /**
     * Parses a JSON scalar node into {@code String}, {@code Long}, {@code BigDecimal}, or {@code Boolean} (matching
     * {@code ChartSpecParser.parseScalar} so {@code SpecValidator.valueMatchesType} accepts it directly). Returns
     * {@code null} for JSON {@code null}, objects, arrays, or numbers outside the supported range.
     */
    static Object parseScalar(JsonNode node) {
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
}
