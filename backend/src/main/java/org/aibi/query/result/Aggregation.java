package org.aibi.query.result;

import org.aibi.common.type.DataType;

/** Aggregation of a measure, same values as {@code Aggregation} in openapi.yaml (US-40). */
public enum Aggregation {
    SUM, AVG, MIN, MAX, COUNT, COUNT_DISTINCT;

    /**
     * Whether the aggregation applies to a field of this type (openapi.yaml {@code Aggregation}): {@code SUM},
     * {@code AVG} on numbers; {@code MIN}, {@code MAX} on numbers, dates and date-times; {@code COUNT},
     * {@code COUNT_DISTINCT} on anything but {@code UNKNOWN}.
     */
    public boolean accepts(DataType type) {
        return switch (this) {
            case SUM, AVG -> type.isNumeric();
            case MIN, MAX -> type.isNumeric() || type.isTemporal();
            case COUNT, COUNT_DISTINCT -> type != DataType.UNKNOWN;
        };
    }

    /**
     * Type of the aggregated value (openapi.yaml {@code ResultColumn.dataType}): {@code COUNT},
     * {@code COUNT_DISTINCT} → {@code INTEGER}; {@code AVG} → {@code DECIMAL}; the others keep the field type.
     */
    public DataType resultType(DataType fieldType) {
        return switch (this) {
            case COUNT, COUNT_DISTINCT -> DataType.INTEGER;
            case AVG -> DataType.DECIMAL;
            case SUM, MIN, MAX -> fieldType;
        };
    }
}
