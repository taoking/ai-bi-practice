package org.aibi.dashboard;

import static org.aibi.common.security.ResourceVisibility.ALL_USERS;
import static org.aibi.common.security.ResourceVisibility.SPECIFIC_USERS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.aibi.chart.api.ChartDirectory;
import org.aibi.chart.api.ChartFiles;
import org.aibi.chart.api.ChartSnapshot;
import org.aibi.chart.api.ChartSummary;
import org.aibi.common.audit.AuditAction;
import org.aibi.common.audit.AuditEvent;
import org.aibi.common.audit.AuditRecorder;
import org.aibi.common.audit.AuditTargetType;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.common.error.VersionConflictException;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.OwnershipGuard;
import org.aibi.common.security.ResourceVisibility;
import org.aibi.common.security.Role;
import org.aibi.common.type.DataType;
import org.aibi.common.web.PageQuery;
import org.aibi.common.web.PageResult;
import org.aibi.dataset.api.DatasetDirectory;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.query.QueryService;
import org.aibi.query.request.ChartQuery;
import org.aibi.query.request.ExtraFilter;
import org.aibi.query.request.ExtraFilterException;
import org.aibi.query.request.FieldValuesQuery;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.ColumnKind;
import org.aibi.query.result.FieldValues;
import org.aibi.query.result.GeneratedSql;
import org.aibi.query.result.GeneratedSqlParam;
import org.aibi.query.result.GeneratedSqlStatement;
import org.aibi.query.result.PivotTotals;
import org.aibi.query.result.QueryResult;
import org.aibi.query.result.ResultColumn;
import org.aibi.query.spec.ChartSpec;
import org.aibi.query.spec.ChartSpecErrorReason;
import org.aibi.query.spec.ChartType;
import org.aibi.query.spec.FilterOperator;
import org.aibi.user.api.UserDirectory;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.json.JsonMapper;

/**
 * Unit tests for {@link DashboardService}: CRUD order, ownership &amp; version checks, concurrent FK violation
 * translations (架构 §2.5.4), chart data execution and its SQL with {@code ExtraFilterException}
 * mapping and {@code ignoredFilterIds}, and filter value enumeration including {@code DATE_RANGE} 400 rejection.
 */
class DashboardServiceTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-12-07T00:00:00Z");

    private DashboardRepository repository;
    private DashboardQueries queries;
    private DashboardUsageWriter usageWriter;
    private DashboardValidator validator;
    private FilterValueResolver filterValueResolver;
    private CrossFilterFields crossFilterFields;
    private ChartDirectory charts;
    private DatasetDirectory datasets;
    private UserDirectory users;
    private QueryService queryService;
    private AuditRecorder audit;
    private DashboardService service;

    private final CurrentUser editorA = new CurrentUser(10L, Role.EDITOR);
    private final CurrentUser editorB = new CurrentUser(20L, Role.EDITOR);
    private final CurrentUser viewer = new CurrentUser(30L, Role.VIEWER);

    @BeforeEach
    void setUp() {
        repository = mock(DashboardRepository.class);
        queries = mock(DashboardQueries.class);
        usageWriter = mock(DashboardUsageWriter.class);
        validator = mock(DashboardValidator.class);
        filterValueResolver = new FilterValueResolver();
        crossFilterFields = mock(CrossFilterFields.class);
        charts = mock(ChartDirectory.class);
        datasets = mock(DatasetDirectory.class);
        users = mock(UserDirectory.class);
        queryService = mock(QueryService.class);
        audit = mock(AuditRecorder.class);
        service = new DashboardService(repository, queries, usageWriter, validator, filterValueResolver,
                new CrossFilterResolver(crossFilterFields), crossFilterFields, charts, datasets, users, queryService,
                new OwnershipGuard(), Clock.fixed(NOW, ZoneOffset.UTC), audit, mock(ChartFiles.class),
                mock(TransactionTemplate.class));
    }

    @Test
    void createTranslatesConcurrentFkViolationsPerArchitectureSpec() {
        when(validator.validate(any(), any(), any(), any(), any())).thenReturn(new DashboardValidator.Validated(
                List.of(new DashboardLayoutItem(1L, 0, 0, 6, 4, null)),
                List.of(new DashboardFilter("f1", "区域", DashboardFilterType.SELECT, false, 5L, 50L, List.of(), List.of())),
                Map.of(1L, new ChartSummary(1L, "图1", ChartType.BAR, 5L, ALL_USERS, 10L)), Map.of()));

        // fk_dashboard_owner_id -> 401 UNAUTHENTICATED
        when(repository.save(any())).thenThrow(fkViolation("fk_dashboard_owner_id"));
        assertThatThrownBy(() -> service.create(new DashboardRequests.Create("看板", null, List.of(), List.of()), editorA))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo(ErrorCode.UNAUTHENTICATED));

        // fk_dashboard_chart_chart_id -> 400 VALIDATION_FAILED (field=layout, code=NOT_FOUND)
        Dashboard persisted = new Dashboard(1L, "看板", null,
                new DashboardLayoutJson(List.of(new DashboardLayoutItem(1L, 0, 0, 6, 4, null))),
                new DashboardFiltersJson(List.of()), ALL_USERS, 10L, 0L, NOW, NOW);
        org.mockito.Mockito.reset(repository);
        when(repository.save(any())).thenReturn(persisted);
        doThrow(fkViolation("fk_dashboard_chart_chart_id")).when(usageWriter).replaceCharts(anyLong(), anyCollection());

        assertThatThrownBy(() -> service.create(new DashboardRequests.Create("看板", null, List.of(), List.of()), editorA))
                .isInstanceOf(ValidationFailedException.class)
                .satisfies(e -> assertThat(((ValidationFailedException) e).fieldErrors())
                        .containsExactly(new FieldErrorItem("layout", "NOT_FOUND", "引用的图表不存在")));

        // fk_dashboard_filter_usage_field -> 400 VALIDATION_FAILED (field=filters, code=NOT_FOUND)
        org.mockito.Mockito.reset(usageWriter);
        doThrow(fkViolation("fk_dashboard_filter_usage_field")).when(usageWriter)
                .replaceFilterUsages(anyLong(), anyCollection());

        assertThatThrownBy(() -> service.create(new DashboardRequests.Create("看板", null, List.of(), List.of()), editorA))
                .isInstanceOf(ValidationFailedException.class)
                .satisfies(e -> assertThat(((ValidationFailedException) e).fieldErrors())
                        .containsExactly(new FieldErrorItem("filters", "NOT_FOUND", "引用的数据集或字段不存在")));
        verifyNoInteractions(audit);
    }

    /** A constraint violation of the audit insert must not be reported as a problem of the request (架构 §2.13.2). */
    @Test
    void integrityViolationsOfTheAuditInsertAreNotTranslated() {
        Dashboard existing = new Dashboard(5L, "看板", null, new DashboardLayoutJson(List.of()),
                new DashboardFiltersJson(List.of()), ALL_USERS, 10L, 0L, NOW, NOW);
        when(validator.validate(any(), any(), any(), any(), any())).thenReturn(
                new DashboardValidator.Validated(List.of(), List.of(), Map.of(), Map.of()));
        when(repository.findById(5L)).thenReturn(Optional.of(existing));
        when(repository.save(any())).thenReturn(existing);

        for (String constraint : List.of("fk_dashboard_owner_id", "fk_dashboard_chart_chart_id",
                "fk_dashboard_filter_usage_dataset_id", "fk_dashboard_filter_usage_field")) {
            DataIntegrityViolationException violation = fkViolation(constraint);
            doThrow(violation).when(audit).record(any());

            assertThatThrownBy(() -> service.create(
                    new DashboardRequests.Create("看板", null, List.of(), List.of()), editorA)).isSameAs(violation);
            assertThatThrownBy(() -> service.update(5L,
                    new DashboardRequests.Update("看板", null, List.of(), List.of(), 0L), editorA)).isSameAs(violation);
            assertThatThrownBy(() -> service.delete(5L, editorA)).isSameAs(violation);
        }
    }

    /** One statement for the page, and only for the dashboards whose number the reader may see. */
    @Test
    void listCountsTheVisibleUsersOfAPageAtOnce() {
        PageQuery page = new PageQuery(1, 20, new PageQuery.Sort(DashboardSort.NAME, PageQuery.Direction.ASC), null);
        when(queries.list(any(), any())).thenReturn(new PageResult<>(List.of(row(1, SPECIFIC_USERS, editorA.id()),
                row(2, SPECIFIC_USERS, editorB.id()), row(3, ALL_USERS, editorA.id()),
                row(4, SPECIFIC_USERS, editorA.id())), 1, 20, 4));
        when(queries.countVisibleUsers(List.of(1L, 4L))).thenReturn(Map.of(1L, 0, 4L, 3));

        assertThat(service.list(page, null, editorA).items())
                .extracting(DashboardResponse.Summary::visibleUserCount).containsExactly(0, null, null, 3);

        verify(queries).countVisibleUsers(any());
        service.list(page, null, viewer);
        verify(queries).countVisibleUsers(List.of());
    }

    private static DashboardQueries.SummaryRow row(long id, ResourceVisibility visibility, long ownerId) {
        return new DashboardQueries.SummaryRow(id, "d" + id, null, 0, visibility, ownerId, 0, NOW, NOW);
    }

    @Test
    void deleteLocksTheRowBeforeReadingAndAuditsAfterDeleting() {
        when(repository.findById(5L)).thenReturn(Optional.of(new Dashboard(5L, "看板", null,
                new DashboardLayoutJson(List.of(new DashboardLayoutItem(1L, 0, 0, 6, 4, null))),
                new DashboardFiltersJson(List.of()), ALL_USERS, 10L, 0L, NOW, NOW)));

        service.delete(5L, editorA);

        InOrder order = inOrder(queries, repository, audit);
        order.verify(queries).lock(5L);
        order.verify(repository).findById(5L);
        order.verify(repository).deleteById(5L);
        order.verify(audit).record(AuditEvent.of(AuditAction.DASHBOARD_DELETED, AuditTargetType.DASHBOARD, 5L, "看板",
                Map.of("chartCount", 1, "filterCount", 0)));
    }

    @Test
    void updateEnforcesNotFoundOwnershipAndVersionOrder() {
        Dashboard existing = new Dashboard(5L, "旧名", null, new DashboardLayoutJson(List.of()),
                new DashboardFiltersJson(List.of()), ALL_USERS, 10L, 2L, NOW, NOW);
        when(repository.findById(5L)).thenReturn(Optional.of(existing));

        DashboardRequests.Update req = new DashboardRequests.Update("新名", null, List.of(), List.of(), 1L);

        // Non-owner EDITOR -> 403 FORBIDDEN (before version check!)
        assertThatThrownBy(() -> service.update(5L, req, editorB))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo(ErrorCode.FORBIDDEN));

        // Owner with stale version -> 409 VERSION_CONFLICT (currentVersion=2)
        assertThatThrownBy(() -> service.update(5L, req, editorA))
                .isInstanceOf(VersionConflictException.class);

        // Missing dashboard -> 404 DASHBOARD
        when(repository.findById(99L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.update(99L, req, editorA))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> {
                    ApiException api = (ApiException) e;
                    assertThat(api.code()).isEqualTo(ErrorCode.NOT_FOUND);
                    assertThat(api.details()).isEqualTo(new NotFoundDetails(NotFoundDetails.ResourceType.DASHBOARD));
                });
    }

    @Test
    void getChartDataValidatesMembershipWiresExtraFilterAndMapsExtraFilterException() {
        Dashboard dashboard = new Dashboard(5L, "看板", null,
                new DashboardLayoutJson(List.of(new DashboardLayoutItem(1L, 0, 0, 6, 4, null))),
                new DashboardFiltersJson(List.of(
                        new DashboardFilter("f-region", "区域", DashboardFilterType.SELECT, false, 10L, 101L, List.of(), List.of()),
                        new DashboardFilter("f-other", "其他", DashboardFilterType.SELECT, false, 20L, 201L, List.of(), List.of()))),
                ALL_USERS,
                10L, 0L, NOW, NOW);
        when(repository.findById(5L)).thenReturn(Optional.of(dashboard));

        // Chart not in dashboard_chart -> 404 CHART
        when(queries.containsChart(5L, 99L)).thenReturn(false);
        assertThatThrownBy(() -> service.getChartData(5L, 99L, new DashboardRequests.ChartData(List.of(), null), viewer))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> {
                    ApiException api = (ApiException) e;
                    assertThat(api.code()).isEqualTo(ErrorCode.NOT_FOUND);
                    assertThat(api.details()).isEqualTo(new NotFoundDetails(NotFoundDetails.ResourceType.CHART));
                });

        // Chart on dashboard -> calls QueryService with ExtraFilter and attaches ignoredFilterIds
        when(queries.containsChart(5L, 1L)).thenReturn(true);
        ChartSnapshot snap = new ChartSnapshot(1L, "图1", ChartType.KPI, 10L, ALL_USERS, 10L,
                JSON.readTree("{\"specVersion\":1,\"chartType\":\"KPI\",\"datasetId\":10}"));
        when(charts.find(1L)).thenReturn(Optional.of(snap));
        when(queryService.run(any(), any())).thenReturn(new QueryResult(List.of(), List.of(), false, 1));

        DashboardRequests.ChartData req = new DashboardRequests.ChartData(List.of(
                new DashboardRequests.FilterValueInput("f-region", List.of(JSON.readTree("\"华东\""))),
                new DashboardRequests.FilterValueInput("f-other", List.of(JSON.readTree("\"X\"")))), null);
        QueryResult result = service.getChartData(5L, 1L, req, viewer);

        assertThat(result.ignoredFilterIds()).containsExactly("f-other");
        ArgumentCaptor<ChartQuery> queryCaptor = ArgumentCaptor.forClass(ChartQuery.class);
        ArgumentCaptor<QueryContext> ctxCaptor = ArgumentCaptor.forClass(QueryContext.class);
        verify(queryService).run(queryCaptor.capture(), ctxCaptor.capture());
        assertThat(queryCaptor.getValue().entry()).isEqualTo(QueryEntry.DASHBOARD_CHART_DATA);
        assertThat(queryCaptor.getValue().extraFilters())
                .containsExactly(new ExtraFilter(101L, FilterOperator.EQ, List.of("华东"), 0));
        assertThat(ctxCaptor.getValue())
                .isEqualTo(new QueryContext(30L, Role.VIEWER, QueryEntry.DASHBOARD_CHART_DATA, 1L, 5L));

        // ExtraFilterException from QueryService -> 400 VALIDATION_FAILED with exact field path
        when(queryService.run(any(), any())).thenThrow(
                new ExtraFilterException(0, 0, ChartSpecErrorReason.VALUE_TYPE_MISMATCH, "值应为字符串"));
        assertThatThrownBy(() -> service.getChartData(5L, 1L, req, viewer))
                .isInstanceOf(ValidationFailedException.class)
                .satisfies(e -> assertThat(((ValidationFailedException) e).fieldErrors())
                        .containsExactly(new FieldErrorItem("filterValues[0].values[0]",
                                FieldErrorItem.TYPE_MISMATCH, "值应为字符串")));
    }

    @Test
    void getChartSqlGeneratesTheVeryQueryGetChartDataRunsAndNeverRunsIt() {
        Dashboard dashboard = new Dashboard(5L, "看板", null,
                new DashboardLayoutJson(List.of(new DashboardLayoutItem(1L, 0, 0, 6, 4, null))),
                new DashboardFiltersJson(List.of(
                        new DashboardFilter("f-region", "区域", DashboardFilterType.SELECT, false, 10L, 101L, List.of(), List.of()),
                        new DashboardFilter("f-date", "日期", DashboardFilterType.DATE_RANGE, false, 10L, 105L, List.of(), List.of()),
                        new DashboardFilter("f-other", "其他", DashboardFilterType.SELECT, false, 20L, 201L, List.of(), List.of()))),
                ALL_USERS,
                10L, 0L, NOW, NOW);
        when(repository.findById(5L)).thenReturn(Optional.of(dashboard));
        when(repository.findById(99L)).thenReturn(Optional.empty());
        when(queries.containsChart(5L, 1L)).thenReturn(true);
        when(charts.find(1L)).thenReturn(Optional.of(new ChartSnapshot(1L, "图1", ChartType.KPI, 10L, ALL_USERS, 10L,
                JSON.readTree("{\"specVersion\":1,\"chartType\":\"KPI\",\"datasetId\":10}"))));
        GeneratedSql generated = new GeneratedSql("SELECT ?", List.of(new GeneratedSqlParam(1, DataType.STRING, "华东")),
                DatabaseKind.MYSQL, "Asia/Shanghai", 7, "0123456789abcdef");
        when(queryService.generateSql(any(), any())).thenReturn(generated);

        DashboardRequests.ChartData request = new DashboardRequests.ChartData(List.of(
                new DashboardRequests.FilterValueInput("f-other", List.of(JSON.readTree("\"X\""))),
                new DashboardRequests.FilterValueInput("f-region", List.of(JSON.readTree("\"华东\""))),
                new DashboardRequests.FilterValueInput("f-date",
                        List.of(JSON.readTree("null"), JSON.readTree("\"2026-01-31\"")))), null);

        // No owner check: editorB does not own the dashboard.
        assertThat(service.getChartSql(5L, 1L, request, editorB)).isEqualTo(new GeneratedSql("SELECT ?",
                generated.params(), DatabaseKind.MYSQL, "Asia/Shanghai", 7, "0123456789abcdef", null, List.of("f-other"),
                List.of()));
        assertThat(service.getChartSql(5L, 1L, new DashboardRequests.ChartData(null, null), editorB).ignoredFilterIds())
                .isEmpty();
        verify(queryService, never()).run(any(), any());

        ArgumentCaptor<ChartQuery> sqlQuery = ArgumentCaptor.forClass(ChartQuery.class);
        ArgumentCaptor<QueryContext> sqlContext = ArgumentCaptor.forClass(QueryContext.class);
        verify(queryService, times(2)).generateSql(sqlQuery.capture(), sqlContext.capture());
        when(queryService.run(any(), any())).thenReturn(new QueryResult(List.of(), List.of(), false, 7));
        service.getChartData(5L, 1L, request, editorB);
        verify(queryService).run(sqlQuery.getAllValues().getFirst(), sqlContext.getAllValues().getFirst());
        assertThat(sqlQuery.getAllValues().getFirst().extraFilters()).containsExactly(
                new ExtraFilter(101L, FilterOperator.EQ, List.of("华东"), 1),
                new ExtraFilter(105L, FilterOperator.LTE, List.of("2026-01-31"), 2));

        // The single bound came from position 1 of the submitted values.
        when(queryService.generateSql(any(), any())).thenThrow(
                new ExtraFilterException(2, 0, ChartSpecErrorReason.VALUE_TYPE_MISMATCH, "值类型不符"));
        assertThatThrownBy(() -> service.getChartSql(5L, 1L, request, editorB))
                .isInstanceOfSatisfying(ValidationFailedException.class, e -> assertThat(e.fieldErrors())
                        .containsExactly(new FieldErrorItem("filterValues[2].values[1]",
                                FieldErrorItem.TYPE_MISMATCH, "值类型不符")));

        for (long[] missing : new long[][]{{99L, 1L}, {5L, 2L}}) {
            assertThatThrownBy(() -> service.getChartSql(missing[0], missing[1], request, editorB))
                    .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.details())
                            .isEqualTo(new NotFoundDetails(missing[0] == 99L
                                    ? NotFoundDetails.ResourceType.DASHBOARD : NotFoundDetails.ResourceType.CHART)));
        }
    }

    /** Pivot fields come from the query module; the dashboard module only adds the ignored IDs (架构 §2.6.4). */
    @Test
    void chartDataAndSqlKeepEveryFieldOfTheQueryModule() {
        chartOnDashboard();
        List<PivotTotals> totals = List.of(new PivotTotals(0, false, false, List.of(List.of(7L))));
        List<GeneratedSqlStatement> statements = List.of(
                new GeneratedSqlStatement(0, false, "SELECT 2", List.of(), 1, "fedcba9876543210"));
        ResultColumn column = new ResultColumn("m0", ColumnKind.MEASURE, 101L, "数量", DataType.INTEGER,
                Aggregation.SUM, null);
        when(queryService.run(any(), any())).thenReturn(
                new QueryResult(List.of(column), List.of(List.of(7L)), true, 1, totals, null, null));
        when(queryService.generateSql(any(), any())).thenReturn(new GeneratedSql("SELECT 1", List.of(),
                DatabaseKind.MARIADB, "UTC", 1, "0123456789abcdef", statements, null, null));

        for (DashboardRequests.ChartData request : List.of(new DashboardRequests.ChartData(null, null),
                new DashboardRequests.ChartData(List.of(), List.of()))) {
            assertThat(service.getChartData(5L, 1L, request, viewer)).isEqualTo(new QueryResult(List.of(column),
                    List.of(List.of(7L)), true, 1, totals, List.of(), List.of()));
            assertThat(service.getChartSql(5L, 1L, request, editorB)).isEqualTo(new GeneratedSql("SELECT 1", List.of(),
                    DatabaseKind.MARIADB, "UTC", 1, "0123456789abcdef", statements, List.of(), List.of()));
        }
    }

    /** One filter value and one cross filter have the same position in their lists; the errors must not mix. */
    @Test
    void crossFiltersReachDataAndSqlAfterTheFilterValuesAndErrorsPointAtTheRightOne() {
        ChartSpec.Dimension region = new ChartSpec.Dimension(101L, null);
        DashboardLayoutItem.CrossFilter enabled = new DashboardLayoutItem.CrossFilter(List.of(region), List.of());
        chartOnDashboard();
        when(repository.findById(5L)).thenReturn(Optional.of(new Dashboard(5L, "看板", null,
                new DashboardLayoutJson(List.of(new DashboardLayoutItem(1L, 0, 0, 6, 4, null),
                        new DashboardLayoutItem(2L, 6, 0, 6, 4, enabled),
                        new DashboardLayoutItem(3L, 0, 4, 6, 4, null))),
                new DashboardFiltersJson(List.of(new DashboardFilter("f-city", "城市", DashboardFilterType.SELECT, false,
                        10L, 102L, List.of(), List.of()))), ALL_USERS, 10L, 0L, NOW, NOW)));
        when(crossFilterFields.load(List.of(2L))).thenReturn(
                Map.of(2L, new CrossFilterFields.Source(10L, Set.of(region))));
        DashboardRequests.ChartData request = new DashboardRequests.ChartData(
                List.of(new DashboardRequests.FilterValueInput("f-city", List.of(JSON.readTree("\"上海\"")))),
                List.of(crossFilter(2L, "\"华东\""), crossFilter(3L, "\"华北\"")));
        when(queryService.run(any(), any())).thenReturn(new QueryResult(List.of(), List.of(), false, 1));
        when(queryService.generateSql(any(), any())).thenReturn(new GeneratedSql("SELECT 1", List.of(),
                DatabaseKind.POSTGRESQL, "UTC", 1, "0123456789abcdef", null, null, null));

        assertThat(service.getChartData(5L, 1L, request, viewer).ignoredCrossFilterChartIds()).containsExactly(3L);
        assertThat(service.getChartSql(5L, 1L, request, editorB).ignoredCrossFilterChartIds()).containsExactly(3L);

        ArgumentCaptor<ChartQuery> data = ArgumentCaptor.forClass(ChartQuery.class);
        ArgumentCaptor<ChartQuery> sql = ArgumentCaptor.forClass(ChartQuery.class);
        verify(queryService).run(data.capture(), any());
        verify(queryService).generateSql(sql.capture(), any());
        assertThat(data.getValue().extraFilters()).containsExactly(
                new ExtraFilter(102L, FilterOperator.EQ, List.of("上海"), 0),
                new ExtraFilter(101L, FilterOperator.EQ, List.of("华东"), 10));
        assertThat(sql.getValue()).isEqualTo(data.getValue());

        Map.of(0, "filterValues[0].values[0]", 10, "crossFilters[0].selections[0].value").forEach((index, field) -> {
            ExtraFilterException error = new ExtraFilterException(index, 0, ChartSpecErrorReason.VALUE_TYPE_MISMATCH,
                    "类型不符");
            when(queryService.run(any(), any())).thenThrow(error);
            when(queryService.generateSql(any(), any())).thenThrow(error);
            for (ThrowingCallable call : List.<ThrowingCallable>of(
                    () -> service.getChartData(5L, 1L, request, viewer),
                    () -> service.getChartSql(5L, 1L, request, editorB))) {
                assertThatThrownBy(call).isInstanceOfSatisfying(ValidationFailedException.class,
                        e -> assertThat(e.fieldErrors()).containsExactly(
                                new FieldErrorItem(field, FieldErrorItem.TYPE_MISMATCH, "类型不符")));
            }
            org.mockito.Mockito.reset(queryService);
        });
    }

    @Test
    void aRefusedCrossFilterRunsNothing() {
        chartOnDashboard();
        DashboardRequests.ChartData request = new DashboardRequests.ChartData(null,
                List.of(crossFilter(2L, "\"华东\"")));

        for (ThrowingCallable call : List.<ThrowingCallable>of(
                () -> service.getChartData(5L, 1L, request, viewer),
                () -> service.getChartSql(5L, 1L, request, editorB))) {
            assertThatThrownBy(call).isInstanceOfSatisfying(ValidationFailedException.class,
                    e -> assertThat(e.fieldErrors()).singleElement()
                            .extracting(FieldErrorItem::field, FieldErrorItem::code)
                            .containsExactly("crossFilters[0].sourceChartId", DashboardValidator.NOT_FOUND));
        }
        verifyNoInteractions(queryService);
    }

    @Test
    void updateChecksAgainstTheStoredLayoutAndFilters() {
        List<DashboardLayoutItem> stored = List.of(new DashboardLayoutItem(1L, 0, 0, 6, 4, null));
        List<DashboardFilter> storedFilters = List.of(
                new DashboardFilter("f1", "区域", DashboardFilterType.SELECT, false, 5L, 50L, List.of(), List.of()));
        Dashboard existing = new Dashboard(5L, "看板", null, new DashboardLayoutJson(stored),
                new DashboardFiltersJson(storedFilters), ALL_USERS, 10L, 0L, NOW, NOW);
        when(repository.findById(5L)).thenReturn(Optional.of(existing));
        when(repository.save(any())).thenReturn(existing);
        when(validator.validate(List.of(), List.of(), stored, storedFilters, editorA)).thenReturn(
                new DashboardValidator.Validated(List.of(), List.of(), Map.of(), Map.of()));

        service.update(5L, new DashboardRequests.Update("看板", null, List.of(), List.of(), 0L), editorA);

        verify(validator).validate(List.of(), List.of(), stored, storedFilters, editorA);
    }

    private static DashboardRequests.CrossFilterInput crossFilter(long source, String value) {
        return new DashboardRequests.CrossFilterInput(source, List.of(
                new DashboardRequests.CrossFilterSelectionInput(101L, null, JSON.readTree(value))));
    }

    private void chartOnDashboard() {
        when(repository.findById(5L)).thenReturn(Optional.of(new Dashboard(5L, "看板", null,
                new DashboardLayoutJson(List.of(new DashboardLayoutItem(1L, 0, 0, 6, 4, null))),
                new DashboardFiltersJson(List.of()), ALL_USERS, 10L, 0L, NOW, NOW)));
        when(queries.containsChart(5L, 1L)).thenReturn(true);
        when(charts.find(1L)).thenReturn(Optional.of(new ChartSnapshot(1L, "图1", ChartType.KPI, 10L, ALL_USERS, 10L,
                JSON.readTree("{\"specVersion\":1,\"chartType\":\"KPI\",\"datasetId\":10}"))));
    }

    @Test
    void listFilterValuesRejectsMissingAndDateRangeAndDelegatesSelect() {
        Dashboard dashboard = new Dashboard(5L, "看板", null,
                new DashboardLayoutJson(List.of()),
                new DashboardFiltersJson(List.of(
                        new DashboardFilter("f-sel", "区域", DashboardFilterType.SELECT, true, 10L, 101L, List.of(), List.of()),
                        new DashboardFilter("f-date", "日期", DashboardFilterType.DATE_RANGE, false, 10L, 105L, List.of(), List.of()))),
                ALL_USERS,
                10L, 0L, NOW, NOW);
        when(repository.findById(5L)).thenReturn(Optional.of(dashboard));

        // Unknown filterId -> 404 DASHBOARD_FILTER
        assertThatThrownBy(() -> service.listFilterValues(5L, "missing", null, viewer))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> {
                    ApiException api = (ApiException) e;
                    assertThat(api.code()).isEqualTo(ErrorCode.NOT_FOUND);
                    assertThat(api.details()).isEqualTo(new NotFoundDetails(NotFoundDetails.ResourceType.DASHBOARD_FILTER));
                });

        // DATE_RANGE -> 400 VALIDATION_FAILED (field=filterId, code=TYPE_MISMATCH)
        assertThatThrownBy(() -> service.listFilterValues(5L, "f-date", null, viewer))
                .isInstanceOf(ValidationFailedException.class)
                .satisfies(e -> assertThat(((ValidationFailedException) e).fieldErrors())
                        .containsExactly(new FieldErrorItem("filterId", FieldErrorItem.TYPE_MISMATCH,
                                DashboardService.DATE_RANGE_VALUES_UNSUPPORTED_MESSAGE)));

        // SELECT -> delegates to QueryService.listFieldValues with DASHBOARD_FILTER_VALUES
        FieldValues expected = new FieldValues(List.of("华东", "华北"), false);
        when(queryService.listFieldValues(
                FieldValuesQuery.dashboardFilter(10L, 101L, "华"),
                new QueryContext(30L, Role.VIEWER, QueryEntry.DASHBOARD_FILTER_VALUES, null, 5L)))
                .thenReturn(expected);
        assertThat(service.listFilterValues(5L, "f-sel", "华", viewer)).isEqualTo(expected);
    }

    private static DataIntegrityViolationException fkViolation(String constraint) {
        ServerErrorMessage msg = new ServerErrorMessage("ERROR\0C23503\0n" + constraint + "\0");
        return new DataIntegrityViolationException("fk", new PSQLException(msg));
    }
}
