package org.aibi.report;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;

import org.aibi.common.audit.AuditAction;
import org.aibi.common.audit.AuditEvent;
import org.aibi.common.audit.AuditOrigin;
import org.aibi.common.audit.AuditRecorder;
import org.aibi.common.audit.AuditTargetType;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.common.persistence.OptimisticLocks;
import org.aibi.common.persistence.VisibilityViolations;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.OwnershipGuard;
import org.aibi.common.security.Role;
import org.aibi.common.security.VisibilityChange;
import org.aibi.common.security.VisibilityScope;
import org.aibi.dataset.api.DatasetDirectory;
import org.aibi.report.ReportVisibilityRepository.ListedUser;
import org.aibi.report.ReportVisibilityRepository.StoredVisibility;
import org.aibi.user.api.LockedUser;
import org.aibi.user.api.UserDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Reading and saving who may see a report (PRD US-98, 架构 §2.18.2, 按人可见范围设计 §3.3, §4.2). Roles are enforced on the
 * controller. The shortcuts {@code publish} and {@code unpublish} are in {@link ReportService}; they leave the list
 * alone.
 *
 * <p>Lock order of a save, as for the grants of a datasource (架构 §2.14.5): first the users, in one statement
 * ({@link UserDirectory#lockForGrant}), then the report, then its list. Deleting a user locks the user first, too, and
 * takes the rows of the list with it.
 */
@Service
public class ReportVisibilityService {

    private static final Logger log = LoggerFactory.getLogger(ReportVisibilityService.class);

    private static final String DUPLICATE = "DUPLICATE";
    private static final String NOT_FOUND = "NOT_FOUND";
    /** Users the audit log lists by name; its counts are complete. */
    private static final int MAX_AUDITED_USERS = 50;

    private final ReportVisibilityRepository repository;
    private final ReportQueries queries;
    private final DatasetDirectory datasets;
    private final UserDirectory users;
    private final OwnershipGuard ownership;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final AuditRecorder audit;

    ReportVisibilityService(ReportVisibilityRepository repository, ReportQueries queries, DatasetDirectory datasets,
            UserDirectory users, OwnershipGuard ownership, TransactionTemplate transactions, Clock clock,
            AuditRecorder audit) {
        this.repository = repository;
        this.queries = queries;
        this.datasets = datasets;
        this.users = users;
        this.ownership = ownership;
        this.transactions = transactions;
        this.clock = clock;
        this.audit = audit;
    }

    /**
     * openapi {@code getReportVisibility}. {@code lockForGrant} is the one lookup of users that returns all the columns
     * shown; its locks only hold up the deletion of these users, for a moment.
     */
    public ReportVisibilitySettings get(long reportId, CurrentUser reader) {
        return transactions.execute(status -> {
            StoredVisibility stored = loadManaged(reportId, reader);
            return settings(stored.visibility(), stored.version(), stored.users().values(),
                    users.lockForGrant(stored.users().keySet()));
        });
    }

    /**
     * openapi {@code updateReportVisibility}: 404 → 403 {@code RESOURCE_NOT_VISIBLE} → 403 owner → 403
     * {@code DATASOURCE_NOT_GRANTED} (only when more people get to see the report) → 409 {@code VERSION_CONFLICT} → 400
     * {@code DUPLICATE} → 400 {@code NOT_FOUND}, {@code INVALID_VALUE} → save and audit, also when nothing changed.
     */
    public ReportVisibilitySettings update(long reportId, ReportRequests.VisibilityUpdate request, CurrentUser actor) {
        // The name written into the list. Taken once, before any lock: the actor is not locked and may be deleted
        // meanwhile, which does not stop the save.
        AuditOrigin origin = audit.captureOrigin();
        if (origin.actorUsername() == null) {
            // Deleted since the request was authenticated (架构 §2.5.4).
            throw new ApiException(ErrorCode.UNAUTHENTICATED);
        }
        Saved saved = transactions.execute(status -> save(reportId, request, actor, origin));
        log.info("report visibility changed id={} visibilityFrom={} visibilityTo={} added={} removed={}", reportId,
                saved.from(), request.visibility(), saved.added(), saved.removed());
        return saved.settings();
    }

    private record Saved(ReportVisibilitySettings settings, ReportVisibility from, int added, int removed) {
    }

    private Saved save(long reportId, ReportRequests.VisibilityUpdate request, CurrentUser actor, AuditOrigin origin) {
        StoredVisibility before = loadManaged(reportId, actor);
        Set<Long> listed = before.users().keySet();
        VisibilityChange change = VisibilityChange.between(scope(before.visibility(), listed),
                scope(request.visibility(), request.userIds()));
        if (change.expands() && actor.role() != Role.ADMIN) {
            // Read after the report. If a save of the template came in between, the version check below or the update
            // refuses this one.
            queries.findDatasetIds(reportId).forEach(datasetId -> datasets.requireUsable(actor, datasetId));
        }
        OptimisticLocks.requireVersion(request.version(), before.version());
        requireNoDuplicates(request.userIds());

        Set<Long> affected = new HashSet<>(listed);
        affected.addAll(request.userIds());
        Map<Long, LockedUser> locked = users.lockForGrant(affected);
        requireAllowed(request.userIds(), listed, locked);

        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        OptimisticLocks.requireUpdated(
                repository.updateVisibility(reportId, request.version(), request.visibility(), now),
                () -> queries.findVersion(reportId), NotFoundDetails.ResourceType.REPORT);

        // The version did not move, so the list is still the one read above, except for users deleted before the lock:
        // their rows went with them and are not removed here.
        SortedSet<Long> removed = new TreeSet<>(change.removedUserIds());
        removed.retainAll(locked.keySet());
        repository.delete(reportId, removed);
        insert(reportId, change.addedUserIds(), origin, now);
        audit.record(AuditEvent.of(AuditAction.REPORT_VISIBILITY_CHANGED, AuditTargetType.REPORT, reportId,
                before.reportName(), auditDetails(before.visibility(), request.visibility(),
                        change.addedUserIds().stream().map(locked::get).toList(),
                        removed.stream().map(locked::get).toList())).withOrigin(origin));

        List<ListedUser> after = request.userIds().stream()
                .map(userId -> before.users().getOrDefault(userId,
                        new ListedUser(userId, origin.actorId(), origin.actorUsername(), now)))
                .toList();
        return new Saved(settings(request.visibility(), request.version() + 1, after, locked), before.visibility(),
                change.addedUserIds().size(), removed.size());
    }

    /** What reading and saving have in common: 404 → 403 {@code RESOURCE_NOT_VISIBLE} → 403 owner. */
    private StoredVisibility loadManaged(long reportId, CurrentUser user) {
        StoredVisibility stored = repository.find(reportId)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, null,
                        new NotFoundDetails(NotFoundDetails.ResourceType.REPORT)));
        ReportAccess.requireVisible(user, reportId, stored.visibility(), stored.ownerId(),
                stored.users().containsKey(user.id()), null);
        ownership.requireCanModify(stored, user);
        return stored;
    }

    private static VisibilityScope scope(ReportVisibility visibility, Collection<Long> userIds) {
        return switch (visibility) {
            case UNPUBLISHED -> VisibilityScope.unpublished(userIds);
            case SPECIFIC_USERS -> VisibilityScope.specificUsers(userIds);
            case ALL_USERS -> VisibilityScope.allUsers(userIds);
        };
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

    /** Whoever is on the list already may stay, also as an ADMIN or disabled. */
    private static void requireAllowed(List<Long> userIds, Set<Long> listed, Map<Long, LockedUser> locked) {
        List<FieldErrorItem> errors = new ArrayList<>();
        for (int i = 0; i < userIds.size(); i++) {
            String field = "userIds[" + i + "]";
            LockedUser user = locked.get(userIds.get(i));
            boolean added = !listed.contains(userIds.get(i));
            if (user == null) {
                errors.add(new FieldErrorItem(field, NOT_FOUND, "用户不存在"));
            } else if (added && user.role() == Role.ADMIN) {
                errors.add(new FieldErrorItem(field, FieldErrorItem.INVALID_VALUE, "管理员默认可查看全部资源，无需添加"));
            } else if (added && !user.enabled()) {
                errors.add(new FieldErrorItem(field, FieldErrorItem.INVALID_VALUE, "不能添加已停用的用户"));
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
    private void insert(long reportId, Set<Long> userIds, AuditOrigin origin, Instant now) {
        try {
            repository.insert(reportId, userIds, origin.actorId(), origin.actorUsername(), now);
        } catch (DataIntegrityViolationException e) {
            throw VisibilityViolations.translate(e);
        }
    }

    /** Exactly the keys openapi {@code AuditLog.details} lists for the action, all of them always. */
    private static Map<String, Object> auditDetails(ReportVisibility from, ReportVisibility to, List<LockedUser> added,
            List<LockedUser> removed) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("visibilityFrom", from.name());
        details.put("visibilityTo", to.name());
        details.put("addedUsers", audited(added));
        details.put("removedUsers", audited(removed));
        details.put("addedCount", added.size());
        details.put("removedCount", removed.size());
        return details;
    }

    private static List<Map<String, Object>> audited(List<LockedUser> users) {
        return users.stream().limit(MAX_AUDITED_USERS)
                .map(user -> Map.<String, Object>of("id", user.id(), "username", user.username()))
                .toList();
    }

    /** Leaves out users that are gone: their rows are gone, too. */
    private static ReportVisibilitySettings settings(ReportVisibility visibility, long version,
            Collection<ListedUser> listed, Map<Long, LockedUser> users) {
        List<ReportVisibilitySettings.User> items = listed.stream()
                .filter(row -> users.containsKey(row.userId()))
                .map(row -> {
                    LockedUser user = users.get(row.userId());
                    return new ReportVisibilitySettings.User(user.id(), user.username(), user.displayName(),
                            user.role(), user.enabled(), row.grantedById(), row.grantedByName(), row.grantedAt());
                })
                // Usernames are ASCII and unique ignoring case.
                .sorted(Comparator.comparing(ReportVisibilitySettings.User::username, String.CASE_INSENSITIVE_ORDER))
                .toList();
        return new ReportVisibilitySettings(visibility, items, version);
    }
}
