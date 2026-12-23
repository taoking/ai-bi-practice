package org.aibi.dashboard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.aibi.chart.api.ChartDirectory;
import org.aibi.chart.api.ChartSummary;
import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.common.type.DataType;
import org.aibi.query.result.Aggregation;
import org.aibi.query.spec.ChartType;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.query.spi.FieldRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Unit tests for {@link DashboardValidator}: 12-column grid layout checks, duplicate / missing charts, filter ID
 * uniqueness, dataset &amp; field existence, field type compatibility (UNKNOWN / BOOLEAN multiple / SELECT /
 * DATE_RANGE), {@code excludedChartIds} membership, and {@code defaultValues} validation &amp; normalisation.
 */
class DashboardValidatorTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private ChartDirectory charts;
    private DatasetLookup datasets;
    private DashboardValidator validator;

    private DatasetLookup.Dataset salesDataset;

    @BeforeEach
    void setUp() {
        charts = mock(ChartDirectory.class);
        datasets = mock(DatasetLookup.class);
        validator = new DashboardValidator(charts, datasets);

        salesDataset = new DatasetLookup.Dataset(10L, 1L, DatasetKind.TABLE, "sample", "sales_orders", null, List.of(
                new DatasetLookup.Field(101L, "region", 1, DataType.STRING, false, "区域", FieldRole.DIMENSION, null, false),
                new DatasetLookup.Field(102L, "quantity", 2, DataType.INTEGER, false, "数量", FieldRole.MEASURE, Aggregation.SUM, false),
                new DatasetLookup.Field(103L, "amount", 3, DataType.DECIMAL, false, "金额", FieldRole.MEASURE, Aggregation.SUM, false),
                new DatasetLookup.Field(104L, "is_paid", 4, DataType.BOOLEAN, false, "已支付", FieldRole.DIMENSION, null, false),
                new DatasetLookup.Field(105L, "order_date", 5, DataType.DATE, false, "下单日期", FieldRole.DIMENSION, null, false),
                new DatasetLookup.Field(106L, "order_time", 6, DataType.DATETIME, false, "下单时间", FieldRole.DIMENSION, null, false),
                new DatasetLookup.Field(107L, "raw_json", 7, DataType.UNKNOWN, false, "原始JSON", FieldRole.DIMENSION, null, true)));

        when(datasets.find(10L)).thenReturn(Optional.of(salesDataset));
        when(charts.findSummaries(anyCollection())).thenReturn(Map.of(
                1L, new ChartSummary(1L, "图1", ChartType.BAR, 10L, 5L),
                2L, new ChartSummary(2L, "图2", ChartType.KPI, 10L, 5L)));
    }

    @Test
    void validatesAndNormalizesValidLayoutAndFilters() {
        List<DashboardRequests.LayoutItemInput> layout = List.of(
                new DashboardRequests.LayoutItemInput(1L, 0, 0, 6, 4, null),
                new DashboardRequests.LayoutItemInput(2L, 6, 0, 6, 4, null));
        List<DashboardRequests.FilterInput> filters = List.of(
                new DashboardRequests.FilterInput("f-region", "  区域  ", DashboardFilterType.SELECT, true, 10L, 101L,
                        List.of(2L, 2L), nodes("[\"华东\", \"华北\"]")),
                new DashboardRequests.FilterInput("f-paid", "是否支付", DashboardFilterType.SELECT, false, 10L, 104L,
                        null, nodes("[true]")),
                new DashboardRequests.FilterInput("f-amount", "金额", DashboardFilterType.SELECT, true, 10L, 103L,
                        List.of(), nodes("[299.50, 100]")),
                new DashboardRequests.FilterInput("f-date", "日期", DashboardFilterType.DATE_RANGE, true, 10L, 106L,
                        List.of(), nodes("[\"2025-12-29\", null]")));

        DashboardValidator.Validated validated = validator.validate(layout, filters);

        assertThat(validated.layout()).containsExactly(
                new DashboardLayoutItem(1L, 0, 0, 6, 4),
                new DashboardLayoutItem(2L, 6, 0, 6, 4));
        assertThat(validated.filters()).hasSize(4);

        DashboardFilter fRegion = validated.filters().get(0);
        assertThat(fRegion.name()).isEqualTo("区域");
        assertThat(fRegion.multiple()).isTrue();
        assertThat(fRegion.excludedChartIds()).containsExactly(2L);
        assertThat(fRegion.defaultValues()).containsExactly("华东", "华北");

        DashboardFilter fAmount = validated.filters().get(2);
        assertThat(fAmount.defaultValues()).hasSize(2);
        assertThat(fAmount.defaultValues().get(0)).isInstanceOf(BigDecimal.class);
        assertThat((BigDecimal) fAmount.defaultValues().get(0)).isEqualByComparingTo("299.50");
        assertThat(fAmount.defaultValues().get(1)).isEqualTo(100L);

        // DATE_RANGE always normalizes multiple to false and preserves null open-ended bound.
        DashboardFilter fDate = validated.filters().get(3);
        assertThat(fDate.multiple()).isFalse();
        assertThat(fDate.defaultValues()).containsExactly("2025-12-29", null);
    }

    @Test
    void rejectsGridOverflowDuplicateChartAndMissingChart() {
        when(charts.findSummaries(anyCollection())).thenReturn(Map.of(
                1L, new ChartSummary(1L, "图1", ChartType.BAR, 10L, 5L)));

        // x + w = 13 > 12
        assertFieldError(
                () -> validator.validate(List.of(new DashboardRequests.LayoutItemInput(1L, 7, 0, 6, 4, null)), List.of()),
                "layout[0].w", FieldErrorItem.RANGE);

        // duplicate chartId
        assertFieldError(
                () -> validator.validate(List.of(
                        new DashboardRequests.LayoutItemInput(1L, 0, 0, 6, 4, null),
                        new DashboardRequests.LayoutItemInput(1L, 6, 0, 6, 4, null)), List.of()),
                "layout[1].chartId", DashboardValidator.DUPLICATE);

        // missing chartId
        assertFieldError(
                () -> validator.validate(List.of(new DashboardRequests.LayoutItemInput(99L, 0, 0, 6, 4, null)), List.of()),
                "layout[0].chartId", DashboardValidator.NOT_FOUND);
    }

    /** In the contract but not implemented yet (CR-006): refused, not dropped. */
    @Test
    void rejectsACrossFilterOnAnyLayoutItem() {
        when(charts.findSummaries(anyCollection())).thenReturn(Map.of(
                1L, new ChartSummary(1L, "图1", ChartType.BAR, 10L, 5L),
                2L, new ChartSummary(2L, "图2", ChartType.BAR, 10L, 5L)));
        DashboardRequests.LayoutCrossFilterInput crossFilter = new DashboardRequests.LayoutCrossFilterInput(
                List.of(new DashboardRequests.CrossFilterFieldInput(101L, null)), null, null);

        assertFieldError(
                () -> validator.validate(List.of(
                        new DashboardRequests.LayoutItemInput(1L, 0, 0, 6, 4, null),
                        new DashboardRequests.LayoutItemInput(2L, 6, 0, 6, 4, crossFilter)), List.of()),
                "layout[1].crossFilter", FieldErrorItem.INVALID_VALUE);
    }

    @Test
    void rejectsDuplicateFilterIdMissingDatasetOrFieldAndIncompatibleTypes() {
        List<DashboardRequests.LayoutItemInput> layout = List.of(new DashboardRequests.LayoutItemInput(1L, 0, 0, 6, 4, null));

        // duplicate filter id
        assertFieldError(() -> validator.validate(layout, List.of(
                new DashboardRequests.FilterInput("f1", "A", DashboardFilterType.SELECT, false, 10L, 101L, null, null),
                new DashboardRequests.FilterInput("f1", "B", DashboardFilterType.SELECT, false, 10L, 101L, null, null))),
                "filters[1].id", DashboardValidator.DUPLICATE);

        // missing dataset
        assertFieldError(() -> validator.validate(layout, List.of(
                new DashboardRequests.FilterInput("f1", "A", DashboardFilterType.SELECT, false, 999L, 101L, null, null))),
                "filters[0].datasetId", DashboardValidator.NOT_FOUND);

        // field not in dataset
        assertFieldError(() -> validator.validate(layout, List.of(
                new DashboardRequests.FilterInput("f1", "A", DashboardFilterType.SELECT, false, 10L, 999L, null, null))),
                "filters[0].fieldId", DashboardValidator.NOT_FOUND);

        // UNKNOWN field forbidden
        assertFieldError(() -> validator.validate(layout, List.of(
                new DashboardRequests.FilterInput("f1", "A", DashboardFilterType.SELECT, false, 10L, 107L, null, null))),
                "filters[0].fieldId", FieldErrorItem.TYPE_MISMATCH);

        // SELECT on DATE / DATETIME forbidden
        assertFieldError(() -> validator.validate(layout, List.of(
                new DashboardRequests.FilterInput("f1", "A", DashboardFilterType.SELECT, false, 10L, 105L, null, null))),
                "filters[0].type", FieldErrorItem.TYPE_MISMATCH);

        // DATE_RANGE on STRING forbidden
        assertFieldError(() -> validator.validate(layout, List.of(
                new DashboardRequests.FilterInput("f1", "A", DashboardFilterType.DATE_RANGE, false, 10L, 101L, null, null))),
                "filters[0].type", FieldErrorItem.TYPE_MISMATCH);

        // BOOLEAN with multiple=true forbidden (openapi DashboardFilter)
        assertFieldError(() -> validator.validate(layout, List.of(
                new DashboardRequests.FilterInput("f1", "A", DashboardFilterType.SELECT, true, 10L, 104L, null, null))),
                "filters[0].multiple", FieldErrorItem.TYPE_MISMATCH);

        // excludedChartIds must be in layout
        assertFieldError(() -> validator.validate(layout, List.of(
                new DashboardRequests.FilterInput("f1", "A", DashboardFilterType.SELECT, false, 10L, 101L, List.of(2L), null))),
                "filters[0].excludedChartIds[0]", DashboardValidator.NOT_FOUND);
    }

    @Test
    void validatesDefaultValuesForSelectAndDateRange() {
        List<DashboardRequests.LayoutItemInput> layout = List.of(new DashboardRequests.LayoutItemInput(1L, 0, 0, 6, 4, null));

        // single SELECT with 2 defaults -> SIZE
        assertFieldError(() -> validator.validate(layout, List.of(
                new DashboardRequests.FilterInput("f1", "A", DashboardFilterType.SELECT, false, 10L, 101L, null,
                        nodes("[\"华东\", \"华北\"]")))),
                "filters[0].defaultValues", FieldErrorItem.SIZE);

        // SELECT with null element -> TYPE_MISMATCH
        assertFieldError(() -> validator.validate(layout, List.of(
                new DashboardRequests.FilterInput("f1", "A", DashboardFilterType.SELECT, true, 10L, 101L, null,
                        nodes("[null]")))),
                "filters[0].defaultValues[0]", FieldErrorItem.TYPE_MISMATCH);

        // STRING SELECT with NUL character -> INVALID_VALUE (prevents PG jsonb 22P05 500)
        assertFieldError(() -> validator.validate(layout, List.of(
                new DashboardRequests.FilterInput("f1", "A", DashboardFilterType.SELECT, true, 10L, 101L, null,
                        nodes("[\"华东\", \"bad\\u0000val\"]")))),
                "filters[0].defaultValues[1]", FieldErrorItem.INVALID_VALUE);

        // INTEGER SELECT with decimal default -> TYPE_MISMATCH
        assertFieldError(() -> validator.validate(layout, List.of(
                new DashboardRequests.FilterInput("f1", "A", DashboardFilterType.SELECT, false, 10L, 102L, null,
                        nodes("[3.14]")))),
                "filters[0].defaultValues[0]", FieldErrorItem.TYPE_MISMATCH);

        // DATE_RANGE with 1 element -> SIZE
        assertFieldError(() -> validator.validate(layout, List.of(
                new DashboardRequests.FilterInput("f1", "日期", DashboardFilterType.DATE_RANGE, false, 10L, 105L, null,
                        nodes("[\"2025-01-01\"]")))),
                "filters[0].defaultValues", FieldErrorItem.SIZE);

        // DATE_RANGE with invalid calendar date -> TYPE_MISMATCH
        assertFieldError(() -> validator.validate(layout, List.of(
                new DashboardRequests.FilterInput("f1", "日期", DashboardFilterType.DATE_RANGE, false, 10L, 105L, null,
                        nodes("[\"2025-02-30\", \"2025-03-01\"]")))),
                "filters[0].defaultValues[0]", FieldErrorItem.TYPE_MISMATCH);

        // DATE_RANGE with DATETIME timestamp (must be YYYY-MM-DD only) -> TYPE_MISMATCH
        assertFieldError(() -> validator.validate(layout, List.of(
                new DashboardRequests.FilterInput("f1", "时间", DashboardFilterType.DATE_RANGE, false, 10L, 106L, null,
                        nodes("[\"2025-01-01\", \"2025-01-02T00:00:00\"]")))),
                "filters[0].defaultValues[1]", FieldErrorItem.TYPE_MISMATCH);

        // DATE_RANGE [null, null] is valid (both ends unbounded)
        DashboardValidator.Validated open = validator.validate(layout, List.of(
                new DashboardRequests.FilterInput("f1", "日期", DashboardFilterType.DATE_RANGE, false, 10L, 105L, null,
                        nodes("[null, null]"))));
        assertThat(open.filters().getFirst().defaultValues()).containsExactly(null, null);
    }

    private static List<JsonNode> nodes(String jsonArray) {
        JsonNode arr = JSON.readTree(jsonArray);
        return arr.valueStream().toList();
    }

    private static void assertFieldError(Runnable call, String expectedField, String expectedCode) {
        assertThatThrownBy(call::run)
                .isInstanceOf(ValidationFailedException.class)
                .satisfies(ex -> {
                    ValidationFailedException v = (ValidationFailedException) ex;
                    assertThat(v.fieldErrors()).anySatisfy(item -> {
                        assertThat(item.field()).isEqualTo(expectedField);
                        assertThat(item.code()).isEqualTo(expectedCode);
                    });
                });
    }
}
