package org.aibi.query.result;

import java.util.Objects;

import org.aibi.common.type.DataType;

/**
 * A column inferred from {@code ResultSetMetaData} for a SQL dataset (PRD US-33, 数据模型 §4).
 *
 * @param columnName label returned by {@code ResultSetMetaData.getColumnLabel} (may be blank; validated on save)
 * @param ordinal    1-based column position in the query result
 * @param dbType     raw database type name as reported by the driver
 * @param dataType   mapped system type (数据模型 §4)
 * @param tzAware    {@code true} only for PG {@code timestamptz} and MySQL {@code TIMESTAMP}
 */
public record InferredColumn(String columnName, int ordinal, String dbType, DataType dataType, boolean tzAware) {

    public InferredColumn {
        Objects.requireNonNull(columnName, "columnName");
        Objects.requireNonNull(dbType, "dbType");
        Objects.requireNonNull(dataType, "dataType");
        if (ordinal < 1) {
            throw new IllegalArgumentException("ordinal must be positive: " + ordinal);
        }
        if (tzAware && dataType != DataType.DATETIME) {
            throw new IllegalArgumentException("only DATETIME can be tzAware, not " + dataType);
        }
    }
}
