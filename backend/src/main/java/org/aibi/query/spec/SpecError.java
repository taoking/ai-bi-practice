package org.aibi.query.spec;

import java.util.Objects;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;

/**
 * Details payload for 422 {@code CHART_SPEC_INVALID} (openapi.yaml {@code ChartSpecInvalidDetails}).
 *
 * @param path   JSON path relative to the spec root (e.g. {@code measures[0].aggregation}), empty string for the root
 * @param reason contract reason code for rules R1～R19
 */
public record SpecError(String path, ChartSpecErrorReason reason) {

    public SpecError {
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(reason, "reason");
    }

    /** Wraps this error in a 422 {@code CHART_SPEC_INVALID} {@link ApiException}. */
    public ApiException toException(String message) {
        return new ApiException(ErrorCode.CHART_SPEC_INVALID, message, this);
    }
}
