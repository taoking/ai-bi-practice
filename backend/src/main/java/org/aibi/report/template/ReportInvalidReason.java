package org.aibi.report.template;

/** Same values as {@code ReportInvalidReason} in openapi.yaml; meanings and order of the checks: {@code ReportTemplate}. */
public enum ReportInvalidReason {
    TEMPLATE_VERSION_UNSUPPORTED,
    INVALID_STRUCTURE,
    DUPLICATE,
    OUT_OF_GRID,
    SOURCE_NOT_FOUND,
    PARENT_NOT_FOUND,
    DATASET_NOT_FOUND,
    FIELD_NOT_FOUND,
    FIELD_TYPE_UNSUPPORTED,
    AGGREGATION_NOT_ALLOWED,
    GRAIN_REQUIRED,
    TIME_GRAIN_NOT_ALLOWED,
    OPERATOR_NOT_ALLOWED,
    VALUE_COUNT,
    VALUE_TYPE_MISMATCH,
    EXPAND_INVALID,
    SORT_REQUIRED,
    PARENT_CYCLE,
    PARENT_DIRECTION,
    UNDER_DETAIL,
    PARENT_REQUIRED,
    BLOCKS_OVERLAP,
    CELLS_OVERLAP
}
