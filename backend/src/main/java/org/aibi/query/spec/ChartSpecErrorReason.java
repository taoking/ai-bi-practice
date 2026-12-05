package org.aibi.query.spec;

/**
 * Reason codes of {@code ChartSpecErrorReason} in openapi.yaml, one-to-one with rules R1～R19 of {@code ChartSpec}.
 */
public enum ChartSpecErrorReason {
    SPEC_VERSION_UNSUPPORTED,
    INVALID_STRUCTURE,
    DATASET_NOT_FOUND,
    FIELD_NOT_FOUND,
    CHANNEL_COUNT,
    AGGREGATION_NOT_ALLOWED,
    TIME_GRAIN_NOT_ALLOWED,
    OPERATOR_NOT_ALLOWED,
    VALUE_COUNT,
    VALUE_TYPE_MISMATCH,
    LIMIT_EXCEEDED,
    SORT_KEY_INVALID,
    DUPLICATE_FIELD,
    FIELD_TYPE_UNSUPPORTED,
    SORT_FIELD_TYPE_UNSUPPORTED
}
