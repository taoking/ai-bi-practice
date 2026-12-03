package org.aibi.query.sql.ast;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Objects;

/**
 * A bind value (ADR-003 rule 1): the only AST node that carries a value from the user. It is always rendered as
 * {@code ?} and bound with {@code PreparedStatement.setObject}; there is no way to render it as a literal.
 *
 * @param value {@code String}, {@code Long}, {@code BigDecimal}, {@code Boolean}, {@code LocalDate} or
 *              {@code LocalDateTime} (the IR's value types, {@code Condition})
 */
public record Param(Object value) {

    public Param {
        Objects.requireNonNull(value, "bind values must not be null");
        if (!(value instanceof String || value instanceof Long || value instanceof BigDecimal
                || value instanceof Boolean || value instanceof LocalDate || value instanceof LocalDateTime)) {
            throw new IllegalArgumentException("unsupported bind value type: " + value.getClass().getName());
        }
    }

    /** Leaves the value out: it must not reach logs or exception messages (PRD §2.9). */
    @Override
    public String toString() {
        return "Param[" + value.getClass().getSimpleName() + "]";
    }
}
