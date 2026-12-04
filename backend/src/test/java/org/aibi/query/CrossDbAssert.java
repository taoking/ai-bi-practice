package org.aibi.query;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Compares query results across databases the way PRD US-24 and ADR-007 "跨库比较的口径" define it. The mode of
 * every column is given by the test case, never guessed from the values:
 * <ul>
 *   <li>{@link Mode#RELATIVE}: {@code AVG} and {@code SUM} of floating-point columns. Equal when both are 0, else
 *       {@code |a − b| ≤ 1e-9 × max(|a|, |b|)}, computed in {@link MathContext#DECIMAL128}.</li>
 *   <li>{@link Mode#NUMERIC}: other {@code DECIMAL} values, {@code compareTo == 0} ({@code 7.50} equals
 *       {@code 7.5}). No tolerance: both databases compute these exactly.</li>
 *   <li>{@link Mode#EXACT}: integers, strings, dates, booleans; {@code equals}.</li>
 * </ul>
 * In every mode {@code null} equals only {@code null}. Rows are paired by their key columns (the dimensions), not by
 * position, unless the case asserts an order.
 */
public final class CrossDbAssert {

    /** US-24: relative tolerance for {@link Mode#RELATIVE}. */
    public static final BigDecimal TOLERANCE = new BigDecimal("1e-9");

    public enum Mode {
        EXACT, NUMERIC, RELATIVE
    }

    private CrossDbAssert() {
    }

    /** Whether {@code a} and {@code b} are the same value under {@code mode}. */
    public static boolean matches(Object a, Object b, Mode mode) {
        if (a == null || b == null) {
            return a == null && b == null;
        }
        return switch (mode) {
            case EXACT -> a.equals(b);
            case NUMERIC -> decimal(a).compareTo(decimal(b)) == 0;
            case RELATIVE -> relativelyEqual(decimal(a), decimal(b));
        };
    }

    private static boolean relativelyEqual(BigDecimal a, BigDecimal b) {
        if (a.signum() == 0 && b.signum() == 0) {
            return true;
        }
        BigDecimal difference = a.subtract(b, MathContext.DECIMAL128).abs();
        BigDecimal scale = a.abs().max(b.abs());
        return difference.compareTo(TOLERANCE.multiply(scale, MathContext.DECIMAL128)) <= 0;
    }

    private static BigDecimal decimal(Object value) {
        return switch (value) {
            case BigDecimal d -> d;
            case Long l -> BigDecimal.valueOf(l);
            case Integer i -> BigDecimal.valueOf(i);
            case String s -> new BigDecimal(s);
            default -> throw new IllegalArgumentException("not a number: " + value.getClass().getSimpleName() + " " + value);
        };
    }

    /**
     * Same rows, paired by the first {@code keyColumns} columns (compared {@link Mode#EXACT}); order does not matter.
     *
     * @param modes one per column; the key columns' modes must be {@code EXACT}
     * @throws AssertionError listing every difference
     */
    public static void assertSameRows(String what, List<List<Object>> expected, List<List<Object>> actual, int keyColumns,
            List<Mode> modes) {
        checkModes(modes, keyColumns);
        Map<List<Object>, List<Object>> byKey = index(what + " (expected)", expected, keyColumns, modes.size());
        Map<List<Object>, List<Object>> actualByKey = index(what + " (actual)", actual, keyColumns, modes.size());
        List<String> problems = new ArrayList<>();
        for (Map.Entry<List<Object>, List<Object>> row : byKey.entrySet()) {
            List<Object> other = actualByKey.get(row.getKey());
            if (other == null) {
                problems.add("missing row " + row.getValue());
            } else {
                compareRow(row.getValue(), other, modes, problems);
            }
        }
        for (List<Object> key : actualByKey.keySet()) {
            if (!byKey.containsKey(key)) {
                problems.add("unexpected row " + actualByKey.get(key));
            }
        }
        fail(what, problems);
    }

    /** Same rows in the same order (for cases that assert a sort). */
    public static void assertSameRowsInOrder(String what, List<List<Object>> expected, List<List<Object>> actual,
            List<Mode> modes) {
        checkModes(modes, 0);
        List<String> problems = new ArrayList<>();
        if (expected.size() != actual.size()) {
            problems.add("expected " + expected.size() + " rows, got " + actual.size());
        }
        for (int i = 0; i < Math.min(expected.size(), actual.size()); i++) {
            List<String> rowProblems = new ArrayList<>();
            compareRow(expected.get(i), actual.get(i), modes, rowProblems);
            for (String p : rowProblems) {
                problems.add("row " + i + ": " + p);
            }
        }
        fail(what, problems);
    }

    private static void checkModes(List<Mode> modes, int keyColumns) {
        for (int i = 0; i < keyColumns; i++) {
            if (modes.get(i) != Mode.EXACT) {
                throw new IllegalArgumentException("key column " + i + " must be compared EXACT");
            }
        }
    }

    private static Map<List<Object>, List<Object>> index(String what, List<List<Object>> rows, int keyColumns, int width) {
        Map<List<Object>, List<Object>> byKey = new LinkedHashMap<>();
        for (List<Object> row : rows) {
            if (row.size() != width) {
                throw new AssertionError(what + ": row " + row + " has " + row.size() + " columns, expected " + width);
            }
            List<Object> key = new ArrayList<>(row.subList(0, keyColumns));
            if (byKey.put(key, row) != null) {
                throw new AssertionError(what + ": key " + key + " appears twice");
            }
        }
        return byKey;
    }

    private static void compareRow(List<Object> expected, List<Object> actual, List<Mode> modes, List<String> problems) {
        if (expected.size() != modes.size() || actual.size() != modes.size()) {
            problems.add("width differs: " + expected + " vs " + actual);
            return;
        }
        for (int c = 0; c < modes.size(); c++) {
            if (!matches(expected.get(c), actual.get(c), modes.get(c))) {
                problems.add("column " + c + " (" + modes.get(c) + "): expected " + describe(expected.get(c)) + ", got "
                        + describe(actual.get(c)) + " in " + actual);
            }
        }
    }

    private static String describe(Object value) {
        return value == null ? "null" : value + " (" + value.getClass().getSimpleName() + ")";
    }

    private static void fail(String what, List<String> problems) {
        if (!problems.isEmpty()) {
            throw new AssertionError(what + ":\n  " + String.join("\n  ", problems));
        }
    }

    /** Convenience for building expected rows with {@code null}s, which {@link List#of} rejects. */
    public static List<Object> row(Object... values) {
        List<Object> row = new ArrayList<>(values.length);
        for (Object v : values) {
            row.add(v);
        }
        return row;
    }
}
