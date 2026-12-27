package org.aibi.report.formula;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.IntUnaryOperator;
import java.util.function.LongConsumer;

import org.aibi.query.result.TimeGrain;
import org.aibi.report.formula.Expr.Fn;
import org.aibi.report.formula.Expr.Op;
import org.aibi.report.formula.FormulaChecks.CheckedFormula;
import org.aibi.report.template.Axis;
import org.aibi.report.template.Parents;
import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.ReportTemplate.Group;

/**
 * Calculates the formulas of a report that is laid out (openapi {@code ReportFormulaContent}, CR-008 §5.5, 架构 §2.15.11).
 * Numbers are {@code BigDecimal}s with 34 significant digits after every step; only the result of the report rounds them
 * to decimal places. Empty is {@code null}.
 *
 * <p>A copy of a cell never looks for another one: which copy of a cell it refers to follows from the ordinals of its own
 * anchors, and what covers several copies, as {@code SUM} or {@code RUNNING}, is worked out once for all of them. So the
 * effort is that of the copies times the length of their formulas.
 */
public final class FormulaEvaluator {

    private static final MathContext PRECISION = new MathContext(34, RoundingMode.HALF_UP);
    /** From 1E308 on a number is too large; below 1E-308 it is 0. Otherwise exponents could grow without end. */
    private static final int MAX_EXPONENT = 308;

    /** The value of an expression, or of a cell, in one of the copies of a cell. */
    private interface Values {
        Object at(int row, int column);
    }

    /**
     * What a function gives for each of the groups of copies of a cell that share their outermost anchors.
     *
     * @param rowAnchors how many of them along the rows
     */
    private record TotalsKey(Fn fn, String cellId, int rowAnchors, int columnAnchors) {
    }

    private record RunningKey(String cellId, Axis axis) {
    }

    /** @param outer which copy of the anchor outside of the period */
    private record Period(int outer, LocalDate start) {
    }

    private final Parents parents;
    private final Function<String, CellCopies> copiesOf;
    private final LongConsumer textLengths;
    private final Map<String, Object[][]> results = new HashMap<>();
    private final Map<TotalsKey, Object[][]> totals = new HashMap<>();
    private final Map<RunningKey, Object[][]> runnings = new HashMap<>();

    private FormulaEvaluator(Parents parents, Function<String, CellCopies> copiesOf, LongConsumer textLengths) {
        this.parents = parents;
        this.copiesOf = copiesOf;
        this.textLengths = textLengths;
    }

    /**
     * @param formulas    from {@link FormulaChecks#check}, in that order
     * @param copiesOf    by cell ID, also of the formulas
     * @param textLengths is told the length of every text that is a result, before the next one is calculated
     * @return the values of each formula, by cell ID: {@code [row copy][column copy]}, not rounded
     * @throws FormulaOverflowException when a number gets too large
     */
    public static Map<String, Object[][]> evaluate(List<CheckedFormula> formulas, Parents parents,
            Function<String, CellCopies> copiesOf, LongConsumer textLengths) {
        FormulaEvaluator evaluator = new FormulaEvaluator(parents, copiesOf, textLengths);
        formulas.forEach(evaluator::evaluate);
        return evaluator.results;
    }

    /** The cells whose {@link CellCopies#value} may be asked for. */
    public static Set<String> referredCells(List<CheckedFormula> formulas, Parents parents) {
        Set<String> referred = new HashSet<>();
        formulas.forEach(formula -> FormulaChecks.collectReferences(formula.expr(), referred));
        // The dates of the periods to go along.
        for (String cellId : List.copyOf(referred)) {
            for (Axis axis : Axis.values()) {
                List<Cell> anchors = parents.anchors(axis, cellId);
                if (!anchors.isEmpty()) {
                    referred.add(anchors.getLast().id());
                }
            }
        }
        return referred;
    }

    private void evaluate(CheckedFormula formula) {
        String cellId = formula.cell().id();
        CellCopies copies = copiesOf.apply(cellId);
        Values values = new Compiler(formula.cell(), copies).compile(formula.expr());
        Object[][] result = new Object[copies.count(Axis.ROWS)][copies.count(Axis.COLUMNS)];
        for (int row = 0; row < result.length; row++) {
            for (int column = 0; column < result[row].length; column++) {
                Object value = values.at(row, column);
                if (value instanceof String text) {
                    textLengths.accept(text.length());
                }
                result[row][column] = value;
            }
        }
        results.put(cellId, result);
    }

    // ---- one formula -------------------------------------------------------------------------------

    /** Prepares a formula of one cell, so that its value in a copy takes a few lookups. */
    private final class Compiler {

        private final Cell cell;
        private final CellCopies copies;

        Compiler(Cell cell, CellCopies copies) {
            this.cell = cell;
            this.copies = copies;
        }

        /** With every number within the limits, also in between: a product of two of those is still harmless. */
        Values compile(Expr expr) {
            Values values = compileUnlimited(expr);
            return (row, column) -> {
                Object value = values.at(row, column);
                return value instanceof BigDecimal number ? limited(number) : value;
            };
        }

        private Values compileUnlimited(Expr expr) {
            return switch (expr) {
                case Expr.Num num -> constant(num.value());
                case Expr.Text text -> constant(text.value());
                case Expr.Ref ref -> {
                    Values referred = valuesOf(ref.cellId());
                    IntUnaryOperator rowOf = copyOf(ref.cellId(), Axis.ROWS);
                    IntUnaryOperator columnOf = copyOf(ref.cellId(), Axis.COLUMNS);
                    yield (row, column) -> referred.at(rowOf.applyAsInt(row), columnOf.applyAsInt(column));
                }
                case Expr.Negate negate -> {
                    Values operand = compile(negate.operand());
                    yield (row, column) -> operand.at(row, column) instanceof BigDecimal number ? number.negate() : null;
                }
                case Expr.Binary binary -> {
                    Values left = compile(binary.left());
                    Values right = compile(binary.right());
                    yield (row, column) -> calculate(binary.op(), left.at(row, column), right.at(row, column));
                }
                case Expr.Aggregate aggregate -> compileAggregate(aggregate);
                case Expr.PrevPeriod prev -> {
                    Axis axis = axisOf(prev.cellId(), prev.directionId());
                    yield compilePrevious(prev.cellId(), axis, previousPeriods(prev.cellId(), axis, prev.periods()));
                }
                case Expr.PrevRow prev -> {
                    Axis axis = axisOf(prev.cellId(), prev.directionId());
                    yield compilePrevious(prev.cellId(), axis, previousCopies(prev.cellId(), axis));
                }
                case Expr.Running running -> {
                    Object[][] sums = runnings.computeIfAbsent(new RunningKey(running.cellId(),
                            axisOf(running.cellId(), running.directionId())), FormulaEvaluator.this::runningSums);
                    IntUnaryOperator rowOf = copyOf(running.cellId(), Axis.ROWS);
                    IntUnaryOperator columnOf = copyOf(running.cellId(), Axis.COLUMNS);
                    yield (row, column) -> sums[rowOf.applyAsInt(row)][columnOf.applyAsInt(column)];
                }
                case Expr.If choice -> {
                    Values condition = compile(choice.condition());
                    Values then = compile(choice.then());
                    Values otherwise = compile(choice.otherwise());
                    yield (row, column) -> condition.at(row, column) instanceof Boolean met
                            ? (met ? then : otherwise).at(row, column) : null;
                }
                case Expr.IfNull ifNull -> {
                    Values value = compile(ifNull.value());
                    Values fallback = compile(ifNull.fallback());
                    yield (row, column) -> {
                        Object found = value.at(row, column);
                        return found != null ? found : fallback.at(row, column);
                    };
                }
                case Expr.IsNull isNull -> {
                    Values value = compile(isNull.value());
                    yield (row, column) -> value.at(row, column) == null;
                }
                case Expr.Round round -> {
                    Values value = compile(round.value());
                    // Never adds zeros: a large number would get hundreds of digits.
                    yield (row, column) -> value.at(row, column) instanceof BigDecimal number
                            ? number.scale() > round.digits() ? number.setScale(round.digits(), RoundingMode.HALF_UP)
                                    : number
                            : null;
                }
                case Expr.Abs abs -> {
                    Values value = compile(abs.value());
                    yield (row, column) -> value.at(row, column) instanceof BigDecimal number ? number.abs() : null;
                }
            };
        }

        private static Values constant(Object value) {
            return (row, column) -> value;
        }

        private BigDecimal limited(BigDecimal number) {
            if (number.signum() == 0) {
                // Without the decimal places that a product of zeros piles up.
                return BigDecimal.ZERO;
            }
            // Of the first digit.
            long exponent = (long) number.precision() - number.scale() - 1;
            if (exponent >= MAX_EXPONENT) {
                throw new FormulaOverflowException(cell);
            }
            return exponent < -MAX_EXPONENT ? BigDecimal.ZERO : number;
        }

        /** Which copy of a cell belongs to a copy of this one along the axis, when only one does. */
        private IntUnaryOperator copyOf(String cellId, Axis axis) {
            return copyOfAnchor(axis, parents.anchors(axis, cellId).size());
        }

        /** Which copy of its {@code anchors}-th anchor a copy of this cell belongs to; with none it is the only one. */
        private IntUnaryOperator copyOfAnchor(Axis axis, int anchors) {
            return anchors == 0 ? index -> 0 : index -> copies.ordinals(axis, index)[anchors - 1];
        }

        private Values compileAggregate(Expr.Aggregate aggregate) {
            int rowAnchors = aggregate.all() ? 0 : sharedAnchors(aggregate.cellId(), Axis.ROWS);
            int columnAnchors = aggregate.all() ? 0 : sharedAnchors(aggregate.cellId(), Axis.COLUMNS);
            Object[][] byGroup = totals.computeIfAbsent(
                    new TotalsKey(aggregate.fn(), aggregate.cellId(), rowAnchors, columnAnchors),
                    FormulaEvaluator.this::totals);
            IntUnaryOperator rowOf = copyOfAnchor(Axis.ROWS, rowAnchors);
            IntUnaryOperator columnOf = copyOfAnchor(Axis.COLUMNS, columnAnchors);
            return (row, column) -> byGroup[rowOf.applyAsInt(row)][columnOf.applyAsInt(column)];
        }

        /** How many anchors both cells have; each has one parent, so those are the outermost ones. */
        private int sharedAnchors(String cellId, Axis axis) {
            List<Cell> own = parents.anchors(axis, cell.id());
            List<Cell> others = parents.anchors(axis, cellId);
            int shared = 0;
            while (shared < own.size() && shared < others.size()
                    && own.get(shared).id().equals(others.get(shared).id())) {
                shared++;
            }
            return shared;
        }

        /** @param previous for each copy of the cell along the axis the one to take, -1 for none */
        private Values compilePrevious(String cellId, Axis axis, int[] previous) {
            Values referred = valuesOf(cellId);
            IntUnaryOperator rowOf = copyOf(cellId, Axis.ROWS);
            IntUnaryOperator columnOf = copyOf(cellId, Axis.COLUMNS);
            return (row, column) -> {
                int ofRow = rowOf.applyAsInt(row);
                int ofColumn = columnOf.applyAsInt(column);
                int taken = previous[axis == Axis.ROWS ? ofRow : ofColumn];
                return taken < 0 ? null : axis == Axis.ROWS ? referred.at(taken, ofColumn) : referred.at(ofRow, taken);
            };
        }
    }

    /** The direction to go: the one written, otherwise the only one in which the cell repeats. */
    private Axis axisOf(String cellId, String directionId) {
        for (Axis axis : Axis.values()) {
            List<Cell> anchors = parents.anchors(axis, cellId);
            if (!anchors.isEmpty() && (directionId == null || anchors.getLast().id().equals(directionId))) {
                return axis;
            }
        }
        throw new IllegalStateException("no direction for " + cellId + ", which step 9 refuses");
    }

    /** By the copies of the cell itself. */
    private Values valuesOf(String cellId) {
        Object[][] calculated = results.get(cellId);
        if (calculated != null) {
            return (row, column) -> calculated[row][column];
        }
        CellCopies copies = copiesOf.apply(cellId);
        return (row, column) -> switch (copies.value(row, column)) {
            case Long integer -> BigDecimal.valueOf(integer);
            case BigInteger integer -> new BigDecimal(integer);
            case null -> null;
            case Object other -> other;
        };
    }

    // ---- over several copies -----------------------------------------------------------------------

    private Object[][] totals(TotalsKey key) {
        CellCopies copies = copiesOf.apply(key.cellId());
        Values values = valuesOf(key.cellId());
        int rows = copies.count(Axis.ROWS);
        int columns = copies.count(Axis.COLUMNS);
        int[] groupOfRow = groups(copies, Axis.ROWS, key.rowAnchors());
        int[] groupOfColumn = groups(copies, Axis.COLUMNS, key.columnAnchors());
        // Also for the groups without any copy.
        Object[][] totals = new Object[copiesOfAnchor(key.cellId(), Axis.ROWS, key.rowAnchors())]
                [copiesOfAnchor(key.cellId(), Axis.COLUMNS, key.columnAnchors())];
        int[][] counts = new int[totals.length][];
        Arrays.setAll(counts, row -> new int[totals[row].length]);
        for (int row = 0; row < rows; row++) {
            for (int column = 0; column < columns; column++) {
                Object value = values.at(row, column);
                if (value != null) {
                    Object[] line = totals[groupOfRow[row]];
                    int group = groupOfColumn[column];
                    counts[groupOfRow[row]][group]++;
                    line[group] = switch (key.fn()) {
                        case SUM, AVG -> sum(line[group], value);
                        case MIN -> line[group] == null || compare(value, line[group]) < 0 ? value : line[group];
                        case MAX -> line[group] == null || compare(value, line[group]) > 0 ? value : line[group];
                        case COUNT -> null;
                    };
                }
            }
        }
        if (key.fn() == Fn.COUNT || key.fn() == Fn.AVG) {
            for (int row = 0; row < totals.length; row++) {
                for (int column = 0; column < totals[row].length; column++) {
                    BigDecimal count = BigDecimal.valueOf(counts[row][column]);
                    totals[row][column] = key.fn() == Fn.COUNT ? count
                            : calculate(Op.DIVIDE, totals[row][column], count);
                }
            }
        }
        return totals;
    }

    /** For each copy of a cell the copy of its {@code anchors}-th anchor. */
    private static int[] groups(CellCopies copies, Axis axis, int anchors) {
        int[] groups = new int[copies.count(axis)];
        Arrays.setAll(groups, index -> anchors == 0 ? 0 : copies.ordinals(axis, index)[anchors - 1]);
        return groups;
    }

    private int copiesOfAnchor(String cellId, Axis axis, int anchors) {
        return anchors == 0 ? 1 : copiesOf.apply(parents.anchors(axis, cellId).get(anchors - 1).id()).count(axis);
    }

    /** For each copy of a cell the sum from the first one in the same copy of all other anchors. */
    private Object[][] runningSums(RunningKey key) {
        CellCopies copies = copiesOf.apply(key.cellId());
        Values values = valuesOf(key.cellId());
        Axis across = key.axis().other();
        int[] outer = outerCopies(key.cellId(), key.axis());
        Object[][] sums = new Object[copies.count(Axis.ROWS)][copies.count(Axis.COLUMNS)];
        for (int other = 0; other < copies.count(across); other++) {
            Object sum = null;
            for (int index = 0; index < outer.length; index++) {
                if (index > 0 && outer[index] != outer[index - 1]) {
                    sum = null;
                }
                int row = key.axis() == Axis.ROWS ? index : other;
                int column = key.axis() == Axis.ROWS ? other : index;
                Object value = values.at(row, column);
                if (value != null) {
                    sum = sum(sum, value);
                }
                sums[row][column] = sum;
            }
        }
        return sums;
    }

    private int[] previousCopies(String cellId, Axis axis) {
        int[] outer = outerCopies(cellId, axis);
        int[] previous = new int[outer.length];
        Arrays.setAll(previous, index -> index > 0 && outer[index] == outer[index - 1] ? index - 1 : -1);
        return previous;
    }

    /** By the date, not by the position: a period without data is missing, and the direction may be descending. */
    private int[] previousPeriods(String cellId, Axis axis, int periods) {
        Cell direction = parents.anchors(axis, cellId).getLast();
        TimeGrain grain = ((Group) direction.content()).timeGrain();
        CellCopies dates = copiesOf.apply(direction.id());
        int[] outer = outerCopies(cellId, axis);
        // Not kept in an array: the effort test counts how often a date is asked for, and so notices a search.
        IntFunction<LocalDate> startOf = index ->
                (LocalDate) (axis == Axis.ROWS ? dates.value(index, 0) : dates.value(0, index));
        Map<Period, Integer> copyByPeriod = new HashMap<>(outer.length * 2);
        for (int index = 0; index < outer.length; index++) {
            LocalDate start = startOf.apply(index);
            if (start != null) {
                copyByPeriod.put(new Period(outer[index], start), index);
            }
        }
        int[] previous = new int[outer.length];
        Arrays.setAll(previous, index -> {
            LocalDate start = startOf.apply(index);
            return start == null ? -1
                    : copyByPeriod.getOrDefault(new Period(outer[index], before(start, grain, periods)), -1);
        });
        return previous;
    }

    private static LocalDate before(LocalDate start, TimeGrain grain, int periods) {
        return switch (grain) {
            case DAY -> start.minusDays(periods);
            case WEEK -> start.minusWeeks(periods);
            case MONTH -> start.minusMonths(periods);
            case QUARTER -> start.minusMonths(3L * periods);
            case YEAR -> start.minusYears(periods);
        };
    }

    /** For each copy of a cell along the axis the copy of the anchor outside of the innermost one. */
    private int[] outerCopies(String cellId, Axis axis) {
        return groups(copiesOf.apply(cellId), axis, parents.anchors(axis, cellId).size() - 1);
    }

    // ---- single values -----------------------------------------------------------------------------

    private static Object sum(Object sum, Object value) {
        return sum == null ? value : ((BigDecimal) sum).add((BigDecimal) value, PRECISION);
    }

    /** Empty when one of them is, and for a division by 0. */
    private static Object calculate(Op op, Object left, Object right) {
        if (left == null || right == null) {
            return null;
        }
        return switch (op) {
            case ADD -> ((BigDecimal) left).add((BigDecimal) right, PRECISION);
            case SUBTRACT -> ((BigDecimal) left).subtract((BigDecimal) right, PRECISION);
            case MULTIPLY -> ((BigDecimal) left).multiply((BigDecimal) right, PRECISION);
            case DIVIDE -> ((BigDecimal) right).signum() == 0 ? null
                    : ((BigDecimal) left).divide((BigDecimal) right, PRECISION);
            case EQ -> compare(left, right) == 0;
            case NE -> compare(left, right) != 0;
            case LT -> compare(left, right) < 0;
            case GT -> compare(left, right) > 0;
            case LE -> compare(left, right) <= 0;
            case GE -> compare(left, right) >= 0;
        };
    }

    /** Of the same type: numbers by size whatever their decimal places, texts by code points. */
    private static int compare(Object left, Object right) {
        return switch (left) {
            case BigDecimal number -> number.compareTo((BigDecimal) right);
            case String text -> compareCodePoints(text, (String) right);
            case LocalDate date -> date.compareTo((LocalDate) right);
            case LocalDateTime dateTime -> dateTime.compareTo((LocalDateTime) right);
            case Boolean bool -> bool.compareTo((Boolean) right);
            default -> throw new IllegalStateException("unexpected type " + left.getClass().getName());
        };
    }

    /** Not {@code String.compareTo}: it puts characters beyond U+FFFF before those from U+E000 on. */
    private static int compareCodePoints(String left, String right) {
        int length = Math.min(left.length(), right.length());
        int index = 0;
        while (index < length && left.charAt(index) == right.charAt(index)) {
            index++;
        }
        if (index == length) {
            return Integer.compare(left.length(), right.length());
        }
        char ofLeft = left.charAt(index);
        char ofRight = right.charAt(index);
        // One of a pair stands for a code point beyond all single ones.
        boolean leftIsPair = Character.isSurrogate(ofLeft);
        return leftIsPair == Character.isSurrogate(ofRight) ? Character.compare(ofLeft, ofRight) : leftIsPair ? 1 : -1;
    }
}
