package org.aibi.dashboard;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.aibi.chart.api.ChartSnapshot;
import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.common.type.DataType;
import org.aibi.query.request.ExtraFilter;
import org.aibi.query.request.ExtraFilterException;
import org.aibi.query.spec.ChartSpecErrorReason;
import org.aibi.query.spec.FilterOperator;
import org.aibi.query.spec.SpecValidator;
import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;

/**
 * Resolves {@code DashboardChartDataRequest.filterValues} into query {@link ExtraFilter}s and {@code ignoredFilterIds}
 * (openapi.yaml {@code DashboardChartDataRequest}, PRD US-63, 架构 §2.2, §2.6.3).
 *
 * <p>Processing order for each {@code filterValues[i]}:
 * <ol>
 *   <li>{@code filterId} not configured on this dashboard → 400 {@code VALIDATION_FAILED} ({@code NOT_FOUND},
 *       preventing VIEWER from injecting arbitrary filter conditions);</li>
 *   <li>duplicate {@code filterId} in the same request → 400 {@code VALIDATION_FAILED} ({@code DUPLICATE});</li>
 *   <li>filter belongs to this dashboard but does not apply to this chart (different dataset or excluded) → ignored
 *       without error and recorded in {@code ignoredFilterIds};</li>
 *   <li>filter applies to this chart → empty values skip filtering; otherwise convert to {@link ExtraFilter} for
 *       {@code QueryService} / {@code SpecToIr} to validate against the chart's field type (R8～R10 / R17 / R18).</li>
 * </ol>
 */
@Component
class FilterValueResolver {

    /**
     * Resolved filters ready to execute.
     *
     * @param extraFilters             filters applying to the chart, to AND into its query
     * @param appliedFilterIds         IDs of conditions added to the query (excluding empty ranges)
     * @param ignoredFilterIds         dashboard filter IDs sent in the request that do not apply to the chart
     * @param singleValueOriginalIndex maps {@code requestIndex} → original index inside {@code values} when a single
     *                                 bound was extracted from position 1 (e.g. {@code DATE_RANGE [null, end]} → LTE)
     */
    record Resolved(
            List<ExtraFilter> extraFilters,
            List<String> appliedFilterIds,
            List<String> ignoredFilterIds,
            Map<Integer, Integer> singleValueOriginalIndex) {
    }

    Resolved resolve(Dashboard dashboard, ChartSnapshot chart, List<DashboardRequests.FilterValueInput> inputs) {
        List<DashboardRequests.FilterValueInput> list = inputs == null ? List.of() : inputs;
        if (list.isEmpty()) {
            return new Resolved(List.of(), List.of(), List.of(), Map.of());
        }

        Map<String, DashboardFilter> filtersById = new HashMap<>();
        for (DashboardFilter filter : dashboard.filters().items()) {
            filtersById.put(filter.id(), filter);
        }

        Set<String> seenFilterIds = new HashSet<>();
        List<ExtraFilter> extraFilters = new ArrayList<>();
        List<String> applied = new ArrayList<>();
        List<String> ignoredFilterIds = new ArrayList<>();
        Map<Integer, Integer> singleValueOriginalIndex = new HashMap<>();

        for (int i = 0; i < list.size(); i++) {
            DashboardRequests.FilterValueInput input = list.get(i);
            String filterId = input.filterId();
            DashboardFilter filter = filtersById.get(filterId);
            if (filter == null) {
                throw new ValidationFailedException(List.of(new FieldErrorItem(
                        "filterValues[" + i + "].filterId", DashboardValidator.NOT_FOUND, "筛选器不属于该仪表盘")));
            }
            if (!seenFilterIds.add(filterId)) {
                throw new ValidationFailedException(List.of(new FieldErrorItem(
                        "filterValues[" + i + "].filterId", DashboardValidator.DUPLICATE, "同一个筛选器不能重复传值")));
            }
            if (!filter.appliesTo(chart.id(), chart.datasetId())) {
                ignoredFilterIds.add(filterId);
                continue;
            }

            List<JsonNode> values = input.values();
            if (values == null || values.isEmpty()) {
                continue;
            }

            ExtraFilter condition = filter.type() == DashboardFilterType.SELECT
                    ? toSelectExtraFilter(i, filter, values)
                    : toDateRangeExtraFilter(i, filter, values, singleValueOriginalIndex);
            if (condition != null) {
                extraFilters.add(condition);
                applied.add(filterId);
            }
        }

        return new Resolved(List.copyOf(extraFilters), List.copyOf(applied), List.copyOf(ignoredFilterIds),
                Map.copyOf(singleValueOriginalIndex));
    }

    /**
     * Translates an {@link ExtraFilterException} thrown by {@code SpecToIr} into 400 {@code VALIDATION_FAILED} with
     * the exact {@code filterValues[i]...} JSON path (架构 §2.6.3).
     */
    ValidationFailedException translate(ExtraFilterException e, Resolved resolved) {
        int reqIdx = e.requestIndex();
        String field;
        if (e.valueIndex() != null) {
            int valIdx = e.valueIndex();
            if (valIdx == 0 && resolved.singleValueOriginalIndex().containsKey(reqIdx)) {
                valIdx = resolved.singleValueOriginalIndex().get(reqIdx);
            }
            field = "filterValues[" + reqIdx + "].values[" + valIdx + "]";
        } else if (e.reason() == ChartSpecErrorReason.FIELD_NOT_FOUND) {
            field = "filterValues[" + reqIdx + "].filterId";
        } else {
            field = "filterValues[" + reqIdx + "].values";
        }
        String code = switch (e.reason()) {
            case VALUE_COUNT -> FieldErrorItem.SIZE;
            case VALUE_TYPE_MISMATCH, OPERATOR_NOT_ALLOWED, FIELD_TYPE_UNSUPPORTED -> FieldErrorItem.TYPE_MISMATCH;
            case FIELD_NOT_FOUND -> DashboardValidator.NOT_FOUND;
            default -> FieldErrorItem.INVALID_VALUE;
        };
        return new ValidationFailedException(List.of(new FieldErrorItem(field, code, e.getMessage())));
    }

    private static ExtraFilter toSelectExtraFilter(int requestIndex, DashboardFilter filter, List<JsonNode> values) {
        if (!filter.multiple()) {
            if (values.size() > 1) {
                throw new ValidationFailedException(List.of(new FieldErrorItem(
                        "filterValues[" + requestIndex + "].values", FieldErrorItem.SIZE, "单选筛选器最多只能选 1 个值")));
            }
            Object scalar = DashboardValidator.parseScalar(values.get(0));
            if (scalar == null) {
                throw new ValidationFailedException(List.of(new FieldErrorItem(
                        "filterValues[" + requestIndex + "].values[0]", FieldErrorItem.TYPE_MISMATCH, "筛选值类型不合法")));
            }
            return new ExtraFilter(filter.fieldId(), FilterOperator.EQ, List.of(scalar), requestIndex);
        }

        if (values.size() > DashboardRequests.MAX_VALUES) {
            throw new ValidationFailedException(List.of(new FieldErrorItem(
                    "filterValues[" + requestIndex + "].values", FieldErrorItem.SIZE,
                    "筛选值最多 " + DashboardRequests.MAX_VALUES + " 个")));
        }
        List<Object> scalars = new ArrayList<>(values.size());
        for (int j = 0; j < values.size(); j++) {
            Object scalar = DashboardValidator.parseScalar(values.get(j));
            if (scalar == null) {
                throw new ValidationFailedException(List.of(new FieldErrorItem(
                        "filterValues[" + requestIndex + "].values[" + j + "]", FieldErrorItem.TYPE_MISMATCH,
                        "筛选值类型不合法")));
            }
            scalars.add(scalar);
        }
        return new ExtraFilter(filter.fieldId(), FilterOperator.IN, scalars, requestIndex);
    }

    private static ExtraFilter toDateRangeExtraFilter(int requestIndex, DashboardFilter filter, List<JsonNode> values,
            Map<Integer, Integer> singleValueOriginalIndex) {
        if (values.size() != 2) {
            throw new ValidationFailedException(List.of(new FieldErrorItem(
                    "filterValues[" + requestIndex + "].values", FieldErrorItem.SIZE,
                    "日期范围筛选器需要空数组或 [开始, 结束] 两个值")));
        }
        String start = parseDateBound(requestIndex, 0, values.get(0));
        String end = parseDateBound(requestIndex, 1, values.get(1));
        if (start == null && end == null) {
            return null;
        }
        if (start != null && end == null) {
            return new ExtraFilter(filter.fieldId(), FilterOperator.GTE, List.of(start), requestIndex);
        }
        if (start == null) {
            singleValueOriginalIndex.put(requestIndex, 1);
            return new ExtraFilter(filter.fieldId(), FilterOperator.LTE, List.of(end), requestIndex);
        }
        return new ExtraFilter(filter.fieldId(), FilterOperator.BETWEEN, List.of(start, end), requestIndex);
    }

    private static String parseDateBound(int requestIndex, int valueIndex, JsonNode node) {
        if (DashboardValidator.isJsonNull(node)) {
            return null;
        }
        Object scalar = DashboardValidator.parseScalar(node);
        if (!SpecValidator.valueMatchesType(DataType.DATE, scalar)) {
            throw new ValidationFailedException(List.of(new FieldErrorItem(
                    "filterValues[" + requestIndex + "].values[" + valueIndex + "]", FieldErrorItem.TYPE_MISMATCH,
                    "日期格式须为 YYYY-MM-DD")));
        }
        return (String) scalar;
    }
}
