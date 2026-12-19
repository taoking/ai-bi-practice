package org.aibi.query.ir;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

import org.aibi.common.type.DataType;

/**
 * The filter tree (WHERE). Leaves compare a column with values; values always become bind parameters
 * (ADR-003 rule 1) and must have the Java type that matches the column:
 *
 * <table>
 *   <tr><th>column</th><th>value</th></tr>
 *   <tr><td>{@code STRING}</td><td>{@code String}</td></tr>
 *   <tr><td>{@code INTEGER}</td><td>{@code Long}</td></tr>
 *   <tr><td>{@code DECIMAL}</td><td>{@code BigDecimal} or {@code Long}</td></tr>
 *   <tr><td>{@code DATE}</td><td>{@code LocalDate}</td></tr>
 *   <tr><td>{@code DATETIME}</td><td>{@code LocalDateTime}, in the datasource's time zone (US-24)</td></tr>
 *   <tr><td>{@code BOOLEAN}</td><td>{@code Boolean}</td></tr>
 * </table>
 *
 * {@code UNKNOWN} columns cannot be filtered. {@code SpecToIr} calls {@link TemporalFilters} to expand date-only
 * values on {@code DATETIME} fields before building the IR. Equality normally becomes
 * {@code >= d 00:00 AND < d+1 00:00}; for 9999-12-31 the upper bound is inclusive at 23:59:59.999999.
 */
public sealed interface Condition {

    /** No condition: an empty {@link And}. */
    static Condition none() {
        return new And(List.of());
    }

    /** {@code true} for an empty {@link And}, i.e. no WHERE clause. */
    default boolean isNone() {
        return this instanceof And and && and.conditions().isEmpty();
    }

    /** Both conditions; {@link #none()} on either side drops out. Used to add a filter to an existing tree. */
    static Condition and(Condition left, Condition right) {
        if (left.isNone()) {
            return right;
        }
        if (right.isNone()) {
            return left;
        }
        return new And(List.of(left, right));
    }

    enum Operator {
        EQ, NE, GT, GTE, LT, LTE
    }

    /** {@code column <op> value}. {@code STRING} and {@code BOOLEAN} columns take {@code EQ} and {@code NE} only. */
    record Compare(ColumnRef column, Operator operator, Object value) implements Condition {

        public Compare {
            Objects.requireNonNull(operator, "operator");
            checkFilterable(column);
            if ((column.type() == DataType.STRING || column.type() == DataType.BOOLEAN)
                    && operator != Operator.EQ && operator != Operator.NE) {
                throw new IllegalArgumentException(operator + " on a " + column.type() + " column: " + column.name());
            }
            checkValue(column, value);
        }
    }

    /** {@code column BETWEEN low AND high}, both ends included; numbers, dates and date-times. */
    record Between(ColumnRef column, Object low, Object high) implements Condition {

        public Between {
            checkFilterable(column);
            if (!column.type().isNumeric() && !column.type().isTemporal()) {
                throw new IllegalArgumentException("BETWEEN on a " + column.type() + " column: " + column.name());
            }
            checkValue(column, low);
            checkValue(column, high);
        }
    }

    /**
     * {@code column IN (values)}, or {@code NOT IN} when {@code negated}; strings and numbers, 1 to
     * {@value #MAX_IN_VALUES} values.
     */
    record In(ColumnRef column, List<Object> values, boolean negated) implements Condition {

        public static final int MAX_IN_VALUES = 1000;

        public In {
            checkFilterable(column);
            if (column.type() != DataType.STRING && !column.type().isNumeric()) {
                throw new IllegalArgumentException("IN on a " + column.type() + " column: " + column.name());
            }
            // Copy first, then check the copy: the caller's list may still change after the check.
            values = Collections.unmodifiableList(new ArrayList<>(values));
            if (values.isEmpty() || values.size() > MAX_IN_VALUES) {
                throw new IllegalArgumentException("IN needs 1 to " + MAX_IN_VALUES + " values, got " + values.size());
            }
            for (Object value : values) {
                checkValue(column, value);
            }
        }
    }

    /** Case-insensitive substring match on a {@code STRING} column; {@code %} and {@code _} match literally. */
    record Contains(ColumnRef column, String text) implements Condition {

        public Contains {
            checkFilterable(column);
            if (column.type() != DataType.STRING) {
                throw new IllegalArgumentException("CONTAINS on a " + column.type() + " column: " + column.name());
            }
            Objects.requireNonNull(text, "text");
        }
    }

    /**
     * Case-insensitive substring match on the text representation of any non-{@code UNKNOWN} column (PRD US-35 field
     * value search {@code q}); {@code %} and {@code _} match literally. {@code STRING} columns match directly without a
     * cast; non-string columns are formatted as text by the dialect ({@code Expr.AsText}).
     */
    record TextContains(ColumnRef column, String text) implements Condition {

        public TextContains {
            checkFilterable(column);
            Objects.requireNonNull(text, "text");
        }
    }

    /** {@code column IS NULL}, or {@code IS NOT NULL} when {@code negated}. */
    record IsNull(ColumnRef column, boolean negated) implements Condition {

        public IsNull {
            checkFilterable(column);
        }
    }

    /** All of {@code conditions}; empty means no condition. */
    record And(List<Condition> conditions) implements Condition {

        public And {
            conditions = copyOfNonNull(conditions);
        }
    }

    /** Any of {@code conditions}; at least one. */
    record Or(List<Condition> conditions) implements Condition {

        public Or {
            conditions = copyOfNonNull(conditions);
            if (conditions.isEmpty()) {
                throw new IllegalArgumentException("OR needs at least one condition");
            }
        }
    }

    record Not(Condition condition) implements Condition {

        public Not {
            Objects.requireNonNull(condition, "condition");
        }
    }

    private static List<Condition> copyOfNonNull(List<Condition> conditions) {
        List<Condition> copy = new ArrayList<>(conditions);
        copy.forEach(c -> Objects.requireNonNull(c, "condition"));
        return Collections.unmodifiableList(copy);
    }

    private static void checkFilterable(ColumnRef column) {
        Objects.requireNonNull(column, "column");
        if (column.type() == DataType.UNKNOWN) {
            throw new IllegalArgumentException("cannot filter an UNKNOWN column: " + column.name());
        }
    }

    private static void checkValue(ColumnRef column, Object value) {
        Objects.requireNonNull(value, "filter values must not be null (use IsNull)");
        boolean matches = switch (column.type()) {
            case STRING -> value instanceof String;
            case INTEGER -> value instanceof Long;
            case DECIMAL -> value instanceof BigDecimal || value instanceof Long;
            case DATE -> value instanceof LocalDate;
            case DATETIME -> value instanceof LocalDateTime;
            case BOOLEAN -> value instanceof Boolean;
            case UNKNOWN -> false;
        };
        if (!matches) {
            throw new IllegalArgumentException("a " + value.getClass().getSimpleName() + " value for a " + column.type()
                    + " column: " + column.name());
        }
    }
}
