package org.aibi.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;

import org.aibi.common.audit.AuditAction;
import org.aibi.common.audit.AuditEvent;
import org.aibi.common.audit.AuditRecorder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionTemplate;

/** Order of the steps and failures of the purge (架构 §2.13.4); the SQL is covered by {@link AuditPurgeJobIT}. */
@ExtendWith(OutputCaptureExtension.class)
class AuditPurgeJobTest {

    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00.123456789Z");
    private static final Instant CUTOFF = Instant.parse("2026-11-22T10:00:00.123456Z");
    private static final int BATCH = AuditPurgeJob.BATCH_SIZE;

    private final AuditQueries queries = mock(AuditQueries.class);
    private final AuditRecorder recorder = mock(AuditRecorder.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);

    @Test
    void auditsInACommittedTransactionThenDeletesInBatches(CapturedOutput output) {
        when(queries.countBefore(CUTOFF)).thenReturn(2L * BATCH + 3);
        when(queries.deleteBatchBefore(CUTOFF, BATCH)).thenReturn(BATCH, BATCH, 3);

        job(30).run();

        InOrder order = inOrder(queries, recorder, transactions);
        order.verify(queries).countBefore(CUTOFF);
        order.verify(transactions).getTransaction(any());
        order.verify(recorder).record(AuditEvent.withoutTarget(AuditAction.AUDIT_PURGED, Map.of(
                "retentionDays", 30, "cutoff", "2026-11-22T10:00:00.123456Z", "rowCount", 2L * BATCH + 3)));
        order.verify(transactions).commit(any());
        order.verify(queries, times(3)).deleteBatchBefore(CUTOFF, BATCH);
        order.verifyNoMoreInteractions();
        assertThat(output).contains("audit.purged rows=10003");
    }

    @Test
    void stopsAfterAnEmptyBatchWhenTheLastOneWasFull() {
        when(queries.countBefore(CUTOFF)).thenReturn((long) BATCH);
        when(queries.deleteBatchBefore(CUTOFF, BATCH)).thenReturn(BATCH, 0);

        job(30).run();

        verify(queries, times(2)).deleteBatchBefore(CUTOFF, BATCH);
    }

    @Test
    void nothingExpiredWritesNothing(CapturedOutput output) {
        job(30).run();

        verify(queries).countBefore(CUTOFF);
        verifyNoMoreInteractions(queries);
        verifyNoInteractions(recorder, transactions);
        assertThat(output).doesNotContain("audit.purged");
    }

    @Test
    void zeroDaysNeverLooks() {
        job(0).run();

        verifyNoInteractions(queries, recorder, transactions);
    }

    @Test
    void failedAuditDeletesNothing(CapturedOutput output) {
        when(queries.countBefore(CUTOFF)).thenReturn(1L);
        doThrow(new DataAccessResourceFailureException("secret text")).when(recorder).record(any());

        job(30).run();

        verify(queries, never()).deleteBatchBefore(any(), anyInt());
        assertThat(output).contains("WARN", "audit purge failed after deleting 0 rows")
                .doesNotContain("audit.purged", "secret text");
    }

    @Test
    void failedCommitOfTheAuditDeletesNothing(CapturedOutput output) {
        when(queries.countBefore(CUTOFF)).thenReturn(1L);
        doThrow(new TransactionSystemException("commit failed")).when(transactions).commit(any());

        job(30).run();

        verify(queries, never()).deleteBatchBefore(any(), anyInt());
        assertThat(output).contains("audit purge failed after deleting 0 rows").doesNotContain("audit.purged");
    }

    @Test
    void failedBatchEndsTheRunWithAWarning(CapturedOutput output) {
        when(queries.countBefore(CUTOFF)).thenReturn(3L * BATCH);
        when(queries.deleteBatchBefore(CUTOFF, BATCH)).thenReturn(BATCH)
                .thenThrow(new DataAccessResourceFailureException("gone"));

        job(30).run();

        verify(queries, times(2)).deleteBatchBefore(CUTOFF, BATCH);
        assertThat(output).contains("audit purge failed after deleting 5000 rows").doesNotContain("audit.purged");
    }

    private AuditPurgeJob job(int retentionDays) {
        return new AuditPurgeJob(new AuditProperties(retentionDays), queries, recorder,
                new TransactionTemplate(transactions), Clock.fixed(NOW, ZoneOffset.UTC));
    }
}
