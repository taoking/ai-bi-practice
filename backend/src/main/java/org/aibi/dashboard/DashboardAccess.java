package org.aibi.dashboard;

import java.util.List;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.persistence.Paging;
import org.aibi.common.reference.ResourceRef;
import org.aibi.common.reference.ResourceType;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.ResourceVisibility;
import org.aibi.common.security.Role;
import org.aibi.query.request.QueryEntry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Who may see a dashboard (PRD US-98, 架构 §2.18.1, 按人可见范围设计 §2.2): the only place that decides it.
 * {@link #canSee} and {@link #visibleTo} say the same and are tested with the same cases; change both together. Nothing
 * is cached, so a change of the visibility, its list or a role counts from the next request on.
 *
 * <p>Seeing the dashboard does not open its charts: {@code ChartDirectory} answers for those.
 */
public final class DashboardAccess {

    private static final Logger log = LoggerFactory.getLogger(DashboardAccess.class);

    /** Name in 409/422 reference lists when the viewer cannot see the dashboard (按人可见范围设计 §6.4). */
    public static final String MASKED_NAME = "（无权查看的仪表盘）";

    /** SQL: whether the user of the one parameter is on the visibility list of the row of {@code dashboard}. */
    public static final String ON_LIST = """
            EXISTS (SELECT 1 FROM dashboard_visibility_user v
                     WHERE v.dashboard_id = dashboard.id AND v.user_id = ?)""";

    static final String NOT_VISIBLE_MESSAGE = "你没有权限查看这个仪表盘";
    /** Same text as in the chart module. */
    static final String CHART_NOT_VISIBLE_MESSAGE = "你没有权限查看这张图表";
    static final String NO_FILTER_TARGET_MESSAGE = "当前仪表盘上没有你可查看的相关图表，无法获取该筛选器的候选值";

    /** A condition on the {@code dashboard} table with its {@code ?} parameters in order. */
    record Condition(String sql, List<Object> params) {

        private static Condition of(String sql, Object... params) {
            return new Condition(sql, List.of(params));
        }
    }

    private DashboardAccess() {
    }

    /**
     * An owner who has become a VIEWER is not the owner any more in this sense.
     *
     * @param onList whether {@code user} is on the dashboard's visibility list, which only counts for
     *               {@code SPECIFIC_USERS}
     */
    public static boolean canSee(CurrentUser user, ResourceVisibility visibility, long ownerId, boolean onList) {
        return switch (visibility) {
            case ALL_USERS -> true;
            case SPECIFIC_USERS -> user.role() == Role.ADMIN
                    || (user.role() == Role.EDITOR && ownerId == user.id())
                    || onList;
        };
    }

    /** {@link #canSee} in SQL. */
    static Condition visibleTo(CurrentUser user) {
        String everybodyOrListed = "dashboard.visibility = ? OR (dashboard.visibility = ? AND " + ON_LIST + ")";
        String all = ResourceVisibility.ALL_USERS.name();
        String specific = ResourceVisibility.SPECIFIC_USERS.name();
        return switch (user.role()) {
            case ADMIN -> Condition.of("TRUE");
            case EDITOR -> Condition.of(everybodyOrListed + " OR dashboard.owner_id = ?", all, specific, user.id(),
                    user.id());
            case VIEWER -> Condition.of(everybodyOrListed, all, specific, user.id());
        };
    }

    /** For the rows of the list and for {@code total} alike. */
    static Paging onlyVisible(Paging paging, CurrentUser user) {
        Condition visible = visibleTo(user);
        return paging.where(visible.sql(), visible.params().toArray());
    }

    /**
     * A dashboard in a reference list. One the viewer cannot see keeps its ID and owner, so that they know whom to
     * contact, but not its name.
     */
    public static ResourceRef toResourceRef(CurrentUser viewer, long dashboardId, String dashboardName,
            ResourceVisibility visibility, long ownerId, String ownerName, boolean onList) {
        boolean accessible = canSee(viewer, visibility, ownerId, onList);
        return new ResourceRef(ResourceType.DASHBOARD, dashboardId, accessible ? dashboardName : MASKED_NAME, ownerId,
                ownerName, accessible);
    }

    /**
     * For every endpoint of a dashboard, after 404 and before anything else is checked (架构 §2.18.1).
     *
     * @param entry what the dashboard is loaded for, {@code null} when that is no query; for the log
     * @throws ApiException 403 {@code RESOURCE_NOT_VISIBLE} without anything about the dashboard
     */
    static void requireVisible(CurrentUser user, long dashboardId, ResourceVisibility visibility, long ownerId,
            boolean onList, QueryEntry entry) {
        if (!canSee(user, visibility, ownerId, onList)) {
            throw notVisible(ResourceType.DASHBOARD, dashboardId, entry, NOT_VISIBLE_MESSAGE);
        }
    }

    /** Logs the refusal, too. */
    static ApiException notVisible(ResourceType type, long id, QueryEntry entry, String message) {
        logDenied(type, id, entry);
        return new ApiException(ErrorCode.RESOURCE_NOT_VISIBLE, message);
    }

    /** Who: the userId of the MDC. No names. */
    static void logDenied(ResourceType type, long id, QueryEntry entry) {
        log.info("resource.visibility_denied resourceType={} resourceId={} entry={}", type, id,
                entry == null ? "-" : entry);
    }
}
