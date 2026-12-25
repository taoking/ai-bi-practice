package org.aibi.query.request;

import java.util.Objects;

import org.aibi.query.spec.ChartSpecErrorReason;

/**
 * What is wrong with a {@link ReportQuery.Filter} (架构 §2.6.7 step 2).
 *
 * @param index   of the filter in the list that was checked
 * @param path    {@link ReportQuery.Filter#path()} followed by the part that is wrong, such as {@code .values[1]}
 * @param reason  {@code FIELD_NOT_FOUND}, {@code FIELD_TYPE_UNSUPPORTED}, {@code OPERATOR_NOT_ALLOWED},
 *                {@code VALUE_COUNT} or {@code VALUE_TYPE_MISMATCH}; {@code ReportInvalidReason} has the same names
 * @param message for the user; holds no filter values
 */
public record FilterProblem(int index, String path, ChartSpecErrorReason reason, String message) {

    public FilterProblem {
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(reason, "reason");
        Objects.requireNonNull(message, "message");
    }
}
