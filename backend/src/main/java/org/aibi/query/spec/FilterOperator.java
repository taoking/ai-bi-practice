package org.aibi.query.spec;

import org.aibi.common.type.DataType;

/**
 * Filter operators of {@code FilterOperator} in openapi.yaml (US-40, US-52).
 *
 * <p>{@link #accepts(DataType)} implements R8; {@link #minValues()} and {@link #maxValuesForR9()} implement R9
 * (the 1000-value upper bound of {@code IN} / {@code NOT_IN} belongs to R17).
 */
public enum FilterOperator {
    EQ,
    NE,
    GT,
    GTE,
    LT,
    LTE,
    BETWEEN,
    IN,
    NOT_IN,
    CONTAINS,
    IS_NULL,
    IS_NOT_NULL;

    /** Whether this operator is allowed on a field of {@code type} (openapi.yaml {@code FilterOperator}, R8). */
    public boolean accepts(DataType type) {
        return switch (type) {
            case STRING -> switch (this) {
                case EQ, NE, IN, NOT_IN, CONTAINS, IS_NULL, IS_NOT_NULL -> true;
                case GT, GTE, LT, LTE, BETWEEN -> false;
            };
            case INTEGER, DECIMAL -> switch (this) {
                case EQ, NE, GT, GTE, LT, LTE, BETWEEN, IN, IS_NULL, IS_NOT_NULL -> true;
                case NOT_IN, CONTAINS -> false;
            };
            case DATE, DATETIME -> switch (this) {
                case EQ, GT, GTE, LT, LTE, BETWEEN, IS_NULL, IS_NOT_NULL -> true;
                case NE, IN, NOT_IN, CONTAINS -> false;
            };
            case BOOLEAN -> switch (this) {
                case EQ, IS_NULL, IS_NOT_NULL -> true;
                case NE, GT, GTE, LT, LTE, BETWEEN, IN, NOT_IN, CONTAINS -> false;
            };
            case UNKNOWN -> false;
        };
    }

    /** Minimum number of filter values required by R9. */
    public int minValues() {
        return switch (this) {
            case IS_NULL, IS_NOT_NULL -> 0;
            case BETWEEN -> 2;
            case EQ, NE, GT, GTE, LT, LTE, IN, NOT_IN, CONTAINS -> 1;
        };
    }

    /**
     * Maximum number of filter values enforced by R9 ({@link Integer#MAX_VALUE} for {@code IN} / {@code NOT_IN},
     * whose 1000-item cap is checked at R17).
     */
    public int maxValuesForR9() {
        return switch (this) {
            case IS_NULL, IS_NOT_NULL -> 0;
            case BETWEEN -> 2;
            case IN, NOT_IN -> Integer.MAX_VALUE;
            case EQ, NE, GT, GTE, LT, LTE, CONTAINS -> 1;
        };
    }

    /** Whether this operator takes a value list capped at 1000 items by R17. */
    public boolean isListOperator() {
        return this == IN || this == NOT_IN;
    }
}
