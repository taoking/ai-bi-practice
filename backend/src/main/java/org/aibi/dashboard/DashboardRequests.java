package org.aibi.dashboard;

import java.util.List;

import org.aibi.common.validation.CodePointLength;
import org.aibi.common.validation.TrimmedLength;
import org.aibi.query.result.TimeGrain;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import tools.jackson.databind.JsonNode;

/**
 * Request bodies of {@code /api/dashboards/**} (openapi {@code DashboardCreateRequest}, {@code DashboardUpdateRequest},
 * {@code DashboardLayoutItem}, {@code DashboardFilter}, {@code DashboardChartDataRequest}, {@code FilterValueInput},
 * {@code CrossFilterInput}).
 *
 * <p>{@code defaultValues} and {@code FilterValueInput.values} are received as raw {@link JsonNode} items so numeric
 * precision ({@code Long} / {@code BigDecimal}), {@code null} elements, and unsupported JSON types (objects / arrays)
 * are validated precisely without Jackson turning decimals into {@code Double}.
 */
final class DashboardRequests {

    static final String NAME_MESSAGE = "名称去掉首尾空白后须为 1～64 个字符";
    static final String DESCRIPTION_MESSAGE = "描述不能超过 500 个字符";
    static final String NO_NUL = "[^\\x00]*";
    static final String NUL_MESSAGE = "不能包含 NUL 字符";
    static final String FILTER_ID_PATTERN = "^[A-Za-z0-9_-]{1,64}$";
    static final String FILTER_ID_MESSAGE = "筛选器 ID 须为 1～64 位字母、数字、下划线或连字符";
    static final int MAX_LAYOUT_ITEMS = 50;
    static final int MAX_FILTERS = 10;
    static final int MAX_VALUES = 1000;
    static final int MAX_CROSS_FILTERS = 10;
    static final int MAX_CROSS_FILTER_FIELDS = 10;
    static final int MAX_CROSS_FILTER_SELECTIONS = 2;

    private DashboardRequests() {
    }

    /** openapi {@code DashboardCreateRequest}: {@code layout} and {@code filters} are optional (default {@code []}). */
    record Create(
            @NotNull(message = "请输入名称") @TrimmedLength(max = 64, message = NAME_MESSAGE) String name,
            @CodePointLength(max = 500, message = DESCRIPTION_MESSAGE) @Pattern(regexp = NO_NUL, message = NUL_MESSAGE)
            String description,
            @Size(max = MAX_LAYOUT_ITEMS, message = "布局最多包含 50 个图表块")
            List<@NotNull(message = "布局项不能为空") @Valid LayoutItemInput> layout,
            @Size(max = MAX_FILTERS, message = "筛选器最多 10 个")
            List<@NotNull(message = "筛选器配置不能为空") @Valid FilterInput> filters) {
    }

    /** openapi {@code DashboardUpdateRequest}: PUT replaces name, description, layout and filters atomically. */
    record Update(
            @NotNull(message = "请输入名称") @TrimmedLength(max = 64, message = NAME_MESSAGE) String name,
            @CodePointLength(max = 500, message = DESCRIPTION_MESSAGE) @Pattern(regexp = NO_NUL, message = NUL_MESSAGE)
            String description,
            @NotNull(message = "缺少布局配置") @Size(max = MAX_LAYOUT_ITEMS, message = "布局最多包含 50 个图表块")
            List<@NotNull(message = "布局项不能为空") @Valid LayoutItemInput> layout,
            @NotNull(message = "缺少筛选器配置") @Size(max = MAX_FILTERS, message = "筛选器最多 10 个")
            List<@NotNull(message = "筛选器配置不能为空") @Valid FilterInput> filters,
            @NotNull(message = "缺少版本号") @PositiveOrZero(message = "版本号不能为负数") Long version) {
    }

    /** openapi {@code DashboardLayoutItem}: {@code x + w <= 12} is checked in {@link DashboardValidator}. */
    record LayoutItemInput(
            @NotNull(message = "缺少图表 ID") @Positive(message = "图表 ID 必须是正整数") Long chartId,
            @NotNull(message = "缺少 x 坐标") @Min(value = 0, message = "x 必须在 0～10 之间")
            @Max(value = 10, message = "x 必须在 0～10 之间") Integer x,
            @NotNull(message = "缺少 y 坐标") @Min(value = 0, message = "y 必须在 0～1000 之间")
            @Max(value = 1000, message = "y 必须在 0～1000 之间") Integer y,
            @NotNull(message = "缺少宽度 w") @Min(value = 2, message = "w 必须在 2～12 之间")
            @Max(value = 12, message = "w 必须在 2～12 之间") Integer w,
            @NotNull(message = "缺少高度 h") @Min(value = 2, message = "h 必须在 2～24 之间")
            @Max(value = 24, message = "h 必须在 2～24 之间") Integer h,
            @Valid LayoutCrossFilterInput crossFilter) {
    }

    /**
     * openapi {@code DashboardCrossFilter}; not {@code null} is rejected by {@link DashboardValidator} until cross
     * filtering is implemented (CR-006). {@code stale} is computed for responses and ignored here.
     */
    record LayoutCrossFilterInput(
            @NotNull(message = "缺少联动字段") @Size(min = 1, max = MAX_CROSS_FILTER_FIELDS, message = "联动字段须为 1～10 个")
            List<@NotNull(message = "联动字段不能为空") @Valid CrossFilterFieldInput> fields,
            @Size(max = MAX_LAYOUT_ITEMS, message = "排除的图表最多 50 个")
            List<@NotNull(message = "图表 ID 不能为空") @Positive(message = "图表 ID 必须是正整数") Long> excludedChartIds,
            Boolean stale) {
    }

    /** openapi {@code Dimension}. */
    record CrossFilterFieldInput(
            @NotNull(message = "缺少字段 ID") @Positive(message = "字段 ID 必须是正整数") Long fieldId,
            TimeGrain timeGrain) {
    }

    /** openapi {@code DashboardFilter}. */
    record FilterInput(
            @NotNull(message = "缺少筛选器 ID") @Pattern(regexp = FILTER_ID_PATTERN, message = FILTER_ID_MESSAGE) String id,
            @NotNull(message = "请输入筛选器名称") @TrimmedLength(max = 64, message = NAME_MESSAGE) String name,
            @NotNull(message = "缺少筛选器类型") DashboardFilterType type,
            Boolean multiple,
            @NotNull(message = "缺少数据集 ID") @Positive(message = "数据集 ID 必须是正整数") Long datasetId,
            @NotNull(message = "缺少字段 ID") @Positive(message = "字段 ID 必须是正整数") Long fieldId,
            List<@NotNull(message = "图表 ID 不能为空") @Positive(message = "图表 ID 必须是正整数") Long> excludedChartIds,
            @Size(max = MAX_VALUES, message = "默认值最多 1000 个") List<JsonNode> defaultValues) {
    }

    /** openapi {@code DashboardChartDataRequest}. */
    record ChartData(
            @Size(max = MAX_FILTERS, message = "筛选值最多 10 项")
            List<@NotNull(message = "筛选值项不能为空") @Valid FilterValueInput> filterValues,
            @Size(max = MAX_CROSS_FILTERS, message = "联动选择最多 10 项")
            List<@NotNull(message = "联动选择项不能为空") @Valid CrossFilterInput> crossFilters) {
    }

    /**
     * openapi {@code CrossFilterInput}; any item is rejected by {@link DashboardService} until cross filtering is
     * implemented (CR-006).
     */
    record CrossFilterInput(
            @NotNull(message = "缺少来源图表 ID") @Positive(message = "图表 ID 必须是正整数") Long sourceChartId,
            @NotNull(message = "缺少选中的维度值")
            @Size(min = 1, max = MAX_CROSS_FILTER_SELECTIONS, message = "选中的维度值须为 1～2 个")
            List<@NotNull(message = "选中的维度值不能为空") @Valid CrossFilterSelectionInput> selections) {
    }

    /** openapi {@code CrossFilterSelection}: {@code value} must be present and may be JSON {@code null}. */
    record CrossFilterSelectionInput(
            @NotNull(message = "缺少字段 ID") @Positive(message = "字段 ID 必须是正整数") Long fieldId,
            TimeGrain timeGrain,
            @NotNull(message = "缺少选中的值") JsonNode value) {
    }

    /** openapi {@code FilterValueInput}. */
    record FilterValueInput(
            @NotNull(message = "缺少筛选器 ID") @Pattern(regexp = FILTER_ID_PATTERN, message = FILTER_ID_MESSAGE)
            String filterId,
            @NotNull(message = "缺少筛选值") @Size(max = MAX_VALUES, message = "筛选值最多 1000 个")
            List<JsonNode> values) {
    }
}
