package org.aibi.chart;

import static org.aibi.common.security.ResourceVisibility.ALL_USERS;
import static org.aibi.common.security.ResourceVisibility.SPECIFIC_USERS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.aibi.chart.api.ChartFiles;
import org.aibi.common.audit.AuditAction;
import org.aibi.common.audit.AuditEvent;
import org.aibi.common.audit.AuditRecorder;
import org.aibi.common.audit.AuditTargetType;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.common.error.VersionConflictException;
import org.aibi.common.reference.ReferenceRegistry;
import org.aibi.common.reference.ResourceInUseDetails;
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
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.GeneratedSql;
import org.aibi.query.result.QueryResult;
import org.aibi.query.spec.ChartSpec;
import org.aibi.query.spec.ChartSpecErrorReason;
import org.aibi.query.spec.ChartType;
import org.aibi.query.spec.ResolvedSpec;
import org.aibi.query.spec.SpecError;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.query.spi.FieldRole;
import org.aibi.user.api.UserDirectory;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Unit tests for {@link ChartService}: ordering of checks (404 → 403 not visible → 403 not the owner → 403 no grant →
 * 409 → 422), write order (root before {@code chart_field_usage}), spec normalization, constraint-name FK translation
 * (架构 §2.5.4), and {@code preview} / {@code getData} / {@code previewSql} / {@code getSql} delegation to
 * {@link QueryService}.
 */
class ChartServiceTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-12-05T12:00:00.123456Z");
    private static final CurrentUser ADMIN = new CurrentUser(1L, Role.ADMIN);
    private static final CurrentUser OWNER = new CurrentUser(2L, Role.EDITOR);
    private static final CurrentUser OTHER_EDITOR = new CurrentUser(3L, Role.EDITOR);
    private static final CurrentUser VIEWER = new CurrentUser(4L, Role.VIEWER);

    private ChartRepository repository;
    private ChartQueries queries;
    private ChartFieldUsageWriter fieldUsageWriter;
    private QueryService queryService;
    private DatasetDirectory datasets;
    private UserDirectory users;
    private AuditRecorder audit;
    private ChartService service;
    private final ChartFiles files = mock(ChartFiles.class);
    private final TransactionTemplate transactions = mock(TransactionTemplate.class);

    @BeforeEach
    void setUp() {
        repository = mock(ChartRepository.class);
        queries = mock(ChartQueries.class);
        fieldUsageWriter = mock(ChartFieldUsageWriter.class);
        queryService = mock(QueryService.class);
        datasets = mock(DatasetDirectory.class);
        users = mock(UserDirectory.class);
        audit = mock(AuditRecorder.class);
        service = new ChartService(repository, queries, fieldUsageWriter, queryService, datasets, users,
                new OwnershipGuard(), new ReferenceRegistry(List.of()), Clock.fixed(NOW, ZoneOffset.UTC), JSON,
                audit, files, transactions);
    }

    @Test
    void createValidatesNormalizesSpecWritesRootBeforeFieldUsageAndTrimsName() {
        // Raw spec carries an unknown field and omits optional filters; resolved spec strips unknown and normalizes filters=[]
        JsonNode raw = JSON.readTree("""
                {"specVersion":1,"chartType":"KPI","datasetId":10,"measures":[{"fieldId":101,"aggregation":"SUM"}],"extra":"drop"}
                """);
        ResolvedSpec resolved = resolvedKpi(10L, 101L);
        when(queryService.validateSpec(raw, OWNER)).thenReturn(resolved);
        when(repository.save(any())).thenAnswer(inv -> {
            Chart c = inv.getArgument(0);
            return new Chart(50L, c.name(), c.description(), c.chartType(), c.datasetId(), c.specVersion(),
                    c.spec(), c.visibility(), c.ownerId(), 0L, c.createdAt(), c.updatedAt());
        });
        when(datasets.findNames(List.of(10L))).thenReturn(Map.of(10L, "订单表"));
        when(users.findDisplayNames(List.of(OWNER.id()))).thenReturn(Map.of(OWNER.id(), "编辑者"));

        ChartResponse resp = service.create(new ChartRequests.Create("  销售额  ", "月度统计", raw), OWNER);

        assertThat(resp.id()).isEqualTo(50L);
        assertThat(resp.name()).isEqualTo("销售额");
        assertThat(resp.description()).isEqualTo("月度统计");
        assertThat(resp.chartType()).isEqualTo(ChartType.KPI);
        assertThat(resp.datasetId()).isEqualTo(10L);
        assertThat(resp.datasetName()).isEqualTo("订单表");
        assertThat(resp.ownerName()).isEqualTo("编辑者");
        assertThat(resp.version()).isZero();
        assertThat(resp.spec().has("extra")).isFalse();
        assertThat(resp.spec().get("filters").isArray()).isTrue();
        assertThat(resp.spec().get("filters")).isEmpty();
        assertThat(resp.spec().has("limit")).isFalse();
        // The default of the column is another one, so it has to be written.
        assertThat(resp.visibility()).isEqualTo(SPECIFIC_USERS);

        InOrder order = inOrder(repository, fieldUsageWriter);
        order.verify(repository).save(argThat(chart -> chart.visibility() == SPECIFIC_USERS));
        order.verify(fieldUsageWriter).replace(eq(50L), eq(resolved.referencedFieldIds()));
    }

    @Test
    void updateEnforcesOrder404Then403Then409Before422SpecValidation() {
        Chart existing = existingChart(50L, OWNER.id(), 2L);
        JsonNode badSpec = JSON.readTree("{\"specVersion\":99}");

        // 404 before anything else
        when(repository.findById(999L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.update(999L, new ChartRequests.Update("x", null, badSpec, 0L), OTHER_EDITOR))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> {
                    ApiException api = (ApiException) e;
                    assertThat(api.code()).isEqualTo(ErrorCode.NOT_FOUND);
                    assertThat(api.details()).isEqualTo(new NotFoundDetails(NotFoundDetails.ResourceType.CHART));
                });

        // 403 non-owner before 409 / 422
        when(repository.findById(50L)).thenReturn(Optional.of(existing));
        assertThatThrownBy(() -> service.update(50L, new ChartRequests.Update("x", null, badSpec, 0L), OTHER_EDITOR))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).code())
                .isEqualTo(ErrorCode.FORBIDDEN);

        // 409 version conflict before 422 spec validation
        assertThatThrownBy(() -> service.update(50L, new ChartRequests.Update("x", null, badSpec, 1L), OWNER))
                .isInstanceOf(VersionConflictException.class)
                .extracting(e -> ((VersionConflictException) e).currentVersion())
                .isEqualTo(2L);

        verify(queryService, never()).validateSpec(any(), any());
        verify(repository, never()).save(any());
        verify(fieldUsageWriter, never()).replace(any(Long.class), anyCollection());
    }

    /** 架构 §2.14.2: the right to use the chart's present dataset comes after the owner rule and before the version. */
    @Test
    void updateChecksTheOldDatasetAfterTheOwnerAndBeforeTheVersion() {
        when(repository.findById(50L)).thenReturn(Optional.of(existingChart(50L, OWNER.id(), 2L)));
        ChartRequests.Update stale = new ChartRequests.Update("x", null, kpiSpec(11L, 102L), 1L);

        assertThatThrownBy(() -> service.update(50L, stale, OTHER_EDITOR)).isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).code()).isEqualTo(ErrorCode.FORBIDDEN);
        verifyNoInteractions(datasets);

        ApiException refused = new ApiException(ErrorCode.DATASOURCE_NOT_GRANTED);
        doThrow(refused).when(datasets).requireUsable(OWNER, 10L);
        assertThatThrownBy(() -> service.update(50L, stale, OWNER)).isSameAs(refused);

        verifyNoInteractions(queryService, fieldUsageWriter, audit);
        verify(repository, never()).save(any());
    }

    /** US-95: saving is refused by the spec check, for the dataset in the request; nothing is written before it. */
    @Test
    void createAndUpdateWriteNothingWhenTheSpecIsRefused() {
        JsonNode raw = kpiSpec(11L, 102L);
        ApiException refused = new ApiException(ErrorCode.DATASOURCE_NOT_GRANTED);
        when(repository.findById(50L)).thenReturn(Optional.of(existingChart(50L, OWNER.id(), 0L)));
        when(queryService.validateSpec(raw, OWNER)).thenThrow(refused);

        assertThatThrownBy(() -> service.create(new ChartRequests.Create("c", null, raw), OWNER)).isSameAs(refused);
        assertThatThrownBy(() -> service.update(50L, new ChartRequests.Update("c", null, raw, 0L), OWNER))
                .isSameAs(refused);

        verify(datasets).requireUsable(OWNER, 10L);
        verify(repository, never()).save(any());
        verifyNoInteractions(fieldUsageWriter, audit);
    }

    /** "No datasets on it" must reach the statement as an empty set; {@code null} there means no filter. */
    @Test
    void listTellsADatasourceWithoutDatasetsFromNoFilter() {
        PageQuery page = new PageQuery(1, 20, new PageQuery.Sort(ChartSort.NAME, PageQuery.Direction.ASC), null);
        when(queries.list(any(), any(), any(), any(), any())).thenReturn(new PageResult<>(List.of(), 1, 20, 0));
        when(datasets.findIdsByDatasource(7L)).thenReturn(Set.of());

        service.list(page, 10L, ChartType.KPI, 7L, ADMIN);
        verify(queries).list(page, 10L, ChartType.KPI, Set.of(), ADMIN);

        service.list(page, 10L, ChartType.KPI, null, ADMIN);
        verify(queries).list(page, 10L, ChartType.KPI, null, ADMIN);
    }

    /** One statement for the page, and only for the charts whose number the reader may see. */
    @Test
    void listCountsTheVisibleUsersOfAPageAtOnce() {
        PageQuery page = new PageQuery(1, 20, new PageQuery.Sort(ChartSort.NAME, PageQuery.Direction.ASC), null);
        when(queries.list(any(), any(), any(), any(), any())).thenReturn(new PageResult<>(List.of(
                row(1, SPECIFIC_USERS, OWNER.id()), row(2, SPECIFIC_USERS, OTHER_EDITOR.id()),
                row(3, ALL_USERS, OWNER.id()), row(4, SPECIFIC_USERS, OWNER.id())), 1, 20, 4));
        when(queries.countVisibleUsers(List.of(1L, 4L))).thenReturn(Map.of(1L, 0, 4L, 3));

        assertThat(service.list(page, null, null, null, OWNER).items())
                .extracting(ChartResponse.Summary::visibleUserCount).containsExactly(0, null, null, 3);

        verify(queries).countVisibleUsers(any());
        service.list(page, null, null, null, ADMIN);
        verify(queries).countVisibleUsers(List.of(1L, 2L, 4L));
        service.list(page, null, null, null, VIEWER);
        verify(queries).countVisibleUsers(List.of());
    }

    private static ChartQueries.SummaryRow row(long id, ResourceVisibility visibility, long ownerId) {
        return new ChartQueries.SummaryRow(id, "c" + id, null, ChartType.KPI, 10L, visibility, ownerId, 0, NOW, NOW);
    }

    @Test
    void updateDoesNotTouchFieldUsageWhenConcurrentOptimisticLockFails() {
        Chart existing = existingChart(50L, OWNER.id(), 1L);
        JsonNode raw = kpiSpec(10L, 102L);
        when(repository.findById(50L)).thenReturn(Optional.of(existing));
        when(queryService.validateSpec(raw, ADMIN)).thenReturn(resolvedKpi(10L, 102L));
        when(repository.save(any())).thenThrow(new OptimisticLockingFailureException("stale"));
        when(queries.findVersion(50L)).thenReturn(Optional.of(2L));

        assertThatThrownBy(() -> service.update(50L, new ChartRequests.Update("改名", null, raw, 1L), ADMIN))
                .isInstanceOf(VersionConflictException.class)
                .extracting(e -> ((VersionConflictException) e).currentVersion())
                .isEqualTo(2L);

        verify(fieldUsageWriter, never()).replace(any(Long.class), anyCollection());
    }

    @Test
    void translatesForeignKeyViolationsByConstraintNameOnWriteAndDelete() {
        JsonNode raw = kpiSpec(10L, 101L);
        when(queryService.validateSpec(raw, OWNER)).thenReturn(resolvedKpi(10L, 101L));

        // fk_chart_dataset_id -> 422 CHART_SPEC_INVALID (datasetId, DATASET_NOT_FOUND)
        doThrow(fkViolation("23503", "fk_chart_dataset_id")).when(repository).save(any());
        assertThatThrownBy(() -> service.create(new ChartRequests.Create("c", null, raw), OWNER))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> {
                    ApiException api = (ApiException) e;
                    assertThat(api.code()).isEqualTo(ErrorCode.CHART_SPEC_INVALID);
                    assertThat(api.details()).isEqualTo(
                            new SpecError("datasetId", ChartSpecErrorReason.DATASET_NOT_FOUND));
                });

        // fk_chart_owner_id -> 401 UNAUTHENTICATED
        doThrow(fkViolation("23503", "fk_chart_owner_id")).when(repository).save(any());
        assertThatThrownBy(() -> service.create(new ChartRequests.Create("c", null, raw), OWNER))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).code())
                .isEqualTo(ErrorCode.UNAUTHENTICATED);

        // fk_chart_field_usage_field_id -> 422 CHART_SPEC_INVALID ("", FIELD_NOT_FOUND)
        doReturn(existingChart(50L, OWNER.id(), 0L)).when(repository).save(any());
        doThrow(fkViolation("23503", "fk_chart_field_usage_field_id"))
                .when(fieldUsageWriter).replace(eq(50L), anyCollection());
        assertThatThrownBy(() -> service.create(new ChartRequests.Create("c", null, raw), OWNER))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> {
                    ApiException api = (ApiException) e;
                    assertThat(api.code()).isEqualTo(ErrorCode.CHART_SPEC_INVALID);
                    assertThat(api.details()).isEqualTo(
                            new SpecError("", ChartSpecErrorReason.FIELD_NOT_FOUND));
                });

        // Delete: fk_dashboard_chart_chart_id -> 409 RESOURCE_IN_USE (no list)
        when(repository.findById(50L)).thenReturn(Optional.of(existingChart(50L, OWNER.id(), 0L)));
        doThrow(fkViolation("23001", "fk_dashboard_chart_chart_id")).when(repository).deleteById(50L);
        assertThatThrownBy(() -> service.delete(50L, OWNER))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> {
                    ApiException api = (ApiException) e;
                    assertThat(api.code()).isEqualTo(ErrorCode.RESOURCE_IN_USE);
                    assertThat(api.details()).isEqualTo(ResourceInUseDetails.UNKNOWN);
                });

        // Unrelated integrity violation propagates as-is
        DataIntegrityViolationException other = fkViolation("23503", "fk_unrelated");
        doThrow(other).when(repository).deleteById(50L);
        assertThatThrownBy(() -> service.delete(50L, OWNER)).isSameAs(other);
        verifyNoInteractions(audit);
    }

    /** A constraint violation of the audit insert must not be reported as a problem of the request (架构 §2.13.2). */
    @Test
    void integrityViolationsOfTheAuditInsertAreNotTranslated() {
        JsonNode raw = kpiSpec(10L, 101L);
        Chart existing = existingChart(50L, OWNER.id(), 0L);
        when(queryService.validateSpec(raw, OWNER)).thenReturn(resolvedKpi(10L, 101L));
        when(repository.findById(50L)).thenReturn(Optional.of(existing));
        when(repository.save(any())).thenReturn(existing);

        for (String constraint : List.of("fk_chart_dataset_id", "fk_chart_owner_id", "fk_chart_field_usage_field_id",
                "fk_dashboard_chart_chart_id")) {
            DataIntegrityViolationException violation = fkViolation("23503", constraint);
            doThrow(violation).when(audit).record(any());

            assertThatThrownBy(() -> service.create(new ChartRequests.Create("c", null, raw), OWNER))
                    .isSameAs(violation);
            assertThatThrownBy(() -> service.update(50L, new ChartRequests.Update("c", null, raw, 0L), OWNER))
                    .isSameAs(violation);
            assertThatThrownBy(() -> service.delete(50L, OWNER)).isSameAs(violation);
        }
    }

    @Test
    void deleteLocksTheRowBeforeReadingAndAuditsAfterDeleting() {
        when(repository.findById(50L)).thenReturn(Optional.of(existingChart(50L, OWNER.id(), 0L)));

        service.delete(50L, ADMIN);

        InOrder order = inOrder(queries, repository, audit);
        order.verify(queries).lock(50L);
        order.verify(repository).findById(50L);
        order.verify(repository).deleteById(50L);
        order.verify(audit).record(AuditEvent.of(AuditAction.CHART_DELETED, AuditTargetType.CHART, 50L, "旧图表",
                Map.of("chartType", "KPI", "datasetId", 10L)));
    }

    @Test
    void previewAndGetDataDelegateThroughQueryServiceWithMatchingEntries() {
        JsonNode adHocSpec = kpiSpec(10L, 101L);
        QueryResult expected = new QueryResult(List.of(), List.of(), false, 1);
        when(queryService.run(any(), any())).thenReturn(expected);

        QueryResult previewResult = service.preview(new ChartRequests.Preview(adHocSpec), OWNER);
        assertThat(previewResult).isSameAs(expected);

        ArgumentCaptor<ChartQuery> reqCaptor = ArgumentCaptor.forClass(ChartQuery.class);
        ArgumentCaptor<QueryContext> ctxCaptor = ArgumentCaptor.forClass(QueryContext.class);
        verify(queryService).run(reqCaptor.capture(), ctxCaptor.capture());
        assertThat(reqCaptor.getValue().entry()).isEqualTo(QueryEntry.CHART_PREVIEW);
        assertThat(reqCaptor.getValue().spec()).isEqualTo(adHocSpec);
        assertThat(reqCaptor.getValue().extraFilters()).isEmpty();
        assertThat(ctxCaptor.getValue()).isEqualTo(new QueryContext(OWNER.id(), OWNER.role(), QueryEntry.CHART_PREVIEW));
        verify(repository, never()).save(any());

        // getData: missing chart -> 404 CHART
        when(repository.findById(999L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.getData(999L, VIEWER))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> {
                    ApiException api = (ApiException) e;
                    assertThat(api.code()).isEqualTo(ErrorCode.NOT_FOUND);
                    assertThat(api.details()).isEqualTo(new NotFoundDetails(NotFoundDetails.ResourceType.CHART));
                });

        // getData: saved chart -> runs saved spec with CHART_DATA and reader's role
        Chart saved = existingChart(50L, OWNER.id(), 0L);
        when(repository.findById(50L)).thenReturn(Optional.of(saved));
        QueryResult dataResult = service.getData(50L, VIEWER);
        assertThat(dataResult).isSameAs(expected);

        verify(queryService).run(
                ChartQuery.data(saved.spec().value()),
                new QueryContext(VIEWER.id(), VIEWER.role(), QueryEntry.CHART_DATA, 50L, null));
    }

    @Test
    void exportForwardsQueryFailuresBeforeWritingAnything() {
        Chart saved = existingChart(50L, OWNER.id(), 0L);
        when(repository.findById(50L)).thenReturn(Optional.of(saved));
        for (ErrorCode code : List.of(ErrorCode.QUERY_TIMEOUT, ErrorCode.QUERY_BUSY, ErrorCode.QUERY_FAILED,
                ErrorCode.CHART_SPEC_INVALID, ErrorCode.DATASOURCE_UNAVAILABLE, ErrorCode.PIVOT_TOO_MANY_COLUMNS)) {
            ApiException failure = new ApiException(code);
            doThrow(failure).when(queryService).run(ChartQuery.export(saved.spec().value()),
                    new QueryContext(VIEWER.id(), VIEWER.role(), QueryEntry.CHART_EXPORT, 50L, null));
            assertThatThrownBy(() -> service.export(50L, VIEWER)).isSameAs(failure);
        }
        verifyNoInteractions(files, audit);
    }

    @Test
    void previewSqlAndGetSqlOnlyGenerateWithTheEntriesOfTheirDataCounterparts() {
        JsonNode adHocSpec = kpiSpec(10L, 101L);
        GeneratedSql expected = new GeneratedSql("SELECT 1", List.of(), DatabaseKind.POSTGRESQL, "UTC", 1000,
                "0123456789abcdef");
        when(queryService.generateSql(any(), any())).thenReturn(expected);
        when(repository.findById(50L)).thenReturn(Optional.of(existingChart(50L, OWNER.id(), 0L)));
        when(repository.findById(999L)).thenReturn(Optional.empty());

        assertThat(service.previewSql(new ChartRequests.Preview(adHocSpec), OWNER)).isSameAs(expected);
        verify(queryService).generateSql(ChartQuery.preview(adHocSpec),
                new QueryContext(OWNER.id(), OWNER.role(), QueryEntry.CHART_PREVIEW));

        // No owner check: another EDITOR may look.
        assertThat(service.getSql(50L, OTHER_EDITOR)).isSameAs(expected);
        verify(queryService).generateSql(ChartQuery.data(kpiSpec(10L, 101L)),
                new QueryContext(OTHER_EDITOR.id(), OTHER_EDITOR.role(), QueryEntry.CHART_DATA, 50L, null));

        assertThatThrownBy(() -> service.getSql(999L, ADMIN)).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND);
            assertThat(e.details()).isEqualTo(new NotFoundDetails(NotFoundDetails.ResourceType.CHART));
        });
        verifyNoMoreInteractions(queryService);
        verify(repository, never()).save(any());
    }

    /** 架构 §2.18.1: with nothing but the chart and its list read, whatever comes later in the order of checks. */
    @Test
    void refusesEveryEndpointOfAnInvisibleChartBeforeAnythingElse() {
        when(repository.findById(50L)).thenReturn(Optional.of(restrictedChart()));
        ChartRequests.Update stale = new ChartRequests.Update("x", null, kpiSpec(11L, 102L), 1L);
        CurrentUser ownerNowViewer = new CurrentUser(OWNER.id(), Role.VIEWER);

        for (CurrentUser user : List.of(OTHER_EDITOR, VIEWER, ownerNowViewer)) {
            for (ThrowingCallable call : List.<ThrowingCallable>of(() -> service.get(50L, user),
                    () -> service.update(50L, stale, user), () -> service.delete(50L, user),
                    () -> service.getData(50L, user), () -> service.export(50L, user),
                    () -> service.getSql(50L, user))) {
                assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.RESOURCE_NOT_VISIBLE);
                    assertThat(e.getMessage()).isEqualTo("你没有权限查看这张图表");
                    assertThat(e.details()).isNull();
                });
            }
        }
        verifyNoInteractions(queryService, datasets, users, fieldUsageWriter, files, audit, transactions);
        verify(repository, never()).save(any());
        verify(repository, never()).deleteById(any());
    }

    /** The list is only asked for a chart that has one, and for the user of the request. */
    @Test
    void theVisibilityListOpensTheChartButNotForWriting() {
        when(repository.findById(50L)).thenReturn(Optional.of(restrictedChart()));
        when(queries.isOnVisibilityList(50L, OTHER_EDITOR.id())).thenReturn(true);

        assertThat(service.get(50L, OTHER_EDITOR).visibleUserCount()).isNull();
        service.getData(50L, OTHER_EDITOR);
        verify(queryService).run(any(), any());
        assertThatThrownBy(() -> service.delete(50L, OTHER_EDITOR)).isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).code()).isEqualTo(ErrorCode.FORBIDDEN);
        verify(repository, never()).deleteById(any());

        when(repository.findById(51L)).thenReturn(Optional.of(existingChart(51L, OWNER.id(), 0L)));
        service.get(51L, VIEWER);
        verify(queries, never()).isOnVisibilityList(eq(51L), anyLong());
    }

    private static Chart restrictedChart() {
        Chart chart = existingChart(50L, OWNER.id(), 2L);
        return new Chart(chart.id(), chart.name(), chart.description(), chart.chartType(), chart.datasetId(),
                chart.specVersion(), chart.spec(), SPECIFIC_USERS, chart.ownerId(), chart.version(), NOW, NOW);
    }

    private static ResolvedSpec resolvedKpi(long datasetId, long fieldId) {
        DatasetLookup.Field field = new DatasetLookup.Field(fieldId, "amount", 1, DataType.DECIMAL, false,
                "金额", FieldRole.MEASURE, Aggregation.SUM, false);
        DatasetLookup.Dataset dataset = new DatasetLookup.Dataset(datasetId, 1L, DatasetKind.TABLE, "sample",
                "sales_orders", null, List.of(field));
        ChartSpec.Kpi spec = new ChartSpec.Kpi(1, ChartType.KPI, datasetId,
                List.of(new ChartSpec.Measure(fieldId, Aggregation.SUM)), List.of(), null, null);
        return new ResolvedSpec(spec, dataset, Map.of(fieldId, field));
    }

    private static JsonNode kpiSpec(long datasetId, long fieldId) {
        return JSON.readTree("""
                {"specVersion":1,"chartType":"KPI","datasetId":%d,"measures":[{"fieldId":%d,"aggregation":"SUM"}]}
                """.formatted(datasetId, fieldId));
    }

    private static Chart existingChart(long id, long ownerId, long version) {
        return new Chart(id, "旧图表", "旧描述", ChartType.KPI, 10L, 1, new ChartSpecJson(kpiSpec(10L, 101L)), ALL_USERS,
                ownerId, version, NOW, NOW);
    }

    private static DataIntegrityViolationException fkViolation(String sqlState, String constraintName) {
        // PostgreSQL wire format for ServerErrorMessage: 'C' = SQLSTATE, 'n' = constraint name, '\0' terminated.
        ServerErrorMessage msg = new ServerErrorMessage("C" + sqlState + "\0n" + constraintName + "\0");
        return new DataIntegrityViolationException("fk violation", new PSQLException(msg));
    }
}
