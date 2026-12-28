package org.aibi.dashboard;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;

import org.aibi.chart.api.ChartDirectory;
import org.aibi.chart.api.ChartSummary;
import org.aibi.common.audit.AuditAction;
import org.aibi.common.audit.AuditOrigin;
import org.aibi.common.audit.AuditRecorder;
import org.aibi.common.audit.AuditTargetType;
import org.aibi.common.audit.VisibilityAudit;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.common.persistence.OptimisticLocks;
import org.aibi.common.persistence.VisibilityViolations;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.OwnershipGuard;
import org.aibi.common.security.ResourceVisibility;
import org.aibi.common.security.ResourceVisibilitySettings;
import org.aibi.common.security.ResourceVisibilityUpdateRequest;
import org.aibi.common.security.Role;
import org.aibi.common.security.VisibilityChange;
import org.aibi.common.security.VisibilityScope;
import org.aibi.common.security.VisibilityUser;
import org.aibi.common.security.VisibilityUserIds;
import org.aibi.dashboard.DashboardVisibilityRepository.Member;
import org.aibi.dashboard.DashboardVisibilityRepository.StoredVisibility;
import org.aibi.dataset.api.DatasetDirectory;
import org.aibi.user.api.LockedUser;
import org.aibi.user.api.UserDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Reading and saving who may see a dashboard (PRD US-98, 架构 §2.18.2, 按人可见范围设计 §3.3).
 *
 * <p>Lock order of a save: first the users, in one statement ({@link UserDirectory#lockForGrant}), then the dashboard,
 * then the list. Deleting a user goes from the user to the list too, so neither waits for the other in a circle. Never
 * lock a user after the dashboard.
 */
@Service
class DashboardVisibilityService {

    private static final Logger log = LoggerFactory.getLogger(DashboardVisibilityService.class);

    private final DashboardVisibilityRepository visibilities;
    private final DashboardRepository dashboards;
    private final DashboardQueries queries;
    private final ChartDirectory charts;
    private final DatasetDirectory datasets;
    private final UserDirectory users;
    private final OwnershipGuard ownership;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final AuditRecorder audit;

    DashboardVisibilityService(DashboardVisibilityRepository visibilities, DashboardRepository dashboards,
            DashboardQueries queries, ChartDirectory charts, DatasetDirectory datasets, UserDirectory users,
            OwnershipGuard ownership, TransactionTemplate transactions, Clock clock, AuditRecorder audit) {
        this.visibilities = visibilities;
        this.dashboards = dashboards;
        this.queries = queries;
        this.charts = charts;
        this.datasets = datasets;
        this.users = users;
        this.ownership = ownership;
        this.transactions = transactions;
        this.clock = clock;
        this.audit = audit;
    }

    /**
     * openapi {@code getDashboardVisibility}: 404 → 403 not visible → 403 not the owner. {@code lockForGrant} is the one
     * lookup of users that returns all the columns shown, so this needs a transaction too; its locks only hold up the
     * deletion of these users, for a moment.
     */
    ResourceVisibilitySettings get(long id, CurrentUser actor) {
        return transactions.execute(status -> {
            StoredVisibility stored = loadManaged(id, actor);
            return settings(stored.visibility(), stored.version(), stored.members().values(),
                    users.lockForGrant(stored.members().keySet()));
        });
    }

    /**
     * openapi {@code updateDashboardVisibility}: 404 → 403 not visible → 403 not the owner → 403
     * {@code DATASOURCE_NOT_GRANTED} when it opens more → 409 {@code VERSION_CONFLICT} → 400 {@code DUPLICATE} → 400
     * {@code NOT_FOUND}, {@code INVALID_VALUE} → save and audit, also when nothing changed.
     */
    ResourceVisibilitySettings update(long id, ResourceVisibilityUpdateRequest request, CurrentUser actor) {
        // The name written into the list. Taken once, before any lock: the actor is not locked and may be deleted
        // meanwhile, which does not stop the save.
        AuditOrigin origin = audit.captureOrigin();
        if (origin.actorUsername() == null) {
            // Deleted since the request was authenticated (架构 §2.5.4).
            throw new ApiException(ErrorCode.UNAUTHENTICATED);
        }
        Saved saved = transactions.execute(status -> save(id, request, actor, origin));
        log.info("dashboard visibility changed id={} visibility={} added={} removed={}", id, request.visibility(),
                saved.added(), saved.removed());
        return saved.settings();
    }

    private record Saved(ResourceVisibilitySettings settings, int added, int removed) {
    }

    private Saved save(long id, ResourceVisibilityUpdateRequest request, CurrentUser actor, AuditOrigin origin) {
        StoredVisibility before = loadManaged(id, actor);
        Set<Long> listed = before.members().keySet();
        VisibilityChange change = VisibilityChange.between(VisibilityScope.of(before.visibility(), listed),
                VisibilityScope.of(request.visibility(), request.userIds()));
        if (change.expands() && actor.role() != Role.ADMIN) {
            requireUsableDatasets(id, actor);
        }
        OptimisticLocks.requireVersion(request.version(), before.version());
        VisibilityUserIds.requireUnique(request.userIds());

        Set<Long> affected = new HashSet<>(listed);
        affected.addAll(request.userIds());
        Map<Long, LockedUser> locked = users.lockForGrant(affected);
        VisibilityUserIds.requireSelectable(request.userIds(), listed, userId -> {
            LockedUser user = locked.get(userId);
            return user == null ? null : new VisibilityUserIds.Candidate(user.role(), user.enabled());
        });

        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        OptimisticLocks.requireUpdated(
                visibilities.updateVisibility(id, request.version(), request.visibility(), now),
                () -> queries.findVersion(id), NotFoundDetails.ResourceType.DASHBOARD);

        // The version did not move, so the list is still the one read above, except for users deleted before the lock:
        // their rows went with them and are not removed here.
        SortedMap<Long, String> added = usernames(change.addedUserIds(), locked);
        SortedMap<Long, String> removed = usernames(change.removedUserIds(), locked);
        visibilities.deleteMembers(id, removed.keySet());
        insert(id, added.keySet(), origin, now);
        audit.record(VisibilityAudit.changed(AuditAction.DASHBOARD_VISIBILITY_CHANGED, AuditTargetType.DASHBOARD, id,
                before.name(), before.visibility(), request.visibility(), added, removed).withOrigin(origin));

        List<Member> members = request.userIds().stream()
                .map(userId -> before.members().getOrDefault(userId,
                        new Member(userId, origin.actorId(), origin.actorUsername(), now)))
                .toList();
        return new Saved(settings(request.visibility(), request.version() + 1, members, locked), added.size(),
                removed.size());
    }

    private StoredVisibility loadManaged(long id, CurrentUser actor) {
        StoredVisibility stored = visibilities.find(id).orElseThrow(DashboardService::notFound);
        DashboardAccess.requireVisible(actor, id, stored.visibility(), stored.ownerId(),
                stored.members().containsKey(actor.id()), null);
        ownership.requireCanModify(stored, actor);
        return stored;
    }

    /**
     * What opening a dashboard publishes: the values of its filters and of its cross filters, suspended ones included
     * because they may come back by themselves. Its charts have a visibility of their own, so a dashboard that only
     * places charts needs no grant (按人可见范围设计 §2.4.2).
     *
     * <p>If the content is saved by somebody else in between, the version check refuses this save.
     */
    private void requireUsableDatasets(long id, CurrentUser actor) {
        Dashboard dashboard = dashboards.findById(id).orElseThrow(DashboardService::notFound);
        SortedSet<Long> published = new TreeSet<>();
        dashboard.filters().items().forEach(filter -> published.add(filter.datasetId()));
        List<Long> sources = CrossFilterFields.sourceIds(dashboard.layout().items());
        if (!sources.isEmpty()) {
            charts.findSummaries(sources).values().stream().map(ChartSummary::datasetId).forEach(published::add);
        }
        published.forEach(datasetId -> datasets.requireUsable(actor, datasetId));
    }

    /** Leaves out users that are gone. */
    private static SortedMap<Long, String> usernames(Collection<Long> userIds, Map<Long, LockedUser> locked) {
        SortedMap<Long, String> usernames = new TreeMap<>();
        userIds.stream().filter(locked::containsKey)
                .forEach(userId -> usernames.put(userId, locked.get(userId).username()));
        return usernames;
    }

    /** The locks taken before keep both foreign keys from being violated; translated all the same (架构 §2.5.4). */
    private void insert(long id, Set<Long> userIds, AuditOrigin origin, Instant now) {
        try {
            visibilities.insertMembers(id, userIds, origin.actorId(), origin.actorUsername(), now);
        } catch (DataIntegrityViolationException e) {
            throw VisibilityViolations.translate(e);
        }
    }

    /** Leaves out users that are gone: they are off the list, too. */
    private static ResourceVisibilitySettings settings(ResourceVisibility visibility, long version,
            Collection<Member> members, Map<Long, LockedUser> users) {
        List<VisibilityUser> items = members.stream()
                .filter(member -> users.containsKey(member.userId()))
                .map(member -> {
                    LockedUser user = users.get(member.userId());
                    return new VisibilityUser(user.id(), user.username(), user.displayName(), user.role(),
                            user.enabled(), member.grantedById(), member.grantedByName(), member.grantedAt());
                })
                // Usernames are ASCII and unique ignoring case.
                .sorted(Comparator.comparing(VisibilityUser::username, String.CASE_INSENSITIVE_ORDER))
                .toList();
        return new ResourceVisibilitySettings(visibility, items, version);
    }
}
