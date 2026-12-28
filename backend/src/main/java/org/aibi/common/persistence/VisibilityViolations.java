package org.aibi.common.persistence;

import java.util.List;

import org.springframework.dao.DataIntegrityViolationException;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.common.error.NotFoundDetails.ResourceType;
import org.aibi.common.error.ValidationFailedException;

/** Translate missing parents on visibility list writes only (architecture §2.5.4). */
public final class VisibilityViolations {

    private VisibilityViolations() {
    }

    public static RuntimeException translate(DataIntegrityViolationException failure) {
        String constraint = IntegrityViolations.constraint(failure, IntegrityViolations.FOREIGN_KEY_VIOLATION)
                .orElse("");
        return switch (constraint) {
            case "fk_chart_visibility_user_user_id", "fk_dashboard_visibility_user_user_id",
                    "fk_report_visibility_user_user_id" ->
                    new ValidationFailedException(List.of(new FieldErrorItem("userIds", "NOT_FOUND", "用户不存在")));
            case "fk_chart_visibility_user_chart_id" -> notFound(ResourceType.CHART);
            case "fk_dashboard_visibility_user_dashboard_id" -> notFound(ResourceType.DASHBOARD);
            case "fk_report_visibility_user_report_id" -> notFound(ResourceType.REPORT);
            default -> failure;
        };
    }

    private static ApiException notFound(ResourceType type) {
        return new ApiException(ErrorCode.NOT_FOUND, null, new NotFoundDetails(type));
    }
}
