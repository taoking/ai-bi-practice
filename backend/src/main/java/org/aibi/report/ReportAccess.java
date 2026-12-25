package org.aibi.report;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.persistence.Paging;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;

/**
 * Who may see a report (PRD US-97, 架构 §2.15.2): the only place that decides it. {@link #canSee} and the condition of
 * the list say the same and are tested with the same cases; change both together.
 */
final class ReportAccess {

    private ReportAccess() {
    }

    /** An owner who has become a VIEWER is not the owner any more in this sense. */
    static boolean canSee(CurrentUser user, ReportVisibility visibility, long ownerId) {
        return visibility == ReportVisibility.ALL_USERS || user.role() == Role.ADMIN
                || (user.role() == Role.EDITOR && ownerId == user.id());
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
}
