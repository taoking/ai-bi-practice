package org.aibi.audit;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.aibi.common.audit.AuditAction;
import org.aibi.common.audit.AuditEvent;
import org.aibi.common.audit.AuditRecorder;
import org.aibi.common.error.LogSafeExceptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Deletes audit rows older than {@code BI_AUDIT_RETENTION_DAYS} (架构 §2.13.4). The purge is itself audited first, in
 * a committed transaction; when that fails nothing is deleted. Single instance deployment, so there is no lock.
 */
@Component
class AuditPurgeJob {

    static final int BATCH_SIZE = 5000;

    private static final Logger log = LoggerFactory.getLogger(AuditPurgeJob.class);

    private final AuditProperties properties;
    private final AuditQueries queries;
    private final AuditRecorder recorder;
    private final TransactionTemplate transactions;
    private final Clock clock;

    AuditPurgeJob(AuditProperties properties, AuditQueries queries, AuditRecorder recorder,
            TransactionTemplate transactions, Clock clock) {
        this.properties = properties;
        this.queries = queries;
        this.recorder = recorder;
        this.transactions = transactions;
        this.clock = clock;
    }

    @Scheduled(initialDelay = 10, fixedRate = 24 * 60, timeUnit = TimeUnit.MINUTES)
    void run() {
        if (properties.keepsForever()) {
            return;
        }
        // Once per run, in the precision of the column, so every step means the same rows.
        Instant cutoff = clock.instant().truncatedTo(ChronoUnit.MICROS).minus(properties.retention());
        long deleted = 0;
        try {
            long expired = queries.countBefore(cutoff);
            if (expired == 0) {
                return;
            }
            transactions.executeWithoutResult(status -> recorder.record(purged(cutoff, expired)));
            int batch;
            do {
                batch = queries.deleteBatchBefore(cutoff, BATCH_SIZE);
                deleted += batch;
            } while (batch == BATCH_SIZE);
            log.info("audit.purged rows={}", deleted);
        } catch (RuntimeException e) {
            log.warn("audit purge failed after deleting {} rows, the next run tries again", deleted,
                    LogSafeExceptions.redact(e));
        }
    }

    private AuditEvent purged(Instant cutoff, long expired) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("retentionDays", properties.retentionDays());
        details.put("cutoff", cutoff.toString());
        details.put("rowCount", expired);
        return AuditEvent.withoutTarget(AuditAction.AUDIT_PURGED, details);
    }
}
