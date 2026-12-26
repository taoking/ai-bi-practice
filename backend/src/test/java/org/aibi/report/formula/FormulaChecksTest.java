package org.aibi.report.formula;

import static org.aibi.report.template.ReportInvalidReason.DIRECTION_INVALID;
import static org.aibi.report.template.ReportInvalidReason.DIRECTION_REQUIRED;
import static org.aibi.report.template.ReportInvalidReason.FORMULA_CYCLE;
import static org.aibi.report.template.ReportInvalidReason.NOT_SUMMABLE;
import static org.aibi.report.template.ReportInvalidReason.ONLY_ONE_COPY;
import static org.aibi.report.template.ReportInvalidReason.PERIOD_REQUIRED;
import static org.aibi.report.template.ReportInvalidReason.REFERENCE_AMBIGUOUS;
import static org.aibi.report.template.ReportInvalidReason.RUNNING_DESC;
import static org.aibi.report.template.ReportInvalidReason.TYPE_MISMATCH;
import static org.aibi.report.template.ReportInvalidReason.USE_PREV_PERIOD;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.aibi.query.spi.DatasetLookup;
import org.aibi.report.formula.FormulaChecks.CheckedFormula;
import org.aibi.report.template.Parents;
import org.aibi.report.template.ReportInvalidReason;
import org.aibi.report.template.ReportProblem;
import org.aibi.report.template.ReportTemplate;
import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.Templates;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Steps 8 and 9 of the template checks against CR-008 §5.5, on the {@link FormulaTemplates}. The shared samples are in
 * {@code ReportSamplesTest}.
 */
class FormulaChecksTest {

    private static final Map<Long, DatasetLookup.Dataset> DATASETS = Templates.fixtureDatasets();

    private static void saved(ObjectNode template) {
        Templates.validate(template, DATASETS);
    }

    private static ReportProblem refused(ObjectNode template) {
        List<ReportProblem> problems = Templates.problems(() -> Templates.validate(template, DATASETS));
        assertThat(problems).as("%s", problems).hasSize(1);
        return problems.getFirst();
    }

    private static void assertRefused(ObjectNode template, ReportInvalidReason reason, String cell, String related) {
        ReportProblem problem = refused(template);
        assertThat(problem).as(problem.message())
                .extracting(ReportProblem::reason, ReportProblem::cellId, ReportProblem::relatedCellId)
                .containsExactly(reason, FormulaTemplates.id(cell), related == null ? null : FormulaTemplates.id(related));
        assertThat(problem.path()).endsWith(".content.expression");
    }

    // ---- summable, never empty ---------------------------------------------------------------------

    /**
     * Every line of the table of openapi {@code ReportFormulaContent}: the formula is in the city row of
     * {@link FormulaTemplates#twoLevels} and is added up in the row of the region. In that row C (a {@code SUM}) and L may
     * be empty, K (a {@code COUNT}) never is, D is a {@code COUNT_DISTINCT}, M a {@code MAX},
     * N a {@code VALUE}.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            C3                            | yes
            K3                            | yes
            D3                            | no
            M3                            | no
            N3                            | no
            C4                            | no
            K4                            | no
            1                             | no
            K3 + K3                       | yes
            K3 - K3                       | yes
            C3 + K3                       | no
            K3 - C3                       | no
            C3 - L3                       | no
            K3 + D3                       | no
            K3 + 1                        | no
            IFNULL(C3, 0) - IFNULL(L3, 0) | yes
            IFNULL(C3 - L3, 0)            | no
            -C3                           | yes
            -K3 + K3                      | yes
            -D3                           | no
            C3 * 2                        | yes
            2 * C3                        | yes
            C3 * -2                       | yes
            C3 * (1 + 1)                  | no
            C3 * K3                       | no
            K3 * 2 + K3                   | yes
            C3 * 2 + K3                   | no
            C3 / 100                      | yes
            C3 / -100                     | yes
            C3 / 0                        | no
            C3 / 0.00                     | no
            C3 / (1 + 1)                  | no
            C3 / K3                       | no
            1 / C3                        | no
            K3 / 100 + K3                 | yes
            C3 / 100 + K3                 | no
            IFNULL(C3, 0)                 | yes
            IFNULL(C3, 0.00)              | yes
            IFNULL(C3, 1)                 | no
            IFNULL(C3, K3)                | no
            IFNULL(D3, 0)                 | no
            IFNULL(C3, 1) + K3            | no
            IF(1 = 1, C3, C3)             | no
            ABS(C3)                       | no
            ROUND(C3, 2)                  | no
            SUM(C3, ALL)                  | no
            COUNT(C3, ALL)                | no
            PREV_ROW(C3)                  | no
            PREV_ROW(C3) + 0              | no
            RUNNING(C3)                   | no
            """)
    void whatCanBeAddedUp(String formula, String summable) {
        ObjectNode template = FormulaTemplates.twoLevels("E3", formula, "E4", "SUM(E3)");

        if (summable.equals("yes")) {
            saved(template);
            saved(FormulaTemplates.twoLevels("E3", formula, "E4", "AVG(E3)", "F3", "RUNNING(E3)"));
        } else {
            assertRefused(template, NOT_SUMMABLE, "E4", "E3");
            assertRefused(FormulaTemplates.twoLevels("E3", formula, "E4", "AVG(E3)"), NOT_SUMMABLE, "E4", "E3");
            assertRefused(FormulaTemplates.twoLevels("E3", formula, "F3", "RUNNING(E3)"), NOT_SUMMABLE, "F3", "E3");
        }
    }

    /** Of a function over the cities, in the row of the region, added up in the total row. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            SUM(C3)                                 | yes
            COUNT(C3)                               | yes
            COUNT(D3)                               | yes
            COUNT(C3) + COUNT(L3)                   | yes
            SUM(C3) + COUNT(C3)                     | no
            SUM(C3) - SUM(L3)                       | no
            IFNULL(SUM(C3), 0) - IFNULL(SUM(L3), 0) | yes
            SUM(C3, ALL)                            | no
            COUNT(C3, ALL)                          | no
            AVG(C3)                                 | no
            MIN(C3)                                 | no
            MAX(C3)                                 | no
            """)
    void sumsOfSums(String formula, String summable) {
        ObjectNode template = FormulaTemplates.twoLevels("E4", formula, "E5", "SUM(E4)");

        if (summable.equals("yes")) {
            saved(template);
        } else {
            assertRefused(template, NOT_SUMMABLE, "E5", "E4");
        }
    }

    /** What is wrong with a value stays wrong however many formulas are between it and the sum. */
    @ParameterizedTest
    @ValueSource(strings = {"D3", "C4", "C3 - L3", "C3 / K3", "M3"})
    void aDetourOverOtherFormulasDoesNotHelp(String formula) {
        assertRefused(FormulaTemplates.twoLevels("E3", formula, "F3", "E3", "G3", "IFNULL(F3 * 2, 0)", "E4", "SUM(G3)"),
                NOT_SUMMABLE, "E4", "G3");
        saved(FormulaTemplates.twoLevels("E3", "C3", "F3", "E3", "G3", "IFNULL(F3 * 2, 0)", "E4", "SUM(G3)"));
    }

    @Test
    void whatIsNotAddedUpIsNotChecked() {
        saved(FormulaTemplates.twoLevels("E4", "COUNT(D3)", "F4", "MAX(D3) - MIN(D3)", "G4", "MAX(M3)"));
    }

    /** Row by row a product is what {@code SUM(x * y)} is in SQL; of totals it is not. */
    @Test
    void productsCanBeAddedUpInDetailRowsOnly() {
        saved(FormulaTemplates.detailRows("E2", "C2 * D2", "E3", "SUM(E2)", "F2", "RUNNING(E2)"));
        saved(FormulaTemplates.detailRows("E3", "SUM(B2)", "F3", "SUM(D2)", "G2", "RUNNING(D2)"));
        // One side is not summable itself.
        assertRefused(FormulaTemplates.detailRows("E2", "C2 * ABS(D2)", "E3", "SUM(E2)"), NOT_SUMMABLE, "E3", "E2");
        assertRefused(FormulaTemplates.detailRows("E2", "C2 * (D2 - C2)", "E3", "SUM(E2)"), NOT_SUMMABLE, "E3", "E2");
        saved(FormulaTemplates.detailRows("E2", "C2 * (IFNULL(D2, 0) - IFNULL(C2, 0))", "E3", "SUM(E2)"));
        assertRefused(FormulaTemplates.twoLevels("E3", "C3 * L3", "E4", "SUM(E3)"), NOT_SUMMABLE, "E4", "E3");
    }

    /** A total of a row is repeated in every column: the same row and another column is not the same place. */
    @Test
    void acrossRowsAndColumns() {
        saved(FormulaTemplates.crosstab("D4", "IFNULL(C4, 0)", "F4", "SUM(D4)", "D5", "SUM(D4)", "F5", "SUM(F4)"));
        // F4 has the region only: in each column of D4 it is the same one.
        assertRefused(FormulaTemplates.crosstab("F4", "SUM(C4)", "D4", "F4", "D5", "SUM(D4)"), NOT_SUMMABLE, "D5", "D4");
        // By column over the regions, repeated for each region.
        assertRefused(FormulaTemplates.crosstab("F4", "SUM(C5)", "F5", "SUM(F4)"), NOT_SUMMABLE, "F5", "F4");
    }

    // ---- messages of NOT_SUMMABLE ------------------------------------------------------------------

    @Test
    void anEmptySideIsToldWithTheRepairAndTheTotals() {
        assertThat(refused(FormulaTemplates.twoLevels("E3", "C3 - L3", "E4", "SUM(E3)")).message())
                .isEqualTo("E4：E3 里 C3、L3 可能没有数据，相加时会漏掉整行。请把 E3 里的 C3、L3 改成 IFNULL(C3, 0)、IFNULL(L3, 0)，"
                        + "或直接用合计格 C4、L4 计算");
        // Too late, but the same repair.
        assertThat(refused(FormulaTemplates.twoLevels("E3", "IFNULL(C3 - L3, 0)", "E4", "SUM(E3)")).message())
                .contains("IFNULL(C3, 0)、IFNULL(L3, 0)", "C4、L4");
        // The maximum cannot be added up at all.
        assertThat(refused(FormulaTemplates.twoLevels("E3", "C3 + M3 * 0 + K3", "E4", "SUM(E3)")).message())
                .contains("请改用汇总格");
        // A count is never empty.
        assertThat(refused(FormulaTemplates.twoLevels("E3", "C3 + K3", "E4", "SUM(E3)")).message())
                .contains("请把 E3 里的 C3 改成 IFNULL(C3, 0)", "合计格 C4、K4");
    }

    @Test
    void theTotalsAreThoseOfTheRowOfTheSum() {
        assertThat(refused(FormulaTemplates.twoLevels("E3", "C3 - L3", "E5", "SUM(E3)")).message())
                .contains("合计格 C5、L5");
        assertThat(refused(FormulaTemplates.twoLevels("E3", "C3 - L3", "E4", "SUM(E3, ALL)")).message())
                .contains("合计格 C5、L5");
        assertThat(refused(FormulaTemplates.twoLevels("E4", "SUM(C3) - SUM(L3)", "E5", "SUM(E4)")).message())
                .contains("IFNULL(SUM(C3), 0)、IFNULL(SUM(L3), 0)", "合计格 C5、L5");
        // No total helps a running total or an average.
        assertThat(refused(FormulaTemplates.twoLevels("E3", "C3 - L3", "F3", "RUNNING(E3)")).message())
                .contains("IFNULL(C3, 0)").doesNotContain("合计格");
        assertThat(refused(FormulaTemplates.twoLevels("E3", "C3 - L3", "E4", "AVG(E3)")).message())
                .doesNotContain("合计格");
        assertThat(refused(FormulaTemplates.twoLevels("E4", "SUM(C3) + COUNT(C3)", "E5", "SUM(E4)")).message())
                .contains("IFNULL(SUM(C3), 0)").doesNotContain("合计格");
        // The total of a product is not the product of the totals.
        assertThat(refused(FormulaTemplates.detailRows("E2", "C2 * D2 + D2", "E3", "SUM(E2)")).message())
                .contains("给加减的每一边补上").doesNotContain("合计格");
    }

    /** Total cells as close as those of the row of the sum, but of something else, are not proposed (#597). */
    @Test
    void theTotalsCoverWhatTheSumCovers() {
        // Cities know nothing of regions: SUM(E3) is that of the whole report, C5 and D5 are those of one city.
        assertThat(refused(FormulaTemplates.twoBlocks("E3", "C3 - D3", "E5", "SUM(E3)")).message())
                .contains("或直接用合计格 C7、D7 计算");
        saved(FormulaTemplates.twoBlocks("E3", "C3 - D3", "E5", "C7 - D7"));
        assertThat(refused(FormulaTemplates.twoBlocks("E3", "C3 - D3", "E5", "SUM(E3)", "C7", "1")).message())
                .contains("IFNULL(C3, 0)、IFNULL(D3, 0)").doesNotContain("合计格");

        // A quarter knows nothing of the totals of the regions: C5 is that of one quarter, F5 that of everything.
        assertThat(refused(FormulaTemplates.crosstab("F4", "SUM(C4) - SUM(C4)", "D5", "SUM(F4)")).message())
                .contains("或直接用合计格 F5 计算");
        assertThat(refused(FormulaTemplates.crosstab("F4", "SUM(C4) - SUM(C4)", "D5", "SUM(F4)", "F5", "1")).message())
                .contains("IFNULL(SUM(C4), 0)").doesNotContain("合计格");
        assertThat(refused(FormulaTemplates.crosstab("D4", "C4 - C4", "D5", "SUM(D4)")).message())
                .contains("或直接用合计格 C5 计算");
    }

    @Test
    void theTotalsAreAllThatIsAddedUpOrNone() {
        // C4 and L4 lack the K3 that F3 adds.
        assertThat(refused(FormulaTemplates.twoLevels("E3", "C3 - L3", "F3", "E3 + K3", "E4", "SUM(F3)")).message())
                .contains("请把 E3 里的 C3、L3 改成").doesNotContain("合计格");
    }

    /** No more than five are named, and they are not looked for either: that took most of the time of the checks. */
    @Test
    void manyPartsAreNotNamed() {
        ObjectNode template = FormulaTemplates.twoLevels("E3", "C3 - F3 - G3 - H3 - I3 - J3", "F3", "C3", "G3", "C3",
                "H3", "C3", "I3", "C3", "J3", "C3", "E4", "SUM(E3)");
        assertThat(refused(template).message())
                .isEqualTo("E4：E3 里加减的一边可能没有数据，相加时会漏掉整行。请在 E3 里给加减的每一边补上 IFNULL(…, 0)");
    }

    /** What is known about F3 is what is known about C3. */
    @Test
    void bothSidesAreToldAlsoWhenTheyAreAlike() {
        assertThat(refused(FormulaTemplates.twoLevels("E3", "C3 - F3", "F3", "C3", "E4", "SUM(E3)")).message())
                .contains("请把 E3 里的 C3、F3 改成 IFNULL(C3, 0)、IFNULL(F3, 0)");
    }

    @Test
    void bothFactorsAreToldAtOnce() {
        assertThat(refused(FormulaTemplates.detailRows("E2", "(C2 - C2) * (D2 - D2)", "E3", "SUM(E2)")).message())
                .contains("请把 E2 里的 C2、D2 改成 IFNULL(C2, 0)、IFNULL(D2, 0)");
    }

    @Test
    void theFormulaToChangeIsTheOneWithTheEmptySide() {
        assertThat(refused(FormulaTemplates.twoLevels("E3", "C3 - L3", "F3", "E3 * 2", "E4", "SUM(F3)")).message())
                .contains("请把 E3 里的 C3、L3 改成");
        // F3 has one of its own, but first E3 has to be right.
        assertThat(refused(FormulaTemplates.twoLevels("E3", "C3 - L3", "F3", "C3 + E3", "E4", "SUM(F3)")).message())
                .contains("请把 E3 里的 C3、L3 改成");
    }

    @Test
    void anythingElseNeedsATotalCell() {
        assertThat(refused(FormulaTemplates.twoLevels("E4", "SUM(D3)")).message())
                .isEqualTo("E4：D3 不能按行相加，加起来不等于真实的合计，请改用汇总格");
        assertThat(refused(FormulaTemplates.twoLevels("E3", "C3 - D3", "E4", "SUM(E3)")).message())
                .contains("请改用汇总格").doesNotContain("IFNULL");
    }

    // ---- copies ------------------------------------------------------------------------------------

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", textBlock = """
            E3 | C3 / C4           | -
            E3 | C3 / C5           | -
            E3 | A3                | -
            E4 | C3                | C3
            E4 | 1 + C4 * C3       | C3
            E5 | C4                | C4
            E4 | B3                | B3
            E4 | PREV_ROW(C3)      | C3
            E4 | PREV_ROW(C3, A3)  | C3
            E4 | PREV_PERIOD(C3)   | C3
            E4 | RUNNING(C3)       | C3
            """)
    void aPlainReferenceNeedsExactlyOneCopy(String at, String formula, String ambiguous) {
        ObjectNode template = FormulaTemplates.twoLevels(at, formula);

        if (ambiguous == null) {
            saved(template);
        } else {
            assertRefused(template, REFERENCE_AMBIGUOUS, at, ambiguous);
        }
    }

    @Test
    void theMessageOfAnAmbiguousReferenceSaysWhatElseToWrite() {
        assertThat(refused(FormulaTemplates.twoLevels("E4", "C3")).message())
                .isEqualTo("E4：这里 C3 可能有多份，请改用 SUM(C3)，或改为引用父格是 A3 的汇总格");
        assertThat(refused(FormulaTemplates.twoLevels("E5", "C3")).message()).contains("没有父格的汇总格");
        // SUM(D3) would be refused next.
        assertThat(refused(FormulaTemplates.twoLevels("E4", "D3")).message()).doesNotContain("SUM");
        assertThat(refused(FormulaTemplates.crosstab("F4", "C4")).message()).contains("SUM(C4)", "父格是 A4 ");
        assertRefused(FormulaTemplates.crosstab("D5", "C4"), REFERENCE_AMBIGUOUS, "D5", "C4");
    }

    /** Their first parameter has to be a cell, and that cell has to expand along with something they can go along. */
    @Test
    void theMessageOfAnAmbiguousFirstParameterSuggestsNoSum() {
        assertThat(refused(FormulaTemplates.twoLevels("E4", "RUNNING(C3)")).message())
                .isEqualTo("E4：这里 C3 可能有多份，请改为引用父格是 A3 的汇总格");
        assertThat(refused(FormulaTemplates.twoLevels("E4", "PREV_ROW(C3)")).message())
                .isEqualTo("E4：这里 C3 可能有多份，请改为引用父格是 A3 的汇总格");
        // A3 is no period, D3 cannot be added up, and in E5 there is nothing to go along.
        assertThat(refused(FormulaTemplates.twoLevels("E4", "PREV_PERIOD(C3)")).message())
                .isEqualTo("E4：这里 C3 可能有多份，PREV_PERIOD 的第一个参数在这里只能有一份");
        assertThat(refused(FormulaTemplates.twoLevels("E4", "RUNNING(D3)")).message()).doesNotContain("请");
        assertThat(refused(FormulaTemplates.twoLevels("E5", "RUNNING(C3)")).message()).doesNotContain("请");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", textBlock = """
            E3 | SUM(C3, ALL)   | -
            E4 | SUM(C3)        | -
            E3 | SUM(C3)        | C3
            E3 | COUNT(C4)      | C4
            E4 | MAX(C4)        | C4
            E3 | AVG(C5)        | C5
            E3 | SUM(C5, ALL)   | C5
            E5 | MIN(C5, ALL)   | C5
            E3 | SUM(D3)        | D3
            """)
    void aFunctionNeedsMoreThanOneCopy(String at, String formula, String once) {
        ObjectNode template = FormulaTemplates.twoLevels(at, formula);

        if (once == null) {
            saved(template);
        } else {
            assertRefused(template, ONLY_ONE_COPY, at, once);
        }
    }

    @Test
    void theMessageOfOneCopySuggestsAllOnlyWhereThatHelps() {
        assertThat(refused(FormulaTemplates.twoLevels("E3", "C3 / SUM(C3)")).message()).contains("SUM(C3, ALL)");
        assertThat(refused(FormulaTemplates.twoLevels("E3", "SUM(C5)")).message()).contains("请直接写 C5")
                .doesNotContain("ALL");
        // Refused next, or something else than was meant.
        assertThat(refused(FormulaTemplates.twoLevels("E3", "SUM(D3)")).message())
                .isEqualTo("E3：D3 在这里只有一份，不用汇总");
        assertThat(refused(FormulaTemplates.twoLevels("E3", "MAX(B3)")).message()).doesNotContain("ALL");
        assertThat(refused(FormulaTemplates.twoLevels("E3", "COUNT(D3)")).message()).contains("COUNT(D3, ALL)");
        assertThat(refused(FormulaTemplates.twoLevels("E3", "COUNT(C5)")).message())
                .isEqualTo("E3：C5 在整张表里只有一份，不用汇总");
    }

    // ---- directions --------------------------------------------------------------------------------

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", textBlock = """
            PREV_PERIOD(C4, C2)    | -                  | -
            PREV_ROW(C4, A4)       | -                  | -
            RUNNING(C4, C2)        | -                  | -
            RUNNING(C4, A4)        | -                  | -
            PREV_PERIOD(C5)        | -                  | -
            RUNNING(C5)            | -                  | -
            PREV_ROW(F4)           | -                  | -
            PREV_ROW(A4)           | -                  | -
            PREV_PERIOD(C2)        | -                  | -
            PREV_PERIOD(C4)        | DIRECTION_REQUIRED | C4
            PREV_ROW(C4)           | DIRECTION_REQUIRED | C4
            RUNNING(C4)            | DIRECTION_REQUIRED | C4
            RUNNING(C5, A4)        | DIRECTION_INVALID  | A4
            RUNNING(F4, C2)        | DIRECTION_INVALID  | C2
            RUNNING(C4, C4)        | DIRECTION_INVALID  | C4
            RUNNING(C4, A1)        | DIRECTION_INVALID  | A1
            RUNNING(F5)            | DIRECTION_INVALID  | F5
            PREV_ROW(F5, A4)       | DIRECTION_INVALID  | F5
            PREV_PERIOD(C4, A4)    | PERIOD_REQUIRED    | A4
            PREV_PERIOD(F4)        | PERIOD_REQUIRED    | A4
            PREV_ROW(C4, C2)       | USE_PREV_PERIOD    | C2
            PREV_ROW(C5)           | USE_PREV_PERIOD    | C2
            """)
    void directions(String formula, ReportInvalidReason reason, String related) {
        ObjectNode template = FormulaTemplates.crosstab("D4", formula, "F4", "SUM(C4)");

        if (reason == null) {
            saved(template);
        } else {
            assertRefused(template, reason, "D4", related);
        }
    }

    @Test
    void theDirectionIsTheInnermostExpandingCell() {
        saved(FormulaTemplates.twoLevels("E3", "RUNNING(C3, B3)", "E4", "RUNNING(C4, A3)"));
        assertRefused(FormulaTemplates.twoLevels("E3", "RUNNING(C3, A3)"), DIRECTION_INVALID, "E3", "A3");
        saved(FormulaTemplates.detailRows("E2", "PREV_ROW(D2, B2)"));
        assertRefused(FormulaTemplates.detailRows("E2", "PREV_PERIOD(D2)"), PERIOD_REQUIRED, "E2", "B2");
    }

    /** Only directions that are not refused next. */
    @Test
    void theMessagesOfDirectionsSayWhatCanBeWritten() {
        assertThat(refused(FormulaTemplates.crosstab("D4", "PREV_PERIOD(C4)")).message())
                .endsWith("请写明沿哪个方向，如 PREV_PERIOD(C4, C2)");
        assertThat(refused(FormulaTemplates.crosstab("D4", "PREV_PERIOD(C4, 12)")).message())
                .endsWith("如 PREV_PERIOD(C4, C2, 12)");
        assertThat(refused(FormulaTemplates.crosstab("D4", "PREV_ROW(C4)")).message()).endsWith("如 PREV_ROW(C4, A4)");
        assertThat(refused(FormulaTemplates.crosstab("D4", "RUNNING(C4)")).message())
                .endsWith("如 RUNNING(C4, C2) 或 RUNNING(C4, A4)");
        assertThat(refused(descending(FormulaTemplates.crosstab("D4", "RUNNING(C4)"), "C2")).message())
                .endsWith("如 RUNNING(C4, A4)");
        assertThat(refused(FormulaTemplates.crosstab("D4", "PREV_PERIOD(C4, A4, 12)")).message())
                .endsWith("要取上一行请改用 PREV_ROW(C4, A4)");
        assertThat(refused(FormulaTemplates.crosstab("D4", "PREV_ROW(C5)")).message())
                .endsWith("请改用 PREV_PERIOD(C5, C2)");
        assertThat(refused(FormulaTemplates.crosstab("D4", "PREV_ROW(C4, A1)")).message()).endsWith("方向只能是 A4");
        assertThat(refused(FormulaTemplates.crosstab("D4", "PREV_ROW(C5, A4)")).message()).endsWith("它随 C2 展开");
        assertThat(refused(FormulaTemplates.twoLevels("E3", "RUNNING(C3, A3)")).message()).contains("方向只能是 B3");
    }

    @Test
    void runningFromTheLatestPeriodBackIsRefused() {
        assertRefused(descending(FormulaTemplates.crosstab("D4", "RUNNING(C4, C2)"), "C2"), RUNNING_DESC, "D4", "C2");
        saved(descending(FormulaTemplates.crosstab("D4", "PREV_PERIOD(C4, C2)"), "C2"));
        // In descending order of anything else it goes in the order shown.
        saved(descending(FormulaTemplates.crosstab("D4", "RUNNING(C4, A4)"), "A4"));
    }

    static ObjectNode descending(ObjectNode template, String cell) {
        template.get("cells").valueStream().filter(node -> node.get("id").asString().equals(FormulaTemplates.id(cell)))
                .forEach(node -> ((ObjectNode) node.get("content")).put("direction", "DESC"));
        return template;
    }

    // ---- types -------------------------------------------------------------------------------------

    /** In {@link FormulaTemplates#types}: A text, B number, C date, D date-time, E boolean, F a month, H a text cell. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", quoteCharacter = '`', textBlock = """
            B1 + 1                                 | NUMBER   | -
            A1 + 1                                 | -        | A1
            1 - C1                                 | -        | C1
            1 * (C1 = C1)                          | -        | -
            -A1                                    | -        | A1
            ROUND(A1, 1)                           | -        | A1
            ABS(E1)                                | -        | E1
            A1 = "x"                               | BOOLEAN  | -
            A1 < "x"                               | BOOLEAN  | -
            A1 = 1                                 | -        | A1
            1 = A1                                 | -        | A1
            C1 >= C1                               | BOOLEAN  | -
            C1 = D1                                | -        | C1
            C1 = F1                                | BOOLEAN  | -
            D1 = F1                                | -        | D1
            E1 = (1 = 1)                           | BOOLEAN  | -
            E1 <> E1                               | BOOLEAN  | -
            E1 < E1                                | -        | E1
            (1 = 1) > (1 = 1)                      | -        | -
            IF(E1, "a", A1)                        | TEXT     | -
            IF(E1, C1, C1)                         | DATE     | -
            IF(B1, 1, 2)                           | -        | B1
            IF(E1, 1, "a")                         | -        | -
            IF(E1, 1, A1)                          | -        | A1
            IFNULL(A1, "")                         | TEXT     | -
            IFNULL(A1, 0)                          | -        | A1
            IFNULL(D1, D1)                         | DATETIME | -
            ISNULL(A1)                             | BOOLEAN  | -
            ISNULL(H1)                             | -        | H1
            ISNULL(A1 + 1)                         | -        | A1
            H1                                     | -        | H1
            SUM(B1)                                | NUMBER   | -
            SUM(A1)                                | -        | A1
            AVG(C1)                                | -        | C1
            SUM(H1, ALL)                           | -        | H1
            COUNT(E1)                              | NUMBER   | -
            COUNT(A1)                              | NUMBER   | -
            MAX(B1)                                | NUMBER   | -
            MIN(C1)                                | DATE     | -
            MAX(D1)                                | DATETIME | -
            MIN(F1)                                | DATE     | -
            MAX(A1)                                | -        | A1
            MIN(E1)                                | -        | E1
            """)
    void types(String formula, FormulaType type, String related) {
        boolean aggregate = formula.matches("(SUM|AVG|COUNT|MIN|MAX)\\(.*");
        ObjectNode template = FormulaTemplates.types(aggregate ? "B9" : "G1", formula);

        if (type != null) {
            assertThat(checked(template)).singleElement().extracting(CheckedFormula::type).isEqualTo(type);
        } else {
            assertRefused(template, TYPE_MISMATCH, aggregate ? "B9" : "G1", related);
        }
    }

    @Test
    void typesOfTheOtherCopiesAndOfOtherFormulas() {
        assertThat(checked(FormulaTemplates.twoLevels("E3", "PREV_ROW(B3)", "F3", "ISNULL(E3)", "G3", "RUNNING(C3)")))
                .extracting(formula -> formula.cell().id(), CheckedFormula::type).containsExactly(
                        tuple("c-e3", FormulaType.TEXT), tuple("c-f3", FormulaType.BOOLEAN),
                        tuple("c-g3", FormulaType.NUMBER));
        assertRefused(FormulaTemplates.twoLevels("E3", "RUNNING(B3)"), TYPE_MISMATCH, "E3", "B3");
        assertRefused(FormulaTemplates.twoLevels("E3", "PREV_ROW(A1)"), TYPE_MISMATCH, "E3", "A1");
        assertRefused(FormulaTemplates.twoLevels("E3", "\"a\"", "F3", "E3 + 1"), TYPE_MISMATCH, "F3", "E3");
        assertRefused(FormulaTemplates.twoLevels("E3", "\"a\"", "E4", "SUM(E3)"), TYPE_MISMATCH, "E4", "E3");
        // A number, but not to be added up.
        assertRefused(FormulaTemplates.twoLevels("E3", "RUNNING(N3)"), NOT_SUMMABLE, "E3", "N3");
    }

    /** The first problem from the inside out and from left to right. */
    @Test
    void oneProblemPerFormula() {
        assertRefused(FormulaTemplates.twoLevels("E4", "SUM(D3) + C3"), NOT_SUMMABLE, "E4", "D3");
        assertRefused(FormulaTemplates.twoLevels("E4", "C3 + SUM(D3)"), REFERENCE_AMBIGUOUS, "E4", "C3");
        assertRefused(FormulaTemplates.twoLevels("E3", "\"a\" + SUM(C3)"), ONLY_ONE_COPY, "E3", "C3");
        assertRefused(FormulaTemplates.twoLevels("E4", "SUM(B4)"), TYPE_MISMATCH, "E4", "B4");
    }

    // ---- between formulas --------------------------------------------------------------------------

    @Test
    void whatRefersToAFormulaWithAProblemIsNotReported() {
        List<ReportProblem> problems = Templates.problems(() -> Templates.validate(FormulaTemplates.twoLevels(
                "E4", "SUM(F3) + C3", "E3", "A3 + 1", "F3", "E3 * 2", "F4", "C3", "G3", "C3 + 1"), DATASETS));

        // E4 has a problem of its own, but refers to E3 over F3.
        assertThat(problems).extracting(ReportProblem::cellId, ReportProblem::reason)
                .containsExactly(tuple("c-e3", TYPE_MISMATCH), tuple("c-f4", REFERENCE_AMBIGUOUS));
    }

    @Test
    void everyFormulaInACircleIsReported() {
        // E3 → F3 → G3 → E3; H3 leads into it, I3 out of it, J3 is alone in another.
        List<ReportProblem> problems = Templates.problems(() -> Templates.validate(FormulaTemplates.twoLevels(
                "E3", "I3 + F3", "F3", "C3 * G3", "G3", "RUNNING(E3)", "H3", "E3", "I3", "C3",
                "J3", "PREV_ROW(J3)"), DATASETS));

        assertThat(problems).extracting(ReportProblem::cellId, ReportProblem::relatedCellId, ReportProblem::reason)
                .containsExactly(tuple("c-e3", "c-f3", FORMULA_CYCLE), tuple("c-f3", "c-g3", FORMULA_CYCLE),
                        tuple("c-g3", "c-e3", FORMULA_CYCLE), tuple("c-j3", "c-j3", FORMULA_CYCLE));
    }

    /** What lies between two circles is in none, and the cell named is of the same circle. */
    @Test
    void twoCirclesInARow() {
        List<ReportProblem> problems = Templates.problems(() -> Templates.validate(FormulaTemplates.twoLevels(
                "E3", "G3 + F3", "F3", "E3", "G3", "H3", "H3", "I3", "I3", "H3"), DATASETS));

        assertThat(problems).extracting(ReportProblem::cellId, ReportProblem::relatedCellId)
                .containsExactly(tuple("c-e3", "c-f3"), tuple("c-f3", "c-e3"), tuple("c-h3", "c-i3"),
                        tuple("c-i3", "c-h3"));
    }

    /** A direction is an expanding cell: naming a formula there is wrong, but no circle. */
    @Test
    void aDirectionIsNoDependency() {
        assertRefused(FormulaTemplates.twoLevels("E3", "RUNNING(C3, E3)"), DIRECTION_INVALID, "E3", "E3");
    }

    @Test
    void theOrderToCalculateIn() {
        List<CheckedFormula> formulas = checked(FormulaTemplates.twoLevels("E3", "SUM(F4, ALL)", "F4", "SUM(G3)",
                "G3", "C3 * 2", "H3", "1", "F5", "C5"));

        assertThat(formulas).extracting(formula -> formula.cell().id())
                .containsExactly("c-g3", "c-f4", "c-e3", "c-h3", "c-f5");
    }

    /** As long a chain as a template has cells, sent in a shuffled order: no recursion over other formulas. */
    @Test
    void aChainOfTwoThousandFormulas() {
        int count = 2000;
        ObjectNode template = Templates.json("{'templateVersion':1,'rowCount':200,'columnCount':50,'sources':[]}");
        ArrayNode cells = template.putArray("cells");
        List<Integer> order = IntStream.range(0, count).boxed().collect(Collectors.toList());
        Collections.shuffle(order, new Random(588));
        for (int i : order) {
            cells.addObject().put("id", "f" + i).put("row", i / 50 + 1).put("column", i % 50 + 1).putObject("content")
                    .put("type", "FORMULA").put("expression", i == count - 1 ? "1" : "{f" + (i + 1) + "} + 1");
        }

        assertThat(checked(template)).hasSize(count).first().extracting(formula -> formula.cell().id())
                .isEqualTo("f1999");

        cells.valueStream().filter(cell -> cell.get("id").asString().equals("f1999"))
                .forEach(cell -> ((ObjectNode) cell.get("content")).put("expression", "{f0}"));
        assertThat(Templates.problems(() -> Templates.validate(template, DATASETS))).hasSize(50)
                .allMatch(problem -> problem.reason() == FORMULA_CYCLE);
    }

    static List<CheckedFormula> checked(ObjectNode raw) {
        Parents parents = Templates.validate(raw, DATASETS);
        ReportTemplate template = Templates.normalized(raw);
        Map<String, Integer> indices = new HashMap<>();
        for (Cell cell : template.cells()) {
            indices.put(cell.id(), indices.size());
        }
        return FormulaChecks.check(template, parents, DATASETS, indices);
    }
}
