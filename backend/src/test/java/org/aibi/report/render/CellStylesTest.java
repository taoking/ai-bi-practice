package org.aibi.report.render;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;

import org.aibi.common.type.DataType;
import org.aibi.report.render.ReportResult.Style;
import org.aibi.report.template.ReportTemplate.Border;
import org.aibi.report.template.ReportTemplate.BorderStyle;
import org.aibi.report.template.ReportTemplate.Borders;
import org.aibi.report.template.ReportTemplate.Condition;
import org.aibi.report.template.ReportTemplate.ConditionOperator;
import org.aibi.report.template.ReportTemplate.ConditionStyle;
import org.aibi.report.template.ReportTemplate.NumberFormat;
import org.aibi.report.template.ReportTemplate.NumberFormatType;
import org.aibi.report.template.ReportTemplate.TextAlign;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** openapi {@code ReportCondition}: which values meet which condition, and what it changes. */
class CellStylesTest {

    private static final String RED = "#C00000";
    private static final String BLUE = "#1F4E79";
    private static final Style NUMBER = new Style(DataType.DECIMAL, null);
    private static final Style TEXT = new Style(DataType.STRING, null);

    private static Condition condition(ConditionOperator operator, String color, Object... values) {
        return new Condition(operator, List.of(values), new ConditionStyle(color, null, null));
    }

    private static boolean meets(Style style, Object value, ConditionOperator operator, Object... values) {
        Style shown = CellStyles.of(style, List.of(condition(operator, RED, values))).of(value);
        assertThat(shown.color()).isIn(null, RED);
        return shown.color() != null;
    }

    /** {@code met} are the values of the row that meet the condition, of these: */
    private static final List<String> NUMBERS = Arrays.asList("-100", "-1.5", "-0.00000001", "0", "0.00000001", "1.5",
            "99.6", "100", "100.00000001", null);

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            GT           | 100            | 100.00000001
            GT           | 0              | 0.00000001 1.5 99.6 100 100.00000001
            GTE          | 100            | 100 100.00000001
            GTE          | -1.5           | -1.5 -0.00000001 0 0.00000001 1.5 99.6 100 100.00000001
            LT           | 0              | -100 -1.5 -0.00000001
            LT           | -1.5           | -100
            LTE          | 0              | -100 -1.5 -0.00000001 0
            LTE          | -1.5           | -100 -1.5
            EQ           | 0              | 0
            EQ           | 0.00           | 0
            EQ           | 100.0          | 100
            EQ           | -1.50          | -1.5
            EQ           | 0.00000001     | 0.00000001
            NE           | 0              | -100 -1.5 -0.00000001 0.00000001 1.5 99.6 100 100.00000001
            BETWEEN      | -1.5 0         | -1.5 -0.00000001 0
            BETWEEN      | 0 100          | 0 0.00000001 1.5 99.6 100
            BETWEEN      | 100 100        | 100
            IS_EMPTY     |                | null
            IS_NOT_EMPTY |                | -100 -1.5 -0.00000001 0 0.00000001 1.5 99.6 100 100.00000001
            """)
    void numbers(ConditionOperator operator, String limits, String met) {
        Object[] values = limits == null ? new Object[0]
                : Arrays.stream(limits.split(" ")).map(BigDecimal::new).toArray();

        assertThat(NUMBERS.stream().filter(number ->
                meets(NUMBER, number == null ? null : new BigDecimal(number), operator, values)).map(String::valueOf))
                .containsExactly(met.split(" "));
    }

    /** {@code _} is a space, {@code ''} the empty text; the values are these: */
    private static final List<String> TEXTS = Arrays.asList("缺货", "缺货_", "_", "East", "east", "Ｅast", "", null);

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            EQ           | 缺货  | 缺货
            EQ           | _     | _
            EQ           | East  | East
            NE           | 缺货  | 缺货_ _ East east Ｅast
            CONTAINS     | 缺    | 缺货 缺货_
            CONTAINS     | _     | 缺货_ _
            CONTAINS     | ast   | East east Ｅast
            CONTAINS     | E     | East
            NOT_CONTAINS | 缺    | _ East east Ｅast
            NOT_CONTAINS | _     | 缺货 East east Ｅast
            IS_EMPTY     |       | '' null
            IS_NOT_EMPTY |       | 缺货 缺货_ _ East east Ｅast
            """)
    void texts(ConditionOperator operator, String value, String met) {
        Object[] values = value == null ? new Object[0] : new Object[] {value.replace('_', ' ')};

        assertThat(TEXTS.stream()
                .filter(text -> meets(TEXT, text == null ? null : text.replace('_', ' '), operator, values))
                .map(text -> text == null ? "null" : text.isEmpty() ? "''" : text))
                .containsExactly(met.split(" "));
    }

    /**
     * {@code String.contains} would compare 500,000 times at each of 500,000 places, for minutes; how often it is really
     * compared is in {@link TextSearchTest}.
     */
    @Test
    void searchesLongTextsThatNearlyMatchEverywhereAtOnce() {
        String text = "a".repeat(1_000_000);
        String word = "a".repeat(250_000) + "b" + "a".repeat(250_000);

        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            assertThat(meets(TEXT, text, ConditionOperator.CONTAINS, word)).isFalse();
            assertThat(meets(TEXT, text, ConditionOperator.NOT_CONTAINS, word)).isTrue();
        });
    }

    /** With the value that the result has, rounded to 8 decimal places, whatever its Java type. */
    @Test
    void comparesTheValueOfTheResult() {
        BigDecimal third = new BigDecimal("0.33333333");
        assertThat(meets(NUMBER, new BigDecimal("0.333333333333"), ConditionOperator.EQ, third)).isTrue();
        assertThat(meets(NUMBER, new BigDecimal("0.333333333333"), ConditionOperator.GT, third)).isFalse();
        assertThat(meets(NUMBER, new BigDecimal("-0.000000001"), ConditionOperator.LT, BigDecimal.ZERO)).isFalse();
        assertThat(meets(NUMBER, 0L, ConditionOperator.EQ, new BigDecimal("0.0"))).isTrue();
        assertThat(meets(NUMBER, 7L, ConditionOperator.BETWEEN, new BigDecimal("6.99999999"), new BigDecimal("7.0")))
                .isTrue();
        // One apart, the same as doubles.
        assertThat(meets(NUMBER, new BigInteger("12345678901234567891"), ConditionOperator.EQ,
                new BigDecimal("12345678901234567890"))).isFalse();
        assertThat(meets(NUMBER, 9007199254740993L, ConditionOperator.GT, new BigDecimal("9007199254740992"))).isTrue();
    }

    @Test
    void theFirstThatIsMetCounts() {
        CellStyles styles = CellStyles.of(NUMBER, List.of(
                condition(ConditionOperator.LT, RED, BigDecimal.ZERO),
                condition(ConditionOperator.LT, BLUE, BigDecimal.TEN),
                new Condition(ConditionOperator.LT, List.of(BigDecimal.TEN), new ConditionStyle(null, RED, true))));

        assertThat(styles.of(-1L)).isEqualTo(new Style(DataType.DECIMAL, null, null, null, null, null, null, RED, null, null));
        // Not also the third one: its other effects are not added.
        assertThat(styles.of(1L)).isEqualTo(new Style(DataType.DECIMAL, null, null, null, null, null, null, BLUE, null, null));
        assertThat(styles.of(10L)).isSameAs(NUMBER);
    }

    @Test
    void whatTheEffectDoesNotNameStays() {
        Style own = new Style(DataType.DECIMAL, null, new NumberFormat(NumberFormatType.PERCENT, 1, null),
                TextAlign.CENTER, true, true, 14, BLUE, "#EEEEEE",
                new Borders(new Border(BorderStyle.THICK, "#000000"), null, null, null));

        assertThat(CellStyles.of(own, List.of(condition(ConditionOperator.IS_EMPTY, RED))).of(null))
                .isEqualTo(new Style(own.dataType(), null, own.numberFormat(), own.align(), true, true, 14, RED,
                        "#EEEEEE", own.borders()));
        assertThat(CellStyles.of(own, List.of(new Condition(ConditionOperator.IS_EMPTY, List.of(),
                new ConditionStyle(null, RED, null)))).of(null))
                .isEqualTo(new Style(own.dataType(), null, own.numberFormat(), own.align(), true, true, 14, BLUE, RED,
                        own.borders()));
        assertThat(CellStyles.of(NUMBER, List.of(new Condition(ConditionOperator.IS_EMPTY, List.of(),
                new ConditionStyle(null, null, true)))).of(null).bold()).isTrue();
    }
}
