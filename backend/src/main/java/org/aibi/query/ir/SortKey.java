package org.aibi.query.ir;

import java.util.Objects;

/**
 * Sorts by one output column of the projection ({@link Projection#outputs()}), so a key can only name something
 * the query selects (openapi.yaml R12). Nulls always sort last (US-22).
 *
 * @param output position in {@link Projection#outputs()}
 */
public record SortKey(int output, Direction direction) {

    public enum Direction {
        ASC, DESC
    }

    public SortKey {
        Objects.requireNonNull(direction, "direction");
        if (output < 0) {
            throw new IllegalArgumentException("output position must not be negative");
        }
    }

    public static SortKey asc(int output) {
        return new SortKey(output, Direction.ASC);
    }

    public static SortKey desc(int output) {
        return new SortKey(output, Direction.DESC);
    }
}
