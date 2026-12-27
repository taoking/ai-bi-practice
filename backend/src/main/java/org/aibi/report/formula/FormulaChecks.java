package org.aibi.report.formula;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.aibi.common.type.DataType;
import org.aibi.query.result.Aggregation;
import org.aibi.query.spec.SortDirection;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.report.formula.Expr.Binary;
import org.aibi.report.formula.Expr.Fn;
import org.aibi.report.formula.Expr.Negate;
import org.aibi.report.formula.Expr.Num;
import org.aibi.report.formula.Expr.Op;
import org.aibi.report.formula.Expr.Ref;
import org.aibi.report.template.Axis;
import org.aibi.report.template.Parents;
import org.aibi.report.template.ReportInvalidDetails;
import org.aibi.report.template.ReportInvalidReason;
import org.aibi.report.template.ReportProblem;
import org.aibi.report.template.ReportTemplate;
import org.aibi.report.template.ReportTemplate.Aggregate;
import org.aibi.report.template.ReportTemplate.Bound;
import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.ReportTemplate.Detail;
import org.aibi.report.template.ReportTemplate.Formula;
import org.aibi.report.template.ReportTemplate.Group;
import org.aibi.report.template.ReportTemplate.Source;
import org.aibi.report.template.ReportTemplate.Text;
import org.aibi.report.template.ReportTemplate.Value;
import org.aibi.report.template.TemplateParser;

/**
 * Steps 8 and 9 of the template checks: formulas referring to each other in a circle; then references that could mean
 * several copies, types, and sums that would come out wrong (openapi {@code ReportFormulaContent}, CR-008 §5.5, 架构
 * §2.15.11).
 *
 * <p>For every value two things are known along with its type, and both are passed on from formula to formula:
 * <ul>
 *   <li>summable: adding up its copies gives the same as calculating with the real totals. No for whatever is not known
 *       to be;</li>
 *   <li>never empty: needed because an empty side makes a sum of two empty, and {@code SUM} then skips the other side
 *       along with it.</li>
 * </ul>
 */
public final class FormulaChecks {

    /** How many cells a message names at most. */
    private static final int MAX_NAMED_PARTS = 5;

    /** @param type of the result */
    public record CheckedFormula(Cell cell, Expr expr, FormulaType type) {
    }

    /**
     * What is known about the value of a cell or of a part of a formula.
     *
     * @param gap why it is not summable, when the only reason is that something may be empty; otherwise {@code null}
     */
    private record Info(FormulaType type, boolean summable, boolean neverEmpty, Gap gap) {

        Info(FormulaType type, boolean summable, boolean neverEmpty) {
            this(type, summable, neverEmpty, null);
        }

        /** Whether it would be summable if nothing were empty. */
        boolean summableWhenFilled() {
            return summable || gap != null;
        }

        boolean neverEmptyWhenFilled() {
            return neverEmpty || gap != null && gap.fillsAll();
        }
    }

    /**
     * The parts of {@code +} and {@code -} in the formula of {@code cell} that may be empty.
     *
     * @param fillsAll whether the whole is never empty once they are filled; a product still is with its other factor
     */
    private record Gap(Cell cell, List<Expr> parts, boolean fillsAll) {
    }

    /** The functions that go from one copy to the others along an expanding cell. */
    private enum Walk {
        PREV_PERIOD, PREV_ROW, RUNNING;

        /** Whether it can go along {@code direction} at all. */
        boolean accepts(Cell direction) {
            return switch (this) {
                case PREV_PERIOD -> isPeriod(direction);
                case PREV_ROW -> !isPeriod(direction);
                case RUNNING -> !isPeriod(direction)
                        || ((Group) direction.content()).direction() != SortDirection.DESC;
            };
        }

        /** Whether a message can say how to write it: nothing else would be wrong with it then. */
        boolean accepts(Info referred) {
            return this != RUNNING || referred.type() == FormulaType.NUMBER && referred.summable();
        }

        String written(Cell referred, Cell direction, int periods) {
            return this + "(" + FormulaChecks.name(referred) + ", " + FormulaChecks.name(direction)
                    + (periods == 1 ? ")" : ", " + periods + ")");
        }
    }

    /** Ends the check of one formula: only its first problem is told. */
    @SuppressWarnings("serial")
    private static final class Refused extends RuntimeException {

        private final ReportProblem problem;

        Refused(ReportProblem problem) {
            super(null, null, false, false);
            this.problem = problem;
        }
    }

    private final Parents parents;
    private final Map<String, Integer> originalIndices;
    private final List<Cell> ordered;
    private final Map<String, Cell> cells;
    private final Map<String, Map<Long, DataType>> fieldTypes;
    /** The cells with a total, by what they add up. */
    private final Map<Aggregate, List<Cell>> totals = new HashMap<>();
    private final Map<String, Expr> formulas = new LinkedHashMap<>();
    /** Of cells that hold data, and of the formulas checked so far that have no problem. */
    private final Map<String, Info> infos = new HashMap<>();

    private FormulaChecks(ReportTemplate template, Parents parents, Map<Long, DatasetLookup.Dataset> datasets,
            Map<String, Integer> originalIndices) {
        this.parents = parents;
        this.originalIndices = originalIndices;
        this.ordered = template.cells().stream()
                .sorted(Comparator.comparingInt(Cell::row).thenComparingInt(Cell::column)).toList();
        this.cells = new HashMap<>(ordered.size() * 2);
        for (Cell cell : ordered) {
            cells.put(cell.id(), cell);
            if (cell.content() instanceof Aggregate aggregate) {
                totals.computeIfAbsent(aggregate, ignored -> new ArrayList<>()).add(cell);
            }
        }
        this.fieldTypes = new HashMap<>(template.sources().size() * 2);
        for (Source source : template.sources()) {
            Map<Long, DataType> types = new HashMap<>();
            for (DatasetLookup.Field field : datasets.get(source.datasetId()).fields()) {
                types.put(field.id(), field.dataType());
            }
            fieldTypes.put(source.id(), types);
        }
    }

    /**
     * @param template        that has passed steps 1 to 7
     * @param originalIndices cell ID → index in {@code cells[]} as sent by the client
     * @return every formula, each after all those it refers to: the order to calculate them in
     * @throws org.aibi.common.error.ApiException 422 {@code REPORT_INVALID}
     */
    public static List<CheckedFormula> check(ReportTemplate template, Parents parents,
            Map<Long, DatasetLookup.Dataset> datasets, Map<String, Integer> originalIndices) {
        if (template.cells().stream().noneMatch(cell -> cell.content() instanceof Formula)) {
            return List.of();
        }
        return new FormulaChecks(template, parents, datasets, originalIndices).run();
    }

    private List<CheckedFormula> run() {
        for (Cell cell : ordered) {
            if (cell.content() instanceof Formula formula) {
                formulas.put(cell.id(), FormulaParser.parse(formula.expression(), this::name).expr());
            }
        }
        // What each formula refers to first in its text comes first.
        Map<String, Set<String>> references = new LinkedHashMap<>();
        formulas.forEach((cellId, expr) -> {
            Set<String> referred = new LinkedHashSet<>();
            collectReferences(expr, referred);
            referred.retainAll(formulas.keySet());
            references.put(cellId, referred);
        });

        List<List<String>> components = components(references);
        refuseCycles(components, references);

        Map<String, ReportProblem> problems = new HashMap<>();
        Set<String> withoutInfo = new HashSet<>();
        List<CheckedFormula> checked = new ArrayList<>(formulas.size());
        for (List<String> component : components) {
            Cell cell = cells.get(component.getFirst());
            if (references.get(cell.id()).stream().anyMatch(withoutInfo::contains)) {
                withoutInfo.add(cell.id());
                continue;
            }
            Expr expr = formulas.get(cell.id());
            try {
                Info info = infoOf(cell, expr);
                infos.put(cell.id(), info);
                checked.add(new CheckedFormula(cell, expr, info.type()));
            } catch (Refused e) {
                problems.put(cell.id(), e.problem);
                withoutInfo.add(cell.id());
            }
        }
        refuse(problems);
        return List.copyOf(checked);
    }

    private void refuse(Map<String, ReportProblem> problems) {
        if (!problems.isEmpty()) {
            throw ReportInvalidDetails.exception(
                    ordered.stream().map(cell -> problems.get(cell.id())).filter(Objects::nonNull).toList());
        }
    }

    // ---- step 8 ------------------------------------------------------------------------------------

    /** The cells whose values it needs. A direction is none: it expands, so it is no formula. */
    static void collectReferences(Expr expr, Set<String> into) {
        switch (expr) {
            case Num ignored -> { }
            case Expr.Text ignored -> { }
            case Ref ref -> into.add(ref.cellId());
            case Expr.Aggregate aggregate -> into.add(aggregate.cellId());
            case Expr.PrevPeriod prev -> into.add(prev.cellId());
            case Expr.PrevRow prev -> into.add(prev.cellId());
            case Expr.Running running -> into.add(running.cellId());
            case Negate negate -> collectReferences(negate.operand(), into);
            case Binary binary -> {
                collectReferences(binary.left(), into);
                collectReferences(binary.right(), into);
            }
            case Expr.If condition -> {
                collectReferences(condition.condition(), into);
                collectReferences(condition.then(), into);
                collectReferences(condition.otherwise(), into);
            }
            case Expr.IfNull ifNull -> {
                collectReferences(ifNull.value(), into);
                collectReferences(ifNull.fallback(), into);
            }
            case Expr.IsNull isNull -> collectReferences(isNull.value(), into);
            case Expr.Round round -> collectReferences(round.value(), into);
            case Expr.Abs abs -> collectReferences(abs.value(), into);
        }
    }

    private void refuseCycles(List<List<String>> components, Map<String, Set<String>> references) {
        Map<String, ReportProblem> problems = new HashMap<>();
        for (List<String> component : components) {
            Set<String> circle = new HashSet<>(component);
            for (String cellId : component) {
                // One formula alone is in a circle only when it refers to itself.
                references.get(cellId).stream().filter(circle::contains).findFirst().ifPresent(next -> {
                    Cell cell = cells.get(cellId);
                    problems.put(cellId, problem(cell, next, ReportInvalidReason.FORMULA_CYCLE, next.equals(cellId)
                            ? "引用了自己，请改用其他格子"
                            : "引用的 " + name(next) + " 又用到了 " + name(cellId) + "，形成循环引用，请修改其中一个公式"));
                });
            }
        }
        refuse(problems);
    }

    /** @param referred what comes next to look at */
    private record Visit(String cellId, Iterator<String> referred) {
    }

    /**
     * The strongly connected components, each after those it refers to (Tarjan's algorithm). With a stack of its own: a
     * chain can be as long as there are cells.
     */
    private static List<List<String>> components(Map<String, Set<String>> references) {
        List<List<String>> components = new ArrayList<>();
        Map<String, Integer> index = new HashMap<>();
        Map<String, Integer> lowest = new HashMap<>();
        Deque<String> open = new ArrayDeque<>();
        Set<String> isOpen = new HashSet<>();
        Deque<Visit> visits = new ArrayDeque<>();
        for (String root : references.keySet()) {
            String enter = index.containsKey(root) ? null : root;
            while (enter != null || !visits.isEmpty()) {
                if (enter != null) {
                    index.put(enter, index.size());
                    lowest.put(enter, index.get(enter));
                    open.push(enter);
                    isOpen.add(enter);
                    visits.push(new Visit(enter, references.get(enter).iterator()));
                    enter = null;
                }
                Visit visit = visits.element();
                if (visit.referred().hasNext()) {
                    String referred = visit.referred().next();
                    if (!index.containsKey(referred)) {
                        enter = referred;
                    } else if (isOpen.contains(referred)) {
                        lowest.merge(visit.cellId(), index.get(referred), Math::min);
                    }
                    continue;
                }
                visits.pop();
                if (!visits.isEmpty()) {
                    lowest.merge(visits.element().cellId(), lowest.get(visit.cellId()), Math::min);
                }
                if (lowest.get(visit.cellId()).equals(index.get(visit.cellId()))) {
                    List<String> component = new ArrayList<>();
                    String member;
                    do {
                        member = open.pop();
                        isOpen.remove(member);
                        component.add(member);
                    } while (!member.equals(visit.cellId()));
                    components.add(component);
                }
            }
        }
        return components;
    }

    // ---- step 9: what is known about a value -------------------------------------------------------

    /** Of a cell that is no text and no formula with a problem. */
    private Info infoOf(Cell cell) {
        return infos.computeIfAbsent(cell.id(), ignored -> switch (cell.content()) {
            case Aggregate aggregate -> new Info(FormulaType.of(aggregate.aggregation().resultType(fieldType(aggregate))),
                    aggregate.aggregation() == Aggregation.SUM || aggregate.aggregation() == Aggregation.COUNT,
                    aggregate.aggregation() == Aggregation.COUNT
                            || aggregate.aggregation() == Aggregation.COUNT_DISTINCT);
            case Detail detail -> new Info(FormulaType.of(fieldType(detail)), true, false);
            case Value value -> new Info(FormulaType.of(fieldType(value)), isUnderDetail(cell), false);
            case Group group -> new Info(group.timeGrain() != null ? FormulaType.DATE
                    : FormulaType.of(fieldType(group)), false, false);
            case Text ignored2 -> throw new IllegalStateException("a text has no value in a formula: " + cell.id());
            case Formula ignored2 -> throw new IllegalStateException("not checked yet: " + cell.id());
        });
    }

    private DataType fieldType(Bound bound) {
        return fieldTypes.get(bound.sourceId()).get(bound.fieldId());
    }

    /** From the inside out and from left to right; the first problem ends it. */
    private Info infoOf(Cell cell, Expr expr) {
        return switch (expr) {
            case Num ignored -> new Info(FormulaType.NUMBER, false, true);
            case Expr.Text ignored -> new Info(FormulaType.TEXT, false, true);
            case Ref ref -> infoOfReference(cell, ref);
            case Negate negate -> {
                Info operand = infoOf(cell, negate.operand());
                requireNumber(cell, "负号", negate.operand(), operand);
                yield operand;
            }
            case Binary binary -> binary.op().isComparison() ? infoOfComparison(cell, binary)
                    : infoOfArithmetic(cell, binary);
            case Expr.Aggregate aggregate -> infoOfAggregate(cell, aggregate);
            case Expr.PrevPeriod prev -> {
                Cell referred = requireOneCopy(cell, prev.cellId(), Walk.PREV_PERIOD);
                Cell direction = direction(cell, Walk.PREV_PERIOD, referred, prev.directionId(), prev.periods());
                if (!isPeriod(direction)) {
                    throw refused(cell, direction.id(), ReportInvalidReason.PERIOD_REQUIRED, "PREV_PERIOD 要沿着日期分组往前找，"
                            + name(direction) + " 不是带时间粒度的日期分组，要取上一行请改用 "
                            + Walk.PREV_ROW.written(referred, direction, 1));
                }
                yield new Info(infoOf(referred).type(), false, false);
            }
            case Expr.PrevRow prev -> {
                Cell referred = requireOneCopy(cell, prev.cellId(), Walk.PREV_ROW);
                Cell direction = direction(cell, Walk.PREV_ROW, referred, prev.directionId(), 1);
                if (isPeriod(direction)) {
                    throw refused(cell, direction.id(), ReportInvalidReason.USE_PREV_PERIOD, name(direction)
                            + " 是日期分组，中间缺一期时上一行不是上一期，请改用 "
                            + Walk.PREV_PERIOD.written(referred, direction, 1));
                }
                yield new Info(infoOf(referred).type(), false, false);
            }
            case Expr.Running running -> infoOfRunning(cell, running);
            case Expr.If condition -> infoOfIf(cell, condition);
            case Expr.IfNull ifNull -> infoOfIfNull(cell, ifNull);
            case Expr.IsNull isNull -> {
                infoOf(cell, isNull.value());
                yield new Info(FormulaType.BOOLEAN, false, true);
            }
            case Expr.Round round -> infoOfNumberFunction(cell, "ROUND", round.value());
            case Expr.Abs abs -> infoOfNumberFunction(cell, "ABS", abs.value());
        };
    }

    private Info infoOfReference(Cell cell, Ref ref) {
        Cell referred = requireOneCopy(cell, ref.cellId(), null);
        Info info = infoOf(referred);
        // A coarser cell is repeated in every copy of this one: adding those up counts it several times.
        return isWithin(cell, referred) ? info : new Info(info.type(), false, info.neverEmpty());
    }

    private Info infoOfArithmetic(Cell cell, Binary binary) {
        Info left = infoOf(cell, binary.left());
        Info right = infoOf(cell, binary.right());
        requireNumber(cell, binary.op().symbol(), binary.left(), left);
        requireNumber(cell, binary.op().symbol(), binary.right(), right);
        boolean neverEmpty = left.neverEmpty() && right.neverEmpty();
        return switch (binary.op()) {
            case ADD, SUBTRACT -> {
                boolean whenFilled = left.summableWhenFilled() && right.summableWhenFilled();
                boolean summable = left.summable() && right.summable() && neverEmpty;
                yield new Info(FormulaType.NUMBER, summable, neverEmpty,
                        whenFilled && !summable ? gapOfSides(cell, binary, left, right) : null);
            }
            case MULTIPLY -> {
                if (isConstant(binary.right())) {
                    yield left;
                }
                if (isConstant(binary.left())) {
                    yield right;
                }
                // Row by row like SUM(x * y) in SQL; of totals the product is not the total of the products.
                if (!isUnderDetail(cell) || !left.summableWhenFilled() || !right.summableWhenFilled()) {
                    yield new Info(FormulaType.NUMBER, false, neverEmpty);
                }
                yield new Info(FormulaType.NUMBER, left.summable() && right.summable(), neverEmpty,
                        gapOfFactors(cell, left, right));
            }
            case DIVIDE -> isConstant(binary.right()) && !isZero(binary.right()) ? left
                    : new Info(FormulaType.NUMBER, false, false);
            default -> throw new IllegalStateException("not arithmetic: " + binary.op());
        };
    }

    /** What to fill so that the {@code +} or {@code -} becomes summable; something is, or it would be already. */
    private static Gap gapOfSides(Cell cell, Binary binary, Info left, Info right) {
        List<Expr> parts = new ArrayList<>();
        // Not told apart by what is known about them: that can be the same.
        for (boolean isLeft : new boolean[] {true, false}) {
            Info side = isLeft ? left : right;
            if (side.gap() != null && side.gap().cell() != cell) {
                // Another formula has to be changed first.
                return side.gap();
            }
            if (side.gap() != null) {
                parts.addAll(side.gap().parts());
            }
            if (!side.neverEmptyWhenFilled()) {
                parts.add(isLeft ? binary.left() : binary.right());
            }
        }
        return new Gap(cell, List.copyOf(parts), true);
    }

    /** A product becomes summable only when both factors do. */
    private static Gap gapOfFactors(Cell cell, Info left, Info right) {
        List<Expr> parts = new ArrayList<>();
        for (Gap gap : new Gap[] {left.gap(), right.gap()}) {
            if (gap != null && gap.cell() != cell) {
                return gap;
            }
            if (gap != null) {
                parts.addAll(gap.parts());
            }
        }
        return parts.isEmpty() ? null
                : new Gap(cell, List.copyOf(parts), left.neverEmptyWhenFilled() && right.neverEmptyWhenFilled());
    }

    private Info infoOfComparison(Cell cell, Binary binary) {
        Info left = infoOf(cell, binary.left());
        Info right = infoOf(cell, binary.right());
        String symbol = binary.op().symbol();
        requireSameType(cell, "“" + symbol + "”的两边", binary.left(), left, binary.right(), right);
        if (left.type() == FormulaType.BOOLEAN && binary.op() != Op.EQ && binary.op() != Op.NE) {
            throw refused(cell, referredBy(binary.left(), binary.right()), ReportInvalidReason.TYPE_MISMATCH,
                    "布尔值只能用 = 和 <> 比较，不能用 " + symbol);
        }
        return new Info(FormulaType.BOOLEAN, false, left.neverEmpty() && right.neverEmpty());
    }

    private Info infoOfAggregate(Cell cell, Expr.Aggregate aggregate) {
        Fn fn = aggregate.fn();
        Cell referred = requireValue(cell, aggregate.cellId());
        String name = name(referred);
        Info info = infoOf(referred);
        FormulaType type = info.type();
        boolean accepted = switch (fn) {
            case SUM, AVG -> type == FormulaType.NUMBER;
            case MIN, MAX -> type == FormulaType.NUMBER || type == FormulaType.DATE || type == FormulaType.DATETIME;
            case COUNT -> true;
        };
        boolean once = isWithin(referred, null);
        if (once || !aggregate.all() && isWithin(referred, cell)) {
            // Only what could be saved; and the number of a value is not the value.
            String fix = once ? accepted && fn != Fn.COUNT ? "，请直接写 " + name : ""
                    : accepted && (fn != Fn.SUM && fn != Fn.AVG || info.summable())
                            ? "，是不是要写 " + fn + "(" + name + ", ALL)" : "";
            throw refused(cell, referred.id(), ReportInvalidReason.ONLY_ONE_COPY,
                    name + (once ? " 在整张表里" : " 在这里") + "只有一份，不用汇总" + fix);
        }
        if (!accepted) {
            throw refused(cell, referred.id(), ReportInvalidReason.TYPE_MISMATCH, fn + " 只能用在"
                    + (fn == Fn.SUM || fn == Fn.AVG ? "数字" : "数字和日期") + "上，" + name + " 是" + type.label());
        }
        if (fn == Fn.SUM || fn == Fn.AVG) {
            requireSummable(cell, referred, info, fn == Fn.SUM, aggregate.all());
        }
        // Every copy of the referred cell belongs to one copy of this one.
        boolean parts = !aggregate.all() && isWithin(cell, referred);
        return switch (fn) {
            case SUM -> new Info(FormulaType.NUMBER, parts, false);
            case COUNT -> new Info(FormulaType.NUMBER, parts, true);
            case AVG -> new Info(FormulaType.NUMBER, false, false);
            case MIN, MAX -> new Info(type, false, false);
        };
    }

    private Info infoOfRunning(Cell cell, Expr.Running running) {
        Cell referred = requireOneCopy(cell, running.cellId(), Walk.RUNNING);
        Cell direction = direction(cell, Walk.RUNNING, referred, running.directionId(), 1);
        if (!Walk.RUNNING.accepts(direction)) {
            throw refused(cell, direction.id(), ReportInvalidReason.RUNNING_DESC, name(direction)
                    + " 是降序的日期分组，会从最近的一期往回累计，请把它改成升序");
        }
        Info info = infoOf(referred);
        if (info.type() != FormulaType.NUMBER) {
            throw refused(cell, referred.id(), ReportInvalidReason.TYPE_MISMATCH,
                    "RUNNING 只能用在数字上，" + name(referred) + " 是" + info.type().label());
        }
        requireSummable(cell, referred, info, false, false);
        return new Info(FormulaType.NUMBER, false, false);
    }

    private Info infoOfIf(Cell cell, Expr.If expr) {
        Info condition = infoOf(cell, expr.condition());
        Info then = infoOf(cell, expr.then());
        Info otherwise = infoOf(cell, expr.otherwise());
        if (condition.type() != FormulaType.BOOLEAN) {
            throw refused(cell, referredBy(expr.condition()), ReportInvalidReason.TYPE_MISMATCH,
                    "IF 的条件要写成比较或 ISNULL，现在是" + condition.type().label());
        }
        requireSameType(cell, "IF 的两个结果", expr.then(), then, expr.otherwise(), otherwise);
        return new Info(then.type(), false, condition.neverEmpty() && then.neverEmpty() && otherwise.neverEmpty());
    }

    private Info infoOfIfNull(Cell cell, Expr.IfNull expr) {
        Info value = infoOf(cell, expr.value());
        Info fallback = infoOf(cell, expr.fallback());
        requireSameType(cell, "IFNULL 的两个参数", expr.value(), value, expr.fallback(), fallback);
        return isZero(expr.fallback()) ? new Info(value.type(), value.summable(), true, value.gap())
                : new Info(value.type(), false, value.neverEmpty() || fallback.neverEmpty());
    }

    private Info infoOfNumberFunction(Cell cell, String function, Expr parameter) {
        Info info = infoOf(cell, parameter);
        requireNumber(cell, function, parameter, info);
        return new Info(FormulaType.NUMBER, false, info.neverEmpty());
    }

    /** A number as written, with or without a minus sign; {@code 1 + 1} is none. */
    private static boolean isConstant(Expr expr) {
        return expr instanceof Num || expr instanceof Negate negate && isConstant(negate.operand());
    }

    private static boolean isZero(Expr expr) {
        return expr instanceof Num num ? num.value().signum() == 0
                : expr instanceof Negate negate && isZero(negate.operand());
    }

    // ---- step 9: copies ----------------------------------------------------------------------------

    /**
     * Whether all anchors of {@code cell} are anchors of {@code other} too, so that a copy of {@code other} belongs to
     * exactly one copy of {@code cell}.
     *
     * @param other {@code null} for a cell without anchors
     */
    private boolean isWithin(Cell cell, Cell other) {
        for (Axis axis : Axis.values()) {
            Cell innermost = innermost(axis, cell);
            // The anchors further out are its parents, so they follow.
            if (innermost != null && (other == null || parents.anchors(axis, other.id()).stream()
                    .noneMatch(anchor -> anchor.id().equals(innermost.id())))) {
                return false;
            }
        }
        return true;
    }

    /** The innermost anchor, the cell itself when it expands; {@code null} without any. */
    private Cell innermost(Axis axis, Cell cell) {
        List<Cell> anchors = parents.anchors(axis, cell.id());
        return anchors.isEmpty() ? null : anchors.getLast();
    }

    /** The innermost anchor that the copies of both belong to; {@code null} without any. */
    private Cell innermostOfBoth(Axis axis, Cell cell, Cell other) {
        List<Cell> anchors = parents.anchors(axis, cell.id());
        List<Cell> ofOther = parents.anchors(axis, other.id());
        Cell innermost = null;
        // Each anchor has one parent, so those they share are the outermost ones.
        for (int i = 0; i < Math.min(anchors.size(), ofOther.size()) && isSame(anchors.get(i), ofOther.get(i)); i++) {
            innermost = anchors.get(i);
        }
        return innermost;
    }

    private static boolean isSame(Cell cell, Cell other) {
        return cell == null || other == null ? cell == other : cell.id().equals(other.id());
    }

    private boolean isUnderDetail(Cell cell) {
        return parents.anchors(Axis.ROWS, cell.id()).stream()
                .anyMatch(anchor -> !anchor.id().equals(cell.id()) && anchor.content() instanceof Detail);
    }

    private static boolean isPeriod(Cell cell) {
        return cell.content() instanceof Group group && group.timeGrain() != null;
    }

    private Cell requireValue(Cell cell, String referredId) {
        Cell referred = cells.get(referredId);
        if (referred.content() instanceof Text) {
            throw refused(cell, referredId, ReportInvalidReason.TYPE_MISMATCH,
                    "公式不能引用文字格 " + name(referred) + "，请改用有数据的格子");
        }
        return referred;
    }

    /** @param walk whose first parameter it is, {@code null} for a plain reference */
    private Cell requireOneCopy(Cell cell, String referredId, Walk walk) {
        Cell referred = requireValue(cell, referredId);
        if (!isWithin(referred, cell)) {
            throw refused(cell, referredId, ReportInvalidReason.REFERENCE_AMBIGUOUS, "这里 " + name(referred) + " 可能有多份，"
                    + (walk == null ? insteadOf(referred, cell) : insteadOf(referred, cell, walk)));
        }
        return referred;
    }

    private String insteadOf(Cell referred, Cell cell) {
        Info info = infoOf(referred);
        List<Cell> parentsOfTotal = parentsOfTotal(cell);
        return "请" + (info.summable() && info.type() == FormulaType.NUMBER ? "改用 SUM(" + name(referred) + ")，或" : "")
                + "改为引用" + (parentsOfTotal.isEmpty() ? "没有父格" : "父格是 " + names(parentsOfTotal, "、") + " ") + "的汇总格";
    }

    /** No {@code SUM}: the first parameter has to be a cell. The total cell has to expand along with something. */
    private String insteadOf(Cell referred, Cell cell, Walk walk) {
        List<Cell> parentsOfTotal = parentsOfTotal(cell);
        List<Cell> directions = parentsOfTotal.stream().filter(walk::accepts).toList();
        if (directions.isEmpty() || !walk.accepts(infoOf(referred))) {
            return walk + " 的第一个参数在这里只能有一份";
        }
        return "请改为引用父格是 " + names(parentsOfTotal, "、") + " 的汇总格"
                + (parentsOfTotal.size() == 1 ? "" : "，方向写 " + names(directions, " 或 "));
    }

    /** What a total cell needs as parents to have one copy in {@code cell}; a detail row has no totals. */
    private List<Cell> parentsOfTotal(Cell cell) {
        List<Cell> parentsOfTotal = new ArrayList<>();
        for (Axis axis : Axis.values()) {
            parents.anchors(axis, cell.id()).stream().filter(anchor -> !(anchor.content() instanceof Detail))
                    .reduce((outer, inner) -> inner).ifPresent(parentsOfTotal::add);
        }
        return parentsOfTotal;
    }

    /** The expanding cell along which {@code walk} goes. */
    private Cell direction(Cell cell, Walk walk, Cell referred, String directionId, int periods) {
        String name = name(referred);
        List<Cell> candidates = Stream.of(innermost(Axis.COLUMNS, referred), innermost(Axis.ROWS, referred))
                .filter(Objects::nonNull).toList();
        if (candidates.isEmpty()) {
            throw refused(cell, referred.id(), ReportInvalidReason.DIRECTION_INVALID,
                    name + " 不随任何格子展开，只有一份，没有上一份，也不能累计");
        }
        if (directionId == null && candidates.size() == 1) {
            return candidates.getFirst();
        }
        for (Cell candidate : candidates) {
            if (candidate.id().equals(directionId)) {
                return candidate;
            }
        }
        List<Cell> usable = walk.accepts(infoOf(referred)) ? candidates.stream().filter(walk::accepts).toList()
                : List.of();
        if (directionId == null) {
            throw refused(cell, referred.id(), ReportInvalidReason.DIRECTION_REQUIRED, name + " 既向下又向右展开，请写明沿哪个方向"
                    + (usable.isEmpty() ? "" : "，如 " + usable.stream()
                            .map(candidate -> walk.written(referred, candidate, periods))
                            .collect(Collectors.joining(" 或 "))));
        }
        throw refused(cell, directionId, ReportInvalidReason.DIRECTION_INVALID, name + " 不能沿 " + name(directionId)
                + " 的方向找，" + (usable.isEmpty() ? "它随 " + names(candidates, "、") + " 展开"
                        : "方向只能是 " + names(usable, " 或 ")));
    }

    // ---- step 9: types and sums --------------------------------------------------------------------

    private void requireNumber(Cell cell, String operation, Expr operand, Info info) {
        if (info.type() != FormulaType.NUMBER) {
            throw refused(cell, referredBy(operand), ReportInvalidReason.TYPE_MISMATCH, "“" + operation + "”只能用在数字上，"
                    + (operand instanceof Ref ref ? name(ref.cellId()) + " " : "现在") + "是" + info.type().label());
        }
    }

    private void requireSameType(Cell cell, String what, Expr first, Info firstInfo, Expr second, Info secondInfo) {
        if (firstInfo.type() != secondInfo.type()) {
            throw refused(cell, referredBy(first, second), ReportInvalidReason.TYPE_MISMATCH, what
                    + "类型要相同，现在一个是" + firstInfo.type().label() + "，一个是" + secondInfo.type().label());
        }
    }

    /** The first of them that is a cell and nothing else, or {@code null}. */
    private static String referredBy(Expr... candidates) {
        for (Expr candidate : candidates) {
            if (candidate instanceof Ref ref) {
                return ref.cellId();
            }
        }
        return null;
    }

    /**
     * @param isTotal whether it is a plain total, which a total cell could give as well
     * @param ofAll   over the whole report
     */
    private void requireSummable(Cell cell, Cell referred, Info info, boolean isTotal, boolean ofAll) {
        if (info.summable()) {
            return;
        }
        if (info.gap() == null) {
            throw refused(cell, referred.id(), ReportInvalidReason.NOT_SUMMABLE,
                    name(referred) + " 不能按行相加，加起来不等于真实的合计，请改用汇总格");
        }
        Gap gap = info.gap();
        List<String> names = gap.parts().stream().map(this::nameOfPart).distinct().toList();
        boolean named = names.size() <= MAX_NAMED_PARTS && names.stream().allMatch(Objects::nonNull);
        String fix = named
                ? "请把 " + name(gap.cell()) + " 里的 " + String.join("、", names) + " 改成 "
                        + String.join("、", names.stream().map(name -> "IFNULL(" + name + ", 0)").toList())
                : "请在 " + name(gap.cell()) + " 里给加减的每一边补上 IFNULL(…, 0)";
        List<String> totals = isTotal ? totalsFor(referred, ofAll ? null : cell) : List.of();
        throw refused(cell, referred.id(), ReportInvalidReason.NOT_SUMMABLE, name(gap.cell()) + " 里"
                + (named ? " " + String.join("、", names) + " " : "加减的一边") + "可能没有数据，相加时会漏掉整行。" + fix
                + (totals.isEmpty() ? "" : "，或直接用合计格 " + String.join("、", totals) + " 计算"));
    }

    /** {@code C3} or {@code SUM(C3)}; {@code null} for anything longer. */
    private String nameOfPart(Expr part) {
        return switch (part) {
            case Ref ref -> name(ref.cellId());
            case Expr.Aggregate aggregate -> aggregate.fn() + "(" + name(aggregate.cellId())
                    + (aggregate.all() ? ", ALL)" : ")");
            default -> null;
        };
    }

    /**
     * The cells that already have the totals of all that the formula of {@code referred} adds up, over the same copies as
     * {@code SUM} of it in {@code cell}: those in the same copy of every anchor both have. None when one is missing (as for
     * another formula), there are too many to name, or the formula does not simply add up.
     *
     * @param cell {@code null} for the totals of the whole report
     */
    private List<String> totalsFor(Cell referred, Cell cell) {
        Set<String> added = new LinkedHashSet<>();
        if (!collectAdded(formulas.get(referred.id()), added)) {
            return List.of();
        }
        Cell down = cell == null ? null : innermostOfBoth(Axis.ROWS, cell, referred);
        Cell right = cell == null ? null : innermostOfBoth(Axis.COLUMNS, cell, referred);
        Set<String> names = new LinkedHashSet<>();
        for (String cellId : added) {
            Cell total = totalOf(cells.get(cellId), down, right);
            if (total == null) {
                return List.of();
            }
            names.add(name(total));
        }
        return List.copyOf(names);
    }

    /**
     * @return whether it does nothing but add up cells, or their sums, times something constant; and not more of them than
     *         a message names
     */
    private static boolean collectAdded(Expr expr, Set<String> into) {
        return switch (expr) {
            case Num ignored -> true;
            case Ref ref -> {
                into.add(ref.cellId());
                yield into.size() <= MAX_NAMED_PARTS;
            }
            case Expr.Aggregate aggregate when aggregate.fn() == Fn.SUM && !aggregate.all() -> {
                into.add(aggregate.cellId());
                yield into.size() <= MAX_NAMED_PARTS;
            }
            case Negate negate -> collectAdded(negate.operand(), into);
            case Expr.IfNull ifNull -> isZero(ifNull.fallback()) && collectAdded(ifNull.value(), into);
            case Binary binary -> switch (binary.op()) {
                case ADD, SUBTRACT -> collectAdded(binary.left(), into) && collectAdded(binary.right(), into);
                case MULTIPLY, DIVIDE -> (isConstant(binary.left()) || isConstant(binary.right()))
                        && collectAdded(binary.left(), into) && collectAdded(binary.right(), into);
                default -> false;
            };
            default -> false;
        };
    }

    /** The one with exactly these innermost anchors, {@code null} for none along that axis. */
    private Cell totalOf(Cell part, Cell down, Cell right) {
        if (!(part.content() instanceof Bound bound)) {
            return null;
        }
        Aggregation aggregation = bound instanceof Aggregate aggregate ? aggregate.aggregation() : Aggregation.SUM;
        return totals.getOrDefault(new Aggregate(bound.sourceId(), bound.fieldId(), aggregation), List.of()).stream()
                .filter(total -> isSame(innermost(Axis.ROWS, total), down)
                        && isSame(innermost(Axis.COLUMNS, total), right))
                .findFirst().orElse(null);
    }

    // ---- problems ----------------------------------------------------------------------------------

    private String name(String cellId) {
        Cell cell = cells.get(cellId);
        return cell == null ? null : name(cell);
    }

    private static String names(List<Cell> cells, String separator) {
        return cells.stream().map(FormulaChecks::name).collect(Collectors.joining(separator));
    }

    private static String name(Cell cell) {
        return TemplateParser.cellName(cell.row(), cell.column());
    }

    private Refused refused(Cell cell, String relatedCellId, ReportInvalidReason reason, String message) {
        return new Refused(problem(cell, relatedCellId, reason, message));
    }

    private ReportProblem problem(Cell cell, String relatedCellId, ReportInvalidReason reason, String message) {
        return new ReportProblem("cells[" + originalIndices.get(cell.id()) + "].content.expression", cell.id(),
                relatedCellId, null, reason, name(cell) + "：" + message);
    }
}
