package org.aibi.datasource;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.aibi.common.audit.AuditRecorder;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.DuplicateNameDetails;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.common.persistence.IntegrityViolations;
import org.aibi.common.persistence.OptimisticLocks;
import org.aibi.common.reference.ReferenceRegistry;
import org.aibi.common.reference.ReferencedType;
import org.aibi.common.reference.ResourceInUseDetails;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.web.PageQuery;
import org.aibi.common.web.PageResult;
import org.aibi.datasource.api.ConnectionFailureReason;
import org.aibi.datasource.api.ConnectionIdentity;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.api.DatasourceAccess;
import org.aibi.datasource.api.DatasourceAccessMode;
import org.aibi.datasource.connect.ConnectionSpec;
import org.aibi.datasource.connect.StoredPasswords;
import org.aibi.datasource.connect.TargetGuard;
import org.aibi.datasource.metadata.DatasourceSync;
import org.aibi.datasource.metadata.MetadataSyncService;
import org.aibi.datasource.pool.DatasourcePoolRegistry;
import org.aibi.datasource.privilege.PrivilegeLevel;
import org.aibi.datasource.privilege.PrivilegeReport;
import org.aibi.datasource.test.ConnectionTestResult;
import org.aibi.datasource.test.ConnectionTester;
import org.aibi.user.api.UserDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Datasource management (PRD US-10, US-12, US-13, US-14; openapi tag {@code datasources}). Callers are ADMINs for
 * writes and ADMIN / EDITOR for reads; the role checks are on the controller. No owner check: every operation is
 * {@code x-owner-check: false}; the creator is only recorded ({@code ownerId}) and shown ({@code ownerName}).
 *
 * <p>Saving with new connection settings follows 架构 §2.7.5: the backend connects and runs the read-only check
 * itself and never trusts an earlier connection test. That talk to the datasource happens outside any metadata
 * database transaction; the final write is a short transaction whose optimistic lock catches concurrent changes,
 * and the pool of a changed or deleted datasource is closed only after it commits (US-14).
 *
 * <p>Every successful write adds its audit rows in that same transaction (架构 §2.13.2). They are recorded after the
 * business statements and outside the blocks that translate their constraint violations: a failing audit insert rolls
 * the write back and stays a 500.
 */
@Service
public class DatasourceService {

    private static final Logger log = LoggerFactory.getLogger(DatasourceService.class);
    /** Datasets point at the datasource; ON DELETE RESTRICT (数据模型 §6). */
    private static final String DATASET_FOREIGN_KEY = "fk_dataset_datasource_id";
    /** The signed-in user written as owner or acknowledging user (数据模型 §3.2). */
    private static final Set<String> ACTOR_FOREIGN_KEYS = Set.of("fk_datasource_owner_id",
            "fk_datasource_write_risk_ack_by");
    static final String SUPERUSER_MESSAGE = "数据源账号是超级用户或拥有同等权限，请改用只读账号";
    static final String WRITE_RISK_MESSAGE = "数据源账号有写权限或无法判定是否只读，请确认风险后再保存";
    static final String IN_USE_MESSAGE = "该数据源正在被引用，不能删除";

    private final DatasourceRepository repository;
    private final DatasourceQueries queries;
    private final StoredPasswords passwords;
    private final CredentialCipher cipher;
    private final TargetGuard targetGuard;
    private final ConnectionTester tester;
    private final DatasourcePoolRegistry pools;
    private final UserDirectory users;
    private final ReferenceRegistry references;
    private final TransactionTemplate transactions;
    private final MetadataSyncService metadataSync;
    private final Clock clock;
    private final AuditRecorder audit;
    private final DatasourceAccess access;

    DatasourceService(DatasourceRepository repository, DatasourceQueries queries, StoredPasswords passwords,
            CredentialCipher cipher, TargetGuard targetGuard, ConnectionTester tester, DatasourcePoolRegistry pools,
            UserDirectory users, ReferenceRegistry references, TransactionTemplate transactions,
            MetadataSyncService metadataSync, Clock clock, AuditRecorder audit, DatasourceAccess access) {
        this.repository = repository;
        this.queries = queries;
        this.passwords = passwords;
        this.cipher = cipher;
        this.targetGuard = targetGuard;
        this.tester = tester;
        this.pools = pools;
        this.users = users;
        this.references = references;
        this.transactions = transactions;
        this.metadataSync = metadataSync;
        this.clock = clock;
        this.audit = audit;
        this.access = access;
    }

    /**
     * PRD §2.6; {@code ownerName} and the sync state with one extra query each per page (ADR-005 rule 10). Only what
     * {@code user} may use, in {@code total} as well (US-95).
     *
     * @param accessMode {@code null} for both
     */
    public PageResult<DatasourceResponse> list(PageQuery query, DatasourceAccessMode accessMode, CurrentUser user) {
        PageResult<Datasource> page = queries.list(query, access.usable(user), accessMode);
        Map<Long, String> names = users.findDisplayNames(page.items().stream().map(Datasource::ownerId).distinct().toList());
        Map<Long, DatasourceSync> syncs = metadataSync.statuses(page.items().stream().map(Datasource::id).toList());
        return page.map(d -> DatasourceResponse.from(d, names.get(d.ownerId()), syncs.get(d.id())));
    }

    /** openapi {@code getDatasource}: 404 → 403 {@code DATASOURCE_NOT_GRANTED}. */
    public DatasourceResponse get(long id, CurrentUser user) {
        Datasource datasource = load(id);
        access.requireUsable(user, id);
        return response(datasource);
    }

    /**
     * openapi {@code createDatasource}: 409 {@code DUPLICATE_NAME} → 422 target forbidden → 422 connection failed →
     * 422 superuser → 422 write risk not acknowledged → save with the encrypted password → first metadata sync in the
     * background (US-10, US-16), which neither delays this response nor changes its {@code version}. Only ADMINs may use
     * the new datasource until somebody is granted it (US-95); the default of the column, {@code ALL_EDITORS}, is for
     * those created before v1.4.
     */
    public DatasourceResponse create(DatasourceRequests.Create request, CurrentUser actor) {
        String name = request.name().strip();
        requireUniqueName(name, null);
        ConnectionSpec spec = new ConnectionSpec(request.type(), request.host(), request.effectivePort(),
                request.database(), request.username(), request.password(), ZoneId.of(request.effectiveTimezone()));
        Check check = checkConnection(spec, Boolean.TRUE.equals(request.acknowledgeWriteRisk()), actor);
        Instant now = now();
        Datasource datasource = new Datasource(null, name, request.type(), request.host(), request.effectivePort(),
                request.database(), request.username(), cipher.encrypt(request.password()), request.effectiveTimezone(),
                request.description(), check.serverVersion(), check.level(), check.findings(), now, check.ackBy(),
                check.ackByName(), check.ackAt(now), DatasourceAccessMode.GRANTED, actor.id(), null, now, now);
        Datasource saved = transactions.execute(status -> {
            Datasource result = insert(datasource);
            audit.record(DatasourceAudit.created(result));
            auditAcknowledgement(result, actor);
            return result;
        });
        log.info("datasource created id={} level={}", saved.id(), saved.privilegeLevel());
        logAcknowledgement(saved, actor);
        // The response is built first, so it always shows the state before the sync (NEVER) whatever the timing.
        // The transaction above committed already, so the background task sees the row.
        DatasourceResponse response = response(saved);
        metadataSync.syncInBackground(saved.id());
        return response;
    }

    /**
     * openapi {@code updateDatasource}: 404 → 400 {@code IMMUTABLE} (type) → 409 {@code VERSION_CONFLICT} → 400
     * {@code REENTRY_REQUIRED} → 409 {@code DUPLICATE_NAME} → (connection settings changed) 422 series → save.
     */
    public DatasourceResponse update(long id, DatasourceRequests.Update request, CurrentUser actor) {
        Datasource current = load(id);
        if (request.type() != current.type()) {
            throw new ValidationFailedException(List.of(
                    new FieldErrorItem("type", FieldErrorItem.IMMUTABLE, "类型创建后不能修改")));
        }
        OptimisticLocks.requireVersion(request.version(), current.version());
        ConnectionIdentity requested = new ConnectionIdentity(request.host(), request.port(), request.database(),
                request.username());
        // Before anything else looks at the stored password: a changed target needs the password again (#73).
        passwords.requireSameTargetOrPassword(current.target(), request.type(), requested, request.password());
        String name = request.name().strip();
        requireUniqueName(name, id);

        boolean connectionChanged = !requested.equals(current.identity()) || !StoredPasswords.isEmpty(request.password());
        Datasource changed;
        Instant now = now();
        if (connectionChanged) {
            String password = passwords.resolvePassword(current.target(), request.type(), requested, request.password());
            ConnectionSpec spec = new ConnectionSpec(request.type(), request.host(), request.port(), request.database(),
                    request.username(), password, ZoneId.of(request.timezone()));
            Check check = checkConnection(spec, Boolean.TRUE.equals(request.acknowledgeWriteRisk()), actor);
            changed = current.withSettings(name, request.host(), request.port(), request.database(), request.username(),
                    cipher.encrypt(password), request.timezone(), request.description(), request.version(), now)
                    .withCheck(check.serverVersion(), check.level(), check.findings(), now, check.ackBy(),
                            check.ackByName(), check.ackAt(now));
        } else {
            // Name, description, time zone only: no new check, the earlier result and acknowledgement stay (US-10).
            // Exception: a MySQL time zone changed to anything but UTC needs the server's time zone tables (架构 §2.7.5).
            ZoneId zone = ZoneId.of(request.timezone());
            if (!request.timezone().equals(current.timezone())
                    && ConnectionTester.needsTimeZoneTables(current.type(), zone)) {
                String password = passwords.resolvePassword(current.target(), request.type(), requested, request.password());
                checkTimeZone(new ConnectionSpec(current.type(), current.host(), current.port(), current.databaseName(),
                        current.username(), password, zone));
            }
            changed = current.withSettings(name, current.host(), current.port(), current.databaseName(),
                    current.username(), current.passwordCiphertext(), request.timezone(), request.description(),
                    request.version(), now);
        }
        Datasource saved = transactions.execute(status -> {
            Datasource result = save(changed);
            audit.record(DatasourceAudit.updated(current, result, !StoredPasswords.isEmpty(request.password())));
            if (connectionChanged) {
                auditAcknowledgement(result, actor);
                evictAfterCommit(id);
            }
            return result;
        });
        if (connectionChanged) {
            log.info("datasource connection changed id={} level={}", id, saved.privilegeLevel());
            logAcknowledgement(saved, actor);
        }
        return response(saved);
    }

    /** openapi {@code deleteDatasource}: 404 → 409 {@code RESOURCE_IN_USE}; the pool closes after commit (US-14). */
    public void delete(long id, CurrentUser actor) {
        transactions.executeWithoutResult(status -> {
            // Lock before reading: of two concurrent deletes only one deletes and leaves a row, and the audited name
            // is the last one.
            queries.lockForDelete(id);
            Datasource last = load(id);
            references.requireUnreferenced(ReferencedType.DATASOURCE, id, actor, IN_USE_MESSAGE);
            try {
                repository.deleteById(id);
            } catch (DataIntegrityViolationException e) {
                // A dataset was created after the check: its foreign key (ON DELETE RESTRICT) stops the delete.
                if (IntegrityViolations.isForeignKeyViolation(e, DATASET_FOREIGN_KEY)) {
                    throw new ApiException(ErrorCode.RESOURCE_IN_USE, IN_USE_MESSAGE, ResourceInUseDetails.UNKNOWN,
                            Map.of(), e);
                }
                throw e;
            }
            audit.record(DatasourceAudit.deleted(last));
            evictAfterCommit(id);
        });
        log.info("datasource deleted id={}", id);
    }

    // ---- connecting (架构 §2.7.5) ---------------------------------------------------------------

    private void checkTarget(ConnectionSpec spec) {
        targetGuard.failure(spec.identity()).ifPresent(reason -> {
            if (reason == ConnectionFailureReason.TIMEOUT) {
                throw new ApiException(ErrorCode.DATASOURCE_CONNECTION_FAILED, tester.timeoutMessage(),
                        new ConnectionFailedDetails(reason));
            }
            if (reason == ConnectionFailureReason.HOST_UNREACHABLE) {
                throw new ApiException(ErrorCode.DATASOURCE_CONNECTION_FAILED, ConnectionTester.HOST_UNREACHABLE_MESSAGE,
                        new ConnectionFailedDetails(reason));
            }
            throw new ApiException(ErrorCode.DATASOURCE_TARGET_FORBIDDEN, ConnectionTester.targetForbiddenMessage());
        });
    }

    /** Target guard, connection, read-only check and the acknowledgement rule of US-12. */
    private Check checkConnection(ConnectionSpec spec, boolean acknowledged, CurrentUser actor) {
        checkTarget(spec);
        ConnectionTestResult result = tester.test(spec);
        if (!result.success()) {
            ConnectionTestResult.Failure failure = result.failure();
            throw new ApiException(ErrorCode.DATASOURCE_CONNECTION_FAILED, failure.message(),
                    new ConnectionFailedDetails(failure.reason()));
        }
        PrivilegeReport privilege = result.privilege();
        PrivilegeLevel level = privilege.level();
        if (level == PrivilegeLevel.SUPERUSER) {
            throw new ApiException(ErrorCode.DATASOURCE_SUPERUSER_FORBIDDEN, SUPERUSER_MESSAGE, privilege);
        }
        PrivilegeFindings findings = new PrivilegeFindings(privilege.findings());
        if (level == PrivilegeLevel.READ_ONLY) {
            return new Check(result.serverVersion(), level, findings, null, null);
        }
        if (!acknowledged) {
            throw new ApiException(ErrorCode.DATASOURCE_WRITE_RISK_UNACKNOWLEDGED, WRITE_RISK_MESSAGE, privilege);
        }
        String actorName = users.findDisplayNames(List.of(actor.id())).getOrDefault(actor.id(), "");
        return new Check(result.serverVersion(), level, findings, actor.id(), actorName);
    }

    /** Target guard and the time zone check alone, on the stored target (架构 §2.7.5, PRD US-10 exception). */
    private void checkTimeZone(ConnectionSpec spec) {
        checkTarget(spec);
        tester.checkTimeZone(spec).ifPresent(failure -> {
            throw new ApiException(ErrorCode.DATASOURCE_CONNECTION_FAILED, failure.message(),
                    new ConnectionFailedDetails(failure.reason()));
        });
    }

    /** Outcome of a passed check; {@code ackBy} is set for WRITABLE / UNKNOWN only. */
    private record Check(String serverVersion, PrivilegeLevel level, PrivilegeFindings findings, Long ackBy,
            String ackByName) {

        Instant ackAt(Instant now) {
            return ackBy == null ? null : now;
        }
    }

    /** openapi {@code ConnectionFailedDetails}. */
    record ConnectionFailedDetails(ConnectionFailureReason reason) {
    }

    /** US-12, US-93: a row of its own, next to the one of the save. Call only when the save ran the check. */
    private void auditAcknowledgement(Datasource saved, CurrentUser actor) {
        if (acknowledgedBy(saved, actor)) {
            audit.record(DatasourceAudit.writeRiskAcknowledged(saved));
        }
    }

    private static boolean acknowledgedBy(Datasource saved, CurrentUser actor) {
        return saved.writeRiskAckAt() != null && Objects.equals(saved.writeRiskAckBy(), actor.id());
    }

    /** US-12: the acknowledgement is recorded on the datasource and as this structured log event. */
    private static void logAcknowledgement(Datasource saved, CurrentUser actor) {
        if (acknowledgedBy(saved, actor)) {
            log.atInfo()
                    .addKeyValue("event", "datasource.write_risk_acknowledged")
                    .addKeyValue("datasourceId", saved.id())
                    .addKeyValue("acknowledgedBy", actor.id())
                    .addKeyValue("privilegeLevel", saved.privilegeLevel())
                    .log("datasource.write_risk_acknowledged datasourceId={} acknowledgedBy={} level={}",
                            saved.id(), actor.id(), saved.privilegeLevel());
        }
    }

    // ---- persistence ----------------------------------------------------------------------------

    private Datasource insert(Datasource datasource) {
        try {
            return repository.save(datasource);
        } catch (DuplicateKeyException e) {
            // A concurrent create of the same name got past the check; uq_datasource_name_lower stops it.
            throw duplicateName(e);
        } catch (DataIntegrityViolationException e) {
            if (IntegrityViolations.isForeignKeyViolation(e, ACTOR_FOREIGN_KEYS)) {
                // The signed-in user was deleted meanwhile (架构 §2.5.4).
                throw new ApiException(ErrorCode.UNAUTHENTICATED, null, null, Map.of(), e);
            }
            throw e;
        }
    }

    private Datasource save(Datasource changed) {
        try {
            return OptimisticLocks.save(() -> repository.save(changed), () -> queries.findVersion(changed.id()),
                    NotFoundDetails.ResourceType.DATASOURCE);
        } catch (DuplicateKeyException e) {
            throw duplicateName(e);
        }
    }

    /**
     * Closes the datasource's pool once the transaction has committed (US-14, 架构 §2.7.1): a rollback keeps the old
     * settings, so the old pool stays valid. Only this class may evict (架构 §2.4 rule 2).
     */
    private void evictAfterCommit(long id) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                evict(id);
            }
        });
    }

    private void evict(long id) {
        pools.evict(id);
    }

    private void requireUniqueName(String name, Long exceptId) {
        if (queries.nameExists(name, exceptId)) {
            throw duplicateName(null);
        }
    }

    private Datasource load(long id) {
        return repository.findById(id).orElseThrow(DatasourceService::notFound);
    }

    private DatasourceResponse response(Datasource datasource) {
        String ownerName = users.findDisplayNames(List.of(datasource.ownerId())).get(datasource.ownerId());
        DatasourceSync sync = metadataSync.statuses(List.of(datasource.id())).get(datasource.id());
        return DatasourceResponse.from(datasource, ownerName, sync);
    }

    private Instant now() {
        // timestamptz keeps microseconds; truncating here makes the response equal to what a later read returns.
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, null, new NotFoundDetails(NotFoundDetails.ResourceType.DATASOURCE));
    }

    private static ApiException duplicateName(Throwable cause) {
        return new ApiException(ErrorCode.DUPLICATE_NAME, "数据源名称已存在", DuplicateNameDetails.NAME, Map.of(), cause);
    }
}
