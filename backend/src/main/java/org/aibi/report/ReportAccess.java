package org.aibi.report;

import java.util.Collection;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.persistence.Paging;
import org.aibi.common.reference.ResourceRef;
import org.aibi.common.reference.ResourceType;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.aibi.dataset.api.DatasetDirectory;
import org.aibi.query.request.QueryEntry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Who may see a report (PRD US-97, US-98, 架构 §2.18.1, 按人可见范围设计 §2.2) and who may see full error details (架构
 * §2.15.6): the only place that decides both. {@link #canSee} and {@link #onlyVisible} say the same and are tested with
 * the same cases; change both together. Nothing is cached, so a change of the visibility, its list or a role counts from
 * the next request on.
 */
public final class ReportAccess {

    /** Masked name in 409/422 reference lists when the viewer cannot see the report (按人可见范围设计 §6.4, Q5). */
    public static final String MASKED_NAME = "（无权查看的报表）";

    /** SQL: whether the user of the one parameter is on the visibility list of the row of {@code report}. */
    public static final String ON_LIST = """
            EXISTS (SELECT 1 FROM report_visibility_user v
                     WHERE v.report_id = report.id AND v.user_id = ?)""";

    /** The same for a draft and for a list without the reader: it does not tell which. */
    static final String NOT_VISIBLE_MESSAGE = "你没有权限查看这份报表";

    private static final Logger log = LoggerFactory.getLogger(ReportAccess.class);

    private ReportAccess() {
    }

    /**
     * An owner who has become a VIEWER is not the owner any more in this sense.
     *
     * @param onList whether {@code user} is on the report's visibility list, which only counts for
     *               {@code SPECIFIC_USERS}
     */
    public static boolean canSee(CurrentUser user, ReportVisibility visibility, long ownerId, boolean onList) {
        return switch (visibility) {
            case ALL_USERS -> true;
            case SPECIFIC_USERS -> onList || manages(user, ownerId);
            case UNPUBLISHED -> manages(user, ownerId);
        };
    }

    /**
     * openapi {@code VisibleUserCount}: how many users are on the list is only for whoever may change it, and only
     * while the list counts.
     */
    static boolean seesUserCount(CurrentUser user, ReportVisibility visibility, long ownerId) {
        return visibility == ReportVisibility.SPECIFIC_USERS && manages(user, ownerId);
    }

    private static boolean manages(CurrentUser user, long ownerId) {
        return user.role() == Role.ADMIN || (user.role() == Role.EDITOR && ownerId == user.id());
    }

    /**
     * Builds a {@link ResourceRef} for a report referrer (按人可见范围设计 §6.4, Q5): invisible reports keep their ID
     * and owner so the caller knows whom to contact, while their name is masked to {@value #MASKED_NAME} and
     * {@code accessible} is {@code false}.
     */
    public static ResourceRef toResourceRef(CurrentUser viewer, long reportId, String reportName,
            ReportVisibility visibility, long ownerId, String ownerName, boolean onList) {
        boolean accessible = canSee(viewer, visibility, ownerId, onList);
        return new ResourceRef(ResourceType.REPORT, reportId, accessible ? reportName : MASKED_NAME, ownerId,
                ownerName == null ? "" : ownerName, accessible);
    }

    /** {@link #canSee} as a condition on the {@code report} table, for the rows and for {@code total} alike. */
    static Paging onlyVisible(Paging paging, CurrentUser user) {
        String everybodyOrListed = "report.visibility = ? OR (report.visibility = ? AND " + ON_LIST + ")";
        String all = ReportVisibility.ALL_USERS.name();
        String specific = ReportVisibility.SPECIFIC_USERS.name();
        return switch (user.role()) {
            case ADMIN -> paging;
            case EDITOR -> paging.where(everybodyOrListed + " OR report.owner_id = ?", all, specific, user.id(),
                    user.id());
            case VIEWER -> paging.where(everybodyOrListed, all, specific, user.id());
        };
    }

    /**
     * After 404 and before the owner check, for every endpoint of one report.
     *
     * @param onList see {@link #canSee}
     * @param entry  what the report was wanted for, {@code null} when that is no query; for the log only
     * @throws ApiException 403 {@code RESOURCE_NOT_VISIBLE} unless {@link #canSee}
     */
    static void requireVisible(CurrentUser user, long reportId, ReportVisibility visibility, long ownerId,
            boolean onList, QueryEntry entry) {
        if (!canSee(user, visibility, ownerId, onList)) {
            // Who: the userId of the MDC. No names, and not whether it is a draft.
            log.info("resource.visibility_denied resourceType=REPORT resourceId={} entry={}", reportId,
                    entry == null ? "-" : entry);
            throw new ApiException(ErrorCode.RESOURCE_NOT_VISIBLE, NOT_VISIBLE_MESSAGE);
        }
    }

    /**
     * Whether {@code user} may see cell/source/reason error details when rendering a saved report (CR-008 §7.2,
     * 架构 §2.15.6). Defaults to {@code false}: only ADMIN, or the EDITOR owner who currently holds grants for every
     * dataset involved in the report. A preview caller is always the designer and does not go through this check.
     */
    static boolean seesDetails(CurrentUser user, long ownerId, Collection<Long> datasetIds, DatasetDirectory datasets) {
        if (user.role() == Role.ADMIN) {
            return true;
        }
        if (user.role() == Role.EDITOR && user.id() == ownerId) {
            return datasetIds.isEmpty() || datasets.findUsable(user, datasetIds).containsAll(datasetIds);
        }
        return false;
    }
}
