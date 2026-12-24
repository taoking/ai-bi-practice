package org.aibi.datasource.metadata;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

import org.aibi.common.audit.AuditAction;
import org.aibi.common.audit.AuditOrigin;
import org.aibi.common.audit.AuditRecorder;
import org.aibi.common.crypto.CredentialDecryptException;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.LogSafeExceptions;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.common.security.CurrentUser;
import org.aibi.datasource.api.DatasourceAccess;
import org.aibi.datasource.api.DatasourceCatalog;
import org.aibi.datasource.api.DatasourceHandle;
import org.aibi.datasource.api.DatasourceSummary;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Metadata sync and the table tree (PRD US-16, 架构 §2.7.4, 数据模型 §3.3). Role checks are on the controller: sync is
 * ADMIN only, the tree ADMIN and EDITOR; no owner check.
 *
 * <p>A sync: claim a round (an atomic statement; a running round means "return the current state") → read the
 * datasource outside any metadata transaction, within {@code BI_SYNC_TIMEOUT_SECONDS} → in one short transaction,
 * check the round is still ours, replace the tables and mark it {@code SUCCEEDED}; or mark it {@code FAILED} with
 * the reason, keeping the last tables. A round taken over by a newer one writes nothing. None of this touches the
 * {@code datasource} row, so its {@code version} and {@code updatedAt} stay (PRD §2.7).
 *
 * <p>Audit (架构 §2.13.3): the start is recorded in the transaction of the claim and a success in that of the
 * write-back, so neither happens without its row. A failure is recorded after its write-back is committed and only as
 * best effort: otherwise a broken audit log would leave the round {@code RUNNING}. A round that is no longer ours
 * when it ends leaves no end row.
 *
 * <p>Lock order (架构 §2.7.4): every transaction here takes the {@code datasource_sync} row first and the
 * {@code datasource} row second (through the foreign keys), as deleting a datasource does. Never lock the sync row
 * while holding the datasource: the two would deadlock.
 */
@Service
public class MetadataSyncService {

    private static final Logger log = LoggerFactory.getLogger(MetadataSyncService.class);

    private final DatasourceCatalog catalog;
    private final SourceMetadataReader reader;
    private final SourceTableQueries queries;
    private final MetadataSyncExecutor executor;
    private final MetadataSyncProperties properties;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final AuditRecorder recorder;
    private final DatasourceAccess access;

    MetadataSyncService(DatasourceCatalog catalog, SourceMetadataReader reader, SourceTableQueries queries,
            MetadataSyncExecutor executor, MetadataSyncProperties properties, TransactionTemplate transactions,
            Clock clock, AuditRecorder recorder, DatasourceAccess access) {
        this.catalog = catalog;
        this.reader = reader;
        this.queries = queries;
        this.executor = executor;
        this.properties = properties;
        this.transactions = transactions;
        this.clock = clock;
        this.recorder = recorder;
        this.access = access;
    }

    // ---- sync -----------------------------------------------------------------------------------

    /**
     * openapi {@code syncDatasourceMetadata}: runs a sync and returns the state afterwards. A sync already running
     * is not started again; its state ({@code RUNNING}) is returned at once. A failed sync is a 200 with
     * {@code FAILED}.
     *
     * @throws ApiException 404 when the datasource does not exist (or was deleted meanwhile)
     * @throws CredentialDecryptException 500 {@code CREDENTIAL_DECRYPT_FAILED}; the round is recorded as failed
     */
    public DatasourceSync sync(long datasourceId) {
        AuditOrigin origin = recorder.captureOrigin();
        if (!runIfPresent(datasourceId, SyncAudit.Trigger.MANUAL, origin)) {
            throw datasourceNotFound();
        }
        return status(datasourceId);
    }

    /**
     * The first sync after a datasource was created (US-10), in the background on {@code metadataSyncExecutor}: the
     * create response does not wait for it. Call after the datasource is committed. A full queue drops the task with
     * a warning; a failure only ends up in the sync state, the audit log and the log.
     *
     * <p>Whoever created the datasource is the actor of this sync, so the origin is captured here: the background
     * thread has no signed-in user. If that fails, the datasource exists already and the create must still succeed, so
     * there is just no sync.
     */
    public void syncInBackground(long datasourceId) {
        AuditOrigin origin;
        try {
            origin = recorder.captureOrigin();
        } catch (RuntimeException e) {
            log.warn("metadata.sync not submitted, no audit origin datasourceId={} error={}", datasourceId,
                    e.getClass().getSimpleName());
            return;
        }
        boolean accepted = executor.submit(() -> {
            try {
                runIfPresent(datasourceId, SyncAudit.Trigger.AUTO, origin);
            } catch (RuntimeException e) {
                // Already recorded as FAILED where possible; nobody waits for this task.
                log.warn("metadata.sync background run failed datasourceId={} error={}", datasourceId,
                        e.getClass().getSimpleName());
            }
        });
        if (!accepted) {
            log.warn("metadata.sync queue full, dropped datasourceId={}", datasourceId);
        }
    }

    /** @return false when the datasource does not exist: nothing was claimed and nothing recorded */
    private boolean runIfPresent(long id, SyncAudit.Trigger trigger, AuditOrigin origin) {
        Optional<DatasourceHandle> datasource = catalog.find(id);
        DatasourceSummary summary = catalog.findSummaries(List.of(id)).get(id);
        if (datasource.isEmpty() || summary == null) {
            return false;
        }
        run(datasource.get(), new SyncAudit(id, summary.name(), trigger, origin));
        return true;
    }

    private void run(DatasourceHandle datasource, SyncAudit audit) {
        long id = datasource.id();
        OptionalLong claimed = claim(id, audit);
        if (claimed.isEmpty()) {
            log.info("metadata.sync already running datasourceId={}", id);
            return;
        }
        long runId = claimed.getAsLong();
        log.info("metadata.sync started datasourceId={} runId={}", id, runId);
        Deadline deadline = Deadline.after(properties.timeout());
        MetadataSnapshot snapshot;
        try {
            snapshot = reader.read(datasource, properties.maxTables(), deadline);
        } catch (SQLException e) {
            fail(audit, runId, SyncFailures.of(e, datasource, properties.timeout()), "SQLSTATE " + e.getSQLState());
            return;
        } catch (CredentialDecryptException e) {
            fail(audit, runId, SyncFailures.DECRYPT_FAILED, "credential");
            throw e;
        } catch (ApiException e) {
            // The pool found no datasource: it was deleted while we read. Its sync row went with it, so the round is
            // no longer ours and no end row is recorded.
            fail(audit, runId, SyncFailures.INTERNAL, e.code().name());
            throw e;
        } catch (RuntimeException e) {
            fail(audit, runId, SyncFailures.INTERNAL, e.getClass().getSimpleName());
            throw e;
        }
        Boolean written;
        try {
            written = transactions.execute(status -> {
                boolean ours = queries.replace(id, runId, snapshot, now());
                if (ours) {
                    recorder.record(audit.succeeded(runId, snapshot));
                } else {
                    status.setRollbackOnly();
                }
                return ours;
            });
        } catch (RuntimeException e) {
            // The write-back itself failed (metadata database, batch insert, audit row) and was rolled back: record
            // the round as failed now rather than leave it RUNNING until it goes stale. The last tables stay.
            try {
                fail(audit, runId, SyncFailures.INTERNAL, e.getClass().getSimpleName());
            } catch (RuntimeException recording) {
                e.addSuppressed(recording);
            }
            throw e;
        }
        if (Boolean.TRUE.equals(written)) {
            log.info("metadata.sync succeeded datasourceId={} runId={} tables={} columns={} truncated={}", id, runId,
                    snapshot.tables().size(), snapshot.columnCount(), snapshot.truncated());
        } else {
            log.info("sync run superseded datasourceId={} runId={}", id, runId);
        }
    }

    /** Claims a round and records its start, both or neither. Empty when another round is running. */
    private OptionalLong claim(long id, SyncAudit audit) {
        return transactions.execute(status -> {
            OptionalLong claimed;
            try {
                claimed = queries.claim(id, now(), properties.staleSeconds());
            } catch (DataIntegrityViolationException e) {
                // fk_datasource_sync_datasource_id: deleted after the lookup. Only around the claim: a constraint
                // violation of the audit insert says nothing about the datasource.
                throw datasourceNotFound();
            }
            claimed.ifPresent(runId -> recorder.record(audit.started(runId)));
            return claimed;
        });
    }

    private void fail(SyncAudit audit, long runId, String message, String cause) {
        long id = audit.datasourceId();
        if (queries.fail(id, runId, message, now())) {
            log.warn("metadata.sync failed datasourceId={} runId={} cause={}", id, runId, cause);
            recordFailure(audit, runId, cause);
        } else {
            log.info("sync run superseded datasourceId={} runId={} cause={}", id, runId, cause);
        }
    }

    /**
     * Never throws: the failure is committed already, and the caller still has to return it or throw the exception
     * that caused it. {@code recordBestEffort} protects the write only, so building the event is protected here, with
     * the recorder's own log line (架构 §2.10).
     */
    private void recordFailure(SyncAudit audit, long runId, String cause) {
        try {
            recorder.recordBestEffort(audit.failed(runId, cause));
        } catch (RuntimeException e) {
            Long actorId = audit.origin().actorId();
            log.error("audit.write_failed action={} actorId={} targetId={} error={}",
                    AuditAction.DATASOURCE_SYNC_FINISHED, actorId == null ? "-" : actorId, audit.datasourceId(),
                    e.getClass().getSimpleName(), LogSafeExceptions.redact(e));
        }
    }

    // ---- state ----------------------------------------------------------------------------------

    /** The sync state of one datasource as openapi {@code DatasourceSync}; {@code NEVER} without a row. */
    public DatasourceSync status(long datasourceId) {
        return queries.findSync(datasourceId).map(this::view).orElseGet(() -> {
            if (catalog.find(datasourceId).isEmpty()) {
                throw datasourceNotFound();
            }
            return DatasourceSync.NEVER;
        });
    }

    /** Sync states for a page of datasources (one query); datasources never synced get {@code NEVER}. */
    public Map<Long, DatasourceSync> statuses(Collection<Long> datasourceIds) {
        Map<Long, SourceTableQueries.SyncRow> rows = queries.findSyncs(datasourceIds);
        Map<Long, DatasourceSync> result = new HashMap<>();
        for (Long id : datasourceIds) {
            SourceTableQueries.SyncRow row = rows.get(id);
            result.put(id, row == null ? DatasourceSync.NEVER : view(row));
        }
        return result;
    }

    /**
     * A {@code RUNNING} row older than the stale limit belongs to a run that will not come back (a restart): shown
     * as {@code FAILED} "同步中断", and the next sync takes it over (数据模型 §3.3).
     */
    private DatasourceSync view(SourceTableQueries.SyncRow row) {
        SyncStatus status = SyncStatus.valueOf(row.status());
        String message = row.errorMessage();
        if (status == SyncStatus.RUNNING
                && row.startedAt().isBefore(now().minusSeconds(properties.staleSeconds()))) {
            status = SyncStatus.FAILED;
            message = SyncFailures.ABANDONED;
        }
        return new DatasourceSync(status, row.startedAt(), row.finishedAt(), row.lastSucceededAt(), row.tableCount(),
                row.columnCount(), row.truncated(), status == SyncStatus.FAILED ? message : null);
    }

    // ---- table tree -----------------------------------------------------------------------------

    /**
     * openapi {@code listSourceTables}: tables and views of the last successful sync, not paged; empty when never
     * synced. 404 → 403 {@code DATASOURCE_NOT_GRANTED}.
     *
     * @param q      already validated (≤ 64 characters after stripping); blank = no search
     * @param schema already validated; null = all schemas
     */
    public SourceTables.TableList tables(long datasourceId, String q, String schema, CurrentUser user) {
        requireDatasource(datasourceId);
        access.requireUsable(user, datasourceId);
        String search = q == null || q.isBlank() ? null : q.strip();
        // PostgreSQL cannot compare text containing NUL, and no synced schema name has one.
        List<SourceTables.Table> items = schema != null && schema.indexOf('\u0000') >= 0
                ? List.of() : queries.listTables(datasourceId, search, schema);
        boolean truncated = queries.findSync(datasourceId).map(SourceTableQueries.SyncRow::truncated).orElse(false);
        return new SourceTables.TableList(items, items.size(), truncated);
    }

    /**
     * openapi {@code listSourceColumns}: columns of one table in ordinal order. Schema and table match exactly
     * (case-sensitive). 404 {@code DATASOURCE} → 403 {@code DATASOURCE_NOT_GRANTED} → 404 {@code TABLE}: without a
     * grant the answer does not tell whether the table exists.
     */
    public List<SourceTables.Column> columns(long datasourceId, String schema, String table, CurrentUser user) {
        SourceTableQueries.ColumnLookup result = queries.lookupColumns(datasourceId, schema, table)
                .orElseThrow(MetadataSyncService::datasourceNotFound);
        access.requireUsable(user, datasourceId);
        if (!result.tableFound()) {
            throw new ApiException(ErrorCode.NOT_FOUND, "表不在元数据里，请先同步元数据",
                    new NotFoundDetails(NotFoundDetails.ResourceType.TABLE));
        }
        return result.columns();
    }

    private void requireDatasource(long datasourceId) {
        if (catalog.find(datasourceId).isEmpty()) {
            throw datasourceNotFound();
        }
    }

    private Instant now() {
        // timestamptz keeps microseconds; truncating makes what we return equal to a later read.
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static ApiException datasourceNotFound() {
        return new ApiException(ErrorCode.NOT_FOUND, null, new NotFoundDetails(NotFoundDetails.ResourceType.DATASOURCE));
    }
}
