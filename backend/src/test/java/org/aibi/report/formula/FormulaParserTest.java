package org.aibi.report.formula;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.util.List;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.aibi.report.template.TemplateParser;
import org.aibi.report.template.Templates;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.JsonNode;

/** Syntax of formulas (openapi {@code ReportFormulaContent}); {@code formulas.json} is shared with the frontend. */
class FormulaParserTest {

    private static final JsonNode FORMULAS = Templates.formulas();

    /** Positions as {@code formulas.json} gives them. */
    private static String nameOf(String cellId) {
        JsonNode place = FORMULAS.get("cells").get(cellId);
        return place == null ? null : TemplateParser.cellName(place.get(0).asInt(), place.get(1).asInt());
    }

    private static Expr parse(String source) {
        return FormulaParser.parse(source, FormulaParserTest::nameOf).expr();
    }

    private static String refused(String source) {
        FormulaSyntaxException refused = catchThrowableOfType(FormulaSyntaxException.class, () -> parse(source));
        assertThat(refused).as(source).isNotNull();
        return refused.getMessage();
    }

    static List<JsonNode> valid() {
        return FORMULAS.get("valid").valueStream().toList();
    }

    static List<JsonNode> invalid() {
        return FORMULAS.get("invalid").valueStream().toList();
    }

    @ParameterizedTest
    @MethodSource("valid")
    void validFormulasGiveTheTreeOfTheSample(JsonNode sample) {
        FormulaParser.Parsed parsed = FormulaParser.parse(sample.get("expression").asString(),
                FormulaParserTest::nameOf);

        assertThat(tree(parsed.expr())).isEqualTo(sample.get("tree").asString());
        assertThat(parsed.missingReferenceAt()).isNull();
    }

    @ParameterizedTest
    @MethodSource("invalid")
    void invalidFormulasAreRefused(JsonNode sample) {
        assertThat(refused(sample.get("expression").asString())).startsWith("公式");
    }

    @Test
    void thereAreSamples() {
        assertThat(valid()).hasSize(27);
        assertThat(invalid()).hasSize(55);
    }

    /** Before it is stored: only what the parser takes for blank, or the formula would change with its spaces. */
    @Test
    void stripRemovesOnlyTheFourBlankCharacters() {
        assertThat(FormulaParser.strip(" \t\r\n1 + 2\n\r\t ")).isEqualTo("1 + 2");
        assertThat(FormulaParser.strip(" \t\r\n")).isEmpty();
        assertThat(FormulaParser.strip("")).isEmpty();
        for (String other : List.of("\u3000", "\u00a0", "\ufeff", "\f", "\u000b", "\u001f", "\u2003", "\u2028", "\u0085")) {
            assertThat(FormulaParser.strip(other + "1" + other)).isEqualTo(other + "1" + other);
            assertThat(refused(other + "1")).startsWith("公式第 1 个字符有误");
            assertThat(refused("1" + other)).startsWith("公式第 2 个字符有误");
        }
    }

    /** The tree in the notation of {@code formulas.json}. */
    private static String tree(Expr expr) {
        return switch (expr) {
            case Expr.Num num -> num.value().toPlainString();
            case Expr.Text text -> '"' + text.value().replace("\"", "\"\"") + '"';
            case Expr.Ref ref -> cell(ref.cellId());
            case Expr.Negate negate -> call("neg", tree(negate.operand()));
            case Expr.Binary binary -> call(binary.op().symbol(), tree(binary.left()), tree(binary.right()));
            case Expr.Aggregate all when all.all() -> call(all.fn().name(), cell(all.cellId()), "ALL");
            case Expr.Aggregate aggregate -> call(aggregate.fn().name(), cell(aggregate.cellId()));
            case Expr.PrevPeriod prev -> call("PREV_PERIOD", cell(prev.cellId()), direction(prev.directionId()),
                    String.valueOf(prev.periods()));
            case Expr.PrevRow prev -> call("PREV_ROW", cell(prev.cellId()), direction(prev.directionId()));
            case Expr.Running running -> call("RUNNING", cell(running.cellId()), direction(running.directionId()));
            case Expr.If condition -> call("IF", tree(condition.condition()), tree(condition.then()),
                    tree(condition.otherwise()));
            case Expr.IfNull ifNull -> call("IFNULL", tree(ifNull.value()), tree(ifNull.fallback()));
            case Expr.IsNull isNull -> call("ISNULL", tree(isNull.value()));
            case Expr.Round round -> call("ROUND", tree(round.value()), String.valueOf(round.digits()));
            case Expr.Abs abs -> call("ABS", tree(abs.value()));
        };
    }

    private static String call(String... parts) {
        return Stream.of(parts).collect(Collectors.joining(" ", "(", ")"));
    }

    private static String cell(String id) {
        return "{" + id + "}";
    }

    private static String direction(String id) {
        return id == null ? "auto" : cell(id);
    }

    // ---- limits ------------------------------------------------------------------------------------

    @Test
    void aReferenceCountsFiveCharactersWhateverItsIdAndPlace() {
        String longId = "{" + "x".repeat(64) + "}";
        // 83 × "ref+" of 6 each, and 2.
        String atLimit = "{c}+".repeat(83) + "10";
        assertThat(parse(atLimit)).isNotNull();
        assertThat(parse(atLimit.replace("{c}", longId))).isNotNull();
        assertThat(refused(atLimit + "0")).contains("500").contains("501");
        assertThat(refused(atLimit.replace("{c}", longId) + "0")).contains("501");
    }

    /** Moving cells changes what the user sees, never whether the formula can be saved. */
    @ParameterizedTest
    @ValueSource(strings = {"A1", "AX200"})
    void theNameOfACellDoesNotChangeTheLength(String name) {
        Function<String, String> names = ignored -> name;
        String atLimit = "{c}+".repeat(83) + "10";

        assertThat(FormulaParser.parse(atLimit, names).expr()).isNotNull();
        assertThat(catchThrowableOfType(FormulaSyntaxException.class, () -> FormulaParser.parse(atLimit + "0", names)))
                .isNotNull();
    }

    /** Code points; inside a text braces are no reference; white space around the formula does not count. */
    @Test
    void whatElseCountsForTheLength() {
        String emoji = "\uD83D\uDE00";
        assertThat(parse('"' + emoji.repeat(498) + '"')).isEqualTo(new Expr.Text(emoji.repeat(498)));
        assertThat(refused('"' + emoji.repeat(499) + '"')).contains("501");
        assertThat(refused('"' + "{c-c3}".repeat(83) + "x\"")).contains("501");
        assertThat(parse(" \n" + "1".repeat(1) + "+1".repeat(249) + "\t ")).isNotNull();
        assertThat(refused("1" + "+1".repeat(250))).contains("501");
        // An escaped quote does not end the text.
        assertThat(parse("\"\"\"{c-c3}\"")).isEqualTo(new Expr.Text("\"{c-c3}"));
    }

    @ParameterizedTest
    @CsvSource({"(, )", "-, ''", "ABS(, )", "'IF(1=1,1,', )", "'IFNULL(', ',0)'"})
    void twentyLevelsOfNestingAndNoMore(String open, String close) {
        assertThat(parse(open.repeat(20) + "1" + (close == null ? "" : close).repeat(20))).isNotNull();
        assertThat(refused(open.repeat(21) + "1" + (close == null ? "" : close).repeat(21))).contains("20 层");
    }

    @Test
    void aFunctionInsideOfTwentyParenthesesIsOneLevelTooMany() {
        assertThat(parse("(".repeat(19) + "SUM({c-c3})" + ")".repeat(19))).isNotNull();
        assertThat(refused("(".repeat(20) + "SUM({c-c3})" + ")".repeat(20))).contains("20 层");
        // Side by side is not nested.
        assertThat(parse("(1)" + "+(1)".repeat(60))).isNotNull();
    }

    @Test
    void numbersHaveAtMost34DigitsWithoutLeadingZeros() {
        assertThat(parse("0".repeat(20) + "1".repeat(34))).isNotNull();
        assertThat(parse("0." + "0".repeat(20) + "1".repeat(34))).isNotNull();
        assertThat(refused("1".repeat(20) + "." + "1".repeat(15))).contains("34 位");
        assertThat(refused("1." + "0".repeat(34))).contains("34 位");
    }

    @ParameterizedTest
    @ValueSource(strings = {"PREV_PERIOD({c-c3}, 366)", "PREV_PERIOD({c-c3}, 001)", "ROUND(1, 0)", "ROUND(1, 8)",
            "1\r\n+ 1", "SUM ({c-c3})"})
    void atTheEdgeOfTheRules(String source) {
        assertThat(parse(source)).isNotNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"PREV_PERIOD({c-c3}, 4294967297)", "PREV_PERIOD({c-c3},)", "PREV_PERIOD({c-c3}, {c-c2}, 0)",
            "PREV_PERIOD({c-c3}, {c-c2}, 1, 1)", "PREV_PERIOD(1)", "PREV_ROW({c-c3}, {c-c2}, {c-c2})", "RUNNING(1)",
            "RUNNING({c-c3}, ALL)", "IF(1=1, 1, 2, 3)", "IFNULL(1, 2, 3)", "ISNULL()", "ISNULL(1, 2)", "ROUND(1, 2.0)",
            "ROUND(1, 2, 3)", "ABS(1, 2)", "SUM({c-c3}, ALL, ALL)", "SUM(({c-c3}))", "< 1", "1 < = 2", "1 == 2",
            "()", ")", "1)", "1,2", "{}", "{ c-c3 }", "\u00a01+\u00a01", "SUM\uff08{c-c3}\uff09", "\uff11"})
    void moreThatIsRefused(String source) {
        refused(source);
    }

    // ---- messages ----------------------------------------------------------------------------------

    /** From 1, a reference as long as the user sees it; {@code AA10} has four characters, a deleted cell keeps its ID. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            1 + ?                  | 第 5 个字符
            {c-c3} + ?             | 第 6 个字符
            {c-aa10} + ?           | 第 8 个字符
            {gone} + ?             | 第 10 个字符
            IF({c-c3} = 1, "😀{c-c3}", ?) | 第 23 个字符
            1 = 1 = 1              | 第 7 个字符
            {c-c3} {c-c3}          | 第 4 个字符
            SUM(1)                 | 第 5 个字符
            1 + "abc               | 第 5 个字符
            {c-c3} +               | 第 4 个字符后面没有写完
            (1                     | 第 2 个字符后面没有写完
            """)
    void messagesSayWhereAsTheUserCounts(String source, String position) {
        assertThat(refused(source)).contains(position);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            PREV({c-c3})  | PREV_ROW
            sum({c-c3})   | 大写
            ALL           | SUM
            TRUE          | 没有这个函数
            1 = 1 = 1     | 括号
            """)
    void messagesSayWhatToDo(String source, String hint) {
        assertThat(refused(source)).contains(hint);
    }

    @Test
    void theFirstMissingReferenceIsToldWithItsPosition() {
        Function<String, String> names = id -> id.equals("c1") ? "A1" : null;
        assertThat(FormulaParser.parse(" {c1} + RUNNING({c1}, {x}) + {y}", names).missingReferenceAt()).isEqualTo(19);
    }

    /** A formula can hold business data, and messages and {@code toString} end up in logs. */
    @Test
    void neitherMessagesNorToStringRepeatTheFormula() {
        for (String source : List.of("张三 + 987654", "\"机密", "Secret(987654)", "987654 987654",
                "\"机密\" + 987654 ?", "9876541234567890123456789012345678901")) {
            assertThat(refused(source)).doesNotContain("张三", "机密", "Secret", "98765");
        }
        assertThat(parse("IF({c-c3} = 987654, \"机密\", -987654)").toString())
                .doesNotContain("机密", "98765").contains("c-c3");
    }
}
