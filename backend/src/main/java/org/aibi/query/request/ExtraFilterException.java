package org.aibi.query.request;

import java.util.Objects;

import org.aibi.query.spec.ChartSpecErrorReason;

/**
 * Thrown when an {@link ExtraFilter} fails R4 / R8～R10 / R17 / R18 validation (架构 §2.6.3).
 * The dashboard module translates this to 400 {@code VALIDATION_FAILED} with
 * {@code field = filterValues[requestIndex].values[valueIndex]}.
 */
public class ExtraFilterException extends RuntimeException {

    private final int requestIndex;
    private final Integer valueIndex;
    private final ChartSpecErrorReason reason;

    public ExtraFilterException(int requestIndex, Integer valueIndex, ChartSpecErrorReason reason, String message) {
        super(Objects.requireNonNull(message, "message"));
        this.requestIndex = requestIndex;
        this.valueIndex = valueIndex;
        this.reason = Objects.requireNonNull(reason, "reason");
    }

    public int requestIndex() {
        return requestIndex;
    }

    /** Index inside {@code values}, or {@code null} when the error is on the filter or {@code values} as a whole. */
    public Integer valueIndex() {
        return valueIndex;
    }

    public ChartSpecErrorReason reason() {
        return reason;
    }
}
