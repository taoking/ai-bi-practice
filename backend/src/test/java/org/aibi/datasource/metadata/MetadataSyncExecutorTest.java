package org.aibi.datasource.metadata;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.time.Clock;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.aibi.common.audit.AuditRecorder;
import org.aibi.datasource.api.DatasourceAccess;
import org.aibi.datasource.api.DatasourceCatalog;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * {@link MetadataSyncExecutor} when both threads are busy and the queue of 20 is full (架构 §2.7.4): the task is
 * dropped, {@code submit} says so instead of throwing, and {@link MetadataSyncService#syncInBackground} carries on
 * for its caller (the create request).
 */
class MetadataSyncExecutorTest {

    private static final long WAIT_SECONDS = 30;

    private final MetadataSyncExecutor executor = new MetadataSyncExecutor();
    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void shutdown() {
        release.countDown();
        executor.destroy();
    }

    @Test
    void fullQueueDropsTheTaskWithoutThrowing() throws Exception {
        CountDownLatch queuedDone = fill();
        AtomicBoolean ran = new AtomicBoolean();

        assertThat(executor.submit(() -> ran.set(true))).isFalse();

        release.countDown();
        assertThat(queuedDone.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        assertThat(ran).isFalse();
    }

    @Test
    void backgroundSyncWithAFullQueueDoesNotAffectTheCaller() throws Exception {
        CountDownLatch queuedDone = fill();
        DatasourceCatalog catalog = mock(DatasourceCatalog.class);
        MetadataSyncService service = new MetadataSyncService(catalog, null, null, executor,
                new MetadataSyncProperties(120, 5000), null, Clock.systemUTC(), mock(AuditRecorder.class),
                mock(DatasourceAccess.class));

        assertThatCode(() -> service.syncInBackground(42)).doesNotThrowAnyException();

        release.countDown();
        assertThat(queuedDone.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        verifyNoInteractions(catalog);
    }

    /** Occupies both threads until {@link #release}, then fills the queue; the latch counts the queued tasks down. */
    private CountDownLatch fill() throws InterruptedException {
        CountDownLatch running = new CountDownLatch(2);
        for (int i = 0; i < 2; i++) {
            assertThat(executor.submit(() -> {
                running.countDown();
                try {
                    release.await(WAIT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            })).isTrue();
        }
        assertThat(running.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        CountDownLatch queuedDone = new CountDownLatch(20);
        for (int i = 0; i < 20; i++) {
            assertThat(executor.submit(queuedDone::countDown)).isTrue();
        }
        return queuedDone;
    }
}
