package org.aibi.dashboard;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.aibi.chart.api.ChartDirectory;
import org.aibi.chart.api.ChartSnapshot;
import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.type.DataType;
import org.aibi.query.request.ExtraFilter;
import org.aibi.query.request.ExtraFilterException;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.spec.ChartSpec;
import org.aibi.query.spec.ChartSpecErrorReason;
import org.aibi.query.spec.FilterOperator;
import org.aibi.query.spec.SpecValidator;
import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;

/**
 * Resolves {@code DashboardChartDataRequest.crossFilters} into query {@link ExtraFilter}s and
 * {@code ignoredCrossFilterChartIds} (openapi.yaml {@code DashboardChartDataRequest}, PRD US-64, 架构 §2.6.6).
 *
 * <p>What counts is the configuration <em>saved</em> on the dashboard, never the request. For each
 * {@code crossFilters[i]}, in this order:
 * <ol>
 *   <li>the source chart is not on this dashboard, was sent before, or is the chart being queried → 400;</li>
 *   <li>the reader may not see the source, it is not enabled or stale, or does not apply to this chart (excluded, other
 *       dataset) → ignored without error and recorded, so that a page loaded before a change keeps working;</li>
 *   <li>a field (with its time grain) the owner did not open, or sent twice → 400, so that a VIEWER cannot choose what
 *       to filter by;</li>
 *   <li>the value: {@code null} → {@code IS_NULL}, with a time grain → the whole period, otherwise {@code EQ}, whose
 *       type {@code SpecToIr} checks.</li>
 * </ol>
 */
@Component
class CrossFilterResolver {

    /**
     * {@link ExtraFilter#requestIndex()} of the first cross filter condition; {@code filterValues} has at most
     * {@link DashboardRequests#MAX_FILTERS} items, so its indexes are all below.
     */
    static final int FIRST_REQUEST_INDEX = DashboardRequests.MAX_FILTERS;

    private static final LocalDate LAST_DAY = LocalDate.of(9999, 12, 31);

    private final ChartDirectory charts;
    private final CrossFilterFields crossFilterFields;

    CrossFilterResolver(ChartDirectory charts, CrossFilterFields crossFilterFields) {
        this.charts = charts;
        this.crossFilterFields = crossFilterFields;
    }

    /**
     * Resolved cross filters ready to execute.
     *
     * @param extraFilters    conditions to AND into the chart's query
     * @param appliedChartIds one source ID per applied click, regardless of the number of dimensions
     * @param ignoredChartIds source charts sent in the request whose conditions are left out
     * @param selectionPaths  for {@code requestIndex - FIRST_REQUEST_INDEX}, the path of the selection it comes from
     */
    record Resolved(List<ExtraFilter> extraFilters, List<Long> appliedChartIds, List<Long> ignoredChartIds,
            List<String> selectionPaths) {
    }

    /** @param chart the chart being queried, which {@code reader} may see */
    Resolved resolve(Dashboard dashboard, ChartSnapshot chart, List<DashboardRequests.CrossFilterInput> inputs,
            CurrentUser reader) {
        if (inputs == null || inputs.isEmpty()) {
            return new Resolved(List.of(), List.of(), List.of(), List.of());
        }
        Map<Long, DashboardLayoutItem> itemsByChart = new HashMap<>();
        dashboard.layout().items().forEach(item -> itemsByChart.put(item.chartId(), item));
        List<Long> placed = inputs.stream().map(DashboardRequests.CrossFilterInput::sourceChartId)
                .filter(itemsByChart::containsKey).distinct().toList();
        Set<Long> visible = charts.findVisibleIds(reader, placed);
        Map<Long, CrossFilterFields.Source> sources = crossFilterFields.load(placed.stream()
                .filter(id -> visible.contains(id) && itemsByChart.get(id).crossFilter() != null).toList());

        Set<Long> seen = new HashSet<>();
        List<ExtraFilter> extraFilters = new ArrayList<>();
        List<Long> applied = new ArrayList<>();
        List<Long> ignored = new ArrayList<>();
        List<String> selectionPaths = new ArrayList<>();
        for (int i = 0; i < inputs.size(); i++) {
            DashboardRequests.CrossFilterInput input = inputs.get(i);
            long sourceId = input.sourceChartId();
            String path = "crossFilters[" + i + "]";
            DashboardLayoutItem source = itemsByChart.get(sourceId);
            if (source == null) {
                throw invalid(path + ".sourceChartId", DashboardValidator.NOT_FOUND, "来源图表不在该仪表盘上");
            }
            if (!seen.add(sourceId)) {
                throw invalid(path + ".sourceChartId", DashboardValidator.DUPLICATE, "同一张来源图表不能重复传值");
            }
            if (sourceId == chart.id()) {
                throw invalid(path + ".sourceChartId", FieldErrorItem.INVALID_VALUE, "图表不能过滤自己");
            }
            // Nothing of an invisible source is looked at: the answer is that for one that is not enabled.
            if (!visible.contains(sourceId) || !applies(source, chart, sources)) {
                ignored.add(sourceId);
                continue;
            }
            checkFields(path, source.crossFilter(), input.selections());
            applied.add(sourceId);
            for (int j = 0; j < input.selections().size(); j++) {
                String selectionPath = path + ".selections[" + j + "]";
                extraFilters.add(toExtraFilter(selectionPath, input.selections().get(j),
                        FIRST_REQUEST_INDEX + selectionPaths.size()));
                selectionPaths.add(selectionPath);
            }
        }
        return new Resolved(List.copyOf(extraFilters), List.copyOf(applied), List.copyOf(ignored),
                List.copyOf(selectionPaths));
    }

    /** Whether {@code e} is about a condition from here rather than from {@link FilterValueResolver}. */
    static boolean isCrossFilter(ExtraFilterException e) {
        return e.requestIndex() >= FIRST_REQUEST_INDEX;
    }

    /** Translates an {@link ExtraFilterException} into 400 with the {@code crossFilters[i].selections[j]} path. */
    ValidationFailedException translate(ExtraFilterException e, Resolved resolved) {
        String path = resolved.selectionPaths().get(e.requestIndex() - FIRST_REQUEST_INDEX);
        return e.reason() == ChartSpecErrorReason.FIELD_NOT_FOUND
                ? invalid(path + ".fieldId", DashboardValidator.NOT_FOUND, e.getMessage())
                : invalid(path + ".value", FieldErrorItem.TYPE_MISMATCH, e.getMessage());
    }

    private static boolean applies(DashboardLayoutItem item, ChartSnapshot chart,
            Map<Long, CrossFilterFields.Source> sources) {
        return item.crossFilter() != null
                && !item.crossFilter().excludedChartIds().contains(chart.id())
                && !CrossFilterFields.isStale(item, sources)
                && sources.get(item.chartId()).datasetId() == chart.datasetId();
    }

    private static void checkFields(String path, DashboardLayoutItem.CrossFilter crossFilter,
            List<DashboardRequests.CrossFilterSelectionInput> selections) {
        Set<Long> seen = new HashSet<>();
        for (int j = 0; j < selections.size(); j++) {
            DashboardRequests.CrossFilterSelectionInput selection = selections.get(j);
            String field = path + ".selections[" + j + "].fieldId";
            if (!crossFilter.fields().contains(
                    new ChartSpec.Dimension(selection.fieldId(), selection.timeGrain()))) {
                throw invalid(field, DashboardValidator.NOT_FOUND, "来源图表没有开放按这个字段联动");
            }
            if (!seen.add(selection.fieldId())) {
                throw invalid(field, DashboardValidator.DUPLICATE, "同一个字段不能重复传值");
            }
        }
    }

    private static ExtraFilter toExtraFilter(String path, DashboardRequests.CrossFilterSelectionInput selection,
            int requestIndex) {
        JsonNode value = selection.value();
        if (DashboardValidator.isJsonNull(value)) {
            return new ExtraFilter(selection.fieldId(), FilterOperator.IS_NULL, List.of(), requestIndex);
        }
        Object scalar = DashboardValidator.parseScalar(value);
        if (selection.timeGrain() != null) {
            return new ExtraFilter(selection.fieldId(), FilterOperator.BETWEEN,
                    period(path, selection.timeGrain(), scalar), requestIndex);
        }
        if (scalar == null) {
            throw invalid(path + ".value", FieldErrorItem.TYPE_MISMATCH, "联动的值类型不合法");
        }
        return new ExtraFilter(selection.fieldId(), FilterOperator.EQ, List.of(scalar), requestIndex);
    }

    /** First and last day of the period; {@code TemporalFilters} includes all of the last day (US-24). */
    private static List<Object> period(String path, TimeGrain grain, Object scalar) {
        if (!SpecValidator.valueMatchesType(DataType.DATE, scalar)) {
            throw invalid(path + ".value", FieldErrorItem.TYPE_MISMATCH, "日期格式须为 YYYY-MM-DD");
        }
        LocalDate start = LocalDate.parse((String) scalar);
        boolean firstDay = switch (grain) {
            case DAY -> true;
            case WEEK -> start.getDayOfWeek() == DayOfWeek.MONDAY;
            case MONTH -> start.getDayOfMonth() == 1;
            case QUARTER -> start.getDayOfMonth() == 1 && start.getMonthValue() % 3 == 1;
            case YEAR -> start.getDayOfYear() == 1;
        };
        if (!firstDay) {
            throw invalid(path + ".value", FieldErrorItem.TYPE_MISMATCH, "日期须为所选区间的第一天");
        }
        LocalDate end = switch (grain) {
            case DAY -> start;
            case WEEK -> start.plusDays(6);
            case MONTH -> start.plusMonths(1).minusDays(1);
            case QUARTER -> start.plusMonths(3).minusDays(1);
            case YEAR -> start.plusYears(1).minusDays(1);
        };
        return List.of(start.toString(), (end.isAfter(LAST_DAY) ? LAST_DAY : end).toString());
    }

    private static ValidationFailedException invalid(String field, String code, String message) {
        return new ValidationFailedException(List.of(new FieldErrorItem(field, code, message)));
    }
}
