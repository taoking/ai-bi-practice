package org.aibi.report;

import java.util.Collection;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.persistence.Paging;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.aibi.dataset.api.DatasetDirectory;

/**
 * Who may see a report (PRD US-97, 架构 §2.15.2) and who may see full error details (架构 §2.15.6): the only place that
 * decides both. {@link #canSee} and the condition of the list say the same and are tested with the same cases; change
 * both together.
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
