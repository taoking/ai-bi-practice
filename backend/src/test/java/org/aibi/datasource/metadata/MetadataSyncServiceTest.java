package org.aibi.datasource.metadata;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.time.Clock;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

import org.aibi.common.audit.AuditAction;
import org.aibi.common.audit.AuditEvent;
import org.aibi.common.audit.AuditOrigin;
import org.aibi.common.audit.AuditRecorder;
import org.aibi.common.crypto.CredentialDecryptException;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.security.Role;
import org.aibi.datasource.api.ConnectionIdentity;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.api.DatasourceAccess;
import org.aibi.datasource.api.DatasourceCatalog;
import org.aibi.datasource.api.DatasourceHandle;
import org.aibi.datasource.api.DatasourceSummary;
import org.aibi.support.Violations;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.MockedConstruction;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Failures around the audit rows of a sync that a real database does not produce on demand (架构 §2.13.3). Everything
 * else is in {@link MetadataSyncAuditIT}.
 */
@ExtendWith(OutputCaptureExtension.class)
class MetadataSyncServiceTest {

    private static final long ID = 11;
    private static final long RUN = 3;
    private static final DatasourceHandle DATASOURCE = new DatasourceHandle(ID, DatabaseKind.POSTGRESQL,
            ZoneId.of("UTC"), new ConnectionIdentity("db", 5432, "shop", "reader"));
    private static final AuditOrigin ADMIN = AuditOrigin.user(7, "admin", Role.ADMIN, "203.0.113.9", "req-1");

    private final DatasourceCatalog catalog = mock(DatasourceCatalog.class);
    private final SourceMetadataReader reader = mock(SourceMetadataReader.class);
    private final SourceTableQueries queries = mock(SourceTableQueries.class);
    private final MetadataSyncExecutor executor = mock(MetadataSyncExecutor.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final AuditRecorder recorder = mock(AuditRecorder.class);
    private final MetadataSyncService service = new MetadataSyncService(catalog, reader, queries, executor,
            new MetadataSyncProperties(120, 5000), new TransactionTemplate(transactions), Clock.systemUTC(), recorder,
            mock(DatasourceAccess.class));

    @BeforeEach
    void setUp() {
        when(recorder.captureOrigin()).thenReturn(ADMIN);
        when(catalog.find(ID)).thenReturn(Optional.of(DATASOURCE));
        when(catalog.findSummaries(List.of(ID)))
                .thenReturn(Map.of(ID, new DatasourceSummary(ID, "orders", DatabaseKind.POSTGRESQL)));
        when(queries.claim(eq(ID), any(), anyLong())).thenReturn(OptionalLong.of(RUN));
        when(queries.fail(eq(ID), eq(RUN), any(), any())).thenReturn(true);
    }

    /** Deleted between the lookup and the claim. */
    @Test
    void foreignKeyViolationOfTheClaimIsNotFound() {
        doThrow(Violations.foreignKey("fk_datasource_sync_datasource_id")).when(queries).claim(eq(ID), any(), anyLong());

        ApiException e = catchThrowableOfType(ApiException.class, () -> service.sync(ID));

        assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND);
        verify(transactions).rollback(any());
        verify(recorder, never()).record(any());
        verifyNoInteractions(reader);
    }

    /** The same violation from the audit insert is a server error, not "no such datasource". */
    @Test
    void constraintViolationOfTheStartRowIsNotTranslated() {
        DataIntegrityViolationException violation = Violations.foreignKey("fk_datasource_sync_datasource_id");
        doThrow(violation).when(recorder).record(any());

        assertThatThrownBy(() -> service.sync(ID)).isSameAs(violation);

        verify(transactions).rollback(any());
        verify(transactions, never()).commit(any());
        verifyNoInteractions(reader);
    }

    /** Deleted before the sync got going: 404 by hand, silence in the background, neither claims anything. */
    @Test
    void missingNameStopsBeforeTheClaim(CapturedOutput output) {
        when(catalog.findSummaries(List.of(ID))).thenReturn(Map.of());

        ApiException e = catchThrowableOfType(ApiException.class, () -> service.sync(ID));
        service.syncInBackground(ID);
        submittedTask().run();

        assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND);
        verifyNoInteractions(queries, transactions);
        verify(recorder, never()).record(any());
        assertThat(output.getAll()).doesNotContain("background run failed");
    }

    @Test
    void failedOriginLookupStopsAManualSyncBeforeTheClaim() {
        DataAccessResourceFailureException failure = new DataAccessResourceFailureException("driver text");
        when(recorder.captureOrigin()).thenThrow(failure);

        assertThatThrownBy(() -> service.sync(ID)).isSameAs(failure);

        verifyNoInteractions(queries, reader, transactions);
    }

    @Test
    void failedOriginLookupDropsTheBackgroundSyncWithAWarning(CapturedOutput output) {
        when(recorder.captureOrigin()).thenThrow(new DataAccessResourceFailureException("driver text"));

        assertThatCode(() -> service.syncInBackground(ID)).doesNotThrowAnyException();

        verifyNoInteractions(executor, catalog, queries);
        assertThat(output.getAll()).contains("WARN", "metadata.sync not submitted, no audit origin datasourceId=11"
                + " error=DataAccessResourceFailureException").doesNotContain("driver text");
    }

    /** The background thread has nobody signed in, so asking there would record SYSTEM. */
    @Test
    void theOriginIsCapturedBeforeTheHandOverAndNotAgain() {
        service.syncInBackground(ID);
        verify(recorder).captureOrigin();

        submittedTask().run();

        verify(recorder).captureOrigin();
        ArgumentCaptor<AuditEvent> started = ArgumentCaptor.forClass(AuditEvent.class);
        verify(recorder).record(started.capture());
        assertThat(started.getValue().origin()).isEqualTo(ADMIN);
        assertThat(started.getValue().details()).containsEntry("trigger", "AUTO");
    }

    /** The state first: whatever happens to the audit row, the round is no longer RUNNING. */
    @Test
    void theFailedStateIsWrittenBeforeItsRowAndOutsideATransaction() throws Exception {
        when(reader.read(any(), anyInt(), any())).thenThrow(new SQLException("driver text", "42501"));

        service.sync(ID);

        InOrder order = inOrder(transactions, queries, recorder);
        order.verify(queries).claim(eq(ID), any(), anyLong());
        order.verify(transactions).commit(any());
        order.verify(queries).fail(eq(ID), eq(RUN), any(), any());
        order.verify(recorder).recordBestEffort(any());
        verify(transactions).getTransaction(any());
    }

    /** {@code recordBestEffort} only protects the write; building the event is ours to protect (PR #381 review). */
    @Test
    void failureToBuildTheEndRowDoesNotHideTheSyncFailure(CapturedOutput output) throws Exception {
        CredentialDecryptException original = mock(CredentialDecryptException.class);
        when(reader.read(any(), anyInt(), any())).thenThrow(original);

        try (MockedConstruction<SyncAudit> audits = mockConstruction(SyncAudit.class, (audit, context) -> {
            when(audit.datasourceId()).thenReturn(ID);
            when(audit.origin()).thenReturn(ADMIN);
            when(audit.failed(anyLong(), any())).thenThrow(new IllegalStateException("no event"));
        })) {
            assertThatThrownBy(() -> service.sync(ID)).isSameAs(original);
            assertThat(audits.constructed()).hasSize(1);
        }

        verify(queries).fail(eq(ID), eq(RUN), any(), any());
        verify(recorder, never()).recordBestEffort(any());
        assertThat(output.getAll()).contains("ERROR", "audit.write_failed action=DATASOURCE_SYNC_FINISHED actorId=7"
                + " targetId=11 error=IllegalStateException");
    }

    @Test
    void failureOfTheRecorderDoesNotHideTheWriteBackFailure() throws Exception {
        DataIntegrityViolationException original = Violations.of("23505", "uq_source_table_name");
        when(reader.read(any(), anyInt(), any())).thenReturn(new MetadataSnapshot(List.of(), false));
        when(queries.replace(eq(ID), eq(RUN), any(), any())).thenThrow(original);
        doThrow(new IllegalStateException("recorder")).when(recorder).recordBestEffort(any());

        assertThatThrownBy(() -> service.sync(ID)).isSameAs(original).hasNoSuppressedExceptions();

        ArgumentCaptor<AuditEvent> finished = ArgumentCaptor.forClass(AuditEvent.class);
        verify(recorder).recordBestEffort(finished.capture());
        assertThat(finished.getValue().action()).isEqualTo(AuditAction.DATASOURCE_SYNC_FINISHED);
        assertThat(finished.getValue().details()).isEqualTo(Map.of("trigger", "MANUAL", "runId", RUN,
                "result", "FAILED", "cause", "DataIntegrityViolationException"));
    }

    private Runnable submittedTask() {
        ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);
        verify(executor).submit(task.capture());
        return task.getValue();
    }
}
