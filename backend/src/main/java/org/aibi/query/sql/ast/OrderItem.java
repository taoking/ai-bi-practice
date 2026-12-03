package org.aibi.query.sql.ast;

import java.util.Objects;

/** One ORDER BY key. Nulls always sort last, in both directions (US-22); the dialect decides how. */
public record OrderItem(Expr expr, Direction direction) {

    public enum Direction {
        ASC, DESC
    }

    public OrderItem {
        Objects.requireNonNull(expr, "expr");
        Objects.requireNonNull(direction, "direction");
    }
}
