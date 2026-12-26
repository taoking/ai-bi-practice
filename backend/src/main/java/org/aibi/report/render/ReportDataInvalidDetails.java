package org.aibi.report.render;

import java.util.Objects;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * {@code details} of 422 {@code REPORT_DATA_INVALID} (openapi {@code ReportDataInvalidDetails}): the template is valid,
 * but the fetched data cannot produce a report.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ReportDataInvalidDetails(Reason reason, String cellId, String sourceId) {

    /** Same values as {@code ReportDataInvalidDetails.reason} in openapi.yaml. */
    public enum Reason {
        VALUE_NOT_UNIQUE, KEY_COLLATION_MISMATCH, KEY_AMBIGUOUS, FORMULA_OVERFLOW
    }

    public ReportDataInvalidDetails {
        Objects.requireNonNull(reason, "reason");
    }

    /** 422 {@code REPORT_DATA_INVALID} for a {@code VALUE} cell that received more than one distinct value in a copy. */
    public static ApiException valueNotUnique(String cellId, String sourceId, String message) {
        return new ApiException(ErrorCode.REPORT_DATA_INVALID, message,
                new ReportDataInvalidDetails(Reason.VALUE_NOT_UNIQUE, cellId, sourceId));
    }
}
