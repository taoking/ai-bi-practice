package org.aibi.dashboard;

import static org.aibi.common.security.ResourceVisibility.ALL_USERS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.aibi.chart.api.ChartDirectory;
import org.aibi.chart.api.ChartSnapshot;
import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.aibi.query.request.ExtraFilter;
import org.aibi.query.request.ExtraFilterException;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.spec.ChartSpec;
import org.aibi.query.spec.ChartSpecErrorReason;
import org.aibi.query.spec.ChartType;
import org.aibi.query.spec.FilterOperator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.json.JsonMapper;

/**
 * Unit tests for {@link CrossFilterResolver}: the four steps of openapi {@code DashboardChartDataRequest.crossFilters}
 * in order, the generated conditions, and where a value refused by the query module is reported.
 */
class CrossFilterResolverTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final long TARGET = 1L;
    private static final long SOURCE = 2L;
    private static final long NOT_ENABLED = 3L;
    private static final long STALE = 4L;
    private static final long EXCLUDING = 5L;
    private static final long OTHER_DATASET = 6L;
    private static final long SECOND_SOURCE = 7L;
    private static final long REGION = 101L;
    private static final long DATE = 105L;
    private static final long NOT_OPENED = 103L;
    private static final ChartSpec.Dimension BY_REGION = new ChartSpec.Dimension(REGION, null);

    private final CrossFilterFields crossFilterFields = mock(CrossFilterFields.class);
    private static final CurrentUser READER = new CurrentUser(9L, Role.VIEWER);

    private final ChartDirectory charts = mock(ChartDirectory.class);
    private final CrossFilterResolver resolver = new CrossFilterResolver(charts, crossFilterFields);
    private final Set<Long> hidden = new HashSet<>();
    private final ChartSnapshot target = new ChartSnapshot(TARGET, "目标图", ChartType.KPI, 10L, ALL_USERS, 2L,
            JSON.readTree("{}"));

    @BeforeEach
    void setUp() {
        currentFields(TimeGrain.MONTH);
        when(charts.findVisibleIds(any(), anyCollection())).thenAnswer(call -> {
            assertThat(call.<CurrentUser>getArgument(0)).isEqualTo(READER);
            Set<Long> visible = new HashSet<>(call.<Collection<Long>>getArgument(1));
            visible.removeAll(hidden);
            return visible;
        });
    }

    @Test
    void nothingSentResolvesToNothing() {
        for (List<DashboardRequests.CrossFilterInput> none : Arrays.asList(null,
                List.<DashboardRequests.CrossFilterInput>of())) {
            assertThat(resolver.resolve(dashboard(TimeGrain.MONTH), target, none, READER))
                    .isEqualTo(new CrossFilterResolver.Resolved(List.of(), List.of(), List.of(), List.of()));
        }
    }

    @Test
    void buildsOneConditionPerSelectionWithIndexesAboveTheFilterValues() {
        CrossFilterResolver.Resolved resolved = resolve(
                input(NOT_ENABLED, selection(NOT_OPENED, null, "1")),
                input(SOURCE, selection(DATE, TimeGrain.MONTH, "\"2026-03-01\""), selection(REGION, null, "\"华东\"")),
                input(SECOND_SOURCE, selection(REGION, null, "null")));

        assertThat(resolved.extraFilters()).containsExactly(
                new ExtraFilter(DATE, FilterOperator.BETWEEN, List.of("2026-03-01", "2026-03-31"), 10),
                new ExtraFilter(REGION, FilterOperator.EQ, List.of("华东"), 11),
                new ExtraFilter(REGION, FilterOperator.IS_NULL, List.of(), 12));
        assertThat(resolved.appliedChartIds()).containsExactly(SOURCE, SECOND_SOURCE);
        assertThat(resolved.ignoredChartIds()).containsExactly(NOT_ENABLED);
        assertThat(resolved.selectionPaths()).containsExactly("crossFilters[1].selections[0]",
                "crossFilters[1].selections[1]", "crossFilters[2].selections[0]");
    }

    /** Step 1, which applies whether or not the source is enabled. */
    @Test
    void refusesASourceNotOnTheDashboardSentTwiceOrTheChartItself() {
        DashboardRequests.CrossFilterInput valid = input(SOURCE, selection(REGION, null, "\"华东\""));

        assertRefused("crossFilters[1].sourceChartId", "NOT_FOUND",
                valid, input(99L, selection(REGION, null, "\"华东\"")));
        assertRefused("crossFilters[1].sourceChartId", "DUPLICATE", valid, valid);
        DashboardRequests.CrossFilterInput ignored = input(NOT_ENABLED, selection(REGION, null, "\"华东\""));
        assertRefused("crossFilters[1].sourceChartId", "DUPLICATE", ignored, ignored);
        assertRefused("crossFilters[0].sourceChartId", "INVALID_VALUE",
                input(TARGET, selection(REGION, null, "\"华东\"")));
    }

    /** Step 2: the selections of an ignored source are not looked at, however wrong. */
    @ParameterizedTest
    @ValueSource(longs = {NOT_ENABLED, STALE, EXCLUDING, OTHER_DATASET})
    void ignoresASourceThatDoesNotApplyWithoutCheckingItsSelections(long source) {
        CrossFilterResolver.Resolved resolved = resolve(
                input(source, selection(REGION, null, "\"华东\""), selection(NOT_OPENED, TimeGrain.DAY, "{}")));

        assertThat(resolved).isEqualTo(new CrossFilterResolver.Resolved(List.of(), List.of(), List.of(source), List.of()));
    }

    /** 按人可见范围设计 §6.3: whatever is configured on it, a hidden source looks like one that is not enabled. */
    @Test
    void ignoresAnInvisibleSourceWithoutLookingAtItsConfiguration() {
        DashboardRequests.CrossFilterInput valid = input(SOURCE, selection(REGION, null, "\"华东\""));
        DashboardRequests.CrossFilterInput wrong = input(SOURCE, selection(NOT_OPENED, TimeGrain.DAY, "{}"));
        DashboardRequests.CrossFilterInput second = input(SECOND_SOURCE, selection(REGION, null, "\"华北\""));
        hidden.add(SOURCE);

        for (DashboardRequests.CrossFilterInput input : List.of(valid, wrong)) {
            clearInvocations(crossFilterFields, charts);
            CrossFilterResolver.Resolved resolved = resolve(input, second);

            assertThat(resolved.ignoredChartIds()).containsExactly(SOURCE);
            assertThat(resolved.appliedChartIds()).containsExactly(SECOND_SOURCE);
            assertThat(resolved.extraFilters())
                    .containsExactly(new ExtraFilter(REGION, FilterOperator.EQ, List.of("华北"), 10));
            // Asked for once, and never loaded.
            verify(charts).findVisibleIds(READER, List.of(SOURCE, SECOND_SOURCE));
            verify(crossFilterFields).load(List.of(SECOND_SOURCE));
        }
        for (long source : new long[]{STALE, EXCLUDING, OTHER_DATASET, NOT_ENABLED}) {
            hidden.add(source);
            assertThat(resolve(input(source, selection(NOT_OPENED, null, "{}")))).isEqualTo(
                    new CrossFilterResolver.Resolved(List.of(), List.of(), List.of(source), List.of()));
        }

        // Step 1 comes before: it says nothing about the chart.
        assertRefused("crossFilters[1].sourceChartId", "DUPLICATE", valid, valid);
        assertRefused("crossFilters[1].sourceChartId", "NOT_FOUND", valid, input(99L, selection(REGION, null, "1")));
        hidden.clear();
        assertThat(resolve(valid).appliedChartIds()).containsExactly(SOURCE);
    }

    /** Step 3 for all selections comes before step 4. */
    @Test
    void refusesFieldsTheOwnerDidNotOpen() {
        assertRefused("crossFilters[0].selections[1].fieldId", "NOT_FOUND",
                input(SOURCE, selection(REGION, null, "{}"), selection(NOT_OPENED, null, "1")));
        // The right field with another grain, or none, is not what was opened.
        for (TimeGrain grain : new TimeGrain[]{TimeGrain.DAY, null}) {
            assertRefused("crossFilters[0].selections[0].fieldId", "NOT_FOUND",
                    input(SOURCE, selection(DATE, grain, "\"2026-03-01\"")));
        }
        assertRefused("crossFilters[0].selections[0].fieldId", "NOT_FOUND",
                input(SOURCE, selection(REGION, TimeGrain.MONTH, "\"2026-03-01\"")));
        assertRefused("crossFilters[0].selections[1].fieldId", "DUPLICATE",
                input(SOURCE, selection(REGION, null, "\"华东\""), selection(REGION, null, "\"华北\"")));
    }

    @ParameterizedTest
    @CsvSource({
            "DAY,2026-03-15,2026-03-15",
            "WEEK,2025-12-29,2026-01-04",
            "MONTH,2024-02-01,2024-02-29",
            "QUARTER,2026-10-01,2026-12-31",
            "YEAR,2026-01-01,2026-12-31",
            // The week of the last day goes on in the year 10000.
            "WEEK,9999-12-27,9999-12-31",
            "MONTH,9999-12-01,9999-12-31",
            "QUARTER,9999-10-01,9999-12-31",
            "YEAR,9999-01-01,9999-12-31",
            "WEEK,0001-01-01,0001-01-07"})
    void aValueWithATimeGrainCoversTheWholePeriod(TimeGrain grain, String first, String last) {
        currentFields(grain);

        assertThat(resolver.resolve(dashboard(grain), target,
                List.of(input(SOURCE, selection(DATE, grain, "\"" + first + "\""))), READER).extraFilters())
                .containsExactly(new ExtraFilter(DATE, FilterOperator.BETWEEN, List.of(first, last), 10));
    }

    @ParameterizedTest
    @CsvSource({"WEEK,2025-12-30", "MONTH,2026-03-02", "QUARTER,2026-02-01", "QUARTER,2026-01-02", "YEAR,2026-02-01"})
    void aValueWithATimeGrainMustBeTheFirstDayOfThePeriod(TimeGrain grain, String value) {
        currentFields(grain);

        assertThatExceptionOfType(ValidationFailedException.class)
                .isThrownBy(() -> resolver.resolve(dashboard(grain), target,
                        List.of(input(SOURCE, selection(DATE, grain, "\"" + value + "\""))), READER))
                .satisfies(e -> assertFieldError(e, "crossFilters[0].selections[0].value", "TYPE_MISMATCH"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"2026-02-30\"", "\"2026-3-01\"", "\"0000-01-01\"", "\"2026-03-01T00:00:00\"", "\"\"",
            "20260301", "true", "{}", "[\"2026-03-01\"]"})
    void aValueWithATimeGrainMustBeARealDate(String value) {
        assertRefused("crossFilters[0].selections[0].value", "TYPE_MISMATCH",
                input(SOURCE, selection(DATE, TimeGrain.MONTH, value)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "[]", "[\"华东\"]"})
    void refusesValuesThatAreNoScalars(String value) {
        assertRefused("crossFilters[0].selections[0].value", "TYPE_MISMATCH",
                input(SOURCE, selection(REGION, null, value)));
    }

    @Test
    void anEmptyPeriodValueMeansIsNull() {
        assertThat(resolve(input(SOURCE, selection(DATE, TimeGrain.MONTH, "null"))).extraFilters())
                .containsExactly(new ExtraFilter(DATE, FilterOperator.IS_NULL, List.of(), 10));
    }

    @ParameterizedTest
    @EnumSource(value = ChartSpecErrorReason.class,
            names = {"VALUE_TYPE_MISMATCH", "OPERATOR_NOT_ALLOWED", "FIELD_NOT_FOUND"})
    void anErrorOfTheQueryModulePointsAtTheSelectionItCameFrom(ChartSpecErrorReason reason) {
        CrossFilterResolver.Resolved resolved = resolve(
                input(SOURCE, selection(REGION, null, "\"华东\"")),
                input(SECOND_SOURCE, selection(REGION, null, "5")));
        ExtraFilterException error = new ExtraFilterException(11, 0, reason, "提示");

        assertThat(CrossFilterResolver.isCrossFilter(error)).isTrue();
        ValidationFailedException translated = resolver.translate(error, resolved);
        if (reason == ChartSpecErrorReason.FIELD_NOT_FOUND) {
            assertFieldError(translated, "crossFilters[1].selections[0].fieldId", "NOT_FOUND");
        } else {
            assertFieldError(translated, "crossFilters[1].selections[0].value", "TYPE_MISMATCH");
        }
        // The last possible item of filterValues is not taken for a cross filter.
        assertThat(CrossFilterResolver.isCrossFilter(
                new ExtraFilterException(DashboardRequests.MAX_FILTERS - 1, 0, reason, "提示"))).isFalse();
    }

    private CrossFilterResolver.Resolved resolve(DashboardRequests.CrossFilterInput... inputs) {
        return resolver.resolve(dashboard(TimeGrain.MONTH), target, List.of(inputs), READER);
    }

    private void assertRefused(String field, String code, DashboardRequests.CrossFilterInput... inputs) {
        assertThatExceptionOfType(ValidationFailedException.class).isThrownBy(() -> resolve(inputs))
                .satisfies(e -> assertFieldError(e, field, code));
    }

    private static void assertFieldError(ValidationFailedException e, String field, String code) {
        assertThat(e.fieldErrors()).extracting(FieldErrorItem::field, FieldErrorItem::code)
                .containsExactly(org.assertj.core.api.Assertions.tuple(field, code));
    }

    /** What the charts offer now; {@link #STALE} moved on to another field. */
    private void currentFields(TimeGrain grain) {
        CrossFilterFields.Source current = new CrossFilterFields.Source(10L,
                Set.of(BY_REGION, new ChartSpec.Dimension(DATE, grain)));
        when(crossFilterFields.load(anyCollection())).thenReturn(Map.of(
                SOURCE, current,
                SECOND_SOURCE, current,
                EXCLUDING, current,
                STALE, new CrossFilterFields.Source(10L, Set.of(new ChartSpec.Dimension(NOT_OPENED, null))),
                OTHER_DATASET, new CrossFilterFields.Source(20L, current.fields())));
    }

    private static Dashboard dashboard(TimeGrain grain) {
        List<ChartSpec.Dimension> fields = List.of(new ChartSpec.Dimension(DATE, grain), BY_REGION);
        return new Dashboard(100L, "看板", null, new DashboardLayoutJson(List.of(
                item(TARGET, new DashboardLayoutItem.CrossFilter(fields, List.of())),
                item(SOURCE, new DashboardLayoutItem.CrossFilter(fields, List.of(NOT_ENABLED))),
                item(NOT_ENABLED, null),
                item(STALE, new DashboardLayoutItem.CrossFilter(fields, List.of())),
                item(EXCLUDING, new DashboardLayoutItem.CrossFilter(fields, List.of(TARGET))),
                item(OTHER_DATASET, new DashboardLayoutItem.CrossFilter(fields, List.of())),
                item(SECOND_SOURCE, new DashboardLayoutItem.CrossFilter(fields, List.of())))),
                new DashboardFiltersJson(List.of()), ALL_USERS, 2L, 0L, Instant.EPOCH, Instant.EPOCH);
    }

    private static DashboardLayoutItem item(long chartId, DashboardLayoutItem.CrossFilter crossFilter) {
        return new DashboardLayoutItem(chartId, 0, 0, 6, 4, crossFilter);
    }

    private static DashboardRequests.CrossFilterInput input(long source,
            DashboardRequests.CrossFilterSelectionInput... selections) {
        return new DashboardRequests.CrossFilterInput(source, List.of(selections));
    }

    private static DashboardRequests.CrossFilterSelectionInput selection(long field, TimeGrain grain, String json) {
        return new DashboardRequests.CrossFilterSelectionInput(field, grain, JSON.readTree(json));
    }
}
