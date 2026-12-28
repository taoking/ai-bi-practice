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

/**
 * Who may see a report (PRD US-97, 架构 §2.15.2) and who may see full error details (架构 §2.15.6): the only place that
 * decides both. {@link #canSee} and the condition of the list say the same and are tested with the same cases; change
 * both together.
 */
public final class ReportAccess {

    /** Masked name in 409/422 reference lists when the viewer cannot see the report (按人可见范围设计 §6.4, Q5). */
    public static final String MASKED_NAME = "（无权查看的报表）";

    private ReportAccess() {
    }

    /**
     * An owner who has become a VIEWER is not the owner any more in this sense. {@code SPECIFIC_USERS} is closed to
     * everybody else, on the list or not: nothing reads the list for this before #641.
     */
    public static boolean canSee(CurrentUser user, ReportVisibility visibility, long ownerId) {
        return visibility == ReportVisibility.ALL_USERS || manages(user, ownerId);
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
            ReportVisibility visibility, long ownerId, String ownerName) {
        boolean accessible = canSee(viewer, visibility, ownerId);
        return new ResourceRef(ResourceType.REPORT, reportId, accessible ? reportName : MASKED_NAME, ownerId,
                ownerName == null ? "" : ownerName, accessible);
    }

    /** {@link #canSee} as a condition on the {@code report} table, for the rows and for {@code total} alike. */
    static Paging onlyVisible(Paging paging, CurrentUser user) {
        String published = ReportVisibility.ALL_USERS.name();
        return switch (user.role()) {
            case ADMIN -> paging;
            case EDITOR -> paging.where("visibility = ? OR owner_id = ?", published, user.id());
            case VIEWER -> paging.where("visibility = ?", published);
        };
    }

    /**
     * After 404 and before the owner check, for every endpoint of one report.
     *
     * @throws ApiException 403 {@code REPORT_NOT_PUBLISHED} unless {@link #canSee}
     */
    static void requireVisible(Report report, CurrentUser user) {
        if (!canSee(user, report.visibility(), report.ownerId())) {
            throw new ApiException(ErrorCode.REPORT_NOT_PUBLISHED);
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
