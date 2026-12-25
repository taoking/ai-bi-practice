package org.aibi.report.render;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.report.ReportProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Concurrency limits for report rendering (CR-008 §5.6, 架构 §2.15.6): global semaphore plus one semaphore per
 * datasource, all non-blocking ({@link Semaphore#tryAcquire()}).
 *
 * <p>Per-datasource capacity is {@code max(1, min(BI_REPORT_MAX_CONCURRENT_PER_DATASOURCE, BI_POOL_MAX_SIZE - 1))} so a
 * small pool still leaves connections for dashboards and never prevents application startup. Slots are acquired global
 * first, then per datasource in ascending datasource ID order; any failure releases already-acquired slots and throws
 * 503 {@code QUERY_BUSY} immediately.
 */
@Component
public class ReportSlots {

    private final Semaphore global;
    private final int perDatasourceLimit;
    private final ConcurrentHashMap<Long, Semaphore> byDatasource = new ConcurrentHashMap<>();

    @Autowired
    public ReportSlots(ReportProperties properties, @Value("${bi.datasource.pool.max-size:5}") int poolMaxSize) {
        this(properties.maxConcurrent(), properties.maxConcurrentPerDatasource(), poolMaxSize);
    }

    public ReportSlots(int maxConcurrent, int maxConcurrentPerDatasource, int poolMaxSize) {
        if (maxConcurrent < 1) {
            throw new IllegalArgumentException("maxConcurrent must be >= 1");
        }
        if (maxConcurrentPerDatasource < 1) {
            throw new IllegalArgumentException("maxConcurrentPerDatasource must be >= 1");
        }
        this.global = new Semaphore(maxConcurrent);
        this.perDatasourceLimit = Math.max(1, Math.min(maxConcurrentPerDatasource, poolMaxSize - 1));
    }

    /** Effective concurrent report limit for each datasource after applying {@code BI_POOL_MAX_SIZE - 1}. */
    public int perDatasourceLimit() {
        return perDatasourceLimit;
    }

    /**
     * Acquires the global slot and one slot for each distinct datasource ID (ascending). A report with no queries passes
     * an empty collection and only holds the global slot.
     *
     * @throws ApiException 503 {@code QUERY_BUSY} immediately when any required slot is unavailable
     */
    public Lease acquire(Collection<Long> datasourceIds) {
        if (!global.tryAcquire()) {
            throw new ApiException(ErrorCode.QUERY_BUSY);
        }
        List<Long> sortedIds = datasourceIds.stream().distinct().sorted().toList();
        List<Semaphore> acquired = new ArrayList<>(sortedIds.size());
        try {
            for (long datasourceId : sortedIds) {
                Semaphore sem = byDatasource.computeIfAbsent(datasourceId, ignored -> new Semaphore(perDatasourceLimit));
                if (!sem.tryAcquire()) {
                    releaseAll(acquired);
                    throw new ApiException(ErrorCode.QUERY_BUSY);
                }
                acquired.add(sem);
            }
            return new Lease(global, acquired);
        } catch (RuntimeException | Error e) {
            if (!(e instanceof ApiException)) {
                releaseAll(acquired);
            }
            throw e;
        }
    }

    private void releaseAll(List<Semaphore> acquired) {
        for (int i = acquired.size() - 1; i >= 0; i--) {
            acquired.get(i).release();
        }
        global.release();
    }

    /** Held concurrency slots; must be closed in a {@code try}-with-resources / {@code finally} block. */
    public static final class Lease implements AutoCloseable {

        private final Semaphore global;
        private final List<Semaphore> datasourceSemaphores;
        private final AtomicBoolean closed = new AtomicBoolean();

        private Lease(Semaphore global, List<Semaphore> datasourceSemaphores) {
            this.global = global;
            this.datasourceSemaphores = List.copyOf(datasourceSemaphores);
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                for (int i = datasourceSemaphores.size() - 1; i >= 0; i--) {
                    datasourceSemaphores.get(i).release();
                }
                global.release();
            }
        }
    }
}
