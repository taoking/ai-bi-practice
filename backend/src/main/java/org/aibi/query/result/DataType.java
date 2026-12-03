package org.aibi.query.result;

/** System type of a field or result column, same values as {@code DataType} in openapi.yaml (数据模型 §4). */
public enum DataType {
    STRING, INTEGER, DECIMAL, DATE, DATETIME, BOOLEAN, UNKNOWN;

    /** {@code INTEGER} or {@code DECIMAL}. */
    public boolean isNumeric() {
        return this == INTEGER || this == DECIMAL;
    }

    /** {@code DATE} or {@code DATETIME}. */
    public boolean isTemporal() {
        return this == DATE || this == DATETIME;
    }
}
