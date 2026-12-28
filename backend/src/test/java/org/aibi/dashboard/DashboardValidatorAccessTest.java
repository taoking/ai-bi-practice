package org.aibi.dashboard;

import static org.aibi.common.security.ResourceVisibility.ALL_USERS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import org.aibi.chart.api.ChartDirectory;
import org.aibi.chart.api.ChartSnapshot;
import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.aibi.common.type.DataType;
import org.aibi.dataset.api.DatasetDirectory;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.spec.ChartSpec;
import org.aibi.query.spec.ChartType;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.query.spi.FieldRole;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import tools.jackson.databind.json.JsonMapper;

/**
 * What {@link DashboardValidator} and {@link StoredConditions} refuse as {@code NOT_GRANTED} (openapi.yaml
 * {@code DashboardWriteFields}, 架构 §2.14.4): each comparison rule on its own, which other errors remain, and the log.
 * Likewise {@code NOT_VISIBLE} for charts the user cannot see (架构 §2.18.3).
 * The EDITOR may use dataset 20 only; 10 and 11 are on one other datasource, 12 is on a third.
 */
@ExtendWith(OutputCaptureExtension.class)
class DashboardValidatorAccessTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final CurrentUser ADMIN = new CurrentUser(1L, Role.ADMIN);
    private static final CurrentUser EDITOR = new CurrentUser(2L, Role.EDITOR);
    private static final String NOT_GRANTED = "NOT_GRANTED";
    private static final ChartSpec.Dimension REGION = new ChartSpec.Dimension(101L, null);
    private static final ChartSpec.Dimension MONTH = new ChartSpec.Dimension(102L, TimeGrain.MONTH);
    private static final long MISSING = 999L;

    private final Map<Long, ChartSnapshot> saved = new HashMap<>();
    /** From the user, whoever it is. */
    private final Set<Long> hidden = new HashSet<>();
    private ChartDirectory charts;
    private DatasetLookup datasets;
    private DatasetDirectory directory;
    private DashboardValidator validator;

    @BeforeEach
    void setUp() {
        charts = mock(ChartDirectory.class);
        datasets = mock(DatasetLookup.class);
        directory = mock(DatasetDirectory.class);
        validator = new DashboardValidator(charts, datasets, directory, new CrossFilterFields(charts, datasets));

        dataset(10L, 1L, DatasetKind.TABLE, 100L);
        dataset(11L, 1L, DatasetKind.SQL, 110L);
        dataset(12L, 3L, DatasetKind.TABLE, 120L);
        dataset(20L, 2L, DatasetKind.TABLE, 200L);
        when(directory.findUsable(any(), anyCollection())).thenAnswer(call -> {
            Collection<Long> ids = call.getArgument(1);
            return ids.contains(20L) ? Set.of(20L) : Set.of();
        });

        chart(1L, 10L, "{\"fieldId\": 101}, {\"fieldId\": 102, \"timeGrain\": \"MONTH\"}");
        chart(2L, 10L, "");
        chart(3L, 10L, "");
        chart(4L, 20L, "{\"fieldId\": 201}");
        chart(5L, 11L, "{\"fieldId\": 111}");
        when(charts.findSummaries(anyCollection())).thenAnswer(call -> {
            Map<Long, Object> found = new HashMap<>();
            found(call.getArgument(0)).forEach(c -> found.put(c.id(), c.summary()));
            return found;
        });
        when(charts.findSnapshots(anyCollection())).thenAnswer(call -> {
            Map<Long, Object> found = new HashMap<>();
            found(call.getArgument(0)).forEach(c -> found.put(c.id(), c));
            return found;
        });
        when(charts.findVisibleIds(any(), anyCollection())).thenAnswer(call -> {
            Set<Long> visible = new HashSet<>(call.<Collection<Long>>getArgument(1));
            visible.removeAll(hidden);
            return visible;
        });
    }

    // ---- filters -----------------------------------------------------------------------------------------

    /** Whatever else is wrong with the filter, so that nothing is told about the fields of the dataset. */
    @Test
    void aNewFilterIsRefusedAndHasNoOtherError() {
        for (DashboardRequests.FilterInput filter : List.of(
                select(10L, 101L), select(11L, 111L),
                // Hidden, missing, of a type that cannot be filtered or not like this.
                select(10L, 103L), select(10L, MISSING), select(10L, 104L), select(10L, 102L), range(10L, 101L),
                new DashboardRequests.FilterInput("f", "f", DashboardFilterType.SELECT, true, 10L, 101L, List.of(MISSING),
                        List.of(JSON.readTree("5"))))) {
            assertErrors(() -> validate(List.of(), List.of(filter), List.of(), List.of(), EDITOR),
                    tuple("filters[0].fieldId", NOT_GRANTED,
                            "你没有这个数据源的使用授权，不能新增筛选器，也不能改它绑定的字段和类型"));
            assertErrors(() -> validate(layout(1L), List.of(filter), storedLayout(1L), List.of(), EDITOR),
                    tuple("filters[0].fieldId", NOT_GRANTED,
                            "你没有这个数据源的使用授权，不能新增筛选器，也不能改它绑定的字段和类型"));
        }
    }

    @Test
    void onlyDatasetFieldAndTypeMakeAFilterTheSame() {
        List<DashboardFilter> stored = List.of(stored("f", DashboardFilterType.SELECT, 10L, 101L));

        // The ID, the name, multiple and the default values may change; two of them are no more than one.
        DashboardRequests.FilterInput other = new DashboardRequests.FilterInput("other", "Other",
                DashboardFilterType.SELECT, true, 10L, 101L, null, List.of(JSON.readTree("\"x\"")));
        assertThat(validate(layout(1L), List.of(select(10L, 101L), other), storedLayout(1L), stored, EDITOR).filters())
                .extracting(DashboardFilter::id).containsExactly("f", "other");

        // The same ID with something else.
        for (DashboardRequests.FilterInput changed : List.of(select(10L, 103L), range(10L, 101L), select(11L, 111L),
                select(11L, 101L))) {
            assertErrorCodes(() -> validate(layout(1L), List.of(changed), storedLayout(1L), stored, EDITOR),
                    tuple("filters[0].fieldId", NOT_GRANTED));
        }
    }

    /** It opens the field's values although the stored filter was on the same field (CR-007 §3.2). */
    @Test
    void aRangeOnAFieldThatBecameTextIsNoReasonToListItsValues() {
        assertErrorCodes(() -> validate(List.of(), List.of(select(10L, 101L)), List.of(),
                List.of(stored("f", DashboardFilterType.DATE_RANGE, 10L, 101L)), EDITOR),
                tuple("filters[0].fieldId", NOT_GRANTED));
    }

    @Test
    void aFilterMayOnlyGetFewerCharts() {
        List<DashboardLayoutItem> layout = storedLayout(1L, 2L, 4L);
        List<DashboardFilter> stored = List.of(stored("f", DashboardFilterType.SELECT, 10L, 101L, 2L));
        Tuple refusal = tuple("filters[0].excludedChartIds", NOT_GRANTED,
                "你没有这个数据源的使用授权，不能让筛选器作用到更多图表，请排除新加的图表");

        // As stored, moved, excluded too, removed, with charts of other datasets, and with the new one excluded.
        validate(layout(1L, 2L, 4L), List.of(select(10L, 101L, 2L)), layout, stored, EDITOR);
        validate(layout(4L, 2L, 1L), List.of(select(10L, 101L, 2L)), layout, stored, EDITOR);
        validate(layout(1L, 2L), List.of(select(10L, 101L, 1L, 2L)), layout, stored, EDITOR);
        validate(List.of(), List.of(select(10L, 101L)), layout, stored, EDITOR);
        validate(layout(1L, 5L), List.of(select(10L, 101L)), layout, stored, EDITOR);
        validate(layout(1L, 2L, 3L), List.of(select(10L, 101L, 2L, 3L)), layout, stored, EDITOR);

        // An excluded one back, a new one, and a new one where the filter had no chart at all.
        assertErrors(() -> validate(layout(1L, 2L), List.of(select(10L, 101L)), layout, stored, EDITOR), refusal);
        assertErrors(() -> validate(layout(1L, 2L, 3L), List.of(select(10L, 101L, 2L)), layout, stored, EDITOR), refusal);
        assertErrors(() -> validate(layout(3L), List.of(select(10L, 101L)), List.of(),
                List.of(stored("f", DashboardFilterType.SELECT, 10L, 101L)), EDITOR), refusal);
        // Also without the message about an exclusion that is not on the dashboard.
        assertErrors(() -> validate(layout(1L, 2L), List.of(select(10L, 101L, 3L)), layout, stored, EDITOR), refusal);
    }

    @Test
    void storedFiltersWithTheSameKeyCountTogether() {
        List<DashboardFilter> stored = List.of(
                stored("a", DashboardFilterType.SELECT, 10L, 101L, 2L, 3L),
                stored("b", DashboardFilterType.SELECT, 10L, 101L, 1L, 3L));

        validate(layout(1L, 2L, 3L), List.of(select(10L, 101L, 3L)), storedLayout(1L, 2L, 3L), stored, EDITOR);
        assertErrorCodes(() -> validate(layout(1L, 2L, 3L), List.of(select(10L, 101L)), storedLayout(1L, 2L, 3L), stored,
                EDITOR), tuple("filters[0].excludedChartIds", NOT_GRANTED));
    }

    // ---- cross filters -----------------------------------------------------------------------------------

    @Test
    void aNewCrossFilterIsRefusedAndHasNoOtherError() {
        Tuple refusal = tuple("layout[0].crossFilter.fields", NOT_GRANTED,
                "你没有这个数据源的使用授权，不能开启联动，也不能改联动字段");
        List<DashboardRequests.LayoutItemInput> valid = List.of(source(1L, List.of(REGION, MONTH)));
        List<DashboardLayoutItem> off = storedLayout(1L);

        assertErrors(() -> validate(valid, List.of(), List.of(), List.of(), EDITOR), refusal);
        assertErrors(() -> validate(valid, List.of(), off, List.of(), EDITOR), refusal);
        // Not what the chart offers, repeated, and with impossible exclusions.
        for (DashboardRequests.LayoutItemInput wrong : List.of(
                source(1L, List.of(new ChartSpec.Dimension(MISSING, null))),
                source(1L, List.of(REGION, REGION)),
                source(1L, List.of(REGION, MONTH), 1L, MISSING))) {
            assertErrors(() -> validate(List.of(wrong), List.of(), off, List.of(), EDITOR), refusal);
        }
        // What another chart has stored is not this one's.
        assertErrors(() -> validate(List.of(source(1L, List.of(REGION))), List.of(),
                List.of(storedSource(2L, List.of(REGION)), storedItem(1L)), List.of(), EDITOR), refusal);
    }

    @Test
    void onlyTheSourceAndTheSetOfFieldsMakeACrossFilterTheSame() {
        List<DashboardLayoutItem> stored = List.of(storedSource(1L, List.of(REGION, MONTH)));

        validate(List.of(source(1L, List.of(MONTH, REGION))), List.of(), stored, List.of(), EDITOR);
        validate(layout(1L), List.of(), stored, List.of(), EDITOR);
        // Another grain, one more, one less: all of them are new.
        for (List<ChartSpec.Dimension> fields : List.of(
                List.of(REGION, new ChartSpec.Dimension(102L, TimeGrain.DAY)),
                List.of(REGION, MONTH, new ChartSpec.Dimension(103L, null)), List.of(REGION))) {
            assertErrorCodes(() -> validate(List.of(source(1L, fields)), List.of(), stored, List.of(), EDITOR),
                    tuple("layout[0].crossFilter.fields", NOT_GRANTED));
        }
    }

    @Test
    void aCrossFilterMayOnlyGetFewerCharts() {
        List<ChartSpec.Dimension> fields = List.of(REGION, MONTH);
        List<DashboardLayoutItem> stored = List.of(storedSource(1L, fields, 2L), storedItem(2L), storedItem(4L));
        Tuple refusal = tuple("layout[0].crossFilter.excludedChartIds", NOT_GRANTED,
                "你没有这个数据源的使用授权，不能让联动作用到更多图表，请排除新加的图表");

        validate(List.of(source(1L, fields, 2L), item(2L), item(4L)), List.of(), stored, List.of(), EDITOR);
        validate(List.of(source(1L, fields, 2L, 3L), item(2L), item(3L)), List.of(), stored, List.of(), EDITOR);
        validate(List.of(source(1L, fields), item(5L)), List.of(), stored, List.of(), EDITOR);

        assertErrors(() -> validate(List.of(source(1L, fields), item(2L)), List.of(), stored, List.of(), EDITOR), refusal);
        assertErrors(() -> validate(List.of(source(1L, fields, 2L), item(2L), item(3L)), List.of(), stored, List.of(),
                EDITOR), refusal);
    }

    /** It comes back by itself when the chart does, so it must not be the way to more charts or a reason to refuse. */
    @Test
    void aSuspendedCrossFilterCountsLikeTheOthers() {
        List<ChartSpec.Dimension> fields = List.of(REGION, MONTH);
        List<DashboardLayoutItem> stored = List.of(storedSource(1L, fields, 2L), storedItem(2L));
        chart(1L, 10L, "{\"fieldId\": 103}");

        DashboardValidator.Validated kept = validate(List.of(source(1L, fields, 2L), item(2L)), List.of(), stored,
                List.of(), EDITOR);
        assertThat(CrossFilterFields.isStale(kept.layout().getFirst(), kept.crossFilterSources())).isTrue();

        assertErrorCodes(() -> validate(List.of(source(1L, fields), item(2L)), List.of(), stored, List.of(), EDITOR),
                tuple("layout[0].crossFilter.excludedChartIds", NOT_GRANTED));
        assertErrorCodes(() -> validate(List.of(source(1L, fields, 2L), item(2L), item(3L)), List.of(), stored, List.of(),
                EDITOR), tuple("layout[0].crossFilter.excludedChartIds", NOT_GRANTED));
        // Confirming the chart's new dimensions is something new.
        assertErrorCodes(() -> validate(List.of(source(1L, List.of(new ChartSpec.Dimension(103L, null)), 2L), item(2L)),
                List.of(), stored, List.of(), EDITOR), tuple("layout[0].crossFilter.fields", NOT_GRANTED));
    }

    /** Somebody else moved the charts to another dataset: saving the same again is no violation. */
    @Test
    void bothSidesUseTheDatasetTheChartsHaveNow() {
        List<ChartSpec.Dimension> fields = List.of(new ChartSpec.Dimension(201L, null));
        List<DashboardLayoutItem> stored = List.of(storedSource(4L, fields), storedItem(2L), storedItem(3L));
        List<DashboardFilter> filters = List.of(stored("f", DashboardFilterType.SELECT, 10L, 101L));
        chart(4L, 10L, "{\"fieldId\": 101}");

        validate(List.of(source(4L, fields), item(2L), item(3L)), List.of(select(10L, 101L)), stored, filters, EDITOR);
        assertErrorCodes(() -> validate(List.of(source(4L, fields), item(2L), item(3L), item(1L)),
                List.of(select(10L, 101L)), stored, filters, EDITOR),
                tuple("layout[0].crossFilter.excludedChartIds", NOT_GRANTED),
                tuple("filters[0].excludedChartIds", NOT_GRANTED));
    }

    // ---- who, what else, and the log ---------------------------------------------------------------------

    @Test
    void existenceAndProblemsElsewhereAreStillTold() {
        List<DashboardRequests.LayoutItemInput> layout = List.of(
                source(1L, List.of(REGION)),
                source(4L, List.of(new ChartSpec.Dimension(MISSING, null))),
                source(MISSING, List.of(REGION)));
        List<DashboardRequests.FilterInput> filters = List.of(
                select(10L, MISSING), select(MISSING, 101L), select(20L, MISSING), range(20L, 201L));

        assertErrorCodes(() -> validate(layout, filters, List.of(), List.of(), EDITOR),
                tuple("layout[2].chartId", "NOT_FOUND"),
                tuple("layout[0].crossFilter.fields", NOT_GRANTED),
                tuple("layout[1].crossFilter.fields", "INVALID_VALUE"),
                tuple("filters[0].fieldId", NOT_GRANTED),
                tuple("filters[1].id", "DUPLICATE"), tuple("filters[1].datasetId", "NOT_FOUND"),
                tuple("filters[2].id", "DUPLICATE"), tuple("filters[2].fieldId", "NOT_FOUND"),
                tuple("filters[3].id", "DUPLICATE"), tuple("filters[3].type", "TYPE_MISMATCH"));
    }

    @Test
    void aGrantedDatasetAndPlacingChartsAreFree(CapturedOutput output) {
        validate(List.of(source(4L, List.of(new ChartSpec.Dimension(201L, null))), item(1L), item(5L)),
                List.of(select(20L, 201L)), List.of(), List.of(), EDITOR);

        // Asked once for everything the dashboard filters by.
        verify(directory, times(1)).findUsable(EDITOR, Set.of(20L));
        assertThat(denials(output)).isEmpty();
    }

    @Test
    void anAdminIsNotAsked(CapturedOutput output) {
        validate(List.of(source(1L, List.of(REGION, MONTH)), item(2L)), List.of(select(10L, 101L), other(select(11L, 111L))),
                List.of(), List.of(), ADMIN);
        assertErrorCodes(() -> validate(List.of(), List.of(select(10L, MISSING)), List.of(), List.of(), ADMIN),
                tuple("filters[0].fieldId", "NOT_FOUND"));

        verify(directory, never()).findUsable(any(), anyCollection());
        assertThat(denials(output)).isEmpty();
    }

    @Test
    void eachRefusedDatasourceIsLoggedOnce(CapturedOutput output) {
        List<DashboardFilter> stored = List.of(stored("kept", DashboardFilterType.SELECT, 12L, 121L));
        // Two datasets of datasource 1 in three places; the one on 3 is kept as it is and 2 is granted.
        assertErrorCodes(() -> validate(List.of(source(1L, List.of(REGION)), source(5L, List.of(REGION))),
                List.of(select(10L, 101L), other(select(12L, 121L))), List.of(), stored, EDITOR),
                tuple("layout[0].crossFilter.fields", NOT_GRANTED),
                tuple("layout[1].crossFilter.fields", NOT_GRANTED),
                tuple("filters[0].fieldId", NOT_GRANTED));

        assertThat(denials(output)).containsExactly("datasourceId=1 entry=-");

        assertErrorCodes(() -> validate(List.of(), List.of(select(12L, 122L), other(select(11L, 111L))), List.of(),
                stored, EDITOR),
                tuple("filters[0].fieldId", NOT_GRANTED), tuple("filters[1].fieldId", NOT_GRANTED));
        assertThat(denials(output)).containsExactly("datasourceId=1 entry=-", "datasourceId=3 entry=-",
                "datasourceId=1 entry=-");
    }

    // ---- charts the user cannot see ----------------------------------------------------------------------

    private static final String NOT_VISIBLE = "NOT_VISIBLE";

    /** The filter applies to one more chart if the hidden one uses dataset 10; that must not show (设计 §6.1 rule 2). */
    @Test
    void aNewHiddenChartIsTheOnlyErrorWhateverItsDataset(CapturedOutput output) {
        List<DashboardFilter> stored = List.of(stored("f", DashboardFilterType.SELECT, 10L, 101L));
        List<DashboardLayoutItem> storedLayout = List.of(storedSource(1L, List.of(REGION, MONTH)));
        for (long added : new long[]{2L, 4L, 5L}) {
            hidden.clear();
            hidden.add(added);
            for (DashboardRequests.LayoutItemInput item : List.of(item(added), source(added, List.of(REGION)),
                    // Neither its fields nor its exclusions are looked at.
                    source(added, List.of(new ChartSpec.Dimension(MISSING, null), REGION, REGION), added, MISSING))) {
                assertErrors(() -> validate(List.of(source(1L, List.of(REGION, MONTH)), item),
                        List.of(select(10L, 101L)), storedLayout, stored, EDITOR),
                        tuple("layout[1].chartId", NOT_VISIBLE, "你无权查看这张图表，不能添加到仪表盘"));
            }
        }
        assertThat(output.getAll()).doesNotContain("datasource.access_denied")
                .contains("resource.visibility_denied resourceType=CHART resourceId=5 entry=-");
        // Seeing it, the filter is what cannot reach it.
        hidden.clear();
        assertErrorCodes(() -> validate(layout(1L, 2L), List.of(select(10L, 101L)), storedLayout(1L), stored, EDITOR),
                tuple("filters[0].excludedChartIds", NOT_GRANTED));
    }

    /** Known to exist: a missing one has another code. Other items keep their own errors. */
    @Test
    void hiddenAndMissingChartsAreReportedNextToOtherErrors() {
        hidden.add(4L);
        assertErrorCodes(() -> validate(List.of(item(MISSING), item(4L), source(1L, List.of(REGION)), item(4L)),
                List.of(select(20L, 201L, 998L)), List.of(), List.of(), EDITOR),
                tuple("layout[3].chartId", "DUPLICATE"),
                tuple("layout[0].chartId", "NOT_FOUND"),
                tuple("layout[1].chartId", NOT_VISIBLE),
                tuple("layout[3].chartId", NOT_VISIBLE),
                tuple("layout[2].crossFilter.fields", NOT_GRANTED),
                tuple("filters[0].excludedChartIds[0]", "NOT_FOUND"));
    }

    @Test
    void aStoredHiddenChartMayBeMovedAndRemovedAndLosesItsCrossFilter() {
        hidden.add(1L);
        List<DashboardLayoutItem> storedLayout = List.of(storedSource(1L, List.of(REGION)), storedItem(4L));

        DashboardValidator.Validated moved = validate(List.of(item(4L), item(1L)), List.of(), storedLayout, List.of(),
                EDITOR);
        assertThat(moved.layout()).extracting(DashboardLayoutItem::chartId).containsExactly(4L, 1L);
        assertThat(moved.layout().getLast()).isEqualTo(new DashboardLayoutItem(1L, 0, 0, 6, 4, null));
        assertThat(moved.visibleChartIds()).containsExactly(4L);
        assertThat(validate(layout(4L), List.of(), storedLayout, List.of(), EDITOR).layout()).hasSize(1);
        verify(charts, never()).findSnapshots(anyCollection());
    }

    /** Neither {@code NOT_GRANTED} nor {@code INVALID_VALUE} next to it, whatever is sent (设计 §6.1 rule 3). */
    @Test
    void aStoredHiddenChartCannotBeConfiguredAsASource(CapturedOutput output) {
        hidden.addAll(List.of(1L, 4L));
        List<DashboardLayoutItem> storedLayout = List.of(storedSource(1L, List.of(REGION)), storedItem(4L));
        ChartSpec.Dimension granted = new ChartSpec.Dimension(201L, null);

        // The datasource of 1 is closed to the EDITOR, that of 4 is not.
        for (DashboardRequests.LayoutItemInput item : List.of(source(1L, List.of(REGION)), source(1L, List.of(MONTH)),
                source(4L, List.of(granted)), source(4L, List.of(REGION, REGION), 4L, MISSING))) {
            assertErrors(() -> validate(List.of(item), List.of(), storedLayout, List.of(), EDITOR),
                    tuple("layout[0].crossFilter", NOT_VISIBLE, "你无权查看这张图表，不能为其配置联动"));
        }
        verify(charts, never()).findSnapshots(anyCollection());
        assertThat(output.getAll()).doesNotContain("datasource.access_denied")
                .contains("resource.visibility_denied resourceType=CHART resourceId=1 entry=-");
    }

    /**
     * 设计 §6.1 rule 3: it stays among the charts a stored filter or cross filter may reach, whatever its dataset, so
     * that excluding it and taking that back does not tell the dataset.
     */
    @ParameterizedTest
    @ValueSource(longs = {2L, 4L, 5L})
    void aStoredHiddenChartCountsForTheReachOfStoredConditionsWhateverItsDataset(long chart) {
        hidden.add(chart);
        List<DashboardLayoutItem> excluded = List.of(storedSource(1L, List.of(REGION, MONTH), chart), storedItem(chart));
        List<DashboardFilter> excluding = List.of(stored("f", DashboardFilterType.SELECT, 10L, 101L, chart));
        List<DashboardLayoutItem> reached = List.of(storedSource(1L, List.of(REGION, MONTH)), storedItem(chart));
        List<DashboardFilter> reaching = List.of(stored("f", DashboardFilterType.SELECT, 10L, 101L));
        List<DashboardRequests.LayoutItemInput> exclude = List.of(source(1L, List.of(REGION, MONTH), chart), item(chart));
        List<DashboardRequests.LayoutItemInput> reach = List.of(source(1L, List.of(REGION, MONTH)), item(chart));

        // As stored, excluded now, and removed.
        validate(exclude, List.of(select(10L, 101L, chart)), excluded, excluding, EDITOR);
        validate(reach, List.of(select(10L, 101L)), reached, reaching, EDITOR);
        validate(exclude, List.of(select(10L, 101L, chart)), reached, reaching, EDITOR);
        validate(List.of(source(1L, List.of(REGION, MONTH))), List.of(select(10L, 101L)), excluded, excluding, EDITOR);
        // No longer excluded.
        assertErrorCodes(() -> validate(reach, List.of(select(10L, 101L)), excluded, excluding, EDITOR),
                tuple("layout[0].crossFilter.excludedChartIds", NOT_GRANTED),
                tuple("filters[0].excludedChartIds", NOT_GRANTED));
        validate(reach, List.of(select(10L, 101L)), excluded, excluding, ADMIN);
    }

    /** One question for all charts, and none without charts. */
    @Test
    void visibilityIsAskedOnce() {
        validate(layout(1L, 2L, 3L, 4L), List.of(), storedLayout(1L), List.of(), EDITOR);
        verify(charts).findVisibleIds(EDITOR, Set.of(1L, 2L, 3L, 4L));
        validate(List.of(), List.of(), storedLayout(1L), List.of(), EDITOR);
        verify(charts, times(1)).findVisibleIds(any(), anyCollection());
    }

    // ---- helpers -----------------------------------------------------------------------------------------

    private DashboardValidator.Validated validate(List<DashboardRequests.LayoutItemInput> layout,
            List<DashboardRequests.FilterInput> filters, List<DashboardLayoutItem> storedLayout,
            List<DashboardFilter> storedFilters, CurrentUser user) {
        return validator.validate(layout, filters, storedLayout, storedFilters, user);
    }

    /** Fields {@code base + 1}: text, 2: date, 3: text and hidden, 4: unknown. */
    private void dataset(long id, long datasourceId, DatasetKind kind, long base) {
        List<DatasetLookup.Field> fields = new ArrayList<>();
        for (DataType type : List.of(DataType.STRING, DataType.DATE, DataType.STRING, DataType.UNKNOWN)) {
            int n = fields.size() + 1;
            fields.add(new DatasetLookup.Field(base + n, "c" + n, n, type, false, "c" + n, FieldRole.DIMENSION, null,
                    n == 3));
        }
        boolean table = kind == DatasetKind.TABLE;
        when(datasets.find(id)).thenReturn(Optional.of(new DatasetLookup.Dataset(id, datasourceId, kind,
                table ? "sample" : null, table ? "orders" : null, table ? null : "SELECT 1", fields)));
    }

    /** A summary table with these dimensions. */
    private void chart(long id, long datasetId, String dimensions) {
        saved.put(id, new ChartSnapshot(id, "c" + id, ChartType.TABLE, datasetId, ALL_USERS, 5L, JSON.readTree("""
                {"specVersion": 1, "chartType": "TABLE", "mode": "AGGREGATE", "datasetId": %d, "dimensions": [%s]}"""
                .formatted(datasetId, dimensions))));
    }

    private List<ChartSnapshot> found(Collection<Long> ids) {
        return ids.stream().filter(saved::containsKey).map(saved::get).toList();
    }

    private static DashboardRequests.FilterInput select(long datasetId, long fieldId, Long... excluded) {
        return new DashboardRequests.FilterInput("f", "f", DashboardFilterType.SELECT, false, datasetId, fieldId,
                List.of(excluded), null);
    }

    private static DashboardRequests.FilterInput range(long datasetId, long fieldId) {
        return new DashboardRequests.FilterInput("f", "f", DashboardFilterType.DATE_RANGE, null, datasetId, fieldId, null,
                null);
    }

    /** With another ID. */
    private static DashboardRequests.FilterInput other(DashboardRequests.FilterInput f) {
        return new DashboardRequests.FilterInput("other", f.name(), f.type(), f.multiple(), f.datasetId(), f.fieldId(),
                f.excludedChartIds(), f.defaultValues());
    }

    private static DashboardFilter stored(String id, DashboardFilterType type, long datasetId, long fieldId,
            Long... excluded) {
        return new DashboardFilter(id, "f", type, false, datasetId, fieldId, List.of(excluded), List.of());
    }

    private static List<DashboardRequests.LayoutItemInput> layout(long... chartIds) {
        List<DashboardRequests.LayoutItemInput> layout = new ArrayList<>();
        for (long id : chartIds) {
            layout.add(item(id));
        }
        return layout;
    }

    private static DashboardRequests.LayoutItemInput item(long chartId) {
        return new DashboardRequests.LayoutItemInput(chartId, 0, 0, 6, 4, null);
    }

    private static DashboardRequests.LayoutItemInput source(long chartId, List<ChartSpec.Dimension> fields,
            Long... excluded) {
        return new DashboardRequests.LayoutItemInput(chartId, 0, 0, 6, 4, new DashboardRequests.LayoutCrossFilterInput(
                fields.stream().map(d -> new DashboardRequests.CrossFilterFieldInput(d.fieldId(), d.timeGrain())).toList(),
                List.of(excluded), null));
    }

    private static List<DashboardLayoutItem> storedLayout(long... chartIds) {
        List<DashboardLayoutItem> layout = new ArrayList<>();
        for (long id : chartIds) {
            layout.add(storedItem(id));
        }
        return layout;
    }

    private static DashboardLayoutItem storedItem(long chartId) {
        return new DashboardLayoutItem(chartId, 6, 8, 6, 4, null);
    }

    private static DashboardLayoutItem storedSource(long chartId, List<ChartSpec.Dimension> fields, Long... excluded) {
        return new DashboardLayoutItem(chartId, 6, 8, 6, 4,
                new DashboardLayoutItem.CrossFilter(fields, List.of(excluded)));
    }

    /** What follows {@code datasource.access_denied}, up to the end of the message, in any log format. */
    private static List<String> denials(CapturedOutput output) {
        return Pattern.compile("datasource\\.access_denied ([^\"\\n]*)").matcher(output.getAll()).results()
                .map(match -> match.group(1)).toList();
    }

    private static void assertErrors(Runnable call, Tuple... errors) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(ValidationFailedException.class,
                e -> assertThat(e.fieldErrors())
                        .extracting(FieldErrorItem::field, FieldErrorItem::code, FieldErrorItem::message)
                        .containsExactly(errors));
    }

    private static void assertErrorCodes(Runnable call, Tuple... errors) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(ValidationFailedException.class,
                e -> assertThat(e.fieldErrors()).extracting(FieldErrorItem::field, FieldErrorItem::code)
                        .containsExactly(errors));
    }
}
