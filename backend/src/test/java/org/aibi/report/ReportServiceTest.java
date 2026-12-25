package org.aibi.report;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.aibi.common.audit.AuditRecorder;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.common.error.VersionConflictException;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.OwnershipGuard;
import org.aibi.common.security.Role;
import org.aibi.common.type.DataType;
import org.aibi.dataset.api.DatasetDirectory;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.query.spi.FieldRole;
import org.aibi.report.template.ReportInvalidDetails;
import org.aibi.report.template.ReportInvalidReason;
import org.aibi.report.template.ReportProblem;
import org.aibi.support.Violations;
import org.aibi.user.api.UserDirectory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InOrder;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What cannot be timed or seen from outside: the write order, foreign keys violated by a concurrent delete (架构 §2.5.4)
 * and which checks come before which. The rest is tested over HTTP.
 */
class ReportServiceTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final CurrentUser OWNER = new CurrentUser(2, Role.EDITOR);
    private static final long OLD_DATASET = 5;
    private static final long NEW_DATASET = 6;

    private final ReportRepository repository = mock(ReportRepository.class);
    private final ReportQueries queries = mock(ReportQueries.class);
    private final ReportUsageWriter usageWriter = mock(ReportUsageWriter.class);
    private final DatasetDirectory datasets = mock(DatasetDirectory.class);
    private final DatasetLookup datasetLookup = mock(DatasetLookup.class);
    private final AuditRecorder audit = mock(AuditRecorder.class);
    private final ReportService service = new ReportService(repository, queries, usageWriter, datasets, datasetLookup,
            mock(UserDirectory.class), new OwnershipGuard(),
            new TransactionTemplate(mock(PlatformTransactionManager.class)),
            Clock.fixed(Instant.parse("2026-12-25T00:00:00Z"), ZoneOffset.UTC), JSON, audit);

    @BeforeEach
    void setUp() {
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

        InOrder order = inOrder(datasets, datasetLookup, repository, usageWriter, audit);
        order.verify(datasets).requireUsable(OWNER, OLD_DATASET);
        order.verify(datasets).findNames(anyCollection());
        order.verify(datasets).requireUsable(OWNER, NEW_DATASET);
        order.verify(datasetLookup).find(NEW_DATASET);
        order.verify(repository).save(any());
        order.verify(usageWriter).replace(eq(1L), any());
        order.verify(audit).record(any());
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
}
