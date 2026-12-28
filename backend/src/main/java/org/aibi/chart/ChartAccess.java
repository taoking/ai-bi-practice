package org.aibi.chart;

import java.util.List;

import org.aibi.common.persistence.Paging;
import org.aibi.common.reference.ResourceRef;
import org.aibi.common.reference.ResourceType;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.ResourceVisibility;
import org.aibi.common.security.Role;

/**
 * Who may see a chart (PRD US-98, 架构 §2.18.1, 按人可见范围设计 §2.2): the only place that decides it. {@link #canSee}
 * and {@link #visibleTo} say the same and are tested with the same cases; change both together. Nothing is cached, so a
 * change of the visibility, its list or a role counts from the next request on.
 */
public final class ChartAccess {

    /** Name in 409/422 reference lists when the viewer cannot see the chart (按人可见范围设计 §6.4). */
    public static final String MASKED_NAME = "（无权查看的图表）";

    /** SQL: whether the user of the one parameter is on the visibility list of the row of {@code chart}. */
    public static final String ON_LIST = """
            EXISTS (SELECT 1 FROM chart_visibility_user v
                     WHERE v.chart_id = chart.id AND v.user_id = ?)""";

    /** A condition on the {@code chart} table with its {@code ?} parameters in order. */
    record Condition(String sql, List<Object> params) {

        private static Condition of(String sql, Object... params) {
            return new Condition(sql, List.of(params));
        }
    }

    private ChartAccess() {
    }

    /**
     * An owner who has become a VIEWER is not the owner any more in this sense.
     *
     * @param onList whether {@code user} is on the chart's visibility list, which only counts for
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
        String everybodyOrListed = "chart.visibility = ? OR (chart.visibility = ? AND " + ON_LIST + ")";
        String all = ResourceVisibility.ALL_USERS.name();
        String specific = ResourceVisibility.SPECIFIC_USERS.name();
        return switch (user.role()) {
            case ADMIN -> Condition.of("TRUE");
            case EDITOR -> Condition.of(everybodyOrListed + " OR chart.owner_id = ?", all, specific, user.id(),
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
     * A chart in a reference list. One the viewer cannot see keeps its ID and owner, so that they know whom to contact,
     * but not its name.
     */
    public static ResourceRef toResourceRef(CurrentUser viewer, long chartId, String chartName,
            ResourceVisibility visibility, long ownerId, String ownerName, boolean onList) {
        boolean accessible = canSee(viewer, visibility, ownerId, onList);
        return new ResourceRef(ResourceType.CHART, chartId, accessible ? chartName : MASKED_NAME, ownerId, ownerName,
                accessible);
    }
}
