package org.aibi.dashboard;

import static org.aibi.common.security.ResourceVisibility.ALL_USERS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.aibi.chart.api.ChartDirectory;
import org.aibi.chart.api.ChartSnapshot;
import org.aibi.chart.api.ChartSummary;
import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.aibi.common.type.DataType;
import org.aibi.dataset.api.DatasetDirectory;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.spec.ChartSpec;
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
 * DATE_RANGE), {@code excludedChartIds} membership, {@code defaultValues} validation &amp; normalisation, and cross
 * filter configuration (US-64).
 */
class DashboardValidatorTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** Needs no grant, so {@link DashboardValidatorAccessTest} covers those checks and this class the others. */
    private static final CurrentUser ADMIN = new CurrentUser(1L, Role.ADMIN);

    private ChartDirectory charts;
    private DatasetLookup datasets;
    private DatasetDirectory directory;
    private DashboardValidator validator;

    private DatasetLookup.Dataset salesDataset;

    @BeforeEach
    void setUp() {
        charts = mock(ChartDirectory.class);
        datasets = mock(DatasetLookup.class);
        directory = mock(DatasetDirectory.class);
        validator = new DashboardValidator(charts, datasets, directory, new CrossFilterFields(charts, datasets));

        salesDataset = new DatasetLookup.Dataset(10L, 1L, DatasetKind.TABLE, "sample", "sales_orders", null, List.of(
                new DatasetLookup.Field(101L, "region", 1, DataType.STRING, false, "区域", FieldRole.DIMENSION, null, false),
                new DatasetLookup.Field(102L, "quantity", 2, DataType.INTEGER, false, "数量", FieldRole.MEASURE, Aggregation.SUM, false),
                new DatasetLookup.Field(103L, "amount", 3, DataType.DECIMAL, false, "金额", FieldRole.MEASURE, Aggregation.SUM, false),
                new DatasetLookup.Field(104L, "is_paid", 4, DataType.BOOLEAN, false, "已支付", FieldRole.DIMENSION, null, false),
                new DatasetLookup.Field(105L, "order_date", 5, DataType.DATE, false, "下单日期", FieldRole.DIMENSION, null, false),
                new DatasetLookup.Field(106L, "order_time", 6, DataType.DATETIME, false, "下单时间", FieldRole.DIMENSION, null, false),
                new DatasetLookup.Field(107L, "raw_json", 7, DataType.UNKNOWN, false, "原始JSON", FieldRole.DIMENSION, null, true)));

        when(datasets.find(10L)).thenReturn(Optional.of(salesDataset));
        when(charts.findVisibleIds(any(), anyCollection())).thenAnswer(
                call -> Set.copyOf(call.<Collection<Long>>getArgument(1)));
        when(charts.findSummaries(anyCollection())).thenReturn(Map.of(
                1L, new ChartSummary(1L, "图1", ChartType.BAR, 10L, ALL_USERS, 5L),
                2L, new ChartSummary(2L, "图2", ChartType.KPI, 10L, ALL_USERS, 5L)));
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

        DashboardValidator.Validated validated = validate(layout, filters);

        assertThat(validated.layout()).containsExactly(
                new DashboardLayoutItem(1L, 0, 0, 6, 4, null),
                new DashboardLayoutItem(2L, 6, 0, 6, 4, null));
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
                1L, new ChartSummary(1L, "图1", ChartType.BAR, 10L, ALL_USERS, 5L)));

        // x + w = 13 > 12
        assertFieldError(
                () -> validate(List.of(new DashboardRequests.LayoutItemInput(1L, 7, 0, 6, 4, null)), List.of()),
                "layout[0].w", FieldErrorItem.RANGE);

        // duplicate chartId
        assertFieldError(
                () -> validate(List.of(
                        new DashboardRequests.LayoutItemInput(1L, 0, 0, 6, 4, null),
                        new DashboardRequests.LayoutItemInput(1L, 6, 0, 6, 4, null)), List.of()),
                "layout[1].chartId", DashboardValidator.DUPLICATE);

        // missing chartId
        assertFieldError(
                () -> validate(List.of(new DashboardRequests.LayoutItemInput(99L, 0, 0, 6, 4, null)), List.of()),
                "layout[0].chartId", DashboardValidator.NOT_FOUND);
    }

    @Test
    void keepsACrossFilterWithTheCurrentFieldsInAnyOrderAndDeduplicatesExclusions() {
        currentDimensions("{\"fieldId\": 105, \"timeGrain\": \"MONTH\"}", "{\"fieldId\": 101}");

        DashboardValidator.Validated validated = validate(layoutWith(new DashboardRequests.LayoutCrossFilterInput(
                List.of(field(101L, null), field(105L, TimeGrain.MONTH)), List.of(2L, 2L), true)), List.of());

        assertThat(validated.layout()).containsExactly(
                new DashboardLayoutItem(1L, 0, 0, 6, 4, new DashboardLayoutItem.CrossFilter(
                        List.of(new ChartSpec.Dimension(101L, null), new ChartSpec.Dimension(105L, TimeGrain.MONTH)),
                        List.of(2L))),
                new DashboardLayoutItem(2L, 6, 0, 6, 4, null));
        assertThat(validated.crossFilterSources()).containsOnlyKeys(1L);
        assertThat(CrossFilterFields.isStale(validated.layout().getFirst(), validated.crossFilterSources())).isFalse();
    }

    @Test
    void rejectsCrossFilterFieldsThatAreNeitherCurrentNorStored() {
        currentDimensions("{\"fieldId\": 105, \"timeGrain\": \"MONTH\"}", "{\"fieldId\": 101}");
        String fields = "layout[0].crossFilter.fields";

        for (List<DashboardRequests.CrossFilterFieldInput> wrong : List.of(
                List.of(field(101L, null)),
                List.of(field(101L, null), field(105L, TimeGrain.DAY)),
                List.of(field(101L, null), field(105L, null)),
                List.of(field(101L, null), field(105L, TimeGrain.MONTH), field(102L, null)))) {
            assertOnlyFieldError(() -> validate(layoutWith(crossFilter(wrong)), List.of()), fields,
                    FieldErrorItem.INVALID_VALUE);
        }
        assertOnlyFieldError(() -> validate(layoutWith(crossFilter(List.of(
                field(101L, null), field(105L, TimeGrain.MONTH), field(101L, null)))), List.of()),
                fields + "[2]", DashboardValidator.DUPLICATE);
    }

    /** The owner can move cards while the cross filter is suspended, but only with what was stored for this chart. */
    @Test
    void acceptsTheStoredFieldsAfterTheChartChanged() {
        currentDimensions("{\"fieldId\": 104}");
        DashboardLayoutItem.CrossFilter stored = new DashboardLayoutItem.CrossFilter(
                List.of(new ChartSpec.Dimension(105L, TimeGrain.MONTH), new ChartSpec.Dimension(101L, null)), List.of());
        List<DashboardRequests.LayoutItemInput> layout = layoutWith(
                crossFilter(List.of(field(101L, null), field(105L, TimeGrain.MONTH))));

        DashboardValidator.Validated validated = validator.validate(layout, List.of(),
                List.of(new DashboardLayoutItem(1L, 3, 3, 6, 4, stored)), List.of(), ADMIN);

        assertThat(CrossFilterFields.isStale(validated.layout().getFirst(), validated.crossFilterSources())).isTrue();
        for (DashboardLayoutItem other : List.of(
                new DashboardLayoutItem(1L, 0, 0, 6, 4, null),
                new DashboardLayoutItem(2L, 0, 0, 6, 4, stored),
                new DashboardLayoutItem(1L, 0, 0, 6, 4, new DashboardLayoutItem.CrossFilter(
                        List.of(new ChartSpec.Dimension(101L, null)), List.of())))) {
            assertOnlyFieldError(() -> validator.validate(layout, List.of(), List.of(other), List.of(), ADMIN),
                    "layout[0].crossFilter.fields", FieldErrorItem.INVALID_VALUE);
        }
    }

    @Test
    void rejectsAPivotTableAsCrossFilterSource() {
        when(charts.findSnapshots(anyCollection())).thenReturn(Map.of(1L, new ChartSnapshot(1L, "图1", ChartType.PIVOT,
                10L, ALL_USERS, 5L, JSON.readTree("""
                        {"specVersion": 1, "chartType": "PIVOT", "datasetId": 10, "dimensions": [{"fieldId": 101}],
                         "measures": [{"fieldId": 102, "aggregation": "SUM"}]}"""))));

        assertOnlyFieldError(() -> validate(layoutWith(crossFilter(List.of(field(101L, null)))), List.of()),
                "layout[0].crossFilter.fields", FieldErrorItem.INVALID_VALUE);
    }

    @Test
    void rejectsCrossFilterExclusionsOutsideTheLayoutOrTheSourceItself() {
        currentDimensions("{\"fieldId\": 101}");

        assertOnlyFieldError(() -> validate(layoutWith(new DashboardRequests.LayoutCrossFilterInput(
                List.of(field(101L, null)), List.of(2L, 99L), null)), List.of()),
                "layout[0].crossFilter.excludedChartIds[1]", DashboardValidator.NOT_FOUND);
        assertOnlyFieldError(() -> validate(layoutWith(new DashboardRequests.LayoutCrossFilterInput(
                List.of(field(101L, null)), List.of(1L), null)), List.of()),
                "layout[0].crossFilter.excludedChartIds[0]", FieldErrorItem.INVALID_VALUE);
    }

    @Test
    void aMissingSourceChartIsReportedOnlyAsMissing() {
        when(charts.findSummaries(anyCollection())).thenReturn(Map.of(
                2L, new ChartSummary(2L, "图2", ChartType.KPI, 10L, ALL_USERS, 5L)));

        assertOnlyFieldError(() -> validate(layoutWith(crossFilter(List.of(field(101L, null)))), List.of()),
                "layout[0].chartId", DashboardValidator.NOT_FOUND);
    }

    @Test
    void rejectsDuplicateFilterIdMissingDatasetOrFieldAndIncompatibleTypes() {
        List<DashboardRequests.LayoutItemInput> layout = List.of(new DashboardRequests.LayoutItemInput(1L, 0, 0, 6, 4, null));

        // duplicate filter id
        assertFieldError(() -> validate(layout, List.of(
                new DashboardRequests.FilterInput("f1", "A", DashboardFilterType.SELECT, false, 10L, 101L, null, null),
                new DashboardRequests.FilterInput("f1", "B", DashboardFilterType.SELECT, false, 10L, 101L, null, null))),
                "filters[1].id", DashboardValidator.DUPLICATE);

        // missing dataset
        assertFieldError(() -> validate(layout, List.of(
                new DashboardRequests.FilterInput("f1", "A", DashboardFilterType.SELECT, false, 999L, 101L, null, null))),
                "filters[0].datasetId", DashboardValidator.NOT_FOUND);

        // field not in dataset
        assertFieldError(() -> validate(layout, List.of(
                new DashboardRequests.FilterInput("f1", "A", DashboardFilterType.SELECT, false, 10L, 999L, null, null))),
                "filters[0].fieldId", DashboardValidator.NOT_FOUND);

        // UNKNOWN field forbidden
        assertFieldError(() -> validate(layout, List.of(
                new DashboardRequests.FilterInput("f1", "A", DashboardFilterType.SELECT, false, 10L, 107L, null, null))),
                "filters[0].fieldId", FieldErrorItem.TYPE_MISMATCH);

        // SELECT on DATE / DATETIME forbidden
        assertFieldError(() -> validate(layout, List.of(
                new DashboardRequests.FilterInput("f1", "A", DashboardFilterType.SELECT, false, 10L, 105L, null, null))),
                "filters[0].type", FieldErrorItem.TYPE_MISMATCH);

        // DATE_RANGE on STRING forbidden
        assertFieldError(() -> validate(layout, List.of(
                new DashboardRequests.FilterInput("f1", "A", DashboardFilterType.DATE_RANGE, false, 10L, 101L, null, null))),
                "filters[0].type", FieldErrorItem.TYPE_MISMATCH);

        // BOOLEAN with multiple=true forbidden (openapi DashboardFilter)
        assertFieldError(() -> validate(layout, List.of(
                new DashboardRequests.FilterInput("f1", "A", DashboardFilterType.SELECT, true, 10L, 104L, null, null))),
                "filters[0].multiple", FieldErrorItem.TYPE_MISMATCH);

        // excludedChartIds must be in layout
        assertFieldError(() -> validate(layout, List.of(
                new DashboardRequests.FilterInput("f1", "A", DashboardFilterType.SELECT, false, 10L, 101L, List.of(2L), null))),
                "filters[0].excludedChartIds[0]", DashboardValidator.NOT_FOUND);
    }

    @Test
    void validatesDefaultValuesForSelectAndDateRange() {
        List<DashboardRequests.LayoutItemInput> layout = List.of(new DashboardRequests.LayoutItemInput(1L, 0, 0, 6, 4, null));

        // single SELECT with 2 defaults -> SIZE
        assertFieldError(() -> validate(layout, List.of(
                new DashboardRequests.FilterInput("f1", "A", DashboardFilterType.SELECT, false, 10L, 101L, null,
                        nodes("[\"华东\", \"华北\"]")))),
                "filters[0].defaultValues", FieldErrorItem.SIZE);

        // SELECT with null element -> TYPE_MISMATCH
        assertFieldError(() -> validate(layout, List.of(
                new DashboardRequests.FilterInput("f1", "A", DashboardFilterType.SELECT, true, 10L, 101L, null,
                        nodes("[null]")))),
                "filters[0].defaultValues[0]", FieldErrorItem.TYPE_MISMATCH);

        // STRING SELECT with NUL character -> INVALID_VALUE (prevents PG jsonb 22P05 500)
        assertFieldError(() -> validate(layout, List.of(
                new DashboardRequests.FilterInput("f1", "A", DashboardFilterType.SELECT, true, 10L, 101L, null,
                        nodes("[\"华东\", \"bad\\u0000val\"]")))),
                "filters[0].defaultValues[1]", FieldErrorItem.INVALID_VALUE);

        // INTEGER SELECT with decimal default -> TYPE_MISMATCH
        assertFieldError(() -> validate(layout, List.of(
                new DashboardRequests.FilterInput("f1", "A", DashboardFilterType.SELECT, false, 10L, 102L, null,
                        nodes("[3.14]")))),
                "filters[0].defaultValues[0]", FieldErrorItem.TYPE_MISMATCH);

        // DATE_RANGE with 1 element -> SIZE
        assertFieldError(() -> validate(layout, List.of(
                new DashboardRequests.FilterInput("f1", "日期", DashboardFilterType.DATE_RANGE, false, 10L, 105L, null,
                        nodes("[\"2025-01-01\"]")))),
                "filters[0].defaultValues", FieldErrorItem.SIZE);

        // DATE_RANGE with invalid calendar date -> TYPE_MISMATCH
        assertFieldError(() -> validate(layout, List.of(
                new DashboardRequests.FilterInput("f1", "日期", DashboardFilterType.DATE_RANGE, false, 10L, 105L, null,
                        nodes("[\"2025-02-30\", \"2025-03-01\"]")))),
                "filters[0].defaultValues[0]", FieldErrorItem.TYPE_MISMATCH);

        // DATE_RANGE with DATETIME timestamp (must be YYYY-MM-DD only) -> TYPE_MISMATCH
        assertFieldError(() -> validate(layout, List.of(
                new DashboardRequests.FilterInput("f1", "时间", DashboardFilterType.DATE_RANGE, false, 10L, 106L, null,
                        nodes("[\"2025-01-01\", \"2025-01-02T00:00:00\"]")))),
                "filters[0].defaultValues[1]", FieldErrorItem.TYPE_MISMATCH);

        // DATE_RANGE [null, null] is valid (both ends unbounded)
        DashboardValidator.Validated open = validate(layout, List.of(
                new DashboardRequests.FilterInput("f1", "日期", DashboardFilterType.DATE_RANGE, false, 10L, 105L, null,
                        nodes("[null, null]"))));
        assertThat(open.filters().getFirst().defaultValues()).containsExactly(null, null);
    }

    /** For a new dashboard. */
    private DashboardValidator.Validated validate(List<DashboardRequests.LayoutItemInput> layout,
            List<DashboardRequests.FilterInput> filters) {
        return validator.validate(layout, filters, List.of(), List.of(), ADMIN);
    }

    /** Chart 1 is a summary table with these dimensions. */
    private void currentDimensions(String... dimensions) {
        when(charts.findSnapshots(anyCollection())).thenReturn(Map.of(1L, new ChartSnapshot(1L, "图1", ChartType.TABLE,
                10L, ALL_USERS, 5L, JSON.readTree("""
                        {"specVersion": 1, "chartType": "TABLE", "mode": "AGGREGATE", "datasetId": 10,
                         "dimensions": [%s]}""".formatted(String.join(",", dimensions))))));
    }

    /** Chart 1 with {@code crossFilter} and chart 2 without. */
    private static List<DashboardRequests.LayoutItemInput> layoutWith(
            DashboardRequests.LayoutCrossFilterInput crossFilter) {
        return List.of(new DashboardRequests.LayoutItemInput(1L, 0, 0, 6, 4, crossFilter),
                new DashboardRequests.LayoutItemInput(2L, 6, 0, 6, 4, null));
    }

    private static DashboardRequests.LayoutCrossFilterInput crossFilter(
            List<DashboardRequests.CrossFilterFieldInput> fields) {
        return new DashboardRequests.LayoutCrossFilterInput(fields, null, null);
    }

    private static DashboardRequests.CrossFilterFieldInput field(long id, TimeGrain grain) {
        return new DashboardRequests.CrossFilterFieldInput(id, grain);
    }

    private static void assertOnlyFieldError(Runnable call, String field, String code) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(ValidationFailedException.class,
                e -> assertThat(e.fieldErrors()).extracting(FieldErrorItem::field, FieldErrorItem::code)
                        .containsExactly(tuple(field, code)));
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
