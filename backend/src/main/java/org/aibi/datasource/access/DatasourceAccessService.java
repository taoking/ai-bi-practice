package org.aibi.datasource.access;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.aibi.common.audit.AuditOrigin;
import org.aibi.common.audit.AuditRecorder;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.common.persistence.IntegrityViolations;
import org.aibi.common.persistence.OptimisticLocks;
import org.aibi.common.security.Role;
import org.aibi.datasource.access.DatasourceGrantQueries.GrantRow;
import org.aibi.datasource.access.DatasourceGrantQueries.StoredAccess;
import org.aibi.datasource.api.DatasourceAccessMode;
import org.aibi.user.api.LockedUser;
import org.aibi.user.api.UserDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Reading and saving the grants of a datasource (PRD US-95, 架构 §2.14.5). Callers are ADMINs, the role check is on the
 * controller.
 *
 * <p>Lock order of a save: first the users, in one statement ({@link UserDirectory#lockForGrant}), then the
 * datasource, then the grants. The usual "aggregate root first" would deadlock here: deleting a user holds the user and
 * then updates {@code datasource.write_risk_ack_by} through its foreign key. Never lock a user, directly or through a
 * foreign key, after the datasource.
 */
@Service
class DatasourceAccessService {

    private static final Logger log = LoggerFactory.getLogger(DatasourceAccessService.class);

    static final String DUPLICATE = "DUPLICATE";
    static final String NOT_FOUND = "NOT_FOUND";
    private static final String USER_FOREIGN_KEY = "fk_datasource_grant_user_id";
    private static final String DATASOURCE_FOREIGN_KEY = "fk_datasource_grant_datasource_id";

    private final DatasourceGrantQueries queries;
    private final UserDirectory users;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final AuditRecorder audit;

    DatasourceAccessService(DatasourceGrantQueries queries, UserDirectory users, TransactionTemplate transactions,
            Clock clock, AuditRecorder audit) {
        this.queries = queries;
        this.users = users;
        this.transactions = transactions;
        this.clock = clock;
        this.audit = audit;
    }

    /**
     * openapi {@code getDatasourceAccess}. {@code lockForGrant} is the one lookup of users that returns all the columns
     * shown, so this needs a transaction too; its locks only hold up the deletion of these users, for a moment.
     */
    DatasourceAccessSettings get(long datasourceId) {
        return transactions.execute(status -> {
            StoredAccess stored = load(datasourceId);
            return settings(stored.accessMode(), stored.version(), stored.grants().values(),
                    users.lockForGrant(stored.grants().keySet()));
        });
    }

    /**
     * openapi {@code updateDatasourceAccess}: 404 → 409 {@code VERSION_CONFLICT} → 400 {@code DUPLICATE} → 400
     * {@code NOT_FOUND}, {@code INVALID_VALUE} → save and audit, also when nothing changed.
     */
    DatasourceAccessSettings update(long datasourceId, DatasourceAccessUpdateRequest request) {
        // The name written into the grants. Taken once, before any lock: the actor is not locked and may be deleted
        // meanwhile, which does not stop the save.
        AuditOrigin actor = audit.captureOrigin();
        if (actor.actorUsername() == null) {
            // Deleted since the request was authenticated (架构 §2.5.4).
            throw new ApiException(ErrorCode.UNAUTHENTICATED);
        }
        Saved saved = transactions.execute(status -> save(datasourceId, request, actor));
        log.info("datasource.access_changed datasourceId={} accessMode={} added={} removed={}", datasourceId,
                request.accessMode(), saved.added(), saved.removed());
        return saved.settings();
    }

    private record Saved(DatasourceAccessSettings settings, int added, int removed) {
    }

    private Saved save(long datasourceId, DatasourceAccessUpdateRequest request, AuditOrigin actor) {
        StoredAccess before = load(datasourceId);
        OptimisticLocks.requireVersion(request.version(), before.version());
        requireNoDuplicates(request.userIds());

        Set<Long> granted = before.grants().keySet();
        Set<Long> affected = new HashSet<>(granted);
        affected.addAll(request.userIds());
        Map<Long, LockedUser> locked = users.lockForGrant(affected);
        requireGrantable(request.userIds(), granted, locked);

        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        OptimisticLocks.requireUpdated(queries.updateMode(datasourceId, request.version(), request.accessMode(), now),
                () -> queries.findVersion(datasourceId), NotFoundDetails.ResourceType.DATASOURCE);

        // The version did not move, so the grants are still those read above, except for users deleted before the lock:
        // their grants went with them and are not removed here.
        Set<Long> addedIds = new TreeSet<>(request.userIds());
        addedIds.removeAll(granted);
        Set<Long> removedIds = new TreeSet<>(granted);
        request.userIds().forEach(removedIds::remove);
        removedIds.retainAll(locked.keySet());

        queries.delete(datasourceId, removedIds);
        insert(datasourceId, addedIds, actor, now);
        audit.record(AccessAudit.changed(datasourceId, before.datasourceName(), before.accessMode(),
                request.accessMode(), addedIds.stream().map(locked::get).toList(),
                removedIds.stream().map(locked::get).toList()).withOrigin(actor));

        List<GrantRow> grants = request.userIds().stream()
                .map(userId -> before.grants().getOrDefault(userId,
                        new GrantRow(userId, actor.actorId(), actor.actorUsername(), now)))
                .toList();
        return new Saved(settings(request.accessMode(), request.version() + 1, grants, locked), addedIds.size(),
                removedIds.size());
    }

    private static void requireNoDuplicates(List<Long> userIds) {
        Set<Long> seen = new HashSet<>();
        List<FieldErrorItem> errors = new ArrayList<>();
        for (int i = 0; i < userIds.size(); i++) {
            if (!seen.add(userIds.get(i))) {
                errors.add(new FieldErrorItem("userIds[" + i + "]", DUPLICATE, "同一个用户只能出现一次"));
            }
        }
        requireNone(errors);
    }

    /** Whoever has a grant already may keep it in any role; a new one is for EDITORs only, disabled ones included. */
    private static void requireGrantable(List<Long> userIds, Set<Long> granted, Map<Long, LockedUser> locked) {
        List<FieldErrorItem> errors = new ArrayList<>();
        for (int i = 0; i < userIds.size(); i++) {
            LockedUser user = locked.get(userIds.get(i));
            if (user == null) {
                errors.add(new FieldErrorItem("userIds[" + i + "]", NOT_FOUND, "用户不存在"));
            } else if (user.role() != Role.EDITOR && !granted.contains(user.id())) {
                errors.add(new FieldErrorItem("userIds[" + i + "]", FieldErrorItem.INVALID_VALUE, "只能授权给编辑者"));
            }
        }
        requireNone(errors);
    }

    private static void requireNone(List<FieldErrorItem> errors) {
        if (!errors.isEmpty()) {
            throw new ValidationFailedException(errors);
        }
    }

    /** The locks taken before keep both foreign keys from being violated; translated all the same (架构 §2.5.4). */
    private void insert(long datasourceId, Set<Long> userIds, AuditOrigin actor, Instant now) {
        try {
            queries.insert(datasourceId, userIds, actor.actorId(), actor.actorUsername(), now);
        } catch (DataIntegrityViolationException e) {
            if (IntegrityViolations.isForeignKeyViolation(e, USER_FOREIGN_KEY)) {
                throw new ValidationFailedException(List.of(new FieldErrorItem("userIds", NOT_FOUND, "用户不存在")));
            }
            if (IntegrityViolations.isForeignKeyViolation(e, DATASOURCE_FOREIGN_KEY)) {
                throw datasourceNotFound();
            }
            throw e;
        }
    }

    /** Leaves out users that are gone: their grants are gone, too. */
    private static DatasourceAccessSettings settings(DatasourceAccessMode accessMode, long version,
            Collection<GrantRow> grants, Map<Long, LockedUser> users) {
        List<DatasourceAccessSettings.Grant> items = grants.stream()
                .filter(grant -> users.containsKey(grant.userId()))
                .map(grant -> {
                    LockedUser user = users.get(grant.userId());
                    return new DatasourceAccessSettings.Grant(user.id(), user.username(), user.displayName(),
                            user.role(), user.enabled(), grant.grantedById(), grant.grantedByName(), grant.grantedAt());
                })
                // Usernames are ASCII and unique ignoring case.
                .sorted(Comparator.comparing(DatasourceAccessSettings.Grant::username, String.CASE_INSENSITIVE_ORDER))
                .toList();
        return new DatasourceAccessSettings(accessMode, items, version);
    }

    private StoredAccess load(long datasourceId) {
        return queries.find(datasourceId).orElseThrow(DatasourceAccessService::datasourceNotFound);
    }

    private static ApiException datasourceNotFound() {
        return new ApiException(ErrorCode.NOT_FOUND, null,
                new NotFoundDetails(NotFoundDetails.ResourceType.DATASOURCE));
    }
}
