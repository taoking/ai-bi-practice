package org.aibi.query.result;

/** What a result column is, same values as {@code ResultColumn.kind} in openapi.yaml. */
public enum ColumnKind {
    DIMENSION, SERIES, MEASURE, COLUMN
}
