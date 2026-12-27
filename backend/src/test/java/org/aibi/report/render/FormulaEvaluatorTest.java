package org.aibi.report.render;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.type.DataType;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.result.ValueNotUniqueDetails;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.report.formula.CellCopies;
import org.aibi.report.formula.FormulaEvaluator;
import org.aibi.report.formula.FormulaTemplates;
import org.aibi.report.template.Axis;
import org.aibi.report.template.ReportTemplate;
import org.aibi.report.template.ReportTooLargeDetails;
import org.aibi.report.template.ReportTooLargeDetails.Limit;
import org.aibi.report.template.SentPositions;
import org.aibi.report.template.TemplateValidator;
import org.aibi.report.template.Templates;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import tools.jackson.databind.node.ObjectNode;

/** {@link FormulaEvaluator} through the layout of a report (openapi {@code ReportFormulaContent}, CR-008 §5.5). */
class FormulaEvaluatorTest {

    private static final Map<Long, DatasetLookup.Dataset> DATASETS = Templates.fixtureDatasets();
    /** 1 and 33 zeros, the largest power of 10 that can be written. */
    private static final String E33 = "1" + "0".repeat(33);
    private static final String E297 = Collections.nCopies(9, E33).stream().collect(Collectors.joining(" * "));

    // ---- single values -------------------------------------------------------------------------------

    /** The amount C5 is 10.5 and the quantity L5 is empty. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\0', textBlock = """
            1 + 2 * 3                                    | 7
            2 - 3 - 4                                    | -5
            8 / 4 / 2                                    | 1
            -C5 - 1                                      | -11.5
            -(C5 - 1)                                    | -9.5
            C5 + L5                                      | null
            L5 - C5                                      | null
            L5 * 0                                       | null
            L5 / C5                                      | null
            C5 / L5                                      | null
            -L5                                          | null
            C5 / 0                                       | null
            0 / 0                                        | null
            C5 / (C5 - 10.5)                             | null
            IFNULL(C5 / 0, 7)                            | 7
            0 / C5                                       | 0
            C5 = 10.50                                   | true
            C5 <> 10.50                                  | false
            1 < 1                                        | false
            1 < 2                                        | true
            1 <= 1                                       | true
            2 <= 1                                       | false
            1 > 1                                        | false
            2 > 1                                        | true
            1 >= 1                                       | true
            1 >= 2                                       | false
            C5 > L5                                      | null
            L5 = L5                                      | null
            L5 <> C5                                     | null
            IF(C5 > 1, "yes", "no")                      | yes
            IF(C5 < 1, "yes", "no")                      | no
            IF(L5 > 1, "yes", "no")                      | null
            IF(ISNULL(L5), "yes", "no")                  | yes
            IF(C5 > 1, L5, 1)                            | null
            ISNULL(C5)                                   | false
            ISNULL(C5 / 0)                               | true
            IFNULL(L5, 3)                                | 3
            IFNULL(C5, 3)                                | 10.5
            IFNULL(L5, L5)                               | null
            ROUND(2.5, 0)                                | 3
            ROUND(-2.5, 0)                               | -3
            ROUND(2.4999, 0)                             | 2
            ROUND(1.005, 2)                              | 1.01
            ROUND(C5, 8)                                 | 10.5
            ROUND(L5, 2)                                 | null
            ABS(-3)                                      | 3
            ABS(C5)                                      | 10.5
            ABS(L5)                                      | null
            "East" = "east"                              | false
            "a" = "a"                                    | true
            "a" < "B"                                    | false
            "ab" > "a"                                   | true
            "" < "a"                                     | true
            "\uFF21" < "\uD83D\uDE00"                    | true
            "\uD83D\uDE00" > "\uFF21"                    | true
            "\uD83D\uDE01" > "\uD83D\uDE00"              | true
            1 / 3                                        | 0.33333333
            2 / 3                                        | 0.66666667
            1 / 3 = 0.3333333333333333333333333333333333 | true
            2 / 3 = 0.6666666666666666666666666666666667 | true
            1 / 3 * 3                                    | 1
            1 / 3 * 3 = 1                                | false
            0.000000004                                  | 0
            -0.000000004                                 | 0
            0.000000005                                  | 0.00000001
            100 * 10                                     | 1000
            """)
    void aSingleValue(String formula, String expected) {
        assertThat(text(value(formula, row(1, null, null, null, null, "10.5"))))
                .isEqualTo(expected.equals("null") ? null : expected);
    }

    /** The value of E5, which appears once. */
    private static Object value(String formula, Object[]... rows) {
        return values(FormulaTemplates.twoLevels("E5", formula), "E5", rows).getFirst();
    }

    /** What is shown is rounded, what another formula takes is not. */
    @Test
    void roundingIsOnlyForTheResult() {
        ObjectNode template = FormulaTemplates.twoLevels("E5", "10 / 3", "F5", "E5 * 300000000", "G5", "E5 = 3.33333333");

        assertThat(texts(values(template, "E5"))).containsExactly("3.33333333");
        assertThat(texts(values(template, "F5"))).containsExactly("1000000000");
        assertThat(values(template, "G5")).containsExactly(false);
    }

    /** Integers above 2^63 are BigIntegers; formulas see one kind of number. */
    @Test
    void integersOfAnySizeAreNumbers() {
        Object[] row = row(1, null, null, null, null, null);
        row[9] = new BigInteger("18446744073709551615");

        assertThat(texts(values(FormulaTemplates.twoLevels("E5", "L5 + 1"), "E5", row)))
                .containsExactly("18446744073709551616");
    }

    @Test
    void theTypeOfTheResultIsThatOfTheFormula() {
        ObjectNode template = FormulaTemplates.types("G1", "B1 * 1", "I1", "A1", "J1", "C1", "K1", "D1", "L1", "E1", "M1",
                "F1");
        Object[] row = row(1, "2026-02-03", "A", "K", null, "2");
        row[3] = LocalDateTime.of(2026, 2, 3, 4, 5, 6);
        row[11] = true;

        Map<String, Object> expected = Map.of("G1", new BigDecimal("2"), "I1", "A", "J1", row[2], "K1", row[3], "L1", true,
                "M1", LocalDate.of(2026, 2, 1));
        Map<String, DataType> types = Map.of("G1", DataType.DECIMAL, "I1", DataType.STRING, "J1", DataType.DATE, "K1",
                DataType.DATETIME, "L1", DataType.BOOLEAN, "M1", DataType.DATE);
        expected.forEach((place, value) -> {
            ReportResult.Cell cell = cells(template, place, row).result().getFirst();
            assertThat(cell.value()).as(place).isEqualTo(value);
            ReportResult.Style style = cells(template, place, row).styles().get(cell.style());
            assertThat(style.dataType()).as(place).isEqualTo(types.get(place));
            assertThat(style.timeGrain()).as(place).isNull();
        });
    }

    @Test
    void datesTimesAndBooleansAreCompared() {
        Object[] row = row(1, "2026-02-03", "A", "K", null, "2");
        row[3] = LocalDateTime.of(2026, 2, 3, 4, 5, 6);
        row[11] = true;
        Object[] later = row(2, "2026-02-13", "A", "K", null, "3");
        later[3] = LocalDateTime.of(2026, 2, 3, 4, 5, 7);
        later[11] = null;

        for (String isTrue : List.of("C1 > F1", "C1 <= C1", "D1 = D1", "ISNULL(PREV_ROW(C1)) = (B1 = 2)",
                "IFNULL(E1 = E1, 1 = 1)")) {
            assertThat(values(FormulaTemplates.types("G1", isTrue), "G1", row, later)).as(isTrue)
                    .containsExactly(true, true);
        }
        assertThat(values(FormulaTemplates.types("G1", "E1 <> E1"), "G1", row, later)).containsExactly(false, null);
        assertThat(values(FormulaTemplates.types("B9", "MIN(C1)"), "B9", row, later)).containsExactly(row[2]);
        assertThat(values(FormulaTemplates.types("B9", "MAX(C1)"), "B9", row, later)).containsExactly(later[2]);
        assertThat(values(FormulaTemplates.types("B9", "MIN(D1)"), "B9", row, later)).containsExactly(row[3]);
        assertThat(values(FormulaTemplates.types("B9", "MAX(D1)"), "B9", row, later)).containsExactly(later[3]);
        assertThat(texts(values(FormulaTemplates.types("B9", "COUNT(E1)"), "B9", row, later))).containsExactly("1");
    }

    // ---- several copies ------------------------------------------------------------------------------

    /** Region A: city K 1, city L empty; region B: city K 4 and 8; region C without an amount. */
    private static final Object[][] REGIONS = {row(1, null, "A", "K", 1L, "1"), row(2, null, "A", "L", null, null),
            row(3, null, "B", "K", 2L, "4"), row(4, null, "B", "M", null, "8"), row(5, null, "C", "K", null, null)};

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            E3 | C3                      | 1 null 4 8 null
            E3 | C4                      | 1 1 12 12 null
            E3 | C3 / C4                 | 1 null 0.33333333 0.66666667 null
            E3 | C3 / SUM(C3, ALL)       | 0.07692308 null 0.30769231 0.61538462 null
            E3 | COUNT(C3, ALL)          | 3 3 3 3 3
            E3 | RUNNING(C3)             | 1 1 4 12 null
            E3 | PREV_ROW(C3)            | null 1 null 4 null
            E3 | RUNNING(C4, A3)         | 1 1 13 13 13
            E3 | PREV_ROW(C4, A3)        | null null 1 1 12
            E4 | SUM(C3)                 | 1 12 null
            E4 | AVG(C3)                 | 1 6 null
            E4 | COUNT(C3)               | 1 2 0
            E4 | COUNT(B3)               | 2 2 1
            E4 | MIN(C3)                 | 1 4 null
            E4 | MAX(C3)                 | 1 8 null
            E4 | SUM(C3, ALL)            | 13 13 13
            E4 | AVG(C3, ALL)            | 4.33333333 4.33333333 4.33333333
            E4 | MIN(C3, ALL)            | 1 1 1
            E4 | MAX(C3, ALL)            | 8 8 8
            E4 | RUNNING(C4)             | 1 13 13
            E5 | SUM(C3)                 | 13
            E5 | COUNT(C4)               | 2
            E5 | AVG(C4)                 | 6.5
            """)
    void overSeveralCopies(String place, String formula, String expected) {
        assertThat(texts(values(FormulaTemplates.twoLevels(place, formula), place, REGIONS)))
                .containsExactly(copies(expected));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            SUM(C3)      | null
            AVG(C3)      | null
            MIN(C3)      | null
            MAX(C3, ALL) | null
            COUNT(C3)    | 0
            SUM(K3)      | null
            """)
    void withoutAnyCopy(String formula, String expected) {
        assertThat(texts(values(FormulaTemplates.twoLevels("E5", formula), "E5"))).containsExactly(copies(expected));
    }

    /**
     * Regions A and B, quarters 2025-04, 2025-07 and 2026-01. A has 1, 2 and 4, B has 8 in the first and 16 in the last.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            D4 | C4                          | 1 2 4 8 null 16
            D4 | C5                          | 9 2 20 9 2 20
            D4 | PREV_PERIOD(C4, C2)         | null 1 null null 8 null
            D4 | PREV_PERIOD(C4, C2, 2)      | null null 2 null null null
            D4 | PREV_PERIOD(C4, C2, 3)      | null null 1 null null 8
            D4 | PREV_ROW(C4, A4)            | null null null 1 2 4
            D4 | RUNNING(C4, C2)             | 1 3 7 8 8 24
            D4 | RUNNING(C4, A4)             | 1 2 4 9 2 20
            D5 | SUM(C4)                     | 9 2 20
            D5 | COUNT(C4)                   | 2 1 2
            D5 | SUM(C4, ALL)                | 31 31 31
            D5 | RUNNING(C5)                 | 9 11 31
            F4 | SUM(C4)                     | 7 24
            F4 | MAX(C2)                     | 2026-01-01 2026-01-01
            F5 | SUM(C4)                     | 31
            """)
    void inBothDirections(String place, String formula, String expected) {
        assertThat(texts(values(FormulaTemplates.crosstab(place, formula), place,
                row(1, "2025-06-30", "A", null, null, "1"), row(2, "2025-07-01", "A", null, null, "2"),
                row(3, "2026-03-31", "A", null, null, "4"), row(4, "2025-04-01", "B", null, null, "8"),
                row(5, "2026-01-01", "B", null, null, "16"))))
                .containsExactly(copies(expected));
    }

    /**
     * Cities K and L come again in region B. A: K 1 and 2, L 4 and empty; B: K 8, L 16 and 32, M 64. So the city totals are
     * 3, 4, 8, 48 and 64, those of the regions 7 and 120.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            F2 | RUNNING(E2)              | 1 3 4 4 8 16 48 64
            F2 | RUNNING(E2, C2)          | 1 3 4 4 8 16 48 64
            F2 | PREV_ROW(E2)             | null 1 null 4 null null 16 null
            F2 | E3                       | 3 3 4 4 8 48 48 64
            F2 | E4                       | 7 7 7 7 120 120 120 120
            F2 | SUM(E3, ALL)             | 127 127 127 127 127 127 127 127
            F2 | RUNNING(E3)              | 3 3 7 7 8 56 56 120
            F2 | PREV_ROW(E3)             | null null 3 3 null 8 8 48
            F2 | SUM(E2, ALL)             | 127 127 127 127 127 127 127 127
            F3 | SUM(E2)                  | 3 4 8 48 64
            F3 | COUNT(E2)                | 2 1 1 2 1
            F3 | MAX(E2)                  | 2 4 8 32 64
            F3 | AVG(E2)                  | 1.5 4 8 24 64
            F3 | SUM(E2, ALL)             | 127 127 127 127 127
            F3 | E3 / E4 * 7 * 120        | 360 480 56 336 448
            F3 | RUNNING(E3)              | 3 7 8 56 120
            F3 | PREV_ROW(E3)             | null 3 null 8 48
            F3 | RUNNING(E4)              | 7 7 127 127 127
            F3 | PREV_ROW(E4)             | null null 7 7 7
            F4 | SUM(E2)                  | 7 120
            F4 | SUM(E3)                  | 7 120
            F4 | COUNT(E3)                | 2 3
            F4 | COUNT(C2)                | 4 4
            F4 | RUNNING(E4)              | 7 127
            F5 | SUM(E2)                  | 127
            F5 | SUM(E3) + SUM(E4)        | 254
            """)
    void inThreeLevelsDown(String place, String formula, String expected) {
        assertThat(texts(values(FormulaTemplates.threeLevelsDown(place, formula), place,
                row(1, null, "A", "K", null, "1"), row(2, null, "A", "K", null, "2"), row(3, null, "A", "L", null, "4"),
                row(4, null, "A", "L", null, null), row(5, null, "B", "K", null, "8"), row(6, null, "B", "L", null, "16"),
                row(7, null, "B", "L", null, "32"), row(8, null, "B", "M", null, "64")))).containsExactly(copies(expected));
    }

    /** The same numbers in quarters: A K 2025-01 and 04, A L 2025-04 and 07, B K 2025-07, B L 2025-07 and 10, B M 2026-01. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            B7 | RUNNING(B5)              | 1 3 4 4 8 16 48 64
            B7 | PREV_PERIOD(B5)          | null 1 null 4 null null 16 null
            B7 | C5                       | 3 3 4 4 8 48 48 64
            B7 | D5                       | 7 7 7 7 120 120 120 120
            B7 | RUNNING(C5)              | 3 3 7 7 8 56 56 120
            B7 | PREV_ROW(C5)             | null null 3 3 null 8 8 48
            C7 | SUM(B5)                  | 3 4 8 48 64
            C7 | COUNT(B5)                | 2 1 1 2 1
            C7 | RUNNING(C5)              | 3 7 8 56 120
            C7 | PREV_ROW(C5)             | null 3 null 8 48
            C7 | C5 / D5 * 7 * 120        | 360 480 56 336 448
            D7 | SUM(B5)                  | 7 120
            D7 | SUM(C5)                  | 7 120
            D7 | RUNNING(D5)              | 7 127
            E7 | SUM(B5)                  | 127
            """)
    void inThreeLevelsAcross(String place, String formula, String expected) {
        assertThat(texts(values(FormulaTemplates.threeLevelsAcross(place, formula), place,
                row(1, "2025-01-01", "A", "K", null, "1"), row(2, "2025-04-01", "A", "K", null, "2"),
                row(3, "2025-04-01", "A", "L", null, "4"), row(4, "2025-07-01", "A", "L", null, null),
                row(5, "2025-07-01", "B", "K", null, "8"), row(6, "2025-07-01", "B", "L", null, "16"),
                row(7, "2025-10-01", "B", "L", null, "32"), row(8, "2026-01-01", "B", "M", null, "64"))))
                .containsExactly(copies(expected));
    }

    /**
     * City K of region A has 1, 2 and 4 in 2025-01, 2025-04 and 2026-01, and city K of region B 8 and 16 in the last two.
     * Three quarters before 2026-01 is 2025-04, but in another year.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            D4 | RUNNING(C4, C3)          | 1 3 4 null 8 16
            D4 | RUNNING(C4, B4)          | 1 2 4 null 8 16
            D4 | PREV_PERIOD(C4, C3)      | null 1 null null null null
            D4 | PREV_PERIOD(C4, C3, 3)   | null null null null null null
            D4 | E4                       | 3 3 4 8 8 16
            D4 | C5                       | 1 2 4 null 8 16
            D5 | SUM(C4)                  | 1 2 4 null 8 16
            D6 | SUM(C4)                  | 1 10 20
            F4 | SUM(C4)                  | 3 4 8 16
            F4 | PREV_PERIOD(E4, C2)      | null 3 null 8
            F5 | SUM(C4)                  | 3 4 8 16
            F6 | SUM(C4)                  | 11 20
            H4 | SUM(C4)                  | 7 24
            H5 | SUM(E4)                  | 7 24
            H6 | SUM(C5)                  | 31
            """)
    void inTwoLevelsBothWays(String place, String formula, String expected) {
        assertThat(texts(values(FormulaTemplates.twoLevelsBothWays(place, formula), place,
                row(1, "2025-01-01", "A", "K", null, "1"), row(2, "2025-04-01", "A", "K", null, "2"),
                row(3, "2026-01-01", "A", "K", null, "4"), row(4, "2025-04-01", "B", "K", null, "8"),
                row(5, "2026-01-01", "B", "K", null, "16")))).containsExactly(copies(expected));
    }

    /** Rows that are alike in everything are still different copies. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            E2 | RUNNING(D2)      | null 5 5 10 1 1
            E2 | PREV_ROW(D2)     | null null 5 null null 1
            E2 | C2 * D2          | null 15 null 15 2 null
            E2 | D2 / SUM(D2, ALL) | null 0.45454545 null 0.45454545 0.09090909 null
            E2 | COUNT(D2, ALL)   | 3 3 3 3 3 3
            E2 | RUNNING(D2, B2)  | null 5 5 10 1 1
            E3 | SUM(D2)          | 11
            E3 | AVG(D2)          | 3.66666667
            E3 | COUNT(B2)        | 6
            """)
    void inDetailRows(String place, String formula, String expected) {
        assertThat(texts(values(FormulaTemplates.detailRows(place, formula), place, row(7, null, null, "K", 1L, null),
                row(8, null, null, "K", 3L, "5"), row(8, null, null, "K", null, null), row(8, null, null, "K", 3L, "5"),
                row(9, null, null, "L", 2L, "1"), row(9, null, null, "L", 2L, null)))).containsExactly(copies(expected));
    }

    /** One period missing each, and one across the end of a year or month. The first of all has none before. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            DAY     | 2024-02-28 2024-02-29 2024-03-01 2024-03-03            | 1 | null 1 2 null
            DAY     | 2024-02-28 2024-02-29 2024-03-01 2024-03-03            | 2 | null null 1 3
            WEEK    | 2024-12-23 2025-01-01 2025-01-06 2025-01-22            | 1 | null 1 2 null
            WEEK    | 2024-12-23 2025-01-01 2025-01-06 2025-01-22            | 2 | null null 1 3
            MONTH   | 2024-12-31 2025-01-01 2025-03-31 2025-04-01            | 1 | null 1 null 3
            MONTH   | 2024-01-31 2024-02-29 2025-01-31 2025-02-28            | 12 | null null 1 2
            QUARTER | 2024-09-30 2024-10-01 2025-02-28 2025-08-31            | 1 | null 1 2 null
            QUARTER | 2024-09-30 2024-10-01 2025-02-28 2025-08-31            | 2 | null null 1 3
            YEAR    | 2020-02-29 2021-12-31 2023-01-01 2024-06-01            | 1 | null 1 null 3
            YEAR    | 2020-02-29 2021-12-31 2023-01-01 2024-06-01            | 366 | null null null null
            """)
    void aPeriodBefore(TimeGrain grain, String days, int periods, String expected) {
        String[] dates = days.split(" ");
        Object[][] rows = IntStream.range(0, dates.length)
                .mapToObj(i -> row(i, dates[i], null, null, null, String.valueOf(i + 1))).toArray(Object[][]::new);
        String formula = "PREV_PERIOD(B1, " + periods + ")";

        assertThat(texts(values(byDate(grain, "ASC", formula), "C1", rows))).containsExactly(copies(expected));
        assertThat(texts(values(byDate(grain, "DESC", formula), "C1", rows)))
                .containsExactlyElementsOf(Arrays.asList(copies(expected)).reversed());
    }

    /** Orders without a date are a group of their own that is no period. */
    @Test
    void noPeriodIsBeforeOrAfterAnEmptyDate() {
        Object[][] rows = {row(1, "2025-01-01", null, null, null, "1"), row(2, null, null, null, null, "2")};

        assertThat(values(byDate(TimeGrain.MONTH, "ASC", "PREV_PERIOD(B1)"), "C1", rows)).containsExactly(null, null);
    }

    /** The same month in another region is no month before. */
    @Test
    void aPeriodBeforeIsInTheSameOuterCopy() {
        ObjectNode template = byRegionAndDate(TimeGrain.MONTH, "PREV_PERIOD(B1)");

        assertThat(texts(values(template, "C1", row(1, "2025-01-01", "A", null, null, "1"),
                row(2, "2025-02-01", "A", null, null, "2"), row(3, "2025-02-01", "B", null, null, "4"),
                row(4, "2025-03-01", "B", null, null, "8"), row(5, "2025-01-01", "C", null, null, "16"),
                row(6, "2025-02-01", "C", null, null, "32"))))
                .containsExactly(null, "1", null, "4", null, "16");
    }

    /** The 34th digit is still there, and a 5 as the 35th rounds it up, also where it is even. */
    @Test
    void sumsAndProductsHave34DigitsRoundedHalfUp() {
        for (String[] numbers : new String[][] {
                {"123456789012345678901234567890", "0.0001", "123456789012345678901234567890.0001"},
                {"1234567890123456789012345678901234", "0.5", "1234567890123456789012345678901235"},
                {"-1234567890123456789012345678901234", "-0.5", "-1234567890123456789012345678901235"}}) {
            Object[][] rows = {row(1, null, "A", "K", null, numbers[0]), row(2, null, "A", "L", null, numbers[1])};
            assertThat(texts(values(FormulaTemplates.twoLevels("E4", "SUM(C3)"), "E4", rows))).containsExactly(numbers[2]);
            assertThat(texts(values(FormulaTemplates.twoLevels("E3", "RUNNING(C3)"), "E3", rows)).getLast())
                    .isEqualTo(numbers[2]);
            assertThat(texts(values(FormulaTemplates.twoLevels("E3", "IFNULL(PREV_ROW(C3), 0) + C3"), "E3", rows)).getLast())
                    .isEqualTo(numbers[2]);
        }
        Object[] row = row(1, null, "A", "K", null, "2469135780246913578024691357802469");
        assertThat(texts(values(FormulaTemplates.twoLevels("E5", "C5 * 5"), "E5", row)))
                .containsExactly("12345678901234567890123456789012350");
        assertThat(texts(values(FormulaTemplates.twoLevels("E5", "C5 / 2"), "E5", row)))
                .containsExactly("1234567890123456789012345678901235");
    }

    private static ObjectNode byRegionAndDate(TimeGrain grain, String formula) {
        ObjectNode template = byDate(grain, "ASC", formula);
        template.put("columnCount", 4);
        template.withArray("cells").add(Templates.json("{'id':'c-d1','row':1,'column':4,'expand':'DOWN','leftParent':"
                + "{'mode':'NONE'},'content':{'type':'GROUP','sourceId':'s1','fieldId':104}}"));
        ((ObjectNode) template.at("/cells/0")).putObject("leftParent").put("mode", "CELL").put("cellId", "c-d1");
        return template;
    }

    private static ObjectNode byDate(TimeGrain grain, String direction, String formula) {
        return Templates.json("""
                {'templateVersion':1,'rowCount':1,'columnCount':3,'sources':[{'id':'s1','name':'订单','datasetId':1}],
                 'cells':[{'id':'c-a1','row':1,'column':1,'expand':'DOWN','content':{'type':'GROUP','sourceId':'s1',
                  'fieldId':102,'timeGrain':'%s','direction':'%s'}},
                  {'id':'c-b1','row':1,'column':2,'content':{'type':'AGGREGATE','sourceId':'s1','fieldId':110,
                  'aggregation':'SUM'}},
                  {'id':'c-c1','row':1,'column':3,'content':{'type':'FORMULA','expression':'%s'}}]}""".formatted(grain,
                direction, FormulaTemplates.expression(formula)));
    }

    // ---- limits --------------------------------------------------------------------------------------

    @Test
    void numbersFrom1E308OnAreRefused() {
        assertThat(text(value(E297 + " * 10000000000"))).isEqualTo("1" + "0".repeat(307));
        for (String formula : List.of(E297 + " * 100000000000", "-" + E297 + " * 100000000000",
                "0 * (" + E297 + " * 100000000000)", E297 + " / (1 / 100000000000)")) {
            assertOverflow(FormulaTemplates.twoLevels("F5", "1", "E5", formula));
        }
        // What is not needed is not calculated.
        assertThat(text(value("IF(1 = 1, 5, " + E297 + " * 100000000000)"))).isEqualTo("5");
        assertThat(text(value("IFNULL(5, " + E297 + " * 100000000000)"))).isEqualTo("5");
    }

    private static void assertOverflow(ObjectNode template) {
        ApiException refused = refused(template);
        assertThat(refused).hasMessage("E5 的公式结果太大，请检查公式");
        assertThat(refused.code()).isEqualTo(ErrorCode.REPORT_DATA_INVALID);
        assertThat(refused.details()).isEqualTo(new ReportDataInvalidDetails(
                ReportDataInvalidDetails.Reason.FORMULA_OVERFLOW, "c-e5", null));
    }

    @Test
    void sumsAndFetchedNumbersAreLimitedAlike() {
        Object[] large = row(1, null, "A", "K", null, "9E307");
        assertThat(text(value("SUM(C4)", large))).isEqualTo("9" + "0".repeat(307));
        for (Object[][] rows : List.of(new Object[][] {large, row(2, null, "B", "K", null, "1E307")},
                new Object[][] {row(1, null, "A", "K", null, "1E308")})) {
            for (String formula : List.of("SUM(C4)", "C5", "MAX(C4) + SUM(C4)")) {
                assertThat(refused(FormulaTemplates.twoLevels("E5", formula), rows).details())
                        .extracting("reason").hasToString("FORMULA_OVERFLOW");
            }
            assertThat(refused(FormulaTemplates.twoLevels("E4", "RUNNING(C4)"), rows).details())
                    .extracting("reason").hasToString("FORMULA_OVERFLOW");
        }
    }

    @Test
    void numbersBelow1EMinus308AreZero() {
        assertThat(value("1 / (" + E297 + ") / 100000000000 = 0")).isEqualTo(false);
        assertThat(value("1 / (" + E297 + ") / 1000000000000 = 0")).isEqualTo(true);
        assertThat(value("-1 / (" + E297 + ") / 1000000000000 = 0")).isEqualTo(true);
        assertThat(value("1 / (1 / (" + E297 + ") / 1000000000000)")).isNull();
    }

    /** Each the square of the one before: digits and decimal places would double every time. */
    @Test
    void aChainOfSquaresStaysSmall() {
        for (String first : List.of("0.00", "1.0000000001", "0.9999999999", "-0.1")) {
            List<String> formulas = new ArrayList<>(List.of("A1", first));
            IntStream.range(1, 200).forEach(i -> formulas.addAll(List.of("A" + (i + 1), "A" + i + " * A" + i)));
            ObjectNode template = Templates.json(
                    "{'templateVersion':1,'rowCount':200,'columnCount':1,'sources':[],'cells':[]}");
            for (int i = 0; i < formulas.size(); i += 2) {
                template.withArray("cells").addObject().put("id", FormulaTemplates.id(formulas.get(i)))
                        .put("row", i / 2 + 1).put("column", 1).putObject("content").put("type", "FORMULA")
                        .put("expression", FormulaTemplates.expression(formulas.get(i + 1)));
            }
            if (first.startsWith("1.")) {
                assertThat(refused(template).details()).extracting("reason").hasToString("FORMULA_OVERFLOW");
            } else {
                assertThat(texts(values(template, "A200"))).containsExactly("0");
            }
        }
    }

    /** 400 characters in each of 25,000 rows are exactly the limit; an inserted parameter counts along with them. */
    @Test
    void textsOfFormulasCountTowardsTheLimit() {
        ObjectNode template = FormulaTemplates.detailRows("E2", "IF(ISNULL(D2), \"" + "x".repeat(400) + "\", \"\")");
        Object[][] rows = IntStream.range(0, 25_001).mapToObj(i -> row(i, null, null, "K", null, i == 0 ? "1" : null))
                .toArray(Object[][]::new);
        assertThat(cells(template, "E2", rows).result()).hasSize(25_001);

        rows[0][10] = null;
        assertTextTooLong(template, Map.of(), rows);

        rows[0][10] = BigDecimal.ONE;
        ((ObjectNode) template.at("/cells/0")).set("content",
                Templates.json("{'type':'TEXT','text':'','parts':[{'type':'PARAMETER','parameterId':'p'}]}"));
        template.putArray("parameters").add(Templates.json("{'id':'p','name':'区域','type':'SINGLE_SELECT'}"));
        assertThat(layout(template, Map.of("c-a1", ""), rows).rowCount()).isGreaterThan(25_000);
        assertTextTooLong(template, Map.of("c-a1", "y"), rows);
    }

    private static void assertTextTooLong(ObjectNode template, Map<String, String> textValues, Object[]... rows) {
        ApiException refused = catchThrowableOfType(ApiException.class, () -> layout(template, textValues, rows));
        assertThat(refused.code()).isEqualTo(ErrorCode.REPORT_TOO_LARGE);
        assertThat(refused.details()).isEqualTo(new ReportTooLargeDetails(Limit.RESULT_TEXT_LENGTH, 10_000_000, null));
    }

    /** 架构 §2.15.10: whatever is wrong with the data comes before what formulas make of it. */
    @Test
    void aValueThatIsNotUniqueComesFirst() {
        ObjectNode template = FormulaTemplates.twoLevels("E3", "C5 * " + E297 + " * 100000000000");
        Object[] row = row(1, null, "A", "K", 1L, "1");

        assertThat(refused(template, row).details()).extracting("reason").hasToString("FORMULA_OVERFLOW");
        assertThat(refused(template, row, row(2, null, "A", "K", 2L, "1")).details())
                .isEqualTo(new ValueNotUniqueDetails("c-n3"));
    }

    // ---- effort --------------------------------------------------------------------------------------

    /**
     * How often anything about a copy is asked for, with 100,000 copies against 1,000: 100 times as often, not 10,000. The
     * counter ends a calculation that asks more, so that it fails rather than hangs.
     */
    @Test
    void theEffortGrowsWithTheCopiesNotWithTheirSquare() {
        List<ObjectNode> templates = List.of(
                FormulaTemplates.twoLevels("E3", "IFNULL(C3, 0) * 2 + K3", "F3", "RUNNING(E3)", "G3", "PREV_ROW(C3)", "H3",
                        "C3 / C4 + AVG(C4, ALL)", "I3", "SUM(E3, ALL) + COUNT(C3, ALL) + MAX(E3, ALL)", "J3",
                        "PREV_ROW(E3) / SUM(C3, ALL)", "E4", "SUM(C3) - MIN(E3)", "F4", "RUNNING(C4)", "E5", "SUM(C3) + AVG(E3)"),
                FormulaTemplates.crosstab("D4", "C4 / PREV_PERIOD(C4, C2) - RUNNING(C4, A4) + C4 / SUM(C4, ALL)",
                        "D5", "SUM(C4) + RUNNING(C5)", "F4", "SUM(C4) / COUNT(D4)", "G4", "PREV_ROW(F4)", "F5",
                        "SUM(C4)"),
                // Every other day only: whoever searches for the day before does not find it anywhere.
                byDate(TimeGrain.DAY, "ASC", "PREV_PERIOD(B1)"), byRegionAndDate(TimeGrain.DAY, "PREV_PERIOD(B1)"));
        for (ObjectNode raw : templates) {
            int nodes = 60;
            // Regions with one or ten cities (days) each, and all of them in one region; or 200 quarters.
            for (int outer : new int[] {1, 10, 0}) {
                long few = effort(raw, 1_000, outer, 1_000L * nodes);
                long start = System.nanoTime();
                long many = effort(raw, 100_000, outer, 100_000L * nodes);
                System.out.printf("FormulaEvaluatorTest: %,d lookups for 1,000 copies, %,d for 100,000 in %d ms%n", few,
                        many, (System.nanoTime() - start) / 1_000_000);
                assertThat(many).isLessThan(110 * few);
            }
        }
    }

    /**
     * @param perOuter copies of an inner cell in one of an outer one, 0 for all
     * @param limit    of the lookups
     */
    private static long effort(ObjectNode raw, int count, int perOuter, long limit) {
        ReportTemplate template = Templates.normalized(raw);
        TemplateValidator.Checked checked = TemplateValidator.validate(template, DATASETS, SentPositions.of(template));
        int columns = count / 500;
        long[] lookups = new long[1];
        int innermost = template.cells().stream()
                .mapToInt(cell -> checked.parents().anchors(Axis.ROWS, cell.id()).size()).max().orElseThrow();
        Function<String, CellCopies> copiesOf = cellId -> new CellCopies() {

            private final int rowAnchors = checked.parents().anchors(Axis.ROWS, cellId).size();
            private final int columnAnchors = checked.parents().anchors(Axis.COLUMNS, cellId).size();
            private final boolean isCrosstab = template.cells().stream().anyMatch(cell -> cell.id().equals("c-c2"));

            @Override
            public int count(Axis axis) {
                if (axis == Axis.COLUMNS) {
                    return columnAnchors == 0 ? 1 : columns;
                }
                return rowAnchors == 0 ? 1 : isCrosstab ? 500 : rowAnchors == innermost ? count
                        : perOuter == 0 ? 1 : count / perOuter;
            }

            @Override
            public int[] ordinals(Axis axis, int index) {
                look();
                return switch (axis == Axis.ROWS ? rowAnchors : columnAnchors) {
                    case 0 -> new int[0];
                    case 1 -> new int[] {index};
                    default -> new int[] {perOuter == 0 ? 0 : index / perOuter, index};
                };
            }

            @Override
            public Object value(int row, int column) {
                look();
                return switch (cellId) {
                    case "c-c2" -> LocalDate.of(2000, 1, 1).plusMonths(3L * column);
                    case "c-a1" -> LocalDate.of(2000, 1, 1).plusDays(2L * (perOuter == 0 ? row : row % perOuter));
                    default -> BigDecimal.valueOf(row % 97 + column + 1);
                };
            }

            private void look() {
                if (++lookups[0] > limit) {
                    throw new AssertionError("more than " + limit + " lookups for " + count + " copies");
                }
            }
        };
        Map<String, Object[][]> results = FormulaEvaluator.evaluate(checked.formulas(), checked.parents(), copiesOf,
                length -> { });
        assertThat(results).hasSize(checked.formulas().size());
        assertThat(results.values().stream().mapToInt(values -> values.length * values[0].length).max())
                .hasValue(count);
        return lookups[0];
    }

    // ---- helpers -------------------------------------------------------------------------------------

    /** Of the columns that the {@link FormulaTemplates} use, at the field ID − 100. */
    private static Object[] row(long id, String day, String region, String city, Long quantity, String amount) {
        Object[] row = new Object[12];
        row[1] = id;
        row[2] = day == null ? null : LocalDate.parse(day);
        row[4] = region;
        row[5] = city;
        row[9] = quantity;
        row[10] = amount == null ? null : new BigDecimal(amount);
        return row;
    }

    private record Cells(List<ReportResult.Cell> result, List<ReportResult.Style> styles) {
    }

    /** All copies of the cell at {@code place}. */
    private static Cells cells(ObjectNode template, String place, Object[]... rows) {
        // Its number format tells it from the others.
        ObjectNode marked = (ObjectNode) template.deepCopy();
        marked.get("cells").valueStream().filter(cell -> cell.get("id").asString().equals(FormulaTemplates.id(place)))
                .forEach(cell -> ((ObjectNode) cell).putObject("style").putObject("numberFormat").put("type", "DECIMAL"));
        ReportResult result = layout(marked, Map.of(), rows);
        return new Cells(result.cells().stream()
                .filter(cell -> result.styles().get(cell.style()).numberFormat() != null).toList(), result.styles());
    }

    private static List<Object> values(ObjectNode template, String place, Object[]... rows) {
        return cells(template, place, rows).result().stream().map(ReportResult.Cell::value).toList();
    }

    private static ApiException refused(ObjectNode template, Object[]... rows) {
        return catchThrowableOfType(ApiException.class, () -> layout(template, Map.of(), rows));
    }

    private static ReportResult layout(ObjectNode raw, Map<String, String> textValues, Object[]... rows) {
        ReportTemplate template = Templates.normalized(raw);
        TemplateValidator.Checked checked = TemplateValidator.validate(template, DATASETS, SentPositions.of(template));
        return ReportLayout.layout(template, checked.parents(), checked.formulas(),
                new RawData(template, checked.parents(), List.of(rows)), DATASETS, textValues, 1_000_000, Instant.EPOCH);
    }

    private static List<String> texts(List<Object> values) {
        return values.stream().map(FormulaEvaluatorTest::text).toList();
    }

    private static String text(Object value) {
        return value instanceof BigDecimal number ? number.toPlainString() : value == null ? null : value.toString();
    }

    private static String[] copies(String spaced) {
        return Stream.of(spaced.split(" ")).map(value -> value.equals("null") ? null : value).toArray(String[]::new);
    }
}
