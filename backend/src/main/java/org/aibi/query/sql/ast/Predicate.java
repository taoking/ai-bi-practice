package org.aibi.query.sql.ast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/** A WHERE condition (ADR-003). Values only appear as {@link Param}s. */
public sealed interface Predicate {

    /** Whether {@code predicate} is an {@link And} of nothing, which needs no WHERE clause. */
    static boolean isAlwaysTrue(Predicate predicate) {
        return predicate instanceof And and && and.predicates().isEmpty();
    }

    enum Comparison {
        EQ, NE, GT, GTE, LT, LTE
    }

    /** {@code left <op> ?}. */
    record Compare(Expr left, Comparison op, Param right) implements Predicate {

        public Compare {
            Objects.requireNonNull(left, "left");
            Objects.requireNonNull(op, "op");
            Objects.requireNonNull(right, "right");
        }
    }

    /** {@code expr BETWEEN ? AND ?}, both ends included. */
    record Between(Expr expr, Param low, Param high) implements Predicate {

        public Between {
            Objects.requireNonNull(expr, "expr");
            Objects.requireNonNull(low, "low");
            Objects.requireNonNull(high, "high");
        }
    }

    /** {@code expr IN (?, ...)}, or {@code NOT IN} when {@code negated}; at least one value. */
    record In(Expr expr, List<Param> values, boolean negated) implements Predicate {

        public In {
            Objects.requireNonNull(expr, "expr");
            values = copyOfNonNull(values, "value");
            if (values.isEmpty()) {
                throw new IllegalArgumentException("IN needs at least one value");
            }
        }
    }

    /**
     * Case-insensitive substring match where every character of {@code text} matches literally (ADR-003 rule 5).
     * The dialect escapes the LIKE wildcards before binding and renders the matching {@code ESCAPE} clause.
     *
     * @param text a {@code String} value
     */
    record Contains(Expr expr, Param text) implements Predicate {

        public Contains {
            Objects.requireNonNull(expr, "expr");
            Objects.requireNonNull(text, "text");
            if (!(text.value() instanceof String)) {
                throw new IllegalArgumentException("CONTAINS needs a String value");
            }
        }
    }

    /** {@code expr IS NULL}, or {@code IS NOT NULL} when {@code negated}. */
    record IsNull(Expr expr, boolean negated) implements Predicate {

        public IsNull {
            Objects.requireNonNull(expr, "expr");
        }
    }

    /** All of {@code predicates}; empty is always true. */
    record And(List<Predicate> predicates) implements Predicate {

        public And {
            predicates = copyOfNonNull(predicates, "predicate");
        }
    }

    /** Any of {@code predicates}; at least one. */
    record Or(List<Predicate> predicates) implements Predicate {

        public Or {
            predicates = copyOfNonNull(predicates, "predicate");
            if (predicates.isEmpty()) {
                throw new IllegalArgumentException("OR needs at least one predicate");
            }
        }
    }

    record Not(Predicate predicate) implements Predicate {

        public Not {
            Objects.requireNonNull(predicate, "predicate");
        }
    }

    private static <T> List<T> copyOfNonNull(List<T> items, String what) {
        List<T> copy = new ArrayList<>(items);
        copy.forEach(item -> Objects.requireNonNull(item, what));
        return Collections.unmodifiableList(copy);
    }
}
