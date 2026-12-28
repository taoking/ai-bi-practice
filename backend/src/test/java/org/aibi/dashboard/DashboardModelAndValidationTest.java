package org.aibi.dashboard;

import static org.aibi.common.security.ResourceVisibility.ALL_USERS;
import static org.aibi.common.security.ResourceVisibility.SPECIFIC_USERS;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.aibi.chart.api.ChartSummary;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.spec.ChartSpec;
import org.aibi.query.spec.ChartType;
import org.junit.jupiter.api.Test;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Unit tests for dashboard JSONB wrappers ({@link DashboardLayoutJson}, {@link DashboardFiltersJson}),
 * {@link DashboardSort}, and Bean Validation constraints on {@link DashboardRequests}.
 */
class DashboardModelAndValidationTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Validator VALIDATOR = Validation.buildDefaultValidatorFactory().getValidator();

    @Test
    void jsonbWrappersRoundTripLayoutAndFiltersIncludingNullDateBounds() {
        DashboardLayoutJson layout = new DashboardLayoutJson(List.of(
                new DashboardLayoutItem(12L, 0, 0, 6, 4, null),
                new DashboardLayoutItem(15L, 6, 0, 6, 8, null)));
        String layoutJson = JSON.writeValueAsString(layout);
        assertThat(JSON.readTree(layoutJson).isArray()).isTrue();
        assertThat(JSON.readValue(layoutJson, DashboardLayoutJson.class)).isEqualTo(layout);

        List<Object> openEnd = Arrays.asList("2025-12-29", null);
        DashboardFiltersJson filters = new DashboardFiltersJson(List.of(
                new DashboardFilter("f-region", "区域", DashboardFilterType.SELECT, true, 5L, 41L,
                        List.of(15L), List.of("华东")),
                new DashboardFilter("f-date", "日期", DashboardFilterType.DATE_RANGE, false, 5L, 42L,
                        List.of(), openEnd)));
        String filtersJson = JSON.writeValueAsString(filters);
        assertThat(JSON.readTree(filtersJson).isArray()).isTrue();
        DashboardFiltersJson roundTripped = JSON.readValue(filtersJson, DashboardFiltersJson.class);
        assertThat(roundTripped).isEqualTo(filters);
        assertThat(roundTripped.items().get(1).defaultValues()).containsExactly("2025-12-29", null);
    }

    @Test
    void aStoredLayoutWithoutCrossFilterIsReadAndAnsweredAsNull() {
        DashboardLayoutJson stored = JSON.readValue("[{\"chartId\": 12, \"x\": 0, \"y\": 1, \"w\": 6, \"h\": 4}]",
                DashboardLayoutJson.class);

        assertThat(stored.items()).containsExactly(new DashboardLayoutItem(12L, 0, 1, 6, 4, null));
        DashboardResponse response = DashboardResponse.from(new Dashboard(1L, "看板", null, stored,
                new DashboardFiltersJson(List.of()), ALL_USERS, 10L, 0L, Instant.EPOCH, Instant.EPOCH), List.of(), List.of(),
                null, null, Set.of(12L), Map.of(), id -> true);
        assertThat(JSON.readTree(JSON.writeValueAsString(response)).get("layout")).isEqualTo(JSON.readTree(
                "[{\"chartId\": 12, \"x\": 0, \"y\": 1, \"w\": 6, \"h\": 4, \"crossFilter\": null}]"));
    }

    /** 数据模型 §5.2: the stored JSON has no {@code stale}, the response always does. */
    @Test
    void aCrossFilterIsStoredWithoutStaleAndAnsweredWithIt() {
        DashboardLayoutJson layout = new DashboardLayoutJson(List.of(new DashboardLayoutItem(12L, 0, 0, 6, 4,
                new DashboardLayoutItem.CrossFilter(List.of(new ChartSpec.Dimension(41L, null),
                        new ChartSpec.Dimension(43L, TimeGrain.MONTH)), List.of(15L)))));
        String crossFilter = "\"fields\": [{\"fieldId\": 41}, {\"fieldId\": 43, \"timeGrain\": \"MONTH\"}], "
                + "\"excludedChartIds\": [15]";

        String stored = JSON.writeValueAsString(layout);
        assertThat(JSON.readTree(stored).at("/0/crossFilter")).isEqualTo(JSON.readTree("{" + crossFilter + "}"));
        assertThat(JSON.readValue(stored, DashboardLayoutJson.class)).isEqualTo(layout);

        Dashboard dashboard = new Dashboard(1L, "看板", null, layout, new DashboardFiltersJson(List.of()), ALL_USERS,
                10L, 0L, Instant.EPOCH, Instant.EPOCH);
        for (boolean stale : new boolean[]{false, true}) {
            Set<ChartSpec.Dimension> current = stale
                    ? Set.of()
                    : Set.copyOf(layout.items().getFirst().crossFilter().fields());
            DashboardResponse response = DashboardResponse.from(dashboard, List.of(), List.of(), null, null, Set.of(12L),
                    Map.of(12L, new CrossFilterFields.Source(5L, current)), id -> true);
            assertThat(JSON.readTree(JSON.writeValueAsString(response)).at("/layout/0/crossFilter"))
                    .isEqualTo(JSON.readTree("{" + crossFilter + ", \"stale\": " + stale + "}"));
        }
    }

    /** openapi {@code DashboardChartSummary}: the masked keys are there, as {@code null}; the visibility is not. */
    @Test
    void aHiddenChartIsAnsweredWithItsPositionAndOwnerOnly() {
        ChartSummary chart = new ChartSummary(12L, "薪资", ChartType.BAR, 5L, SPECIFIC_USERS, 9L);
        Dashboard dashboard = new Dashboard(1L, "看板", null, new DashboardLayoutJson(List.of(new DashboardLayoutItem(12L,
                1, 2, 6, 4, new DashboardLayoutItem.CrossFilter(List.of(new ChartSpec.Dimension(41L, null)),
                        List.of(15L))))), new DashboardFiltersJson(List.of()), ALL_USERS, 10L, 0L, Instant.EPOCH,
                Instant.EPOCH);

        JsonNode hidden = JSON.readTree(JSON.writeValueAsString(DashboardResponse.from(dashboard, List.of(),
                List.of(DashboardResponse.ChartSummaryItem.from(chart, "王五", false, true)), null, null, Set.of(),
                Map.of(), id -> false)));
        assertThat(hidden.at("/layout/0")).isEqualTo(JSON.readTree(
                "{\"chartId\": 12, \"x\": 1, \"y\": 2, \"w\": 6, \"h\": 4, \"crossFilter\": null}"));
        assertThat(hidden.at("/charts/0")).isEqualTo(JSON.readTree("{\"id\": 12, \"accessible\": false, \"name\": null, "
                + "\"chartType\": null, \"datasetId\": null, \"ownerId\": 9, \"ownerName\": \"王五\"}"));

        assertThat(JSON.readTree(JSON.writeValueAsString(DashboardResponse.ChartSummaryItem.from(chart, "王五", true, true))))
                .isEqualTo(JSON.readTree("{\"id\": 12, \"accessible\": true, \"visibility\": \"SPECIFIC_USERS\", "
                        + "\"name\": \"薪资\", \"chartType\": \"BAR\", \"datasetId\": 5, \"ownerId\": 9, "
                        + "\"ownerName\": \"王五\"}"));
    }

    /** openapi {@code CrossFilterSelection.value}: required, and JSON {@code null} is a value. */
    @Test
    void aCrossFilterValueMayBeNullButNotMissing() {
        String selection = "{\"crossFilters\": [{\"sourceChartId\": 2, \"selections\": [{\"fieldId\": 41%s}]}]}";

        assertThat(VALIDATOR.validate(
                JSON.readValue(selection.formatted(", \"value\": null"), DashboardRequests.ChartData.class))).isEmpty();
        assertThat(VALIDATOR.validate(JSON.readValue(selection.formatted(""), DashboardRequests.ChartData.class)))
                .extracting(v -> v.getPropertyPath().toString())
                .containsExactly("crossFilters[0].selections[0].value");
    }

    @Test
    void sortWhitelistMatchesOpenApiContract() {
        assertThat(Arrays.stream(DashboardSort.values()).map(DashboardSort::apiName).toList())
                .containsExactly("name", "createdAt", "updatedAt");
        assertThat(Arrays.stream(DashboardSort.values()).map(DashboardSort::column).toList())
                .containsExactly("name", "created_at", "updated_at");
    }

    @Test
    void requestBeanValidationEnforcesGridBoundsListLimitsAndRequiredFields() {
        // Create allows omitted layout & filters
        assertThat(VALIDATOR.validate(new DashboardRequests.Create("看板", null, null, null))).isEmpty();

        // Update requires layout, filters, version
        Set<ConstraintViolation<DashboardRequests.Update>> missing = VALIDATOR.validate(
                new DashboardRequests.Update("看板", null, null, null, null));
        assertThat(missing).extracting(v -> v.getPropertyPath().toString())
                .containsExactlyInAnyOrder("layout", "filters", "version");

        // LayoutItem bounds: x in 0..10, y in 0..1000, w in 2..12, h in 2..24
        Set<ConstraintViolation<DashboardRequests.LayoutItemInput>> badGrid = VALIDATOR.validate(
                new DashboardRequests.LayoutItemInput(0L, 11, 1001, 1, 25, null));
        assertThat(badGrid).extracting(v -> v.getPropertyPath().toString())
                .containsExactlyInAnyOrder("chartId", "x", "y", "w", "h");

        // At most 50 layout items and 10 filters
        DashboardRequests.LayoutItemInput validCard = new DashboardRequests.LayoutItemInput(1L, 0, 0, 6, 4, null);
        DashboardRequests.FilterInput validFilter = new DashboardRequests.FilterInput(
                "f_1-a", "区域", DashboardFilterType.SELECT, false, 1L, 1L, List.of(), List.of());
        assertThat(VALIDATOR.validate(new DashboardRequests.Create(
                "大看板", null, Collections.nCopies(51, validCard), Collections.nCopies(11, validFilter))))
                .extracting(v -> v.getPropertyPath().toString())
                .containsExactlyInAnyOrder("layout", "filters");

        // Filter ID pattern rejects invalid characters and blank strings
        DashboardRequests.FilterInput badFilterId = new DashboardRequests.FilterInput(
                "bad id!", "区域", DashboardFilterType.SELECT, false, 1L, 1L, null, null);
        assertThat(VALIDATOR.validate(badFilterId))
                .extracting(v -> v.getPropertyPath().toString())
                .containsExactly("id");

        // ChartData allows omitted filterValues; FilterValueInput requires filterId and values
        assertThat(VALIDATOR.validate(new DashboardRequests.ChartData(null, null))).isEmpty();
        assertThat(VALIDATOR.validate(new DashboardRequests.FilterValueInput("f-1", List.<JsonNode>of()))).isEmpty();
        assertThat(VALIDATOR.validate(new DashboardRequests.FilterValueInput("bad!", null)))
                .extracting(v -> v.getPropertyPath().toString())
                .containsExactlyInAnyOrder("filterId", "values");
    }
}
