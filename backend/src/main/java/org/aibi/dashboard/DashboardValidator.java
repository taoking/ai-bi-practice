package org.aibi.dashboard;

import java.util.ArrayList;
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
import org.aibi.common.type.DataType;
import org.aibi.common.type.JsonNumbers;
import org.aibi.query.spec.SpecValidator;
import org.aibi.query.spi.DatasetLookup;
import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;

/**
 * Business validator and normaliser for dashboard {@code layout} and {@code filters} on create and update (openapi.yaml
 * {@code DashboardWriteFields}, {@code DashboardLayoutItem}, {@code DashboardFilter}, 数据模型 §5.2, §5.3).
 *
 * <p>Runs inside the service after role, 404, ownership, and optimistic-lock version checks (架构 §2.5.1, PRD §2.5).
 */
@Component
class DashboardValidator {

    static final int GRID_COLUMNS = 12;
    static final String DUPLICATE = "DUPLICATE";
    static final String NOT_FOUND = "NOT_FOUND";
    /** Cross filtering is in the contract but not implemented yet (CR-006): refused, never dropped silently. */
    static final String CROSS_FILTER_UNSUPPORTED_MESSAGE = "暂不支持图表联动";

    private final ChartDirectory charts;
    private final DatasetLookup datasets;

    DashboardValidator(ChartDirectory charts, DatasetLookup datasets) {
        this.charts = charts;
        this.datasets = datasets;
    }

    /** Validated and normalised layout, filters, and the loaded chart summaries for response assembly. */
    record Validated(
            List<DashboardLayoutItem> layout,
            List<DashboardFilter> filters,
            Map<Long, ChartSummary> chartSummaries) {
    }

    Validated validate(List<DashboardRequests.LayoutItemInput> layoutInput,
            List<DashboardRequests.FilterInput> filtersInput) {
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
            if (item.crossFilter() != null) {
                errors.add(new FieldErrorItem("layout[" + i + "].crossFilter", FieldErrorItem.INVALID_VALUE,
                        CROSS_FILTER_UNSUPPORTED_MESSAGE));
            }
            normalizedLayout.add(new DashboardLayoutItem(chartId, x, y, w, h));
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

        // ---- 2. Filters validation ----
        List<DashboardFilter> normalizedFilters = new ArrayList<>(rawFilters.size());
        Set<String> seenFilterIds = new HashSet<>();
        Map<Long, DatasetLookup.Dataset> datasetCache = new HashMap<>();

        for (int i = 0; i < rawFilters.size(); i++) {
            DashboardRequests.FilterInput f = rawFilters.get(i);
            String prefix = "filters[" + i + "]";

            if (!seenFilterIds.add(f.id())) {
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

            DatasetLookup.Dataset dataset = datasetCache.computeIfAbsent(f.datasetId(),
                    id -> datasets.find(id).orElse(null));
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

        if (!errors.isEmpty()) {
            throw new ValidationFailedException(errors);
        }
        return new Validated(List.copyOf(normalizedLayout), List.copyOf(normalizedFilters), chartSummaries);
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
