package org.aibi.report;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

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
import org.aibi.common.security.Role;
import org.aibi.common.time.ServerTimeZone;
import org.aibi.common.type.DataType;
import org.aibi.common.web.PageQuery;
import org.aibi.common.web.PageResult;
import org.aibi.dataset.api.DatasetDirectory;
import org.aibi.export.CellTextTooLongException;
import org.aibi.export.ExcelExporter;
import org.aibi.query.QueryService;
import org.aibi.query.request.FieldValuesQuery;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.request.ReportQuery;
import org.aibi.query.request.ReportSourcesQuery;
import org.aibi.query.request.ReportTimeBudget;
import org.aibi.query.result.FieldValues;
import org.aibi.query.result.GeneratedReportSql;
import org.aibi.query.result.QueryRowsLimitDetails;
import org.aibi.query.result.ReportRows;
import org.aibi.query.result.ValueNotUniqueDetails;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.query.spi.FieldRole;
import org.aibi.report.render.ReportDataInvalidDetails;
import org.aibi.report.render.ReportRenderer;
import org.aibi.report.render.ReportResult;
import org.aibi.report.render.ReportSlots;
import org.aibi.report.template.ReportInvalidDetails;
import org.aibi.report.template.ReportInvalidReason;
import org.aibi.report.template.ReportProblem;
import org.aibi.report.template.ReportTooLargeDetails;
import org.aibi.support.Violations;
import org.aibi.user.api.UserDirectory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * What cannot be timed or seen from outside: the write order, foreign keys violated by a concurrent delete (架构 §2.5.4)
 * and which checks come before which. The rest is tested over HTTP.
 */
class ReportServiceTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final CurrentUser OWNER = new CurrentUser(2, Role.EDITOR);
    private static final CurrentUser ADMIN = new CurrentUser(1, Role.ADMIN);
    private static final CurrentUser VIEWER = new CurrentUser(3, Role.VIEWER);
    private static final CurrentUser OTHER_EDITOR = new CurrentUser(4, Role.EDITOR);
    private static final long OLD_DATASET = 5;
    private static final long NEW_DATASET = 6;
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-25T00:00:00Z"), ZoneOffset.UTC);
    private static final ServerTimeZone TIME_ZONE = new ServerTimeZone(ZoneId.of("Asia/Shanghai"));

    /** What {@link #valueTemplate} gets. */
    private static final Map<String, ReportRows> CITY = Map.of("s1", new ReportRows(List.of(new ReportRows.LevelRows(
            List.of(), List.of(new ReportRows.Row(new int[0], new Object[] {"上海"})))), Map.of()));

    private final ReportRepository repository = mock(ReportRepository.class);
    private final ReportQueries queries = mock(ReportQueries.class);
    private final ReportUsageWriter usageWriter = mock(ReportUsageWriter.class);
    private final DatasetDirectory datasets = mock(DatasetDirectory.class);
    private final DatasetLookup datasetLookup = mock(DatasetLookup.class);
    private final AuditRecorder audit = mock(AuditRecorder.class);
    private final QueryService queryService = mock(QueryService.class);
    private final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
    private final ReportSlots slots = new ReportSlots(4, 2, 5);
    private final ReportRenderer renderer = new ReportRenderer(queryService, slots, new ReportProperties(100_000, 4, 2),
            CLOCK, TIME_ZONE, new ExcelExporter());
    private final ReportService service = new ReportService(repository, queries, usageWriter, datasets, datasetLookup,
            mock(UserDirectory.class), new OwnershipGuard(),
            new TransactionTemplate(transactionManager), CLOCK, JSON, audit, renderer, queryService);

    @BeforeEach
    void setUp() {
        when(queryService.reportTimeBudget()).thenReturn(new ReportTimeBudget(Duration.ofSeconds(30)));
        when(transactionManager.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        when(repository.findById(1L)).thenReturn(Optional.of(new Report(1L, "Before", null,
                ReportVisibility.UNPUBLISHED, 1, new ReportTemplateJson(template(OLD_DATASET)), OWNER.id(), 3L,
                Instant.EPOCH, Instant.EPOCH)));
        when(repository.save(any())).thenAnswer(call -> {
            Report saved = call.getArgument(0);
            return new Report(1L, saved.name(), saved.description(), saved.visibility(), saved.templateVersion(),
                    saved.template(), saved.ownerId(), 4L, saved.createdAt(), saved.updatedAt());
        });
        when(queries.findDatasetIds(1)).thenReturn(List.of(OLD_DATASET));
        when(datasets.findNames(anyCollection())).thenReturn(Map.of(NEW_DATASET, "new"));
        when(datasetLookup.find(NEW_DATASET)).thenReturn(Optional.of(new DatasetLookup.Dataset(NEW_DATASET, 1L,
                DatasetKind.TABLE, "sample", "orders", null, List.of(
                        new DatasetLookup.Field(10L, "city", 1, DataType.STRING, false, "city", FieldRole.DIMENSION,
                                null, false),
                        new DatasetLookup.Field(11L, "order_date", 2, DataType.DATE, false, "order_date",
                                FieldRole.DIMENSION, null, false)))));
    }

    private static JsonNode template(long datasetId) {
        return JSON.readTree("""
                {"templateVersion":1,"rowCount":1,"columnCount":1,"cells":[],
                 "sources":[{"id":"s1","name":"a","datasetId":%d}]}""".formatted(datasetId));
    }

    private void create() {
        service.create(new ReportRequests.Create("Made", null, template(NEW_DATASET)), OWNER);
    }

    private void update(long version, JsonNode template) {
        service.update(1, new ReportRequests.Update("After", null, template, version), OWNER);
    }

    private static ApiException refused(Runnable request) {
        ApiException refused = catchThrowableOfType(ApiException.class, request::run);
        assertThat(refused).as("refused").isNotNull();
        return refused;
    }

    @Test
    void updateChecksTheOldDatasetsThenTheVersionThenTheNewOnesAndWritesTheRootFirst() {
        update(3, template(NEW_DATASET));

        ArgumentCaptor<TransactionDefinition> defs = ArgumentCaptor.forClass(TransactionDefinition.class);
        InOrder order = inOrder(transactionManager, repository, queries, datasets, datasetLookup, usageWriter, audit);
        order.verify(transactionManager).getTransaction(defs.capture());
        order.verify(repository).findById(1L);
        order.verify(queries).findDatasetIds(1L);
        order.verify(transactionManager).commit(any());
        order.verify(datasets).requireUsable(OWNER, OLD_DATASET);
        order.verify(datasets).findNames(anyCollection());
        order.verify(datasets).requireUsable(OWNER, NEW_DATASET);
        order.verify(datasetLookup).find(NEW_DATASET);
        order.verify(transactionManager).getTransaction(defs.capture());
        order.verify(repository).save(any());
        order.verify(usageWriter).replace(eq(1L), any());
        order.verify(audit).record(any());
        order.verify(transactionManager).commit(any());

        assertThat(defs.getAllValues()).hasSize(2);
        TransactionDefinition readDef = defs.getAllValues().get(0);
        assertThat(readDef.isReadOnly()).isTrue();
        assertThat(readDef.getIsolationLevel()).isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        TransactionDefinition writeDef = defs.getAllValues().get(1);
        assertThat(writeDef.isReadOnly()).isFalse();
        assertThat(writeDef.getIsolationLevel()).isEqualTo(TransactionDefinition.ISOLATION_DEFAULT);
    }

    @Test
    void missingReportRollsBackReadOnlySnapshotWithoutQueryingDatasets() {
        when(repository.findById(99L)).thenReturn(Optional.empty());

        assertThat(refused(() -> service.render(99L, null, OWNER)).code()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(refused(() -> service.update(99L,
                new ReportRequests.Update("After", null, template(NEW_DATASET), 0L), OWNER)).code())
                .isEqualTo(ErrorCode.NOT_FOUND);

        ArgumentCaptor<TransactionDefinition> defs = ArgumentCaptor.forClass(TransactionDefinition.class);
        verify(transactionManager, times(2)).getTransaction(defs.capture());
        assertThat(defs.getAllValues()).allSatisfy(def -> {
            assertThat(def.isReadOnly()).isTrue();
            assertThat(def.getIsolationLevel()).isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        });
        verify(transactionManager, times(2)).rollback(any());
        verify(transactionManager, never()).commit(any());
        verify(queries, never()).findDatasetIds(99L);
        verifyNoInteractions(datasets, datasetLookup, queryService);
    }

    @Test
    void aStaleVersionIsToldBeforeTheTemplateIsRead() {
        assertThat(refused(() -> update(2, template(NEW_DATASET)))).isInstanceOf(VersionConflictException.class);
        assertThat(refused(() -> update(2, JSON.createObjectNode()))).isInstanceOf(VersionConflictException.class);

        verify(datasets, never()).requireUsable(any(), eq(NEW_DATASET));
        verify(repository, never()).save(any());
    }

    @Test
    void aSaveInBetweenIsAVersionConflictAndADeleteIsNotFound() {
        doThrow(new OptimisticLockingFailureException("stale")).when(repository).save(any());
        when(queries.findVersion(1)).thenReturn(Optional.of(8L), Optional.empty());

        assertThat(refused(() -> update(3, template(NEW_DATASET))).code()).isEqualTo(ErrorCode.VERSION_CONFLICT);
        assertThat(refused(() -> update(3, template(NEW_DATASET))).code()).isEqualTo(ErrorCode.NOT_FOUND);
        verifyNoInteractions(usageWriter, audit);
    }

    @ParameterizedTest
    @CsvSource({"fk_report_dataset_dataset_id, DATASET_NOT_FOUND", "fk_report_field_usage_field, FIELD_NOT_FOUND"})
    void whatWasDeletedSinceTheChecksIsToldAsAProblem(String constraint, ReportInvalidReason reason) {
        doThrow(Violations.inBatch("23503", constraint)).when(usageWriter).replace(anyLong(), any());

        for (Runnable request : List.<Runnable>of(this::create, () -> update(3, template(NEW_DATASET)))) {
            ApiException refused = refused(request);
            assertThat(refused.code()).isEqualTo(ErrorCode.REPORT_INVALID);
            assertThat(((ReportInvalidDetails) refused.details()).problems())
                    .extracting(ReportProblem::path, ReportProblem::reason)
                    .containsExactly(tuple("", reason));
        }
        verifyNoInteractions(audit);
    }

    /** The same answer as for a delete just before the write; a 404 would mean the report. */
    @Test
    void aDatasetOfTheNewTemplateDeletedBeforeTheGrantCheckIsToldAsAProblem() {
        doThrow(datasetNotFound()).when(datasets).requireUsable(OWNER, NEW_DATASET);

        for (Runnable request : List.<Runnable>of(this::create, () -> update(3, template(NEW_DATASET)))) {
            ApiException refused = refused(request);
            assertThat(refused.code()).isEqualTo(ErrorCode.REPORT_INVALID);
            assertThat(((ReportInvalidDetails) refused.details()).problems())
                    .extracting(ReportProblem::path, ReportProblem::reason)
                    .containsExactly(tuple("", ReportInvalidReason.DATASET_NOT_FOUND));
        }
        verify(repository, never()).save(any());
        verifyNoInteractions(usageWriter, audit);
    }

    /** A dataset deleted between the grant check and loading fields for step 4 ends as DATASET_NOT_FOUND too. */
    @Test
    void aDatasetDeletedBeforeStepFourIsToldAsAProblem() {
        when(datasetLookup.find(NEW_DATASET)).thenReturn(Optional.empty());

        for (Runnable request : List.<Runnable>of(this::create, () -> update(3, template(NEW_DATASET)))) {
            ApiException refused = refused(request);
            assertThat(refused.code()).isEqualTo(ErrorCode.REPORT_INVALID);
            assertThat(((ReportInvalidDetails) refused.details()).problems())
                    .extracting(ReportProblem::path, ReportProblem::reason)
                    .containsExactly(tuple("", ReportInvalidReason.DATASET_NOT_FOUND));
        }
        verify(repository, never()).save(any());
        verifyNoInteractions(usageWriter, audit);
    }

    /** Normalization sorts cells by row/column, while step 4-7 problem paths must use the indices as sent. */
    @Test
    void stepFourToSevenPathsUseTheOrderSentBeforeNormalization() {
        JsonNode sent = JSON.readTree("""
                {"templateVersion":1,"rowCount":5,"columnCount":5,
                 "sources":[{"id":"s1","name":"a","datasetId":%d}],
                 "cells":[
                   {"id":"c-low","row":5,"column":1,"content":{"type":"AGGREGATE","sourceId":"s1","fieldId":999,"aggregation":"SUM"}},
                   {"id":"c-high","row":1,"column":1,"expand":"DOWN","content":{"type":"GROUP","sourceId":"s1","fieldId":11}}
                 ]}""".formatted(NEW_DATASET));

        ApiException refused = refused(() -> service.create(new ReportRequests.Create("Made", null, sent), OWNER));

        assertThat(refused.code()).isEqualTo(ErrorCode.REPORT_INVALID);
        assertThat(((ReportInvalidDetails) refused.details()).problems())
                .extracting(ReportProblem::path, ReportProblem::cellId, ReportProblem::reason)
                .containsExactly(
                        tuple("cells[1].content.timeGrain", "c-high", ReportInvalidReason.GRAIN_REQUIRED),
                        tuple("cells[0].content.fieldId", "c-low", ReportInvalidReason.FIELD_NOT_FOUND));
    }

    @Test
    void otherRefusalsOfTheGrantCheckAndThoseOfTheOldTemplateStayAsTheyAre() {
        doThrow(new ApiException(ErrorCode.DATASOURCE_NOT_GRANTED)).when(datasets).requireUsable(OWNER, NEW_DATASET);
        assertThat(refused(this::create).code()).isEqualTo(ErrorCode.DATASOURCE_NOT_GRANTED);
        assertThat(refused(() -> update(3, template(NEW_DATASET))).code())
                .isEqualTo(ErrorCode.DATASOURCE_NOT_GRANTED);

        doThrow(datasetNotFound()).when(datasets).requireUsable(OWNER, OLD_DATASET);
        assertThat(refused(() -> update(3, template(NEW_DATASET))).code()).isEqualTo(ErrorCode.NOT_FOUND);
    }

    private static ApiException datasetNotFound() {
        return new ApiException(ErrorCode.NOT_FOUND, null,
                new NotFoundDetails(NotFoundDetails.ResourceType.DATASET));
    }

    @Test
    void aDeletedOwnerIsUnauthenticated() {
        doThrow(Violations.foreignKey("fk_report_owner_id")).when(repository).save(any());

        assertThat(refused(this::create).code()).isEqualTo(ErrorCode.UNAUTHENTICATED);
    }

    @Test
    void otherViolationsAreNotGuessed() {
        doThrow(Violations.of("23514", "ck_report_name")).when(repository).save(any());
        assertThat(catchThrowableOfType(DataIntegrityViolationException.class, this::create)).isNotNull();
    }

    @Test
    void otherViolationsOfTheDerivedTablesAreNotGuessedEither() {
        doThrow(Violations.inBatch("23505", "pk_report_field_usage")).when(usageWriter).replace(anyLong(), any());

        assertThat(catchThrowableOfType(DataIntegrityViolationException.class, this::create)).isNotNull();
    }

    // ---- preview & render --------------------------------------------------------------------------

    private static JsonNode valueTemplate(long datasetId, long fieldId) {
        return JSON.readTree("""
                {"templateVersion":1,"rowCount":1,"columnCount":1,
                 "sources":[{"id":"s1","name":"订单","datasetId":%d}],
                 "cells":[{"id":"c-a1","row":1,"column":1,"content":{"type":"VALUE","sourceId":"s1","fieldId":%d}}]}"""
                .formatted(datasetId, fieldId));
    }

    private void stubReport(ReportVisibility visibility, JsonNode template, long datasetId) {
        when(repository.findById(1L)).thenReturn(Optional.of(new Report(1L, "Sales", null, visibility, 1,
                new ReportTemplateJson(template), OWNER.id(), 0L, Instant.EPOCH, Instant.EPOCH)));
        when(queries.findDatasetIds(1L)).thenReturn(List.of(datasetId));
        when(datasets.findNames(anyCollection())).thenReturn(Map.of(datasetId, "orders"));
        when(datasetLookup.find(datasetId)).thenReturn(Optional.of(new DatasetLookup.Dataset(datasetId, 11L,
                DatasetKind.TABLE, "sample", "orders", null, List.of(
                        new DatasetLookup.Field(10L, "city", 1, DataType.STRING, false, "城市", FieldRole.DIMENSION,
                                null, false)))));
    }

    private static ReportQuery onlyQuery(ArgumentCaptor<ReportSourcesQuery> captor) {
        assertThat(captor.getValue().sources()).hasSize(1);
        assertThat(captor.getValue().alignments()).isEmpty();
        return captor.getValue().sources().getFirst().query();
    }

    @Test
    void previewUsesReportPreviewEntryWithoutGenericErrorsAndEnrichesQueryErrors() {
        JsonNode tpl = valueTemplate(NEW_DATASET, 10L);
        when(datasetLookup.find(NEW_DATASET)).thenReturn(Optional.of(new DatasetLookup.Dataset(NEW_DATASET, 11L,
                DatasetKind.TABLE, "sample", "orders", null, List.of(
                        new DatasetLookup.Field(10L, "city", 1, DataType.STRING, false, "城市", FieldRole.DIMENSION,
                                null, false)))));
        when(queryService.runReport(any(ReportSourcesQuery.class), any()))
                .thenThrow(new ApiException(ErrorCode.REPORT_DATA_INVALID, null, new ValueNotUniqueDetails("c-a1")));

        ApiException refused = refused(() -> service.preview(new ReportRequests.Preview(tpl, null), OWNER));

        assertThat(refused.code()).isEqualTo(ErrorCode.REPORT_DATA_INVALID);
        assertThat(refused.getMessage()).contains("A1").contains("城市");
        assertThat(refused.details()).isEqualTo(new ReportDataInvalidDetails(
                ReportDataInvalidDetails.Reason.VALUE_NOT_UNIQUE, "c-a1", "s1"));

        ArgumentCaptor<ReportSourcesQuery> queryCap = ArgumentCaptor.forClass(ReportSourcesQuery.class);
        ArgumentCaptor<QueryContext> ctxCap = ArgumentCaptor.forClass(QueryContext.class);
        verify(queryService).runReport(queryCap.capture(), ctxCap.capture());
        assertThat(onlyQuery(queryCap).entry()).isEqualTo(QueryEntry.REPORT_PREVIEW);
        assertThat(onlyQuery(queryCap).genericErrors()).isFalse();
        assertThat(ctxCap.getValue().reportId()).isNull();
    }

    @Test
    void renderUnpublishedRequiresGrantsEvenForUnusedSources() {
        stubReport(ReportVisibility.UNPUBLISHED, template(NEW_DATASET), NEW_DATASET);
        when(datasets.findUsable(OWNER, List.of(NEW_DATASET))).thenReturn(Set.of(NEW_DATASET));

        ReportResult result = service.render(1L, null, OWNER);

        assertThat(result.rowCount()).isEqualTo(1);
        assertThat(result.columnCount()).isEqualTo(1);
        verify(datasets).requireUsable(OWNER, NEW_DATASET);
        verifyNoInteractions(queryService);
    }

    @Test
    void renderUnpublishedWithBoundCellsUsesReportPreviewEntryWithoutGenericErrors() {
        stubReport(ReportVisibility.UNPUBLISHED, valueTemplate(NEW_DATASET, 10L), NEW_DATASET);
        when(datasets.findUsable(OWNER, List.of(NEW_DATASET))).thenReturn(Set.of(NEW_DATASET));
        when(queryService.runReport(any(ReportSourcesQuery.class), any())).thenReturn(CITY);

        ReportResult result = service.render(1L, null, OWNER);

        assertThat(result.cells()).hasSize(1);
        assertThat(result.cells().getFirst().value()).isEqualTo("上海");
        verify(datasets).requireUsable(OWNER, NEW_DATASET);

        ArgumentCaptor<ReportSourcesQuery> queryCap = ArgumentCaptor.forClass(ReportSourcesQuery.class);
        ArgumentCaptor<QueryContext> ctxCap = ArgumentCaptor.forClass(QueryContext.class);
        verify(queryService).runReport(queryCap.capture(), ctxCap.capture());
        assertThat(onlyQuery(queryCap).entry()).isEqualTo(QueryEntry.REPORT_PREVIEW);
        assertThat(onlyQuery(queryCap).genericErrors()).isFalse();
        assertThat(ctxCap.getValue().entry()).isEqualTo(QueryEntry.REPORT_PREVIEW);
        assertThat(ctxCap.getValue().reportId()).isEqualTo(1L);
    }

    @Test
    void renderUnpublishedReadsSnapshotInRepeatableReadTransactionBeforeChecksAndQuery() {
        stubReport(ReportVisibility.UNPUBLISHED, valueTemplate(NEW_DATASET, 10L), NEW_DATASET);
        when(datasets.findUsable(OWNER, List.of(NEW_DATASET))).thenReturn(Set.of(NEW_DATASET));
        when(queryService.runReport(any(ReportSourcesQuery.class), any())).thenReturn(CITY);

        service.render(1L, null, OWNER);

        ArgumentCaptor<TransactionDefinition> defCap = ArgumentCaptor.forClass(TransactionDefinition.class);
        InOrder order = inOrder(transactionManager, repository, queries, datasets, datasetLookup, queryService);
        order.verify(transactionManager).getTransaction(defCap.capture());
        order.verify(repository).findById(1L);
        order.verify(queries).findDatasetIds(1L);
        order.verify(transactionManager).commit(any());
        order.verify(datasets).requireUsable(OWNER, NEW_DATASET);
        order.verify(datasets).findUsable(OWNER, List.of(NEW_DATASET));
        order.verify(datasets).findNames(anyCollection());
        order.verify(datasetLookup).find(NEW_DATASET);
        order.verify(queryService).runReport(any(ReportSourcesQuery.class), any());

        assertThat(defCap.getValue().isReadOnly()).isTrue();
        assertThat(defCap.getValue().getIsolationLevel()).isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        verify(transactionManager, times(1)).getTransaction(any());
    }

    @Test
    void renderPublishedReadsSnapshotInRepeatableReadTransactionBeforeSeesDetailsAndQuery() {
        stubReport(ReportVisibility.ALL_USERS, valueTemplate(NEW_DATASET, 10L), NEW_DATASET);
        when(datasets.findUsable(OWNER, List.of(NEW_DATASET))).thenReturn(Set.of());
        when(queryService.runReport(any(ReportSourcesQuery.class), any())).thenReturn(CITY);

        service.render(1L, null, OWNER);

        ArgumentCaptor<TransactionDefinition> defCap = ArgumentCaptor.forClass(TransactionDefinition.class);
        InOrder order = inOrder(transactionManager, repository, queries, datasets, datasetLookup, queryService);
        order.verify(transactionManager).getTransaction(defCap.capture());
        order.verify(repository).findById(1L);
        order.verify(queries).findDatasetIds(1L);
        order.verify(transactionManager).commit(any());
        order.verify(datasets).findUsable(OWNER, List.of(NEW_DATASET));
        order.verify(datasets).findNames(anyCollection());
        order.verify(datasetLookup).find(NEW_DATASET);
        order.verify(queryService).runReport(any(ReportSourcesQuery.class), any());

        assertThat(defCap.getValue().isReadOnly()).isTrue();
        assertThat(defCap.getValue().getIsolationLevel()).isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        verify(transactionManager, times(1)).getTransaction(any());
        verify(datasets, never()).requireUsable(any(), anyLong());
    }

    @Test
    void renderPublishedUsesReportDataEntryAndMasksErrorsWhenCallerCannotSeeDetails() {
        // 1. REPORT_INVALID (missing field in stored template) masked for VIEWER and revoked owner, full for ADMIN/granted owner.
        stubReport(ReportVisibility.ALL_USERS, valueTemplate(NEW_DATASET, 999L), NEW_DATASET);

        ApiException viewerInvalid = refused(() -> service.render(1L, null, VIEWER));
        assertThat(viewerInvalid.code()).isEqualTo(ErrorCode.REPORT_INVALID);
        assertThat(viewerInvalid.getMessage()).isEqualTo("报表需要所有者处理");
        assertThat(viewerInvalid.details()).isNull();
        assertThat(viewerInvalid.getCause()).isNull();

        when(datasets.findUsable(OWNER, List.of(NEW_DATASET))).thenReturn(Set.of());
        ApiException revokedOwnerInvalid = refused(() -> service.render(1L, null, OWNER));
        assertThat(revokedOwnerInvalid.code()).isEqualTo(ErrorCode.REPORT_INVALID);
        assertThat(revokedOwnerInvalid.getMessage()).isEqualTo("报表需要所有者处理");
        assertThat(revokedOwnerInvalid.details()).isNull();
        assertThat(revokedOwnerInvalid.getCause()).isNull();

        ApiException adminInvalid = refused(() -> service.render(1L, null, ADMIN));
        assertThat(adminInvalid.code()).isEqualTo(ErrorCode.REPORT_INVALID);
        assertThat(adminInvalid.details()).isInstanceOf(ReportInvalidDetails.class);

        // 2. REPORT_DATA_INVALID (VALUE_NOT_UNIQUE) masked for non-owner EDITOR and VIEWER, full for granted owner.
        stubReport(ReportVisibility.ALL_USERS, valueTemplate(NEW_DATASET, 10L), NEW_DATASET);
        when(queryService.runReport(any(ReportSourcesQuery.class), any()))
                .thenThrow(new ApiException(ErrorCode.REPORT_DATA_INVALID, null, new ValueNotUniqueDetails("c-a1")));

        ApiException otherEditorData = refused(() -> service.render(1L, null, OTHER_EDITOR));
        assertThat(otherEditorData.code()).isEqualTo(ErrorCode.REPORT_DATA_INVALID);
        assertThat(otherEditorData.getMessage()).isEqualTo("报表需要所有者处理");
        assertThat(otherEditorData.details()).isNull();
        assertThat(otherEditorData.getCause()).isNull();

        ArgumentCaptor<ReportSourcesQuery> queryCap = ArgumentCaptor.forClass(ReportSourcesQuery.class);
        ArgumentCaptor<QueryContext> ctxCap = ArgumentCaptor.forClass(QueryContext.class);
        verify(queryService).runReport(queryCap.capture(), ctxCap.capture());
        assertThat(onlyQuery(queryCap).entry()).isEqualTo(QueryEntry.REPORT_DATA);
        assertThat(onlyQuery(queryCap).genericErrors()).isTrue();
        assertThat(ctxCap.getValue().reportId()).isEqualTo(1L);

        when(datasets.findUsable(OWNER, List.of(NEW_DATASET))).thenReturn(Set.of(NEW_DATASET));
        ApiException grantedOwnerData = refused(() -> service.render(1L, null, OWNER));
        assertThat(grantedOwnerData.code()).isEqualTo(ErrorCode.REPORT_DATA_INVALID);
        assertThat(grantedOwnerData.details()).isEqualTo(new ReportDataInvalidDetails(
                ReportDataInvalidDetails.Reason.VALUE_NOT_UNIQUE, "c-a1", "s1"));

        // 3. REPORT_TOO_LARGE (QUERY_ROWS) enriched with sourceId for ADMIN, masked for VIEWER.
        doThrow(new ApiException(ErrorCode.REPORT_TOO_LARGE, null,
                new QueryRowsLimitDetails(QueryRowsLimitDetails.LIMIT, 10_000, "s1")))
                .when(queryService).runReport(any(ReportSourcesQuery.class), any());

        ApiException viewerTooLarge = refused(() -> service.render(1L, null, VIEWER));
        assertThat(viewerTooLarge.code()).isEqualTo(ErrorCode.REPORT_TOO_LARGE);
        assertThat(viewerTooLarge.getMessage()).isEqualTo("数据太多，请缩小参数范围");
        assertThat(viewerTooLarge.details()).isNull();
        assertThat(viewerTooLarge.getCause()).isNull();

        ApiException adminTooLarge = refused(() -> service.render(1L, null, ADMIN));
        assertThat(adminTooLarge.code()).isEqualTo(ErrorCode.REPORT_TOO_LARGE);
        assertThat(adminTooLarge.getMessage()).contains("订单").contains("10000");
        assertThat(adminTooLarge.details()).isEqualTo(new ReportTooLargeDetails(
                ReportTooLargeDetails.Limit.QUERY_ROWS, 10_000, "s1"));
    }

    @Test
    void slotsAreAlwaysReleasedWhenQueryThrows() {
        ReportSlots tightSlots = new ReportSlots(1, 1, 5);
        ReportRenderer tightRenderer = new ReportRenderer(queryService, tightSlots,
                new ReportProperties(100_000, 1, 1), CLOCK, TIME_ZONE, new ExcelExporter());
        ReportService tightService = new ReportService(repository, queries, usageWriter, datasets, datasetLookup,
                mock(UserDirectory.class), new OwnershipGuard(),
                new TransactionTemplate(mock(PlatformTransactionManager.class)), CLOCK, JSON, audit, tightRenderer,
                queryService);

        stubReport(ReportVisibility.ALL_USERS, valueTemplate(NEW_DATASET, 10L), NEW_DATASET);
        when(queryService.runReport(any(ReportSourcesQuery.class), any()))
                .thenThrow(new ApiException(ErrorCode.QUERY_FAILED, "boom"))
                .thenReturn(CITY);

        assertThat(refused(() -> tightService.render(1L, null, ADMIN)).code()).isEqualTo(ErrorCode.QUERY_FAILED);
        // Slot must have been released so the next render immediately succeeds.
        ReportResult ok = tightService.render(1L, null, ADMIN);
        assertThat(ok.cells()).hasSize(1);
        assertThat(ok.cells().getFirst().value()).isEqualTo("上海");
    }

    /** 400 before 503 before the texts, and a refused text gives its slot back (架构 §2.15.4). */
    @Test
    void interpolatesTextsOnlyWhileHoldingASlotAndMasksAndReleasesWhenTheyAreTooLong() {
        ReportSlots tightSlots = new ReportSlots(1, 1, 5);
        ReportRenderer tightRenderer = new ReportRenderer(queryService, tightSlots,
                new ReportProperties(100_000, 1, 1), CLOCK, TIME_ZONE, new ExcelExporter());
        ReportService tightService = new ReportService(repository, queries, usageWriter, datasets, datasetLookup,
                mock(UserDirectory.class), new OwnershipGuard(),
                new TransactionTemplate(mock(PlatformTransactionManager.class)), CLOCK, JSON, audit, tightRenderer,
                queryService);
        // 11 cells × (1000 values × 1000 characters + 999 separators) > 10,000,000.
        ArrayNode cells = JSON.createArrayNode();
        for (int row = 1; row <= 11; row++) {
            cells.add(JSON.readTree("""
                    {"id":"c%d","row":%d,"column":1,"content":{"type":"TEXT","text":"",
                     "parts":[{"type":"PARAMETER","parameterId":"p1"}]}}""".formatted(row, row)));
        }
        cells.add(JSON.readTree("""
                {"id":"v","row":12,"column":1,"content":{"type":"VALUE","sourceId":"s1","fieldId":10}}"""));
        ObjectNode template = (ObjectNode) JSON.readTree("""
                {"templateVersion":1,"rowCount":12,"columnCount":1,
                 "parameters":[{"id":"p1","name":"城市","type":"MULTI_SELECT","valueType":"STRING"}],
                 "sources":[{"id":"s1","name":"订单","datasetId":%d}]}""".formatted(NEW_DATASET));
        template.set("cells", cells);
        stubReport(ReportVisibility.ALL_USERS, template, NEW_DATASET);
        when(queryService.runReport(any(ReportSourcesQuery.class), any())).thenReturn(CITY);
        ArrayNode longest = JSON.createArrayNode();
        for (int i = 0; i < 1000; i++) {
            longest.add("a".repeat(1000));
        }
        Map<String, JsonNode> tooLong = Map.of("p1", longest);
        Map<String, JsonNode> wrongType = Map.of("p1", JSON.readTree("\"x\""));

        try (ReportSlots.Lease ignored = tightSlots.acquire(List.of())) {
            assertThat(catchThrowableOfType(ValidationFailedException.class,
                    () -> tightService.render(1L, wrongType, ADMIN))).isNotNull();
            assertThat(refused(() -> tightService.render(1L, tooLong, ADMIN)).code()).isEqualTo(ErrorCode.QUERY_BUSY);
        }

        ApiException admin = refused(() -> tightService.render(1L, tooLong, ADMIN));
        assertThat(admin.code()).isEqualTo(ErrorCode.REPORT_TOO_LARGE);
        assertThat(admin.details()).isEqualTo(new ReportTooLargeDetails(
                ReportTooLargeDetails.Limit.RESULT_TEXT_LENGTH, 10_000_000, null));
        ApiException viewer = refused(() -> tightService.render(1L, tooLong, VIEWER));
        assertThat(viewer.code()).isEqualTo(ErrorCode.REPORT_TOO_LARGE);
        assertThat(viewer.getMessage()).isEqualTo("数据太多，请缩小参数范围");
        assertThat(viewer.details()).isNull();
        verifyNoInteractions(queryService);

        ReportResult ok = tightService.render(1L, Map.of("p1", JSON.readTree("[\"上海\",\"北京\"]")), VIEWER);
        assertThat(ok.cells()).hasSize(12);
        assertThat(ok.cells().getFirst().value()).isEqualTo("上海、北京");
    }

    // ---- the SQL -----------------------------------------------------------------------------------

    /** Published or not it is a preview: only that needs the grants once more in the query module. */
    @ParameterizedTest
    @EnumSource(ReportVisibility.class)
    void theSqlOfASavedReportIsAlwaysThatOfAPreviewAndNeedsTheGrants(ReportVisibility visibility) {
        stubReport(visibility, valueTemplate(NEW_DATASET, 10L), NEW_DATASET);
        ArgumentCaptor<QueryContext> ctx = ArgumentCaptor.forClass(QueryContext.class);
        when(queryService.generateReportSql(any(), ctx.capture(), any())).thenReturn(new GeneratedReportSql(1000,
                Map.of(NEW_DATASET, new GeneratedReportSql.Datasource(11, "MYSQL", "UTC")), Map.of(), List.of()));

        assertThat(service.getSql(1, null, OWNER).limit()).isEqualTo(1000);

        assertThat(ctx.getValue()).isEqualTo(QueryContext.ofReport(OWNER.id(), OWNER.role(), QueryEntry.REPORT_PREVIEW, 1L));
        verify(datasets).requireUsable(OWNER, NEW_DATASET);
        verify(queryService, never()).runReport(any(ReportSourcesQuery.class), any());
        verifyNoInteractions(audit);

        doThrow(new ApiException(ErrorCode.DATASOURCE_NOT_GRANTED)).when(datasets).requireUsable(OWNER, NEW_DATASET);
        assertThat(refused(() -> service.getSql(1, null, OWNER)).code()).isEqualTo(ErrorCode.DATASOURCE_NOT_GRANTED);
        assertThat(refused(() -> service.previewSql(new ReportRequests.Preview(valueTemplate(NEW_DATASET, 10L), null),
                OWNER)).code()).isEqualTo(ErrorCode.DATASOURCE_NOT_GRANTED);
        verify(queryService, times(1)).generateReportSql(any(), any(), any());
    }

    /** openapi: a 404 is only about the report itself, whether the dataset is missed by the grants or by the query. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aDatasetDeletedBeforeTheSqlIsGeneratedIsToldAsAProblem(boolean beforeTheGrants) {
        stubReport(ReportVisibility.UNPUBLISHED, valueTemplate(NEW_DATASET, 10L), NEW_DATASET);
        if (beforeTheGrants) {
            doThrow(datasetNotFound()).when(datasets).requireUsable(OWNER, NEW_DATASET);
        } else {
            when(queryService.generateReportSql(any(), any(), any())).thenThrow(datasetNotFound());
        }

        for (Runnable request : List.<Runnable>of(() -> service.getSql(1, null, OWNER),
                () -> service.previewSql(new ReportRequests.Preview(valueTemplate(NEW_DATASET, 10L), null), OWNER))) {
            ApiException refused = refused(request);
            assertThat(refused.code()).isEqualTo(ErrorCode.REPORT_INVALID);
            assertThat(((ReportInvalidDetails) refused.details()).problems()).singleElement()
                    .extracting(ReportProblem::reason).isEqualTo(ReportInvalidReason.DATASET_NOT_FOUND);
        }
    }

    // ---- export ------------------------------------------------------------------------------------

    /** One global slot, and an exporter that shows what is going on while the file is written. */
    private ReportService exportService(ReportSlots tightSlots, ExcelExporter exporter) {
        return new ReportService(repository, queries, usageWriter, datasets, datasetLookup,
                mock(UserDirectory.class), new OwnershipGuard(), new TransactionTemplate(transactionManager), CLOCK,
                JSON, audit, new ReportRenderer(queryService, tightSlots, new ReportProperties(100_000, 1, 1), CLOCK,
                        TIME_ZONE, exporter), queryService);
    }

    private void returnsCity() {
        when(queryService.runReport(any(ReportSourcesQuery.class), any())).thenReturn(CITY);
    }

    @Test
    void exportHoldsItsSlotUntilTheFileIsCompleteAndThenCommitsTheAuditRow() {
        ReportSlots tightSlots = new ReportSlots(1, 1, 5);
        ExcelExporter exporter = mock(ExcelExporter.class);
        when(exporter.exportXlsx(any())).thenAnswer(call -> {
            assertThat(refused(() -> tightSlots.acquire(List.of())).code()).isEqualTo(ErrorCode.QUERY_BUSY);
            verifyNoInteractions(audit);
            return new byte[] {1, 2, 3};
        });
        doAnswer(call -> {
            tightSlots.acquire(List.of()).close();
            return null;
        }).when(audit).record(any());
        stubReport(ReportVisibility.ALL_USERS, valueTemplate(NEW_DATASET, 10L), NEW_DATASET);
        returnsCity();

        ReportService.ReportFile file = exportService(tightSlots, exporter).export(1L, null, VIEWER);

        assertThat(file.content()).containsExactly(1, 2, 3);
        InOrder order = inOrder(queryService, exporter, transactionManager, audit);
        ArgumentCaptor<ReportSourcesQuery> query = ArgumentCaptor.forClass(ReportSourcesQuery.class);
        order.verify(queryService).runReport(query.capture(),
                eq(QueryContext.ofReport(VIEWER.id(), Role.VIEWER, QueryEntry.REPORT_EXPORT, 1L)));
        assertThat(onlyQuery(query).entry()).isEqualTo(QueryEntry.REPORT_EXPORT);
        assertThat(onlyQuery(query).genericErrors()).isTrue();
        order.verify(exporter).exportXlsx(any());
        order.verify(transactionManager).getTransaction(any());
        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        order.verify(audit).record(event.capture());
        order.verify(transactionManager).commit(any());
        assertThat(event.getValue().action()).isEqualTo(AuditAction.REPORT_EXPORTED);
        assertThat(event.getValue().details()).isEqualTo(Map.of("rowCount", 1, "columnCount", 1, "cellCount", 1,
                "parameterNames", List.of(), "fileBytes", 3));
    }

    @Test
    void exportOfAnUnpublishedReportNeedsTheGrantsAndRunsAsAPreview() {
        stubReport(ReportVisibility.UNPUBLISHED, valueTemplate(NEW_DATASET, 10L), NEW_DATASET);
        when(datasets.findUsable(OWNER, List.of(NEW_DATASET))).thenReturn(Set.of(NEW_DATASET));
        returnsCity();

        service.export(1L, null, OWNER);

        verify(datasets).requireUsable(OWNER, NEW_DATASET);
        verify(queryService).runReport(any(ReportSourcesQuery.class),
                eq(QueryContext.ofReport(OWNER.id(), Role.EDITOR, QueryEntry.REPORT_PREVIEW, 1L)));
    }

    @Test
    void exportHandsOutNothingWhenTheAuditRowCannotBeWritten() {
        stubReport(ReportVisibility.ALL_USERS, valueTemplate(NEW_DATASET, 10L), NEW_DATASET);
        returnsCity();
        IllegalStateException broken = new IllegalStateException("audit");
        doThrow(broken).when(audit).record(any());

        assertThatThrownBy(() -> service.export(1L, null, ADMIN)).isSameAs(broken);
    }

    /** Whatever goes wrong while the file is written: no audit row, and the slot is free again. */
    @Test
    void aFailureWhileWritingTheFileReleasesTheSlotAndLeavesNoAuditRow() {
        ReportSlots tightSlots = new ReportSlots(1, 1, 5);
        ExcelExporter exporter = mock(ExcelExporter.class);
        ReportService tightService = exportService(tightSlots, exporter);
        stubReport(ReportVisibility.ALL_USERS, valueTemplate(NEW_DATASET, 10L), NEW_DATASET);
        returnsCity();
        when(exporter.exportXlsx(any())).thenThrow(new CellTextTooLongException(7, 2, 40_000, 32_767));

        ApiException admin = refused(() -> tightService.export(1L, null, ADMIN));
        assertThat(admin.code()).isEqualTo(ErrorCode.REPORT_TOO_LARGE);
        assertThat(admin.getMessage()).contains("第 7 行第 2 列").contains("32767");
        assertThat(admin.details()).isEqualTo(new ReportTooLargeDetails(
                ReportTooLargeDetails.Limit.CELL_TEXT_LENGTH, 32_767, null, 7, 2));
        ApiException viewer = refused(() -> tightService.export(1L, null, VIEWER));
        assertThat(viewer.code()).isEqualTo(ErrorCode.REPORT_TOO_LARGE);
        assertThat(viewer.getMessage()).isEqualTo("数据太多，请缩小参数范围");
        assertThat(viewer.details()).isNull();
        assertThat(viewer.getCause()).isNull();

        OutOfMemoryError error = new OutOfMemoryError("test");
        doThrow(error).when(exporter).exportXlsx(any());
        assertThatThrownBy(() -> tightService.export(1L, null, ADMIN)).isSameAs(error);

        tightSlots.acquire(List.of(1L)).close();
        verifyNoInteractions(audit);
    }

    @Test
    void requestsBindOptionalParametersAndResponseIncludesEmptyParametersPlaceholder() {
        ReportRequests.Render emptyRender = JSON.readValue("{}", ReportRequests.Render.class);
        assertThat(emptyRender.parameters()).isNull();

        ReportRequests.Render withParams = JSON.readValue(
                "{\"parameters\":{\"p1\":\"华东\",\"p2\":null}}", ReportRequests.Render.class);
        assertThat(withParams.parameters()).containsKey("p1").containsKey("p2");
        assertThat(withParams.parameters().get("p1").asString()).isEqualTo("华东");

        ReportRequests.Preview preview = JSON.readValue(
                "{\"template\":{\"templateVersion\":1},\"parameters\":{\"p1\":[\"A\",\"B\"]}}",
                ReportRequests.Preview.class);
        assertThat(preview.template().get("templateVersion").asInt()).isEqualTo(1);
        assertThat(preview.parameters().get("p1")).hasSize(2);

        Report report = new Report(1L, "月报", null, ReportVisibility.UNPUBLISHED, 1,
                ReportTemplateJson.of(JSON.createObjectNode()), OWNER.id(), 0L, CLOCK.instant(), CLOCK.instant());
        ReportResponse response = ReportResponse.from(report, "所有者", null);
        assertThat(response.parameters()).isEmpty();
    }

    /** One statement for the page, and only for the reports whose number the reader may see. */
    @Test
    void listCountsTheVisibleUsersOfAPageAtOnce() {
        PageQuery page = new PageQuery(1, 20, new PageQuery.Sort(ReportSort.NAME, PageQuery.Direction.ASC), null);
        when(queries.list(any(), any(), any())).thenReturn(new PageResult<>(List.of(
                row(1, ReportVisibility.SPECIFIC_USERS), row(2, ReportVisibility.ALL_USERS),
                row(3, ReportVisibility.UNPUBLISHED), row(4, ReportVisibility.SPECIFIC_USERS)), 1, 20, 4));
        when(queries.countVisibleUsers(List.of(1L, 4L))).thenReturn(Map.of(1L, 0, 4L, 3));

        assertThat(service.list(page, OWNER).items()).extracting(ReportResponse.Summary::visibleUserCount)
                .containsExactly(0, null, null, 3);

        verify(queries).countVisibleUsers(any());
    }

    private static ReportQueries.SummaryRow row(long id, ReportVisibility visibility) {
        return new ReportQueries.SummaryRow(id, "r" + id, null, visibility, OWNER.id(), 0, CLOCK.instant(),
                CLOCK.instant());
    }

    // ---- publish & unpublish -----------------------------------------------------------------------

    @Test
    void publishChecksSnapshotThenAllDatasetsAscendingThenVersionAndWritesAudit() {
        when(queries.findDatasetIds(1L)).thenReturn(List.of(OLD_DATASET, NEW_DATASET));

        ReportResponse result = service.publish(1L, new ReportRequests.VisibilityAction(3L), OWNER);

        assertThat(result.visibility()).isEqualTo(ReportVisibility.ALL_USERS);
        assertThat(result.version()).isEqualTo(4L);

        ArgumentCaptor<TransactionDefinition> defs = ArgumentCaptor.forClass(TransactionDefinition.class);
        ArgumentCaptor<Report> savedCap = ArgumentCaptor.forClass(Report.class);
        ArgumentCaptor<AuditEvent> auditCap = ArgumentCaptor.forClass(AuditEvent.class);
        InOrder order = inOrder(transactionManager, repository, queries, datasets, audit);
        order.verify(transactionManager).getTransaction(defs.capture());
        order.verify(repository).findById(1L);
        order.verify(queries).findDatasetIds(1L);
        order.verify(transactionManager).commit(any());
        order.verify(datasets).requireUsable(OWNER, OLD_DATASET);
        order.verify(datasets).requireUsable(OWNER, NEW_DATASET);
        order.verify(transactionManager).getTransaction(defs.capture());
        order.verify(repository).save(savedCap.capture());
        order.verify(audit).record(auditCap.capture());
        order.verify(transactionManager).commit(any());

        assertThat(defs.getAllValues()).hasSize(2);
        assertThat(defs.getAllValues().get(0).isReadOnly()).isTrue();
        assertThat(defs.getAllValues().get(0).getIsolationLevel())
                .isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        assertThat(defs.getAllValues().get(1).isReadOnly()).isFalse();
        assertThat(savedCap.getValue().visibility()).isEqualTo(ReportVisibility.ALL_USERS);
        assertThat(savedCap.getValue().version()).isEqualTo(3L);
        assertThat(savedCap.getValue().updatedAt()).isEqualTo(CLOCK.instant());
        assertThat(auditCap.getValue().action()).isEqualTo(AuditAction.REPORT_PUBLISHED);
        assertThat(auditCap.getValue().targetType()).isEqualTo(AuditTargetType.REPORT);
        assertThat(auditCap.getValue().details()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "visibilityFrom", "UNPUBLISHED",
                "visibilityTo", "ALL_USERS",
                "datasetIds", List.of(OLD_DATASET, NEW_DATASET)));
    }

    @Test
    void publishChecksGrantsBeforeVersionAndRefusesMissingOrStaleOrConcurrentConflict() {
        doThrow(new ApiException(ErrorCode.DATASOURCE_NOT_GRANTED)).when(datasets).requireUsable(OWNER, OLD_DATASET);
        assertThat(refused(() -> service.publish(1L, new ReportRequests.VisibilityAction(99L), OWNER)).code())
                .isEqualTo(ErrorCode.DATASOURCE_NOT_GRANTED);
        verify(repository, never()).save(any());
        verifyNoInteractions(audit);

        when(repository.findById(99L)).thenReturn(Optional.empty());
        assertThat(refused(() -> service.publish(99L, new ReportRequests.VisibilityAction(0L), OWNER)).code())
                .isEqualTo(ErrorCode.NOT_FOUND);

        // Stale version when granted.
        org.mockito.Mockito.reset(datasets);
        assertThat(refused(() -> service.publish(1L, new ReportRequests.VisibilityAction(2L), OWNER)))
                .isInstanceOf(VersionConflictException.class);
        verify(repository, never()).save(any());

        // Concurrent save or delete in between.
        doThrow(new OptimisticLockingFailureException("stale")).when(repository).save(any());
        when(queries.findVersion(1L)).thenReturn(Optional.of(5L), Optional.empty());
        assertThat(refused(() -> service.publish(1L, new ReportRequests.VisibilityAction(3L), OWNER)).code())
                .isEqualTo(ErrorCode.VERSION_CONFLICT);
        assertThat(refused(() -> service.publish(1L, new ReportRequests.VisibilityAction(3L), OWNER)).code())
                .isEqualTo(ErrorCode.NOT_FOUND);
        verifyNoInteractions(audit);
    }

    @Test
    void publishWhenAlreadyPublishedStillChecksGrantsVersionAndRecordsAudit() {
        when(repository.findById(1L)).thenReturn(Optional.of(new Report(1L, "Before", null,
                ReportVisibility.ALL_USERS, 1, new ReportTemplateJson(template(OLD_DATASET)), OWNER.id(), 3L,
                Instant.EPOCH, Instant.EPOCH)));

        ReportResponse result = service.publish(1L, new ReportRequests.VisibilityAction(3L), OWNER);

        assertThat(result.visibility()).isEqualTo(ReportVisibility.ALL_USERS);
        assertThat(result.version()).isEqualTo(4L);
        verify(datasets).requireUsable(OWNER, OLD_DATASET);
        ArgumentCaptor<AuditEvent> auditCap = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit).record(auditCap.capture());
        assertThat(auditCap.getValue().action()).isEqualTo(AuditAction.REPORT_PUBLISHED);
        assertThat(auditCap.getValue().details()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "visibilityFrom", "ALL_USERS",
                "visibilityTo", "ALL_USERS",
                "datasetIds", List.of(OLD_DATASET)));
    }

    @Test
    void unpublishSkipsDatasourceGrantsChecksVersionAndAuditsWithoutDatasetIds() {
        when(repository.findById(1L)).thenReturn(Optional.of(new Report(1L, "Before", null,
                ReportVisibility.ALL_USERS, 1, new ReportTemplateJson(template(OLD_DATASET)), OWNER.id(), 3L,
                Instant.EPOCH, Instant.EPOCH)));

        ReportResponse result = service.unpublish(1L, new ReportRequests.VisibilityAction(3L), OWNER);

        assertThat(result.visibility()).isEqualTo(ReportVisibility.UNPUBLISHED);
        assertThat(result.version()).isEqualTo(4L);
        verifyNoInteractions(datasets);
        ArgumentCaptor<AuditEvent> auditCap = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit).record(auditCap.capture());
        assertThat(auditCap.getValue().action()).isEqualTo(AuditAction.REPORT_UNPUBLISHED);
        assertThat(auditCap.getValue().details()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "visibilityFrom", "ALL_USERS",
                "visibilityTo", "UNPUBLISHED"));
    }

    @Test
    void unpublishWhenAlreadyUnpublishedUpdatesVersionAndHandlesConflicts() {
        ReportResponse result = service.unpublish(1L, new ReportRequests.VisibilityAction(3L), OWNER);
        assertThat(result.visibility()).isEqualTo(ReportVisibility.UNPUBLISHED);
        assertThat(result.version()).isEqualTo(4L);
        ArgumentCaptor<AuditEvent> auditCap = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit).record(auditCap.capture());
        assertThat(auditCap.getValue().details()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "visibilityFrom", "UNPUBLISHED",
                "visibilityTo", "UNPUBLISHED"));

        assertThat(refused(() -> service.unpublish(1L, new ReportRequests.VisibilityAction(2L), OWNER)))
                .isInstanceOf(VersionConflictException.class);

        doThrow(new OptimisticLockingFailureException("stale")).when(repository).save(any());
        when(queries.findVersion(1L)).thenReturn(Optional.of(9L), Optional.empty());
        assertThat(refused(() -> service.unpublish(1L, new ReportRequests.VisibilityAction(3L), OWNER)).code())
                .isEqualTo(ErrorCode.VERSION_CONFLICT);
        assertThat(refused(() -> service.unpublish(1L, new ReportRequests.VisibilityAction(3L), OWNER)).code())
                .isEqualTo(ErrorCode.NOT_FOUND);
        verifyNoInteractions(datasets);
    }

    @Test
    void publishAndUnpublishCheckVisibilityBeforeOwnership() {
        // UNPUBLISHED report: non-owner EDITOR -> 403 RESOURCE_NOT_VISIBLE.
        assertThat(refused(() -> service.publish(1L, new ReportRequests.VisibilityAction(3L), OTHER_EDITOR)).code())
                .isEqualTo(ErrorCode.RESOURCE_NOT_VISIBLE);
        assertThat(refused(() -> service.unpublish(1L, new ReportRequests.VisibilityAction(3L), OTHER_EDITOR)).code())
                .isEqualTo(ErrorCode.RESOURCE_NOT_VISIBLE);

        // ALL_USERS report: non-owner EDITOR -> 403 FORBIDDEN (owner check).
        when(repository.findById(1L)).thenReturn(Optional.of(new Report(1L, "Before", null,
                ReportVisibility.ALL_USERS, 1, new ReportTemplateJson(template(OLD_DATASET)), OWNER.id(), 3L,
                Instant.EPOCH, Instant.EPOCH)));
        assertThat(refused(() -> service.publish(1L, new ReportRequests.VisibilityAction(3L), OTHER_EDITOR)).code())
                .isEqualTo(ErrorCode.FORBIDDEN);
        assertThat(refused(() -> service.unpublish(1L, new ReportRequests.VisibilityAction(3L), OTHER_EDITOR)).code())
                .isEqualTo(ErrorCode.FORBIDDEN);
        verifyNoInteractions(datasets, audit);
    }

    // ---- parameter values & optionSource dataset checks --------------------------------------------

    @Test
    void listParameterValuesFollowsCheckOrderEntryAndMasking() {
        JsonNode tpl = JSON.readTree("""
                {"templateVersion":1,"rowCount":1,"columnCount":1,
                 "parameters":[
                   {"id":"p-city","name":"城市","type":"SINGLE_SELECT","valueType":"STRING",
                    "optionSource":{"datasetId":6,"fieldId":10}},
                   {"id":"p-month","name":"月份","type":"MONTH"},
                   {"id":"p-free","name":"自由","type":"SINGLE_SELECT","valueType":"STRING"}],
                 "sources":[],"cells":[]}""");
        when(repository.findById(1L)).thenReturn(Optional.of(new Report(1L, "Param", null,
                ReportVisibility.UNPUBLISHED, 1, new ReportTemplateJson(tpl), OWNER.id(), 0L,
                Instant.EPOCH, Instant.EPOCH)));
        when(queries.findDatasetIds(1L)).thenReturn(List.of(NEW_DATASET));
        when(datasets.findUsable(OWNER, List.of(NEW_DATASET))).thenReturn(Set.of(NEW_DATASET));
        when(queryService.listFieldValues(any(), any())).thenReturn(new FieldValues(List.of("上海", "杭州"), false));

        // 1. Unpublished: non-owner EDITOR -> 403 RESOURCE_NOT_VISIBLE
        assertThat(refused(() -> service.listParameterValues(1L, "p-city", null, OTHER_EDITOR)).code())
                .isEqualTo(ErrorCode.RESOURCE_NOT_VISIBLE);

        // 2. Unpublished: owner with grant -> REPORT_PREVIEW, genericErrors = false
        FieldValues values = service.listParameterValues(1L, "p-city", "海", OWNER);
        assertThat(values.values()).containsExactly("上海", "杭州");
        verify(queryService).listFieldValues(
                eq(FieldValuesQuery.reportParameter(QueryEntry.REPORT_PREVIEW, NEW_DATASET, 10L, "海", false)),
                eq(QueryContext.ofReport(OWNER.id(), Role.EDITOR, QueryEntry.REPORT_PREVIEW, 1L)));

        // 3. Missing parameter -> 404 REPORT_PARAMETER
        ApiException missingParam = refused(() -> service.listParameterValues(1L, "p-missing", null, OWNER));
        assertThat(missingParam.code()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(missingParam.details())
                .isEqualTo(new NotFoundDetails(NotFoundDetails.ResourceType.REPORT_PARAMETER));

        // 4. MONTH or SINGLE_SELECT without optionSource -> 400 VALIDATION_FAILED (parameterId, TYPE_MISMATCH)
        for (String badParam : List.of("p-month", "p-free")) {
            ValidationFailedException ex = catchThrowableOfType(ValidationFailedException.class,
                    () -> service.listParameterValues(1L, badParam, null, OWNER));
            assertThat(ex.fieldErrors()).extracting(FieldErrorItem::field, FieldErrorItem::code)
                    .containsExactly(tuple("parameterId", FieldErrorItem.TYPE_MISMATCH));
        }

        // 5. Published: VIEWER needs no grant -> REPORT_PARAMETER_VALUES, genericErrors = true
        when(repository.findById(1L)).thenReturn(Optional.of(new Report(1L, "Param", null,
                ReportVisibility.ALL_USERS, 1, new ReportTemplateJson(tpl), OWNER.id(), 0L,
                Instant.EPOCH, Instant.EPOCH)));
        service.listParameterValues(1L, "p-city", null, VIEWER);
        verify(queryService).listFieldValues(
                eq(FieldValuesQuery.reportParameter(QueryEntry.REPORT_PARAMETER_VALUES, NEW_DATASET, 10L, null, true)),
                eq(QueryContext.ofReport(VIEWER.id(), Role.VIEWER, QueryEntry.REPORT_PARAMETER_VALUES, 1L)));
    }

    // ---- drafts and published reports, for an owner without a grant -----------------------------------

    /** One cell and one parameter with option values; the owner's grant for its only dataset is gone. */
    private void stubReportOfOwnerWithoutGrant(ReportVisibility visibility) {
        stubReport(visibility, JSON.readTree("""
                {"templateVersion":1,"rowCount":1,"columnCount":1,
                 "parameters":[{"id":"p-city","name":"城市","type":"SINGLE_SELECT","valueType":"STRING",
                                "optionSource":{"datasetId":%1$d,"fieldId":10}}],
                 "sources":[{"id":"s1","name":"订单","datasetId":%1$d}],
                 "cells":[{"id":"c-a1","row":1,"column":1,
                           "content":{"type":"VALUE","sourceId":"s1","fieldId":10}}]}""".formatted(NEW_DATASET)),
                NEW_DATASET);
        when(datasets.findUsable(OWNER, List.of(NEW_DATASET))).thenReturn(Set.of());
        doThrow(new ApiException(ErrorCode.DATASOURCE_NOT_GRANTED)).when(datasets).requireUsable(OWNER, NEW_DATASET);
        returnsCity();
        when(queryService.listFieldValues(any(), any())).thenReturn(new FieldValues(List.of("上海"), false));
    }

    @Test
    void anOwnerWithoutAGrantGetsNothingOfADraft() {
        stubReportOfOwnerWithoutGrant(ReportVisibility.UNPUBLISHED);

        for (Runnable outlet : List.<Runnable>of(() -> service.render(1L, null, OWNER),
                () -> service.export(1L, null, OWNER),
                () -> service.listParameterValues(1L, "p-city", null, OWNER))) {
            assertThat(refused(outlet).code()).isEqualTo(ErrorCode.DATASOURCE_NOT_GRANTED);
        }
        verify(queryService, never()).runReport(any(ReportSourcesQuery.class), any());
        verify(queryService, never()).listFieldValues(any(), any());
        verifyNoInteractions(audit);
    }

    /** 按人可见范围设计 §2.1, §2.4: {@code SPECIFIC_USERS} is published too, seeing the report is enough. */
    @ParameterizedTest
    @EnumSource(value = ReportVisibility.class, names = "UNPUBLISHED", mode = EnumSource.Mode.EXCLUDE)
    void anOwnerWithoutAGrantGetsTheResultsOfAPublishedReport(ReportVisibility visibility) {
        stubReportOfOwnerWithoutGrant(visibility);

        assertThat(service.render(1L, null, OWNER).cells()).extracting(ReportResult.Cell::value)
                .containsExactly("上海");
        assertThat(service.export(1L, null, OWNER).content()).isNotEmpty();
        assertThat(service.listParameterValues(1L, "p-city", null, OWNER).values()).containsExactly("上海");

        ArgumentCaptor<ReportSourcesQuery> query = ArgumentCaptor.forClass(ReportSourcesQuery.class);
        for (QueryEntry entry : List.of(QueryEntry.REPORT_DATA, QueryEntry.REPORT_EXPORT)) {
            verify(queryService).runReport(query.capture(),
                    eq(QueryContext.ofReport(OWNER.id(), Role.EDITOR, entry, 1L)));
            assertThat(onlyQuery(query).entry()).isEqualTo(entry);
            assertThat(onlyQuery(query).genericErrors()).isTrue();
        }
        verify(queryService).listFieldValues(
                eq(FieldValuesQuery.reportParameter(QueryEntry.REPORT_PARAMETER_VALUES, NEW_DATASET, 10L, null, true)),
                eq(QueryContext.ofReport(OWNER.id(), Role.EDITOR, QueryEntry.REPORT_PARAMETER_VALUES, 1L)));
        verify(datasets, never()).requireUsable(any(), anyLong());
    }

    /**
     * 按人可见范围设计 §3.3: whether the reader is on the list is read with the report, in one snapshot. Somebody on it needs
     * no grant and sees no details; everybody else gets nothing, without a query.
     */
    @ParameterizedTest
    @EnumSource(value = Role.class, names = {"EDITOR", "VIEWER"})
    void aReaderOnTheListGetsTheResultsWithoutAGrant(Role role) {
        CurrentUser reader = new CurrentUser(9, role);
        stubReportOfOwnerWithoutGrant(ReportVisibility.SPECIFIC_USERS);
        List<Runnable> outlets = List.of(() -> service.render(1L, null, reader), () -> service.export(1L, null, reader),
                () -> service.listParameterValues(1L, "p-city", null, reader));

        for (Runnable outlet : outlets) {
            assertThat(refused(outlet).code()).isEqualTo(ErrorCode.RESOURCE_NOT_VISIBLE);
        }
        verifyNoInteractions(datasets, audit);
        verify(queryService, never()).runReport(any(ReportSourcesQuery.class), any());
        verify(queryService, never()).listFieldValues(any(), any());

        when(queries.isOnVisibilityList(1, reader.id())).thenReturn(true);
        clearInvocations(transactionManager, repository, queries);
        outlets.forEach(Runnable::run);

        ArgumentCaptor<TransactionDefinition> definition = ArgumentCaptor.forClass(TransactionDefinition.class);
        InOrder order = inOrder(transactionManager, repository, queries, queryService);
        order.verify(transactionManager).getTransaction(definition.capture());
        order.verify(repository).findById(1L);
        order.verify(queries).findDatasetIds(1L);
        order.verify(queries).isOnVisibilityList(1, reader.id());
        order.verify(transactionManager).commit(any());
        order.verify(queryService).runReport(any(ReportSourcesQuery.class), any());
        assertThat(definition.getValue().isReadOnly()).isTrue();
        assertThat(definition.getValue().getIsolationLevel())
                .isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        ArgumentCaptor<ReportSourcesQuery> query = ArgumentCaptor.forClass(ReportSourcesQuery.class);
        for (QueryEntry entry : List.of(QueryEntry.REPORT_DATA, QueryEntry.REPORT_EXPORT)) {
            verify(queryService).runReport(query.capture(), eq(QueryContext.ofReport(reader.id(), role, entry, 1L)));
            assertThat(onlyQuery(query).genericErrors()).isTrue();
        }
        verify(queryService).listFieldValues(
                eq(FieldValuesQuery.reportParameter(QueryEntry.REPORT_PARAMETER_VALUES, NEW_DATASET, 10L, null, true)),
                eq(QueryContext.ofReport(reader.id(), role, QueryEntry.REPORT_PARAMETER_VALUES, 1L)));
        verify(datasets, never()).requireUsable(any(), anyLong());
    }

    @Test
    void createChecksOptionSourceDatasetExistenceAndGrantsBeforeStep4() {
        JsonNode tpl = JSON.readTree("""
                {"templateVersion":1,"rowCount":1,"columnCount":1,
                 "parameters":[{"id":"p1","name":"城市","type":"SINGLE_SELECT",
                                "optionSource":{"datasetId":999,"fieldId":10}}],
                 "sources":[{"id":"s1","name":"订单","datasetId":6}],
                 "cells":[]}""");
        // Missing optionSource dataset -> step 3 DATASET_NOT_FOUND without asking for grants
        ApiException missing = refused(() -> service.create(new ReportRequests.Create("R", null, tpl), OWNER));
        assertThat(missing.code()).isEqualTo(ErrorCode.REPORT_INVALID);
        assertThat(((ReportInvalidDetails) missing.details()).problems())
                .extracting(ReportProblem::path, ReportProblem::reason)
                .containsExactly(tuple("parameters[0].optionSource.datasetId", ReportInvalidReason.DATASET_NOT_FOUND));
        verify(datasets, never()).requireUsable(any(), anyLong());

        // Existing optionSource dataset without grant -> 403 DATASOURCE_NOT_GRANTED before step 4
        when(datasets.findNames(anyCollection())).thenReturn(Map.of(NEW_DATASET, "orders", 999L, "regions"));
        doThrow(new ApiException(ErrorCode.DATASOURCE_NOT_GRANTED)).when(datasets).requireUsable(OWNER, 999L);
        assertThat(refused(() -> service.create(new ReportRequests.Create("R", null, tpl), OWNER)).code())
                .isEqualTo(ErrorCode.DATASOURCE_NOT_GRANTED);
        verifyNoInteractions(datasetLookup);
    }
}
