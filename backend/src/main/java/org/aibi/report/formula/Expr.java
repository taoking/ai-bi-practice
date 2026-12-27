package org.aibi.report.formula;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * The syntax tree of a formula (架构 §2.15.11), only ever in memory: a template holds the text. Parentheses are not in it.
 * A cell is referred to by its ID. {@code toString} leaves out what the user wrote as a value: it may be business data.
 */
public sealed interface Expr {

    enum Op {
        ADD("+"), SUBTRACT("-"), MULTIPLY("*"), DIVIDE("/"),
        EQ("="), NE("<>"), LT("<"), GT(">"), LE("<="), GE(">=");

        private final String symbol;

        Op(String symbol) {
            this.symbol = symbol;
        }

        public String symbol() {
            return symbol;
        }

        public boolean isComparison() {
            return compareTo(EQ) >= 0;
        }
    }

    /** The functions over all copies of a cell. */
    enum Fn { SUM, AVG, COUNT, MIN, MAX }

    record Num(BigDecimal value) implements Expr {

        public Num {
            Objects.requireNonNull(value, "value");
        }

        @Override
        public String toString() {
            return "Num[***]";
        }
    }

    record Text(String value) implements Expr {

        public Text {
            Objects.requireNonNull(value, "value");
        }

        @Override
        public String toString() {
            return "Text[***]";
        }
    }

    record Ref(String cellId) implements Expr {
    }

    record Negate(Expr operand) implements Expr {
    }

    record Binary(Op op, Expr left, Expr right) implements Expr {
    }

    /** @param all over the whole report instead of the copies belonging to the current one */
    record Aggregate(Fn fn, String cellId, boolean all) implements Expr {
    }

    /**
     * @param directionId the expanding cell to go along, {@code null} when it was not written
     * @param periods     how many to go back, 1 when it was not written
     */
    record PrevPeriod(String cellId, String directionId, int periods) implements Expr {
    }

    /** @param directionId {@code null} when it was not written */
    record PrevRow(String cellId, String directionId) implements Expr {
    }

    /** @param directionId {@code null} when it was not written */
    record Running(String cellId, String directionId) implements Expr {
    }

    record If(Expr condition, Expr then, Expr otherwise) implements Expr {
    }

    record IfNull(Expr value, Expr fallback) implements Expr {
    }

    record IsNull(Expr value) implements Expr {
    }

    record Round(Expr value, int digits) implements Expr {
    }

    record Abs(Expr value) implements Expr {
    }
}
