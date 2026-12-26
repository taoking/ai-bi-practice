package org.aibi.report.formula;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.Function;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.report.formula.FormulaChecks.CheckedFormula;
import org.aibi.report.template.ReportInvalidDetails;
import org.aibi.report.template.ReportInvalidReason;
import org.aibi.report.template.ReportProblem;
import org.aibi.report.template.Templates;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.node.ObjectNode;

/**
 * Random formulas in the three kinds of report of CR-008 §5.5.4: whatever is written is either accepted or refused with a
 * reason, never anything else. That the accepted ones give the right numbers is up to the random test of #591.
 */
class FormulaRandomChecksTest {

    private static final Map<Long, DatasetLookup.Dataset> DATASETS = Templates.fixtureDatasets();
    /** Marks what the user wrote as a value. */
    private static final String SECRET = "机密";
    private static final String SECRET_NUMBER = "97531";
    private static final int TEMPLATES = 4000;

    private record Kind(Function<String[], ObjectNode> template, List<String> places) {
    }

    private static final List<Kind> KINDS = List.of(
            new Kind(FormulaTemplates::twoLevels, List.of("E3", "F3", "G3", "E4", "F4", "E5", "F5")),
            new Kind(FormulaTemplates::crosstab, List.of("D4", "F4", "G4", "D5", "F5")),
            new Kind(FormulaTemplates::detailRows, List.of("E2", "F2", "G2", "D3", "E3")));

    @ParameterizedTest
    @ValueSource(longs = {588, 20261227, 42})
    void acceptedOrRefusedWithAReasonAndNothingElse(long seed) {
        Random random = new Random(seed);
        int accepted = 0;
        Map<ReportInvalidReason, Integer> reasons = new EnumMap<>(ReportInvalidReason.class);
        for (int i = 0; i < TEMPLATES; i++) {
            Kind kind = KINDS.get(i % KINDS.size());
            List<String> cells = FormulaTemplates.cellNames(kind.template().apply(new String[0]));
            List<String> formulas = new ArrayList<>();
            Set<String> used = new HashSet<>();
            List<String> all = new ArrayList<>(cells);
            for (int n = 1 + random.nextInt(3); n > 0; n--) {
                String place = kind.places().get(random.nextInt(kind.places().size()));
                if (used.add(place)) {
                    formulas.add(place);
                    formulas.add(new Generator(random, all).formula());
                    // Mostly refers to the ones before, sometimes to itself.
                    all.add(place);
                }
            }
            ObjectNode template = kind.template().apply(formulas.toArray(String[]::new));
            if (check(template, formulas, reasons)) {
                accepted++;
            }
        }

        assertThat(accepted).as("%s", reasons).isGreaterThan(TEMPLATES / 10);
        assertThat(reasons.keySet()).containsExactlyInAnyOrderElementsOf(EnumSet.of(ReportInvalidReason.FORMULA_SYNTAX,
                ReportInvalidReason.REFERENCE_NOT_FOUND, ReportInvalidReason.FORMULA_CYCLE,
                ReportInvalidReason.REFERENCE_AMBIGUOUS, ReportInvalidReason.ONLY_ONE_COPY,
                ReportInvalidReason.DIRECTION_REQUIRED, ReportInvalidReason.DIRECTION_INVALID,
                ReportInvalidReason.PERIOD_REQUIRED, ReportInvalidReason.USE_PREV_PERIOD,
                ReportInvalidReason.TYPE_MISMATCH, ReportInvalidReason.NOT_SUMMABLE));
    }

    /** @return whether it was accepted */
    private static boolean check(ObjectNode template, List<String> formulas, Map<ReportInvalidReason, Integer> reasons) {
        List<CheckedFormula> checked;
        try {
            checked = FormulaChecksTest.checked(template);
        } catch (ApiException e) {
            assertThat(e.code()).as("%s", formulas).isEqualTo(ErrorCode.REPORT_INVALID);
            assertThat(e.toString()).doesNotContain(SECRET, SECRET_NUMBER);
            List<ReportProblem> problems = ((ReportInvalidDetails) e.details()).problems();
            assertThat(problems).allSatisfy(problem -> {
                assertThat(problem.toString()).doesNotContain(SECRET, SECRET_NUMBER);
                assertThat(problem.message()).doesNotContain("null");
                assertThat(problem.path()).endsWith(".content.expression");
            });
            problems.forEach(problem -> reasons.merge(problem.reason(), 1, Integer::sum));
            return false;
        } catch (RuntimeException | StackOverflowError e) {
            throw new AssertionError("formulas " + formulas, e);
        }
        assertThat(checked).as("%s", formulas).hasSize(formulas.size() / 2);
        assertThat(checked.toString()).doesNotContain(SECRET, SECRET_NUMBER);
        return true;
    }

    /** Writes formulas as the user sees them: mostly well formed and of fitting types. */
    private record Generator(Random random, List<String> cells) {

        private static final List<String> FUNCTIONS = List.of("SUM", "SUM", "AVG", "COUNT", "MIN", "MAX");
        private static final String GARBAGE = "()+-*/=<>,\"{}. 0aA中\n";

        String formula() {
            String formula = random.nextInt(8) == 0 ? any(4) : number(random.nextInt(4));
            if (random.nextInt(25) == 0) {
                int at = random.nextInt(formula.length() + 1);
                int until = Math.min(formula.length(), at + random.nextInt(3));
                formula = formula.substring(0, at) + GARBAGE.charAt(random.nextInt(GARBAGE.length()))
                        + formula.substring(until);
            }
            return formula;
        }

        private String cell() {
            // Z9 is in none of them.
            return random.nextInt(60) == 0 ? "Z9" : cells.get(random.nextInt(cells.size()));
        }

        private String direction() {
            return random.nextInt(3) == 0 ? ", " + cell() : "";
        }

        private String number(int depth) {
            if (random.nextInt(40) == 0) {
                return any(depth);
            }
            if (depth <= 0) {
                return switch (random.nextInt(8)) {
                    case 0 -> SECRET_NUMBER;
                    case 1 -> "0";
                    default -> leaf();
                };
            }
            return switch (random.nextInt(12)) {
                case 0, 1, 2 -> "(" + number(depth - 1) + pick("+", "-") + number(depth - 1) + ")";
                case 3 -> number(depth - 1) + " * " + number(depth - 1);
                case 4 -> number(depth - 1) + "/" + pick(SECRET_NUMBER, "0", number(depth - 1));
                case 5, 6 -> "IFNULL(" + number(depth - 1) + ", " + pick("0", number(depth - 1)) + ")";
                case 7 -> "-" + number(depth - 1);
                case 8 -> "IF(" + condition(depth - 1) + ", " + number(depth - 1) + ", " + number(depth - 1) + ")";
                case 9 -> "ROUND(" + number(depth - 1) + ", 2)";
                case 10 -> "ABS(" + number(depth - 1) + ")";
                default -> leaf();
            };
        }

        private String leaf() {
            return switch (random.nextInt(9)) {
                case 0, 1, 2 -> pick(FUNCTIONS.toArray(String[]::new)) + "(" + cell() + pick("", "", ", ALL") + ")";
                case 3 -> "PREV_PERIOD(" + cell() + direction() + pick("", ", 12") + ")";
                case 4 -> "PREV_ROW(" + cell() + direction() + ")";
                case 5 -> "RUNNING(" + cell() + direction() + ")";
                default -> cell();
            };
        }

        private String condition(int depth) {
            return random.nextInt(3) == 0 ? "ISNULL(" + any(depth - 1) + ")"
                    : number(depth - 1) + pick("=", "<>", "<", ">", "<=", ">=") + number(depth - 1);
        }

        private String any(int depth) {
            return switch (random.nextInt(5)) {
                case 0 -> "\"" + SECRET + "\"";
                case 1 -> "(" + condition(depth) + ")";
                case 2 -> cell();
                default -> number(depth);
            };
        }

        private String pick(String... choices) {
            return choices[random.nextInt(choices.length)];
        }
    }
}
