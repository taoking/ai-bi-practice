package org.aibi.report.formula;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.aibi.common.error.ApiException;
import org.aibi.query.result.Aggregation;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.report.template.Parents;
import org.aibi.report.template.ReportInvalidDetails;
import org.aibi.report.template.ReportInvalidReason;
import org.aibi.report.template.ReportProblem;
import org.aibi.report.template.ReportTemplate;
import org.aibi.report.template.ReportTemplate.Aggregate;
import org.aibi.report.template.ReportTemplate.Bound;
import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.Templates;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.node.ObjectNode;

/**
 * Whatever a message says to write instead can be saved: every function with every cell and direction at every place of
 * the {@link FormulaTemplates}, and every sum of a sum of two.
 */
class FormulaHintsTest {

    private static final Map<Long, DatasetLookup.Dataset> DATASETS = Templates.fixtureDatasets();
    private static final Pattern CALL = Pattern.compile("(?:SUM|AVG|COUNT|MIN|MAX|PREV_PERIOD|PREV_ROW|RUNNING)\\([^)]*\\)");
    private static final Pattern DIRECTIONS = Pattern.compile("方向只能是 (.+)$");
    private static final Pattern DIRECTLY = Pattern.compile("请直接写 (\\w+)$");
    private static final Pattern TOTAL_CELL = Pattern.compile("引用(?:没有父格|父格是 (.+?) )的汇总格(?:，方向写 (.+))?$");
    private static final Pattern FILL = Pattern.compile("请把 (\\w+) 里的 (.+?) 改成 ");
    private static final Pattern TOTALS = Pattern.compile("或直接用合计格 (.+) 计算$");

    private record Kind(Function<String[], ObjectNode> template, List<String> places) {
    }

    private static final List<Kind> KINDS = List.of(
            new Kind(FormulaTemplates::twoLevels, List.of("E3", "E4", "E5")),
            new Kind(FormulaTemplates::twoBlocks, List.of("E3", "E5", "E7")),
            new Kind(FormulaTemplates::crosstab, List.of("D4", "F4", "D5", "G5")),
            new Kind(formulas -> FormulaChecksTest.descending(FormulaTemplates.crosstab(formulas), "C2"),
                    List.of("D4", "F4", "D5", "G5")),
            new Kind(FormulaTemplates::detailRows, List.of("E2", "E3")),
            new Kind(FormulaTemplates::types, List.of("G1", "B9")));

    @Test
    void oneFunction() {
        Map<String, Integer> applied = new TreeMap<>();
        Map<ReportInvalidReason, Integer> reasons = new EnumMap<>(ReportInvalidReason.class);
        for (Kind kind : KINDS) {
            List<String> cells = FormulaTemplates.cellNames(kind.template().apply(new String[0]));
            for (String place : kind.places()) {
                for (String formula : calls(cells)) {
                    ReportProblem problem = problem(kind.template().apply(new String[] {place, formula}));
                    if (problem == null) {
                        continue;
                    }
                    reasons.merge(problem.reason(), 1, Integer::sum);
                    ObjectNode template = kind.template().apply(new String[] {place, formula});
                    alternatives(template, formula, problem.message()).forEach((alternative, hint) -> {
                        ReportProblem next = problem(kind.template().apply(new String[] {place, alternative}));
                        assertThat(next).as("%s in %s, refused with %s, then %s", formula, place, problem.message(),
                                alternative).isNull();
                        applied.merge(hint, 1, Integer::sum);
                    });
                }
            }
        }

        assertThat(applied).as("%s", reasons).containsOnlyKeys("call", "direction", "directly", "total cell");
        assertThat(reasons).containsKeys(ReportInvalidReason.REFERENCE_AMBIGUOUS, ReportInvalidReason.ONLY_ONE_COPY,
                ReportInvalidReason.DIRECTION_REQUIRED, ReportInvalidReason.DIRECTION_INVALID,
                ReportInvalidReason.PERIOD_REQUIRED, ReportInvalidReason.USE_PREV_PERIOD,
                ReportInvalidReason.RUNNING_DESC, ReportInvalidReason.TYPE_MISMATCH, ReportInvalidReason.NOT_SUMMABLE);
    }

    private static List<String> calls(List<String> cells) {
        List<String> calls = new ArrayList<>(cells);
        for (String cell : cells) {
            for (String function : List.of("SUM", "AVG", "COUNT", "MIN", "MAX")) {
                calls.add(function + "(" + cell + ")");
                calls.add(function + "(" + cell + ", ALL)");
            }
            for (String function : List.of("PREV_PERIOD", "PREV_ROW", "RUNNING")) {
                calls.add(function + "(" + cell + ")");
                cells.forEach(direction -> calls.add(function + "(" + cell + ", " + direction + ")"));
            }
            calls.add("PREV_PERIOD(" + cell + ", 12)");
            cells.forEach(direction -> calls.add("PREV_PERIOD(" + cell + ", " + direction + ", 12)"));
        }
        return calls;
    }

    /** What the message says to write in place of the formula, with the kind of the hint. */
    private static Map<String, String> alternatives(ObjectNode template, String formula, String message) {
        Map<String, String> alternatives = new TreeMap<>();
        CALL.matcher(message).results().forEach(call -> alternatives.put(call.group(), "call"));
        Matcher directly = DIRECTLY.matcher(message);
        if (directly.find()) {
            alternatives.put(directly.group(1), "directly");
        }
        Matcher directions = DIRECTIONS.matcher(message);
        if (directions.find()) {
            for (String direction : directions.group(1).split(" 或 ")) {
                alternatives.put(formula.replaceFirst(", \\w+", ", " + direction), "direction");
            }
        }
        Matcher totalCell = TOTAL_CELL.matcher(message);
        if (totalCell.find()) {
            Set<String> innermost = totalCell.group(1) == null ? Set.of() : Set.of(totalCell.group(1).split("、"));
            String directionsOfTotal = totalCell.group(2);
            for (String total : totalCells(template, innermost)) {
                String other = formula.replaceFirst("\\b[A-Z][0-9]+\\b", total);
                if (directionsOfTotal == null) {
                    // One written before belongs to the cell written before.
                    alternatives.put(other.replaceFirst(", [A-Z][0-9]+", ""), "total cell");
                } else {
                    for (String direction : directionsOfTotal.split(" 或 ")) {
                        alternatives.put(other.replaceFirst("(, [A-Z][0-9]+)?(, 12)?\\)", ", " + direction + "$2)"),
                                "total cell");
                    }
                }
            }
        }
        return alternatives;
    }

    /** The cells with a {@code SUM} and exactly these innermost anchors. */
    private static List<String> totalCells(ObjectNode raw, Set<String> innermost) {
        ReportTemplate template = Templates.normalized(raw);
        Parents parents = Parents.resolve(template);
        return template.cells().stream()
                .filter(cell -> cell.content() instanceof Aggregate aggregate
                        && aggregate.aggregation() == Aggregation.SUM)
                .filter(cell -> Stream.of(parents.leftParent(cell.id()), parents.upParent(cell.id()))
                        .filter(parent -> parent != null).map(FormulaHintsTest::nameOf).collect(Collectors.toSet())
                        .equals(innermost))
                .map(FormulaHintsTest::nameOf).toList();
    }

    @Test
    void sumsOfDifferences() {
        int filled = 0;
        int withTotals = 0;
        for (Kind kind : KINDS) {
            List<String> parts = new ArrayList<>();
            for (String cell : FormulaTemplates.cellNames(kind.template().apply(new String[0]))) {
                parts.addAll(List.of(cell, "SUM(" + cell + ")", "COUNT(" + cell + ")"));
            }
            for (String at : kind.places()) {
                List<String> differences = parts.stream()
                        .flatMap(left -> parts.stream().map(right -> left + " - " + right))
                        .filter(difference -> problem(kind.template().apply(new String[] {at, difference})) == null)
                        .toList();
                for (String sumAt : kind.places()) {
                    if (sumAt.equals(at)) {
                        continue;
                    }
                    for (String difference : differences) {
                        for (String sum : List.of("SUM(" + at + ")", "SUM(" + at + ", ALL)", "AVG(" + at + ")")) {
                            List<String> formulas = List.of(at, difference, sumAt, sum);
                            ObjectNode template = kind.template().apply(formulas.toArray(String[]::new));
                            ReportProblem problem = problem(template);
                            if (problem == null || !FILL.matcher(problem.message()).find()) {
                                continue;
                            }
                            assertSaved(kind, at, fill(difference, problem.message()), sumAt, sum);
                            filled++;
                            if (checkTotals(template, formulas, problem)) {
                                Matcher totals = TOTALS.matcher(problem.message());
                                assertThat(totals.find()).isTrue();
                                assertSaved(kind, at, difference, sumAt, totals.group(1).replace("、", " - "));
                                withTotals++;
                            }
                        }
                    }
                }
            }
        }

        assertThat(filled).isGreaterThan(100);
        assertThat(withTotals).isGreaterThan(30);
    }

    /** Sums and products in each other in a detail row, where products add up: one change is enough for one formula. */
    @Test
    void sumsOfSumsAndProducts() {
        Random random = new Random(591);
        int named = 0;
        int all = 0;
        for (int i = 0; i < 5000; i++) {
            Part part = Part.random(random, 3);
            ReportProblem problem = problem(FormulaTemplates.detailRows("E2", part.text(), "E3", "SUM(E2)"));
            if (problem == null) {
                continue;
            }
            Matcher fill = FILL.matcher(problem.message());
            String filled;
            if (fill.find()) {
                filled = part.fill(Set.of(fill.group(2).split("、")), false).text();
                named++;
            } else {
                assertThat(problem.message()).as(part.text()).endsWith("请在 E2 里给加减的每一边补上 IFNULL(…, 0)");
                filled = part.fill(Set.of(), true).text();
                all++;
            }
            ReportProblem next = problem(FormulaTemplates.detailRows("E2", filled, "E3", "SUM(E2)"));
            assertThat(next).as("%s, refused with %s, then %s", part.text(), problem.message(), filled).isNull();
        }

        assertThat(named).isGreaterThan(300);
        assertThat(all).isGreaterThan(300);
    }

    /** @param op {@code null} for a cell; {@code 0} for {@code IFNULL} and {@code -1} for a minus sign, with one operand */
    private record Part(String op, String cell, Part left, Part right) {

        static Part random(Random random, int depth) {
            if (depth == 0 || random.nextInt(4) == 0) {
                return new Part(null, random.nextBoolean() ? "C2" : "D2", null, null);
            }
            Part left = random(random, depth - 1);
            return switch (random.nextInt(8)) {
                case 0 -> new Part("0", null, left, null);
                case 1 -> new Part("-1", null, left, null);
                case 2, 3 -> new Part("*", null, left, random(random, depth - 1));
                default -> new Part(random.nextBoolean() ? "+" : "-", null, left, random(random, depth - 1));
            };
        }

        String text() {
            return switch (op) {
                case null -> cell;
                case "0" -> "IFNULL(" + left.text() + ", 0)";
                case "-1" -> "-" + left.text();
                default -> "(" + left.text() + " " + op + " " + right.text() + ")";
            };
        }

        /** Puts {@code IFNULL} around these cells, or around both sides of each {@code +} and {@code -}. */
        Part fill(Set<String> cells, boolean sides) {
            if (op == null) {
                return cells.contains(cell) ? new Part("0", null, this, null) : this;
            }
            Part newLeft = left.fill(cells, sides);
            Part newRight = right == null ? null : right.fill(cells, sides);
            return sides && (op.equals("+") || op.equals("-"))
                    ? new Part(op, null, new Part("0", null, newLeft, null), new Part("0", null, newRight, null))
                    : new Part(op, null, newLeft, newRight);
        }
    }

    /** 架构 §2.15.11: a message is about one formula, the one referred to first. */
    @Test
    void gapsInTwoFormulasAreToldOneAfterTheOther() {
        assertThat(problem(FormulaTemplates.detailRows("F2", "C2 - D2", "E2", "F2 + C2", "E3", "SUM(E2)")).message())
                .contains("请把 F2 里的 C2、D2 改成 IFNULL(C2, 0)、IFNULL(D2, 0)");
        String filled = "IFNULL(C2, 0) - IFNULL(D2, 0)";
        assertThat(problem(FormulaTemplates.detailRows("F2", filled, "E2", "F2 + C2", "E3", "SUM(E2)")).message())
                .contains("请把 E2 里的 C2 改成 IFNULL(C2, 0)");
        assertThat(problem(FormulaTemplates.detailRows("F2", filled, "E2", "F2 + IFNULL(C2, 0)", "E3", "SUM(E2)")))
                .isNull();
    }

    private static String fill(String difference, String message) {
        Matcher fill = FILL.matcher(message);
        assertThat(fill.find()).isTrue();
        List<String> parts = List.of(fill.group(2).split("、"));
        return Stream.of(difference.split(" - ")).map(part -> parts.contains(part) ? "IFNULL(" + part + ", 0)" : part)
                .collect(Collectors.joining(" - "));
    }

    private static void assertSaved(Kind kind, String... formulas) {
        assertThat(problem(kind.template().apply(formulas))).as("%s", List.of(formulas)).isNull();
    }

    /**
     * That total cells named in a message are over the same copies as the sum they are to replace, and of the same fields.
     * Worked out here from the definition: a copy of the sum takes the copies that agree in all anchors both cells have.
     *
     * @param formulas places and formulas as the user sees them
     * @return whether it names any
     */
    static boolean checkTotals(ObjectNode raw, List<String> formulas, ReportProblem problem) {
        Matcher message = TOTALS.matcher(problem.message());
        if (!message.find()) {
            return false;
        }
        ReportTemplate template = Templates.normalized(raw);
        Parents parents = Parents.resolve(template);
        Map<String, Cell> cells = template.cells().stream().collect(Collectors.toMap(FormulaHintsTest::nameOf,
                Function.identity()));
        Map<String, String> byPlace = new TreeMap<>();
        for (int i = 0; i < formulas.size(); i += 2) {
            byPlace.put(formulas.get(i), formulas.get(i + 1));
        }
        String added = problem.relatedCellId().substring(2).toUpperCase(Locale.ROOT);
        String formula = byPlace.get(problem.cellId().substring(2).toUpperCase(Locale.ROOT));
        // Every other use of it that needs it to be summable would have been refused as well: the first one is it.
        Matcher sum = Pattern.compile("\\b(SUM|AVG|RUNNING)\\(" + added + "\\b(, ALL)?").matcher(formula);
        assertThat(sum.find()).as("%s: %s", formulas, problem.message()).isTrue();
        assertThat(sum.group(1)).isEqualTo("SUM");

        Set<String> anchors = new HashSet<>();
        if (sum.group(2) == null) {
            anchors.addAll(anchors(parents, problem.cellId()));
            anchors.retainAll(anchors(parents, problem.relatedCellId()));
        }
        Set<Aggregate> totals = new HashSet<>();
        for (String name : message.group(1).split("、")) {
            Cell total = cells.get(name);
            assertThat(anchors(parents, total.id())).as("%s: %s", formulas, problem.message()).isEqualTo(anchors);
            totals.add((Aggregate) total.content());
        }
        Set<Aggregate> parts = Pattern.compile("\\b[A-Z][0-9]+\\b").matcher(byPlace.get(added)).results()
                .map(name -> (Bound) cells.get(name.group()).content())
                .map(part -> part instanceof Aggregate aggregate ? aggregate
                        : new Aggregate(part.sourceId(), part.fieldId(), Aggregation.SUM))
                .collect(Collectors.toSet());
        assertThat(totals).as("%s: %s", formulas, problem.message()).isEqualTo(parts);
        return true;
    }

    private static Set<String> anchors(Parents parents, String cellId) {
        return parents.anchors(cellId).stream().map(Cell::id).collect(Collectors.toSet());
    }

    private static String nameOf(Cell cell) {
        return cell.id().substring(2).toUpperCase(Locale.ROOT);
    }

    /** The first one, or {@code null} when it can be saved. */
    private static ReportProblem problem(ObjectNode template) {
        try {
            Templates.validate(template, DATASETS);
            return null;
        } catch (ApiException e) {
            return ((ReportInvalidDetails) e.details()).problems().getFirst();
        }
    }
}
