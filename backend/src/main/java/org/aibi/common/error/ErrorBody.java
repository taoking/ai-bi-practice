package org.aibi.common.error;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The error response body of PRD §2.4 / openapi.yaml {@code ErrorBody}.
 *
 * @param details     contract-defined details for {@code code}; omitted when {@code null}
 * @param fieldErrors only for {@code VALIDATION_FAILED}; omitted when {@code null}
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ErrorBody(
        ErrorCode code,
        String message,
        String requestId,
        Object details,
        List<FieldErrorItem> fieldErrors) {

    public ErrorBody {
        fieldErrors = fieldErrors == null ? null : List.copyOf(fieldErrors);
    }
}
