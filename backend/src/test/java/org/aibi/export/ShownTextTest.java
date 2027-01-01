package org.aibi.export;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.aibi.export.ShownText.Shown;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Numbers, dates and text as Excel shows them, on any server. */
class ShownTextTest {

    /** June 1, 2026, 9:30:15. */
    private static final double DATE = 46174 + (9 * 3600 + 30 * 60 + 15) / 86400.0;

    private static String shown(double value, String format) {
        Shown shown = new ShownText(false).ofNumber(value, format);
        assertThat(shown.isFormatKnown()).as(format).isTrue();
        return shown.text();
    }

    static Stream<Arguments> numbers() {
        return Stream.of(
                Arguments.of("General", 1234.5, "1234.5"),
                Arguments.of("General", 0.1 + 0.2, "0.3"),
                Arguments.of("General", 123456789012.0, "1.23457E+11"),
                Arguments.of("general", 2026, "2026"),
                Arguments.of("", 2026, "2026"),
                Arguments.of("[Red]", 2026, "2026"),
                Arguments.of("@", 2026, "2026"),
                Arguments.of("\"No.\"@", 2026, "2026"),
                Arguments.of("0", 2026, "2026"),
                Arguments.of("#,##0", 1234567.891, "1,234,568"),
                Arguments.of("#,##0.00", -1234.5, "-1,234.50"),
                Arguments.of("0.00", 2.675, "2.68"),
                Arguments.of("0.0%", 0.125, "12.5%"),
                Arguments.of("0%", 0.125, "13%"),
                Arguments.of("0.00E+00", 1234567.891, "1.23E+06"),
                Arguments.of("0.00E+00", 0.000125, "1.25E-04"),
                Arguments.of("0.00E+00", 2.675, "2.68E+00"),
                Arguments.of("##0.0E+0", 1234567.891, "1.2E+6"),
                Arguments.of("##0.0E+0", 0.125, "125.0E-3"),
                Arguments.of("##0.0E+0", -999960, "-1.0E+6"),
                Arguments.of("##0.0E+0", 0, "0.0E+0"),
                // negative in brackets, with room for them
                Arguments.of("#,##0_);(#,##0)", -1234, "(1,234)"),
                Arguments.of("#,##0_);(#,##0)", 1234, "1,234"),
                Arguments.of("#,##0.00_);[Red]\\(#,##0.00\\)", -1234.5, "(1,234.50)"),
                // currencies
                Arguments.of("\"$\"#,##0.00", 1234.5, "$1,234.50"),
                Arguments.of("[$¥-804]#,##0.00", 1234.5, "¥1,234.50"),
                Arguments.of("#,##0.00 [$€-407]", 1234.5, "1,234.50 €"),
                Arguments.of("_ \"¥\"* #,##0.00_ ;_ \"¥\"* \\-#,##0.00_ ;_ \"¥\"* \"-\"??_ ;_ @_ ", 1234.5, "¥1,234.50"),
                Arguments.of("_ \"¥\"* #,##0.00_ ;_ \"¥\"* \\-#,##0.00_ ;_ \"¥\"* \"-\"??_ ;_ @_ ", -1234.5, "¥-1,234.50"),
                Arguments.of("_ \"¥\"* #,##0.00_ ;_ \"¥\"* \\-#,##0.00_ ;_ \"¥\"* \"-\"??_ ;_ @_ ", 0, "¥-"),
                // fractions
                Arguments.of("# ?/?", 1234.5, "1234 1/2"),
                Arguments.of("# ??/??", -0.75, "-3/4"),
                Arguments.of("# ?/?", 3, "3"),
                Arguments.of("# ?/8", 0.5, "4/8"),
                // text around and in between
                Arguments.of("\"第\"0\"季度\"", 1, "第1季度"),
                Arguments.of("\"第 \"0\" 季度\"", 1, "第 1 季度"),
                Arguments.of("第0季度", 1, "第1季度"),
                Arguments.of("0\"月\"", 6, "6月"),
                Arguments.of("\"第\"General\"季度\"", 1, "第1季度"),
                Arguments.of("0000-00-00", 20260601, "2026-06-01"),
                Arguments.of("000\\-0000", 1234567, "123-4567"),
                Arguments.of("#,##0.0,\"千\"", 1234567, "1,234.6千"),
                Arguments.of("0!.0,\"万\"", 26000, "2.6万"),
                Arguments.of("#,##0,\"K\"", 1234567, "1,235K"),
                Arguments.of("#,##0,,\"M\"", 1234567, "1M"),
                Arguments.of("0,;-0,", -26000, "-26"),
                Arguments.of("000000", 42, "000042"),
                // sections
                Arguments.of("0;-0;;@", 0, ""),
                Arguments.of("0;-0;;@", -5, "-5"),
                Arguments.of("▲0.0%;▼0.0%;0.0%", -0.125, "▼12.5%"),
                Arguments.of("[>=10000]0.0,\"千\";0", 12000, "12.0千"),
                Arguments.of("[>=10000]0.0,\"千\";0", 120, "120"),
                Arguments.of("[Red][<0]-0;[Blue]0", -1234, "-1234"),
                // letters with a meaning, or that are only text
                Arguments.of("GENERAL\" pcs\"", 7, "7 pcs"),
                Arguments.of("[Color10]General", 7, "7"),
                Arguments.of("[$-409]0.0", 7, "7.0"),
                Arguments.of("[$USD] 0.0", 7, "USD 7.0"),
                Arguments.of("[$-804];0", 7, "7"),
                Arguments.of("0.0E+0", 1234, "1.2E+3"),
                Arguments.of("0.00E-00", 1234, "1.23E03"),
                Arguments.of("\\U\\S\\D 0", 7, "USD 7"),
                Arguments.of("0!e", 7, "7e"),
                Arguments.of("0_e", 7, "7"),
                Arguments.of("\"e\"0\"kg\"", 7, "e7kg"),
                // the same in any section
                Arguments.of("General;[Red]-General", 46174.395833333336, "46174.39583"),
                Arguments.of("General;[Red]-General", -46174.395833333336, "-46174.39583"),
                Arguments.of("0;0.00E+00", -1234.5678, "1.23E+03"),
                Arguments.of("0.00E+00;(0.0)", -1234.5678, "(1234.6)"),
                Arguments.of("[>=100][Red]0.0;0", 150, "150.0"),
                Arguments.of("# ?/?;-# ?/?", -1.5, "-1 1/2"),
                Arguments.of("\"x\"# ?/?\"kg\"", 1.5, "x1 1/2kg"),
                // the condition counts, not the sign
                Arguments.of("[<-5]0.0;-0;0", -10, "-10.0"),
                Arguments.of("[>=100]0.0;-0", -1, "-1"),
                Arguments.of("0;[<0]-0", -5, "-5"),
                Arguments.of("[Red];(0)", 46174.395833333336, "46174.39583"),
                // other sections do not matter
                Arguments.of("0.0;-0.0;none", 7, "7.0"),
                Arguments.of("[>5]0;none", 7, "7"),
                Arguments.of("0.0E+0;none", 7, "7.0E+0"),
                Arguments.of(";;;", 5, ""),
                Arguments.of("#", 0, ""),
                Arguments.of("#,###", 0, ""),
                Arguments.of("#,###", 1234, "1,234"));
    }

    @ParameterizedTest
    @MethodSource
    void numbers(String format, double value, String expected) {
        assertThat(shown(value, format)).isEqualTo(expected);
    }

    // ---- text in a format -------------------------------------------------------------------------

    /** All of ASCII that can be seen, and what POI, Java or this code gives a meaning to when it is not quoted. */
    private static final List<String> TEXTS = Stream.concat(
            IntStream.rangeClosed(' ', '~').mapToObj(Character::toString),
            Stream.of("‰", "¤", "‱", "€", "£", "¥", "°", "±", "×", "·", "’", "▲", "年", "，", "％", "\u00A0", "\uD83D\uDE00",
                    "\uE000", "\uE001", "\uF8FF", "**", "__", "??", "--", "%%", "0.0", "#,##0", "E+0", "[x]", "General",
                    "AM/PM", "上午/下午", "yyyy")).toList();

    static Stream<Arguments> textAroundNumbers() {
        return Stream.of(
                Arguments.of("0", 1234.5, "1235"),
                Arguments.of("#,##0.00", 1234.5, "1,234.50"),
                Arguments.of("0.0%", 0.125, "12.5%"),
                Arguments.of("0.0,", 1234.5, "1.2"),
                Arguments.of("#", 1234.5, "1235"),
                Arguments.of("0\"x\"0", 1234.5, "123x5"),
                Arguments.of("0.00E+00", 1234.5, "1.23E+03"),
                Arguments.of("##0.0E+0", 1234.5, "1.2E+3"),
                Arguments.of("# ?/?", 1234.5, "1234 1/2"),
                Arguments.of("General", 1234.5, "1234.5"),
                Arguments.of("yyyy-mm-dd", DATE, "2026-06-01"),
                Arguments.of("h:mm AM/PM", DATE, "9:30 AM"),
                Arguments.of("[h]:mm", 1.5, "36:00"));
    }

    /** Whatever is quoted is shown as it is, before and after the number, in any section. */
    @ParameterizedTest
    @MethodSource("textAroundNumbers")
    void quotedTextIsShownAsItIs(String number, double value, String expected) {
        for (String text : TEXTS) {
            String escaped = text.codePoints().allMatch(Character::isBmpCodePoint)
                    ? text.chars().mapToObj(c -> "\\" + (char) c).collect(Collectors.joining()) : "\"" + text + "\"";
            for (String quoted : text.equals("\"") ? List.of(escaped) : List.of("\"" + text + "\"", escaped)) {
                assertThat(shown(value, number + quoted)).as(number + quoted).isEqualTo((expected + text).strip());
                assertThat(shown(value, quoted + number)).as(quoted + number).isEqualTo((text + expected).strip());
                String both = quoted + number + quoted;
                assertThat(shown(value, both + ";-" + both)).as(both).isEqualTo((text + expected + text).strip());
                if (!number.startsWith("yyyy") && !number.startsWith("h")) {
                    assertThat(shown(-value, both)).as(both).isEqualTo(("-" + text + expected + text).strip());
                    assertThat(shown(-value, "0;(" + both + ")")).as(both).isEqualTo("(" + text + expected + text + ")");
                }
            }
        }
    }

    /** Without quotes, too, if they are not placeholders. */
    @ParameterizedTest
    @MethodSource("textAroundNumbers")
    void charactersWithoutAMeaningAreShownAsTheyAre(String number, double value, String expected) {
        for (String text : "‰ ¤ ‱ € £ ¥ $ ° ± × + - ( ) : & ' ^ ~ { } < > = ` | ’ ▲ 年 ， ％ \uE000 \uF8FF".split(" ")) {
            assertThat(shown(value, number + text)).as(number + text).isEqualTo(expected + text);
            assertThat(shown(value, text + number + ";-" + number)).as(text + number).isEqualTo(text + expected);
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
            "0.0‰;[Red]-0.0‰ | 1234.5 | 1234.5‰",
            "0‰;-0‰ | -5 | -5‰",
            "0.00\"**\";-0.00\"**\" | 1234.5 | 1234.50**",
            "\"第_\"0\"_期\";-0 | 7 | 第_7_期",
            "0\\\\;-0\\\\ | 7 | 7\\",
            "0\"?\";-0\"?\" | 1234.5 | 1235?",
            "General\\%;-General | 1234.5 | 1234.5%",
            "¤0;-¤0 | 7 | ¤7",
            "0.0\"‰*_?\"0 | 1234.56 | 1234.5‰*_?6",
            "[$‰]0 | 7 | ‰7",
            "[$a-b-409] 0 | 7 | a 7",
            // a space is left where another character would be, but not before the number
            "0_)\"x\" | 7 | 7 x",
            "_(0_) | -7 | -7",
            "~ # ?/?~ | -1.5 | -1 1/2",
            // only text, or a point after the number
            "\"*?_\" | 7 | *?_",
            "#. | 7 | 7.",
            "0 . | 7 | 7 .",
            "# ?/?/ | 1.5 | 1 1/2/",
            "# ?/? \"kg\"/ | 1.5 | 1 1/2 kg/",
            "0! | 7 | 7!",
            "0!;-0! | -7 | -7!",
            "0\\ | 7 | 7\\",
            ",0 | 1234 | ,1234",
            ",,0 | 1234 | ,,1234",
            "0,.0 | 1234.5 | 1.2"})
    void textIsNotLost(String format, double value, String expected) {
        assertThat(shown(value, format)).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {"0;0;0;\"*_?‰\"@ | *_?‰a", "[$¥-804]@ | ¥a", "@\\* | a*", "@! | a!"})
    void textIsNotLostAroundText(String format, String expected) {
        assertThat(new ShownText(false).ofText("a", format)).isEqualTo(expected);
    }

    // ---- choice of the section --------------------------------------------------------------------

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            // at the limit
            "[<=1]0%;0.0 | 1 | 100%", "[<=1]0%;0.0 | 1.5 | 1.5", "[<1]0%;0.0 | 1 | 1.0",
            "[>=1]0%;0.0 | 1 | 100%", "[>=1]0%;0.0 | 0.5 | 0.5", "[>1]0%;0.0 | 1 | 1.0",
            "[=1]\"x\";0 | 1 | x", "[=1]\"x\";0 | 2 | 2", "[<>0]0.0;\"z\" | 0 | z", "[<>0]0.0;\"z\" | 2 | 2.0",
            // zero is positive if it has no section
            "0.0;(0) | 0 | 0.0", "0.0;(0);\"z\" | 0 | z", "0.0 | 0 | 0.0",
            // for no number
            "[>100]0 | 1.5 | 1.5", "[>100]0 | 100.5 | 101",
            // the sign is shown if a section is not only for negative numbers
            "[>=100]0;0.0 | -1 | -1.0", "0;[<0]0 | -5 | -5", "[<100](0);0 | -5 | -(5)", "[<-1](0);0 | -5 | -(5)",
            "[=0]\"z\";[>0]0;0.0 | -1 | -1.0", "[<>5]0;(0) | -5 | -5",
            // and otherwise is not
            "[<0](0);0 | -5 | (5)", "[<0]\"neg \"0;0 | -5 | neg 5", "[<=0](0);0 | -5 | (5)", "[<=0](0);0 | 0 | (0)",
            "[Blue][<0]▼0.0%;[Red][>0]▲0.0%;0.0% | -0.125 | ▼12.5%", "[>0]0;[<0](0);\"z\" | -5 | (5)",
            "[>5]0;[<=0](0);0 | -5 | (5)", "[>0]0;(0) | -5 | (5)", "[>=0]0;(0) | -5 | (5)", "[<0]-0;0 | -5 | -5",
            "[>0]\"--\"0;0 | 5 | --5",
            // with three sections as in LibreOffice: the first one has a sign unless the second is for all others
            "[Red][<0]0.0;[Yellow][<50]0.0;[Green]0.0 | -5 | -5.0", "[<0](0);0;\"z\" | -5 | -(5)",
            "[<0](0);[<-9]0;0 | -5 | -(5)", "[<0](0);[>9]0;0 | -5 | -(5)", "[<0](0);[<=0]0;0 | -5 | -(5)",
            "[<0](0);[<>0]0;0 | -5 | -(5)",
            "[<0](0);[>0]0;0 | -5 | (5)", "[<0](0);[>=0]0;0 | -5 | (5)", "[<0]0.0;[=0]\"z\";0.0 | -5 | 5.0",
            "[<=0](0);[>0]0;0 | -5 | (5)", "[<=0](0);[>=0]0;0 | -5 | -(5)", "[<=0](0);[=0]0;0 | -5 | -(5)",
            "[<0](0) | -5 | (5)", "[<0](0);@ | -5 | -(5)", "[<0](0);0;@ | -5 | (5)",
            // the second one if it is only for negative numbers
            "[>=1000]0.0,\"K\";(0);0 | -5 | (5)", "[>=1000]0.0,\"K\";[<0](0);0 | -5 | (5)",
            "[=0]0;[<0](0);0 | -5 | (5)", "[>=1000]0;[<50](0);0 | -5 | -(5)",
            // the third one always has it, which LibreOffice leaves out
            "[>=1000000]0.0,,\"M\";[>=1000]0.0,\"K\";0 | -5 | -5", "[>5]0;[>0]0.0;(0) | -5 | -(5)"})
    void theSectionIsChosenAsInExcel(String format, double value, String expected) {
        assertThat(shown(value, format)).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "##0.0E+0;-##0.0E+0 | -1234.5 | -1.2E+3", "##0.0E+0;-##0.0E+0 | -0.3 | -300.0E-3",
            "##0.0E+0;(##0.0E+0) | -1234.5 | (1.2E+3)", "\"x\"##0.0E+0\"y\" | 1234.5 | x1.2E+3y",
            "##0.0E+0;-##0.0E+0 | -999960 | -1.0E+6", "0.##E+0 | 1200 | 1.2E+3", "0.0#E+0 | 1000 | 1.0E+3",
            "00.0E+0 | 7 | 07.0E+0", "0E+000 | 1234 | 1E+003", "0.0\"x\"E+0 | 0.125 | 1.3xE-1", "0.0E-0 | 0.05 | 5.0E-2",
            "\"E+\"0.0E+00\"E-\" | 1234 | E+1.2E+03E-", "0.00E+00 | 1E308 | 1.00E+308", "0.0E+0 | 0 | 0.0E+0"})
    void exponents(String format, double value, String expected) {
        assertThat(shown(value, format)).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "yyyy/m/d | 2026/6/1",
            "yyyy/m/d h:mm | 2026/6/1 9:30",
            "yyyy-mm-dd hh:mm:ss | 2026-06-01 09:30:15",
            "yyyy\"年\"m\"月\"d\"日\" | 2026年6月1日",
            "yyyy\"年\"m\"月\"d\"日\";@ | 2026年6月1日",
            "yyyy年m月d日 | 2026年6月1日",
            "[$-804]yyyy\"年\"m\"月\";@ | 2026年6月",
            "d-mmm-yy | 1-Jun-26",
            "mmmm d, yyyy | June 1, 2026",
            "mmmmm | J",
            "[$-F800]dddd\\,\\ mmmm\\ dd\\,\\ yyyy | Monday, June 01, 2026",
            "[$-804]aaaa;@ | Monday",
            "[$-804]aaa;@ | Mon",
            "[$-x-sysdate]dddd, mmmm dd, yyyy | Monday, June 01, 2026",
            "[$-x-systime]h:mm:ss AM/PM | 9:30:15 AM",
            "[$-F400]h:mm:ss AM/PM | 9:30:15 AM",
            "YYYY-MM-DD HH:MM | 2026-06-01 09:30",
            "\\e\\-yyyy | e-2026",
            "yyyy\" year\" | 2026 year",
            "h:mm AM/PM | 9:30 AM",
            "h:mm A/P | 9:30 A",
            "[$-804]AM/PM h:mm | AM 9:30",
            "上午/下午h\"时\"mm\"分\" | 上午9时30分",
            "mm:ss.0 | 30:15.0",
            "ss.00\" s\" | 15.00 s",
            "YYYY/M/D HH:MM:SS | 2026/6/1 09:30:15",
            "[HH]:MM:SS | 1108185:30:15",
            "[h]:mm:ss | 1108185:30:15"})
    void dates(String format, String expected) {
        assertThat(shown(DATE, format)).isEqualTo(expected);
    }

    @Test
    void timesAndDurations() {
        assertThat(shown(0.75, "上午/下午h\"时\"mm\"分\"")).isEqualTo("下午6时00分");
        assertThat(shown(1.5, "[h]:mm")).isEqualTo("36:00");
        assertThat(shown(1.5, "[mm]:ss")).isEqualTo("2160:00");
        assertThat(shown(2_958_465, "[h]:mm")).isEqualTo("71003160:00");
        // rounded to seconds, not cut off
        assertThat(shown(0.5 - 1e-9, "h:mm")).isEqualTo("12:00");
        assertThat(shown(59.97 / 86400, "mm:ss.0")).isEqualTo("01:00.0");
        assertThat(shown(59.97 / 86400, "mm:ss.00")).isEqualTo("00:59.97");
        assertThat(shown(59.94 / 86400, "[s].0")).isEqualTo("59.9");
    }

    @Test
    void datesCanCountFrom1904() {
        ShownText since1904 = new ShownText(true);

        assertThat(since1904.ofNumber(0, "yyyy-mm-dd").text()).isEqualTo("1904-01-01");
        assertThat(since1904.ofNumber(DATE - 1462, "yyyy-mm-dd h:mm").text()).isEqualTo("2026-06-01 9:30");
        assertThat(since1904.ofNumber(DATE - 1462, "yyyy;;;").text()).isEqualTo("2026");
        // these are no dates
        assertThat(since1904.ofNumber(1.5, "[h]:mm").text()).isEqualTo("36:00");
        assertThat(since1904.ofNumber(1.5, "0.0").text()).isEqualTo("1.5");
    }

    /** The section is chosen by the number in the file; only if it shows a date are the days counted from another year. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            // number, date
            "0;yyyy | 1 | 1 | 1 | true",
            "0;yyyy | -5 | -5 | -5 | false",
            "0.0;-0.0;h:mm | 1.5 | 1.5 | 1.5 | true",
            "0.0;-0.0;h:mm | -1.5 | -1.5 | -1.5 | true",
            "0.0;-0.0;h:mm | 0 | 0:00 | 0:00 | true",
            // date, number
            "yyyy-mm-dd;0 | 46174 | 2026-06-01 | 2030-06-02 | true",
            "yyyy-mm-dd;0 | -5 | 5 | 5 | true",
            "yyyy-mm-dd;(0);\"-\" | -5 | (5) | (5) | true",
            "yyyy-mm-dd;(0);\"-\" | 0 | - | - | true",
            "yyyy-mm-dd | -5 | -5 | -5 | false",
            // conditions, for which 1462 days would make a difference
            "[<1]h:mm;0 | 0.5 | 12:00 | 12:00 | true",
            "[<1]h:mm;0 | 1 | 1 | 1 | true",
            "[>1000]0;yyyy-mm-dd | 1001 | 1001 | 1001 | true",
            "[>1000]0;yyyy-mm-dd | 1000 | 1902-09-26 | 1906-09-27 | true",
            "[<0]0;[>1000]0;yyyy | 1000 | 1902 | 1906 | true",
            // numbers that are too large or small for dates
            "0;yyyy | 3000000 | 3000000 | 3000000 | true",
            "0;[h]:mm | 3000000 | 3000000 | 3000000 | true",
            "yyyy;0 | 3000000 | 3000000 | 3000000 | false",
            "[h]:mm;0 | 1.5 | 36:00 | 36:00 | true",
            "[h]:mm;yyyy | -1.5 | -1.5 | -1.5 | false",
            // what cannot be followed in another section
            "0;[DBNum1]0 | 5 | 5 | 5 | true",
            "0;[DBNum1]0 | -5 | 5 | 5 | false",
            "General;[DBNum1]General | 5 | 5 | 5 | true"})
    void onlyTheSectionForTheNumberCounts(String format, double value, String since1900, String since1904, boolean isKnown) {
        assertThat(new ShownText(false).ofNumber(value, format)).isEqualTo(new Shown(since1900, isKnown));
        assertThat(new ShownText(true).ofNumber(value, format)).isEqualTo(new Shown(since1904, isKnown));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"General | TRUE", "@ | TRUE", "0;0;0;\"label: \"@ | TRUE", "0;0;0;\"text\" | TRUE",
            "@@ | TRUE", "0;;;[Red]General | TRUE", "0 | TRUE", ";;; | ''", "0;0;0; | ''", ";;;_(* [Blue] | ''"})
    void booleansAndErrorsAreShownAsTheyAreOrNotAtAll(String format, String expected) {
        ShownText shownText = new ShownText(false);
        assertThat(shownText.ofBooleanOrError("TRUE", format)).isEqualTo(expected);
        assertThat(shownText.ofBooleanOrError("#N/A", format)).isEqualTo(expected.replace("TRUE", "#N/A"));
        assertThat(shownText.ofBooleanOrError("TRUE", null)).isEqualTo("TRUE");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            // not a format of Excel
            "b1yyyy | 46174 | 46174",
            "0E0 | 2026 | 2026",
            "0.00\"unclosed;[ | 2026 | 2026.00unclosed;[",
            // Excel shows ####
            "yyyy-mm-dd | -5 | -5",
            "yyyy-mm-dd | 1E15 | 1E+15",
            "yyyy-mm-dd | 2958466 | 2958466",
            "[h]:mm | 2958466 | 2958466",
            // years and eras of East Asia, and letters without a meaning
            "e | 46174.5 | 46174.5",
            "e\"年\" | 46174.5 | 46174.5",
            "e\"年\"m\"月\" | 46174.5 | 46174.5",
            "e-mm-dd | 46174.5 | 46174.5",
            "E | 46174.5 | 46174.5",
            "0 E | 46174.5 | 46174.5",
            "Gen\"x\"eral | 46174.5 | 46174.5",
            "ggge\"年\" | 46174.5 | 46174.5",
            "G/通用格式 | 46174.5 | 46174.5",
            "G/通用格式\"元\" | 46174.5 | 46174.5",
            "0.0x | 46174.5 | 46174.5",
            "0.0e+0 | 46174.5 | 46174.5",
            "0.0;none | -3 | -3",
            "[>5]0;none | 3 | 3",
            "0.0E+0;none | -3 | -3",
            "[>100]0;[<0]0 | 50 | 50",
            "0.0.0 | 46174.5 | 46174.5",
            "0.0.0;-0.0.0 | -3 | -3",
            "0.0#0 | 46174.5 | 46174.5",
            "[5]0 | 3 | 3",
            // not clear how large the number would be
            "0%% | 0.5 | 0.5",
            "General% | 0.5 | 0.5",
            "# ?/?% | 0.5 | 0.5",
            "0\"x\", | 1234 | 1234",
            "\"a\"0\"x\", | 1234.5 | 1234.5",
            "(0), | 1234.5 | 1234.5",
            "0.0E+0% | 0.5 | 0.5",
            // what does not go together
            "yyyy 0 | 46174.5 | 46174.5",
            "h.0 | 46174.5 | 46174.5",
            "General 0 | 3 | 3",
            "0/0/0 | 0.5 | 0.5",
            "0 /0 | 0.5 | 0.5",
            "\"a\"0\"x\"/0 | 1234.5 | 1234.5",
            "-0 / 0 | 1234.5 | 1234.5",
            "1 ?/? | 1.5 | 1.5",
            "#,##0 ?/? | 1234.5 | 1234.5",
            "0.0E+# | 1234 | 1234",
            "AM/PM | 46174.5 | 46174.5",
            "上午/下午 | 46174.5 | 46174.5",
            "[h]:mm:ss AM/PM | 1.5 | 1.5",
            "h AM/PM AM/PM | 46174.5 | 46174.5",
            // other digits
            "[DBNum1][$-804]General | 2026 | 2026",
            "[DBNum1][$-804]yyyy\"年\"m\"月\";@ | 46174 | 2026年6月"})
    void formatsThatCannotBeFollowedAreReported(String format, double value, String expected) {
        Shown shown = new ShownText(false).ofNumber(value, format);

        assertThat(shown.text()).isEqualTo(expected);
        assertThat(shown.isFormatKnown()).isEqualTo(format.contains("unclosed"));
        assertThat(new ShownText(false).ofNumber(2026.5, null)).isEqualTo(new Shown("2026.5", false));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "General | a b", "0.00 | a b", "@ | a b", "0;-0; | a b", "_(#,##0_);_(@_) | a b", "\"No. \"@ | No. a b",
            "0;-0;0;\"x\"\\-@ | x-a b", "General;General;General;General | a b", ";;;[Red]@* | a b",
            ";;; | ''", "0;0;0; | ''", ";;;\"***\" | ***", ";;;_(* [Blue] | ''"})
    void textHasASectionOfItsOwn(String format, String expected) {
        assertThat(new ShownText(false).ofText("a b", format)).isEqualTo(expected);
        assertThat(new ShownText(false).ofText("a b", null)).isEqualTo("a b");
    }

    @ParameterizedTest
    @ValueSource(strings = {"en-US", "zh-CN", "de-DE", "tr-TR", "ar-SA", "th-TH", "hi-IN", "ja-JP-u-ca-japanese"})
    void theServerMakesNoDifference(String locale) {
        Locale before = Locale.getDefault();
        TimeZone zoneBefore = TimeZone.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag(locale));
            // where midnight of some days does not exist
            TimeZone.setDefault(TimeZone.getTimeZone("America/Sao_Paulo"));
            assertThat(shown(1234567.891, "#,##0.00")).isEqualTo("1,234,567.89");
            assertThat(shown(1234567.891, "#,##0.0;(0);")).isEqualTo("1,234,567.9");
            assertThat(shown(1234.5, "# ?/?")).isEqualTo("1234 1/2");
            assertThat(shown(1.7, "[h]:mm:ss")).isEqualTo("40:48:00");
            assertThat(shown(1234567.891, "General")).isEqualTo("1234567.891");
            // October 15, 2017, a format of its own so that it is not made before
            assertThat(shown(43023, "yyyy-mm-dd hh:mm\"" + locale + "\"")).isEqualTo("2017-10-15 00:00" + locale);
            assertThat(shown(DATE, "mmmm d dddd AM/PM ss.0\"" + locale + "\""))
                    .isEqualTo("June 1 Monday AM 15.0" + locale);
        } finally {
            Locale.setDefault(before);
            TimeZone.setDefault(zoneBefore);
        }
    }

    /** POI shares its formats between threads. */
    @ParameterizedTest
    @ValueSource(strings = {"0.000;-0.000;0", "[>=1]#,##0.0;0", "yyyy-mm-dd", "[h]:mm:ss"})
    void severalFilesCanUseTheSameFormatAtOnce(String format) throws Exception {
        List<Double> values = Stream.iterate(1.25, value -> value * 1.0007).limit(20_000).filter(value -> value < 2_000_000)
                .toList();
        ShownText alone = new ShownText(false);
        List<String> expected = values.stream().map(value -> alone.ofNumber(value, format).text()).toList();
        assertThat(expected.stream().distinct().count()).isGreaterThan(1000);

        Callable<List<String>> reading = () -> {
            ShownText shownText = new ShownText(false);
            return values.stream().map(value -> shownText.ofNumber(value, format).text()).toList();
        };
        try (ExecutorService threads = Executors.newFixedThreadPool(4)) {
            for (Future<List<String>> shown : threads.invokeAll(List.of(reading, reading, reading, reading))) {
                assertThat(shown.get()).isEqualTo(expected);
            }
        }
    }
}
