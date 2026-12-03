package org.aibi.query.ir;

import java.util.Objects;

import org.aibi.query.result.DataType;

/**
 * A physical column of the query's source (ADR-002 rule 5): the name comes from metadata, never from user input,
 * and is quoted by the dialect. The system type and {@code tzAware} (数据模型 §4) tell the dialect how to
 * truncate and compare it and the result mapper how to read it (US-24).
 *
 * @param tzAware only for {@code DATETIME}: PG {@code timestamptz}, MySQL {@code TIMESTAMP}
 */
public record ColumnRef(String name, DataType type, boolean tzAware) {

    public ColumnRef {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(type, "type");
        if (name.isEmpty()) {
            throw new IllegalArgumentException("column name must not be empty");
        }
        if (tzAware && type != DataType.DATETIME) {
            throw new IllegalArgumentException("only DATETIME columns can be time-zone aware: " + name);
        }
    }

    /** A column without time zone. */
    public static ColumnRef of(String name, DataType type) {
        return new ColumnRef(name, type, false);
    }
}
