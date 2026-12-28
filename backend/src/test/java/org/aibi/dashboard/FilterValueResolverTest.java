package org.aibi.dashboard;

import static org.aibi.common.security.ResourceVisibility.ALL_USERS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.aibi.chart.api.ChartSnapshot;
import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.query.request.ExtraFilter;
import org.aibi.query.request.ExtraFilterException;
import org.aibi.query.spec.ChartSpecErrorReason;
import org.aibi.query.spec.ChartType;
import org.aibi.query.spec.FilterOperator;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Unit tests for {@link FilterValueResolver}: unknown / duplicate filterId rejection, {@code ignoredFilterIds} for
 * cross-dataset and excluded charts, SELECT single/multi &amp; DATE_RANGE conversion (BETWEEN / GTE / LTE / open),
 * and {@link ExtraFilterException} translation back to exact {@code filterValues[i]...} paths.
 */
class FilterValueResolverTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final FilterValueResolver resolver = new FilterValueResolver();

    private final ChartSnapshot chart1 = new ChartSnapshot(1L, "图1", ChartType.BAR, 10L, ALL_USERS, 2L,
            JSON.readTree("{\"specVersion\":1,\"chartType\":\"BAR\",\"datasetId\":10}"));

    private final Dashboard dashboard = new Dashboard(
            100L,
            "看板",
            null,
            new DashboardLayoutJson(List.of(new DashboardLayoutItem(1L, 0, 0, 6, 4, null))),
            new DashboardFiltersJson(List.of(
                    new DashboardFilter("f-region", "区域", DashboardFilterType.SELECT, false, 10L, 101L, List.of(), List.of()),
                    new DashboardFilter("f-cat", "品类", DashboardFilterType.SELECT, true, 10L, 102L, List.of(), List.of()),
                    new DashboardFilter("f-date", "日期", DashboardFilterType.DATE_RANGE, false, 10L, 105L, List.of(), List.of()),
                    new DashboardFilter("f-excluded", "被排除", DashboardFilterType.SELECT, false, 10L, 101L, List.of(1L), List.of()),
                    new DashboardFilter("f-other-ds", "其他数据集", DashboardFilterType.SELECT, false, 20L, 201L, List.of(), List.of()))),
                ALL_USERS,
            2L, 0L, Instant.EPOCH, Instant.EPOCH);

    @Test
    void rejectsFilterIdNotBelongingToDashboardAndDuplicateFilterId() {
        // VIEWER trying to inject a filterId from another dashboard -> 400 NOT_FOUND
        assertFieldError(
                () -> resolver.resolve(dashboard, chart1, List.of(
                        new DashboardRequests.FilterValueInput("foreign-filter", nodes("[\"华东\"]")))),
                "filterValues[0].filterId", DashboardValidator.NOT_FOUND);

        // Duplicate filterId -> 400 DUPLICATE
        assertFieldError(
                () -> resolver.resolve(dashboard, chart1, List.of(
                        new DashboardRequests.FilterValueInput("f-region", nodes("[\"华东\"]")),
                        new DashboardRequests.FilterValueInput("f-region", nodes("[\"华北\"]")))),
                "filterValues[1].filterId", DashboardValidator.DUPLICATE);
    }

    @Test
    void collectsIgnoredFilterIdsForExcludedAndOtherDatasetFiltersWithoutError() {
        FilterValueResolver.Resolved resolved = resolver.resolve(dashboard, chart1, List.of(
                new DashboardRequests.FilterValueInput("f-excluded", nodes("[\"华东\"]")),
                new DashboardRequests.FilterValueInput("f-other-ds", nodes("[\"anything\", \"even\", \"multi\"]")),
                new DashboardRequests.FilterValueInput("f-region", nodes("[\"华东\"]"))));

        assertThat(resolved.appliedFilterIds()).containsExactly("f-region");
        assertThat(resolved.ignoredFilterIds()).containsExactly("f-excluded", "f-other-ds");
        assertThat(resolved.extraFilters()).containsExactly(
                new ExtraFilter(101L, FilterOperator.EQ, List.of("华东"), 2));
    }

    @Test
    void buildsExtraFiltersForSelectAndDateRangeVariants() {
        FilterValueResolver.Resolved resolved = resolver.resolve(dashboard, chart1, List.of(
                new DashboardRequests.FilterValueInput("f-region", nodes("[]")), // empty = no filter
                new DashboardRequests.FilterValueInput("f-cat", nodes("[\"外设\", \"存储\"]")),
                new DashboardRequests.FilterValueInput("f-date", nodes("[\"2025-12-29\", \"2026-01-04\"]"))));

        assertThat(resolved.appliedFilterIds()).containsExactly("f-cat", "f-date");
        assertThat(resolved.ignoredFilterIds()).isEmpty();
        assertThat(resolved.extraFilters()).containsExactly(
                new ExtraFilter(102L, FilterOperator.IN, List.of("外设", "存储"), 1),
                new ExtraFilter(105L, FilterOperator.BETWEEN, List.of("2025-12-29", "2026-01-04"), 2));

        // DATE_RANGE [start, null] -> GTE
        FilterValueResolver.Resolved gte = resolver.resolve(dashboard, chart1, List.of(
                new DashboardRequests.FilterValueInput("f-date", nodes("[\"2026-01-01\", null]"))));
        assertThat(gte.extraFilters()).containsExactly(
                new ExtraFilter(105L, FilterOperator.GTE, List.of("2026-01-01"), 0));

        // DATE_RANGE [null, end] -> LTE and records original valueIndex = 1
        FilterValueResolver.Resolved lte = resolver.resolve(dashboard, chart1, List.of(
                new DashboardRequests.FilterValueInput("f-date", nodes("[null, \"2025-12-31\"]"))));
        assertThat(lte.extraFilters()).containsExactly(
                new ExtraFilter(105L, FilterOperator.LTE, List.of("2025-12-31"), 0));
        assertThat(lte.singleValueOriginalIndex()).containsEntry(0, 1);

        // DATE_RANGE [null, null] -> no filter
        FilterValueResolver.Resolved unbounded = resolver.resolve(dashboard, chart1, List.of(
                new DashboardRequests.FilterValueInput("f-date", nodes("[null, null]"))));
        assertThat(unbounded.extraFilters()).isEmpty();
    }

    @Test
    void preservesBigDecimalPrecisionForNumericSelectValues() {
        FilterValueResolver.Resolved resolved = resolver.resolve(dashboard, chart1, List.of(
                new DashboardRequests.FilterValueInput("f-cat", nodes("[299.50, 100]"))));
        List<Object> values = resolved.extraFilters().getFirst().values();
        assertThat(values).hasSize(2);
        assertThat(values.get(0)).isInstanceOf(BigDecimal.class);
        assertThat((BigDecimal) values.get(0)).isEqualByComparingTo("299.50");
        assertThat(values.get(1)).isEqualTo(100L);
    }

    @Test
    void rejectsInvalidSelectAndDateRangeValueShapes() {
        // Single SELECT with 2 values -> SIZE
        assertFieldError(
                () -> resolver.resolve(dashboard, chart1, List.of(
                        new DashboardRequests.FilterValueInput("f-region", nodes("[\"华东\", \"华北\"]")))),
                "filterValues[0].values", FieldErrorItem.SIZE);

        // SELECT with null or object -> TYPE_MISMATCH
        assertFieldError(
                () -> resolver.resolve(dashboard, chart1, List.of(
                        new DashboardRequests.FilterValueInput("f-cat", nodes("[\"外设\", null]")))),
                "filterValues[0].values[1]", FieldErrorItem.TYPE_MISMATCH);
        assertFieldError(
                () -> resolver.resolve(dashboard, chart1, List.of(
                        new DashboardRequests.FilterValueInput("f-region", nodes("[{\"a\":1}]")))),
                "filterValues[0].values[0]", FieldErrorItem.TYPE_MISMATCH);

        // DATE_RANGE with 1 value -> SIZE
        assertFieldError(
                () -> resolver.resolve(dashboard, chart1, List.of(
                        new DashboardRequests.FilterValueInput("f-date", nodes("[\"2025-01-01\"]")))),
                "filterValues[0].values", FieldErrorItem.SIZE);

        // DATE_RANGE with invalid date -> TYPE_MISMATCH at exact index
        assertFieldError(
                () -> resolver.resolve(dashboard, chart1, List.of(
                        new DashboardRequests.FilterValueInput("f-date", nodes("[\"2025-01-01\", \"2025-02-30\"]")))),
                "filterValues[0].values[1]", FieldErrorItem.TYPE_MISMATCH);
    }

    @Test
    void translatesExtraFilterExceptionToExactFieldErrorPaths() {
        FilterValueResolver.Resolved resolved = new FilterValueResolver.Resolved(List.of(), List.of(), List.of(), Map.of(2, 1));

        ValidationFailedException typeMismatch = resolver.translate(
                new ExtraFilterException(1, 0, ChartSpecErrorReason.VALUE_TYPE_MISMATCH, "值应为整数"), resolved);
        assertThat(typeMismatch.fieldErrors()).containsExactly(
                new FieldErrorItem("filterValues[1].values[0]", FieldErrorItem.TYPE_MISMATCH, "值应为整数"));

        // LTE mapped index 0 back to original values[1]
        ValidationFailedException lteMapped = resolver.translate(
                new ExtraFilterException(2, 0, ChartSpecErrorReason.VALUE_TYPE_MISMATCH, "日期错误"), resolved);
        assertThat(lteMapped.fieldErrors()).containsExactly(
                new FieldErrorItem("filterValues[2].values[1]", FieldErrorItem.TYPE_MISMATCH, "日期错误"));

        ValidationFailedException countErr = resolver.translate(
                new ExtraFilterException(0, null, ChartSpecErrorReason.VALUE_COUNT, "个数不对"), resolved);
        assertThat(countErr.fieldErrors()).containsExactly(
                new FieldErrorItem("filterValues[0].values", FieldErrorItem.SIZE, "个数不对"));

        ValidationFailedException fieldGone = resolver.translate(
                new ExtraFilterException(0, null, ChartSpecErrorReason.FIELD_NOT_FOUND, "字段不存在"), resolved);
        assertThat(fieldGone.fieldErrors()).containsExactly(
                new FieldErrorItem("filterValues[0].filterId", DashboardValidator.NOT_FOUND, "字段不存在"));
    }

    private static List<JsonNode> nodes(String jsonArray) {
        return JSON.readTree(jsonArray).valueStream().toList();
    }

    private static void assertFieldError(Runnable call, String expectedField, String expectedCode) {
        assertThatThrownBy(call::run)
                .isInstanceOf(ValidationFailedException.class)
                .satisfies(ex -> {
                    ValidationFailedException v = (ValidationFailedException) ex;
                    assertThat(v.fieldErrors()).hasSize(1);
                    assertThat(v.fieldErrors().getFirst().field()).isEqualTo(expectedField);
                    assertThat(v.fieldErrors().getFirst().code()).isEqualTo(expectedCode);
                });
    }
}
