package org.aibi.dataset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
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

import org.aibi.common.audit.AuditAction;
import org.aibi.common.audit.AuditEvent;
import org.aibi.common.audit.AuditRecorder;
import org.aibi.common.audit.AuditTargetType;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.common.error.VersionConflictException;
import org.aibi.common.reference.ReferenceProvider;
import org.aibi.common.reference.ReferenceRegistry;
import org.aibi.common.reference.ReferencedType;
import org.aibi.common.reference.References;
import org.aibi.common.reference.ResourceInUseDetails;
import org.aibi.common.reference.ResourceRef;
import org.aibi.common.reference.ResourceType;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.OwnershipGuard;
import org.aibi.common.security.Role;
import org.aibi.common.type.DataType;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.api.DatasourceAccess;
import org.aibi.datasource.api.DatasourceCatalog;
import org.aibi.datasource.api.DatasourceSummary;
import org.aibi.datasource.api.SourceMetadata;
import org.aibi.query.result.Aggregation;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.FieldRole;
import org.aibi.support.Violations;
import org.aibi.user.api.UserDirectory;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;

/**
 * Unit tests for {@link DatasetService}: creation from metadata, foreign-key translation by constraint name (#89 item
 * 4, US-72), SQL text visibility by role (US-33), ownership and optimistic lock ordering.
 */
class DatasetServiceTest {

    static final long DATASET_ID = 50L;
    static final long DATASOURCE_ID = 10L;
    static final long OWNER_ID = 20L;
    static final CurrentUser OWNER = new CurrentUser(OWNER_ID, Role.EDITOR);
    static final CurrentUser OTHER_EDITOR = new CurrentUser(21L, Role.EDITOR);
    static final CurrentUser ADMIN = new CurrentUser(1L, Role.ADMIN);
    static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");
    static final DatasourceSummary SOURCE = new DatasourceSummary(DATASOURCE_ID, "示例 PG", DatabaseKind.POSTGRESQL);

    DatasetRepository repository = mock(DatasetRepository.class);
    DatasetQueries queries = mock(DatasetQueries.class);
    DatasetFieldWriter fieldWriter = mock(DatasetFieldWriter.class);
    DatasourceCatalog datasources = mock(DatasourceCatalog.class);
    DatasourceAccess access = mock(DatasourceAccess.class);
    SourceMetadata metadata = mock(SourceMetadata.class);
    UserDirectory users = mock(UserDirectory.class);
    AuditRecorder audit = mock(AuditRecorder.class);
    DatasetService service;

    @BeforeEach
    void setUp() {
        service = new DatasetService(repository, queries, fieldWriter, datasources, access, metadata, users,
                new OwnershipGuard(), new ReferenceRegistry(List.of()), Clock.fixed(NOW, ZoneOffset.UTC), audit);
        when(datasources.findSummaries(anyCollection())).thenReturn(Map.of(DATASOURCE_ID, SOURCE));
        when(users.findDisplayNames(anyCollection())).thenReturn(Map.of(OWNER_ID, "编辑者", 1L, "管理员"));
    }

    // ---- createTable (US-30) --------------------------------------------------------------------

    @Test
    void createTableFailsWithDatasourceNotFoundBeforeCheckingMetadata() {
        when(datasources.findSummaries(anyCollection())).thenReturn(Map.of());

        ApiException ex = catchThrowableOfType(ApiException.class, () -> service.createTable(
                new DatasetRequests.CreateTable("订单", null, DATASOURCE_ID, "sample", "orders"), OWNER));

        assertThat(ex.code()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(ex.details()).isEqualTo(new NotFoundDetails(NotFoundDetails.ResourceType.DATASOURCE));
        verifyNoInteractions(access, metadata, repository, fieldWriter);
    }

    @Test
    void createTableFailsWithTableNotFoundWhenMetadataMissingOrNeverSynced() {
        when(metadata.findTable(DATASOURCE_ID, "sample", "orders")).thenReturn(Optional.empty());

        ApiException ex = catchThrowableOfType(ApiException.class, () -> service.createTable(
                new DatasetRequests.CreateTable("订单", null, DATASOURCE_ID, "sample", "orders"), OWNER));

        assertThat(ex.code()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(ex.getMessage()).isEqualTo(DatasetService.TABLE_NOT_SYNCED_MESSAGE);
        assertThat(ex.details()).isEqualTo(new NotFoundDetails(NotFoundDetails.ResourceType.TABLE));
        verifyNoInteractions(repository, fieldWriter);
    }

    @Test
    void createTableTranslatesForeignKeysOnInsertByConstraintName() {
        SourceMetadata.Table table = new SourceMetadata.Table("sample", "orders", List.of(
                new SourceMetadata.Column("id", 1, "integer", DataType.INTEGER, false)));
        when(metadata.findTable(DATASOURCE_ID, "sample", "orders")).thenReturn(Optional.of(table));

        // Actor deleted concurrently -> 401 UNAUTHENTICATED
        DataIntegrityViolationException ownerFk = Violations.foreignKey("fk_dataset_owner_id");
        doThrow(ownerFk).when(repository).save(any());
        ApiException unauth = catchThrowableOfType(ApiException.class, () -> service.createTable(
                new DatasetRequests.CreateTable("订单", null, DATASOURCE_ID, "sample", "orders"), OWNER));
        assertThat(unauth.code()).isEqualTo(ErrorCode.UNAUTHENTICATED);
        assertThat(unauth.getCause()).isSameAs(ownerFk);

        // Datasource deleted concurrently -> 404 DATASOURCE
        DataIntegrityViolationException dsFk = Violations.foreignKey("fk_dataset_datasource_id");
        doThrow(dsFk).when(repository).save(any());
        ApiException notFound = catchThrowableOfType(ApiException.class, () -> service.createTable(
                new DatasetRequests.CreateTable("订单", null, DATASOURCE_ID, "sample", "orders"), OWNER));
        assertThat(notFound.code()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(notFound.details()).isEqualTo(new NotFoundDetails(NotFoundDetails.ResourceType.DATASOURCE));
        assertThat(notFound.getCause()).isSameAs(dsFk);

        // Unrelated constraint -> rethrown
        DataIntegrityViolationException other = Violations.of("23514", "ck_dataset_name");
        doThrow(other).when(repository).save(any());
        assertThatThrownBy(() -> service.createTable(
                new DatasetRequests.CreateTable("订单", null, DATASOURCE_ID, "sample", "orders"), OWNER))
                .isSameAs(other);
        verifyNoInteractions(fieldWriter);
    }

    @Test
    void createTableWithZeroColumnsSkipsFieldInsert() {
        when(metadata.findTable(DATASOURCE_ID, "sample", "empty"))
                .thenReturn(Optional.of(new SourceMetadata.Table("sample", "empty", List.of())));
        Dataset saved = new Dataset(DATASET_ID, "空表", null, DatasetKind.TABLE, DATASOURCE_ID, "sample", "empty", null,
                OWNER_ID, 0L, NOW, NOW);
        when(repository.save(any())).thenReturn(saved);

        DatasetResponse response = service.createTable(
                new DatasetRequests.CreateTable("  空表 ", null, DATASOURCE_ID, "sample", "empty"), OWNER);

        assertThat(response.name()).isEqualTo("空表");
        assertThat(response.fields()).isEmpty();
        verify(fieldWriter, never()).insert(eq(DATASET_ID), anyList());
    }

    // ---- get: SQL visibility (US-33) ------------------------------------------------------------

    @Test
    void sqlTextIsReturnedOnlyToAdmin() {
        Dataset sqlDataset = new Dataset(DATASET_ID, "自定义", null, DatasetKind.SQL, DATASOURCE_ID, null, null,
                "SELECT 1 AS a", OWNER_ID, 0L, NOW, NOW);
        when(repository.findById(DATASET_ID)).thenReturn(Optional.of(sqlDataset));
        when(queries.fields(DATASET_ID)).thenReturn(List.of());

        assertThat(service.get(DATASET_ID, ADMIN).sql()).isEqualTo("SELECT 1 AS a");
        assertThat(service.get(DATASET_ID, OWNER).sql()).isNull();
    }

    // ---- update: ordering & optimistic lock -----------------------------------------------------

    @Test
    void updateChecksOwnerBeforeVersionAndTranslatesConcurrentSaveConflict() {
        Dataset stored = new Dataset(DATASET_ID, "原名", null, DatasetKind.TABLE, DATASOURCE_ID, "sample", "orders", null,
                OWNER_ID, 2L, NOW, NOW);
        when(repository.findById(DATASET_ID)).thenReturn(Optional.of(stored));
        DatasetRequests.Update stale = new DatasetRequests.Update("新名", null, null, 1L);

        // Non-owner EDITOR with stale version -> 403 FORBIDDEN (owner before 409)
        ApiException forbidden = catchThrowableOfType(ApiException.class,
                () -> service.update(DATASET_ID, stale, OTHER_EDITOR));
        assertThat(forbidden.code()).isEqualTo(ErrorCode.FORBIDDEN);

        // Owner with stale version -> 409 VERSION_CONFLICT with currentVersion = 2
        VersionConflictException conflict = catchThrowableOfType(VersionConflictException.class,
                () -> service.update(DATASET_ID, stale, OWNER));
        assertThat(conflict.currentVersion()).isEqualTo(2L);

        // Concurrent save race -> 409 VERSION_CONFLICT with re-read currentVersion = 3
        when(queries.fields(DATASET_ID)).thenReturn(List.of());
        when(repository.save(any())).thenThrow(new OptimisticLockingFailureException("race"));
        when(queries.findVersion(DATASET_ID)).thenReturn(Optional.of(3L));
        VersionConflictException race = catchThrowableOfType(VersionConflictException.class,
                () -> service.update(DATASET_ID, new DatasetRequests.Update("新名", null, null, 2L), OWNER));
        assertThat(race.currentVersion()).isEqualTo(3L);
        verify(fieldWriter, never()).updateSettings(eq(DATASET_ID), anyList());
    }

    // ---- delete: FK fallback by constraint name (US-72, #89 item 4) -----------------------------

    @ParameterizedTest
    @ValueSource(strings = {
            "fk_chart_dataset_id",
            "fk_chart_field_usage_field_id",
            "fk_dashboard_filter_usage_dataset_id",
            "fk_dashboard_filter_usage_field",
            "fk_report_dataset_dataset_id",
            "fk_report_field_usage_field"
    })
    void deleteTranslatesReferrerForeignKeysToResourceInUse(String constraint) {
        Dataset stored = new Dataset(DATASET_ID, "订单", null, DatasetKind.TABLE, DATASOURCE_ID, "sample", "orders", null,
                OWNER_ID, 0L, NOW, NOW);
        when(repository.findById(DATASET_ID)).thenReturn(Optional.of(stored));
        DataIntegrityViolationException fk = Violations.restrict(constraint);
        doThrow(fk).when(repository).deleteById(DATASET_ID);

        ApiException ex = catchThrowableOfType(ApiException.class, () -> service.delete(DATASET_ID, OWNER));

        assertThat(ex.code()).isEqualTo(ErrorCode.RESOURCE_IN_USE);
        assertThat(ex.getMessage()).isEqualTo(DatasetService.IN_USE_MESSAGE);
        assertThat(ex.details()).isSameAs(ResourceInUseDetails.UNKNOWN);
        assertThat(ex.getCause()).isSameAs(fk);
        verifyNoInteractions(audit);
    }

    @Test
    void deletePassesViewerToReferenceRegistryAndPropagatesMaskedRefs() {
        Dataset stored = new Dataset(DATASET_ID, "订单", null, DatasetKind.TABLE, DATASOURCE_ID, "sample", "orders", null,
                OWNER_ID, 0L, NOW, NOW);
        when(repository.findById(DATASET_ID)).thenReturn(Optional.of(stored));
        ResourceRef maskedReport = new ResourceRef(ResourceType.REPORT, 70L, "（无权查看的报表）", 21L, "其他编辑者", false);
        ResourceRef visibleReport = new ResourceRef(ResourceType.REPORT, 70L, "机密报表", 21L, "其他编辑者", true);
        ReferenceProvider provider = new ReferenceProvider() {
            @Override
            public ReferencedType referencedType() {
                return ReferencedType.DATASET;
            }

            @Override
            public References find(long referencedId, int limit, CurrentUser viewer) {
                assertThat(referencedId).isEqualTo(DATASET_ID);
                return new References(List.of(viewer.role() == Role.ADMIN ? visibleReport : maskedReport), 1L);
            }
        };
        DatasetService withRefs = new DatasetService(repository, queries, fieldWriter, datasources, access, metadata,
                users, new OwnershipGuard(), new ReferenceRegistry(List.of(provider)), Clock.fixed(NOW, ZoneOffset.UTC),
                audit);

        ApiException editorEx = catchThrowableOfType(ApiException.class, () -> withRefs.delete(DATASET_ID, OWNER));
        assertThat(editorEx.code()).isEqualTo(ErrorCode.RESOURCE_IN_USE);
        assertThat(editorEx.details()).isEqualTo(new ResourceInUseDetails(List.of(maskedReport), 1L));

        ApiException adminEx = catchThrowableOfType(ApiException.class, () -> withRefs.delete(DATASET_ID, ADMIN));
        assertThat(adminEx.code()).isEqualTo(ErrorCode.RESOURCE_IN_USE);
        assertThat(adminEx.details()).isEqualTo(new ResourceInUseDetails(List.of(visibleReport), 1L));

        verify(repository, never()).deleteById(any());
        verifyNoInteractions(audit);
    }

    @Test
    void deleteRethrowsUnrelatedForeignKeyViolation() {
        Dataset stored = new Dataset(DATASET_ID, "订单", null, DatasetKind.TABLE, DATASOURCE_ID, "sample", "orders", null,
                OWNER_ID, 0L, NOW, NOW);
        when(repository.findById(DATASET_ID)).thenReturn(Optional.of(stored));
        DataIntegrityViolationException unrelated = Violations.foreignKey("fk_other_table");
        doThrow(unrelated).when(repository).deleteById(DATASET_ID);

        assertThatThrownBy(() -> service.delete(DATASET_ID, OWNER)).isSameAs(unrelated);
        verifyNoInteractions(audit);
    }

    // ---- datasource grants (US-95, 架构 §2.14): place in the order of checks -----------------------

    @Test
    void createTableChecksTheGrantBeforeTheTable() {
        ApiException refusal = refuse(OWNER);

        assertThatThrownBy(() -> service.createTable(
                new DatasetRequests.CreateTable("订单", null, DATASOURCE_ID, "sample", "nope"), OWNER)).isSameAs(refusal);
        verifyNoInteractions(metadata, repository, fieldWriter, audit);
    }

    /** The owner is refused too, before a stale version and before the references. */
    @Test
    void theGrantIsCheckedAfterTheOwnerAndBeforeAnythingElse() {
        Dataset stored = new Dataset(DATASET_ID, "订单", null, DatasetKind.TABLE, DATASOURCE_ID, "sample", "orders", null,
                OWNER_ID, 2L, NOW, NOW);
        when(repository.findById(DATASET_ID)).thenReturn(Optional.of(stored));
        ApiException refusal = refuse(OWNER);
        refuse(OTHER_EDITOR);
        DatasetRequests.Update stale = new DatasetRequests.Update("新名", null, null, 1L);

        assertThatThrownBy(() -> service.get(DATASET_ID, OWNER)).isSameAs(refusal);
        assertThatThrownBy(() -> service.update(DATASET_ID, stale, OWNER)).isSameAs(refusal);
        assertThatThrownBy(() -> service.delete(DATASET_ID, OWNER)).isSameAs(refusal);

        assertThat(catchThrowableOfType(ApiException.class, () -> service.update(DATASET_ID, stale, OTHER_EDITOR)).code())
                .isEqualTo(ErrorCode.FORBIDDEN);
        assertThat(catchThrowableOfType(ApiException.class, () -> service.delete(DATASET_ID, OTHER_EDITOR)).code())
                .isEqualTo(ErrorCode.FORBIDDEN);

        verify(repository, never()).save(any());
        verify(repository, never()).deleteById(any());
        verifyNoInteractions(fieldWriter, audit);
    }

    @Test
    void aMissingDatasetIs404WithoutAskingForTheGrant() {
        when(repository.findById(DATASET_ID)).thenReturn(Optional.empty());

        for (ThrowingCallable call : List.<ThrowingCallable>of(() -> service.get(DATASET_ID, OWNER),
                () -> service.update(DATASET_ID, new DatasetRequests.Update("新名", null, null, 0L), OWNER),
                () -> service.delete(DATASET_ID, OWNER))) {
            assertThat(catchThrowableOfType(ApiException.class, call).code()).isEqualTo(ErrorCode.NOT_FOUND);
        }
        verifyNoInteractions(access);
    }

    private ApiException refuse(CurrentUser user) {
        ApiException refusal = new ApiException(ErrorCode.DATASOURCE_NOT_GRANTED);
        doThrow(refusal).when(access).requireUsable(user, DATASOURCE_ID);
        return refusal;
    }

    // ---- audit (US-93, 架构 §2.13.2) -------------------------------------------------------------

    @Test
    void deleteLocksTheRowBeforeReadingAndAuditsAfterDeleting() {
        Dataset stored = new Dataset(DATASET_ID, "订单", null, DatasetKind.TABLE, DATASOURCE_ID, "sample", "orders", null,
                OWNER_ID, 0L, NOW, NOW);
        when(repository.findById(DATASET_ID)).thenReturn(Optional.of(stored));

        service.delete(DATASET_ID, ADMIN);

        InOrder order = inOrder(queries, repository, audit);
        order.verify(queries).lock(DATASET_ID);
        order.verify(repository).findById(DATASET_ID);
        order.verify(repository).deleteById(DATASET_ID);
        order.verify(audit).record(AuditEvent.of(AuditAction.DATASET_DELETED, AuditTargetType.DATASET, DATASET_ID, "订单",
                Map.of("kind", "TABLE", "datasourceId", DATASOURCE_ID)));
    }

    /** A constraint violation of the audit insert must not be reported as a problem of the request. */
    @ParameterizedTest
    @ValueSource(strings = {"fk_dataset_owner_id", "fk_dataset_datasource_id", "fk_chart_dataset_id"})
    void integrityViolationsOfTheAuditInsertAreNotTranslated(String constraint) {
        Dataset stored = new Dataset(DATASET_ID, "订单", null, DatasetKind.TABLE, DATASOURCE_ID, "sample", "orders", null,
                OWNER_ID, 0L, NOW, NOW);
        when(metadata.findTable(DATASOURCE_ID, "sample", "orders"))
                .thenReturn(Optional.of(new SourceMetadata.Table("sample", "orders", List.of())));
        when(repository.findById(DATASET_ID)).thenReturn(Optional.of(stored));
        when(repository.save(any())).thenReturn(stored);
        DataIntegrityViolationException violation = Violations.foreignKey(constraint);
        doThrow(violation).when(audit).record(any());

        assertThatThrownBy(() -> service.createTable(
                new DatasetRequests.CreateTable("订单", null, DATASOURCE_ID, "sample", "orders"), OWNER))
                .isSameAs(violation);
        assertThatThrownBy(() -> service.update(DATASET_ID, new DatasetRequests.Update("新名", null, null, 0L), OWNER))
                .isSameAs(violation);
        assertThatThrownBy(() -> service.delete(DATASET_ID, OWNER)).isSameAs(violation);
    }
}
