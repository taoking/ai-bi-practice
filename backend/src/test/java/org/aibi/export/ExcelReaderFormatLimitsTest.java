package org.aibi.export;

import static org.aibi.export.ReaderSupport.assertReadFast;
import static org.aibi.export.ReaderSupport.assertTooLarge;
import static org.aibi.export.ReaderSupport.assertUnreadable;
import static org.aibi.export.ReaderSupport.read;
import static org.aibi.export.XlsxFile.formats;
import static org.aibi.export.XlsxFile.merges;
import static org.aibi.export.XlsxFile.number;
import static org.aibi.export.XlsxFile.ofRows;
import static org.aibi.export.XlsxFile.ofSheet;
import static org.aibi.export.XlsxFile.text;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.aibi.export.ReadNotice.Code;
import org.aibi.export.SheetTooLargeException.Limit;
import org.aibi.export.SheetUnreadableException.Reason;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

/** Number formats that make much out of little, and formats made to break the conversion. */
class ExcelReaderFormatLimitsTest {

    private static final int COLUMNS = 50;
    private static final int CELLS = 2000;
    private static final String TOO_LONG = "\"" + "x".repeat(253) + "\"0";

    /** Rows of 50 cells, each made for its number from 0. */
    private static String rows(int cells, IntFunction<String> cell) {
        StringBuilder rows = new StringBuilder();
        for (int i = 0; i < cells; i++) {
            rows.append(i % COLUMNS == 0 ? "<row>" : "").append(cell.apply(i))
                    .append(i % COLUMNS == COLUMNS - 1 || i == cells - 1 ? "</row>" : "");
        }
        return rows.toString();
    }

    private static String styled(int style, Object value) {
        return "<c s=\"" + style + "\"><v>" + value + "</v></c>";
    }

    // ---- length of a format -----------------------------------------------------------------------

    @Test
    void aFormatHasAtMostAsManyCharactersAsInExcel() {
        String longest = "\"" + "x".repeat(252) + "\"0";
        assertThat(longest).hasSize(255);
        assertThat(TOO_LONG).hasSize(256);

        assertThat(read(ofRows("<row>" + styled(1, 7) + "</row>").part(XlsxFile.STYLES, formats(longest))).cells()
                .getFirst().text()).isEqualTo("x".repeat(252) + "7");
        SheetUnreadableException refused = assertUnreadable(ofRows("<row r=\"3\">" + number("B3", 1, "7") + "</row>")
                .part(XlsxFile.STYLES, formats(TOO_LONG)), Reason.NUMBER_FORMAT_TOO_LONG);
        assertThat(List.of(refused.row(), refused.column())).containsExactly(3, 2);
        // in UTF-16, as Excel counts
        assertUnreadable(ofRows("<row>" + styled(1, 7) + "</row>").part(XlsxFile.STYLES,
                formats("\"" + "\uD83D\uDE00".repeat(127) + "\"")), Reason.NUMBER_FORMAT_TOO_LONG);
    }

    /** 232 KB that would become 600 million characters. */
    @Test
    void aHugeFormatIsRefusedAtTheFirstCell() {
        XlsxFile file = ofRows(rows(CELLS, i -> styled(1, i))).part(XlsxFile.STYLES, formats("\"" + "x".repeat(300_000) + "\"0"));

        SheetUnreadableException refused = assertUnreadable(file, Reason.NUMBER_FORMAT_TOO_LONG);

        assertThat(List.of(refused.row(), refused.column())).containsExactly(1, 1);
    }

    @Test
    void theFormatOfAnyCellToImportIsChecked() {
        String visible = "</cellXfs><fills><fill><patternFill patternType=\"solid\"/></fill></fills>";
        String styles = formats(TOO_LONG);
        String withBackground = styles.replace("numFmtId=\"200\"/>", "numFmtId=\"200\" fillId=\"0\"/>")
                .replace("</cellXfs>", visible).replace("<xf/>", "<xf fillId=\"9\"/>");
        String shared = "<c s=\"1\" t=\"inlineStr\"><is><t>x</t></is></c>";

        for (XlsxFile file : List.of(
                ofRows("<row>" + shared + "</row>").part(XlsxFile.STYLES, styles),
                // empty cells and formulas that are imported for their background, and regions
                ofRows("<row><c s=\"1\"/></row>").part(XlsxFile.STYLES, withBackground),
                ofRows("<row><c s=\"1\"><f>1</f></c></row>").part(XlsxFile.STYLES, withBackground),
                ofSheet("<sheetData><row><c s=\"1\"/></row></sheetData>" + merges("A1:B1"))
                        .part(XlsxFile.STYLES, styles))) {
            SheetUnreadableException refused = assertUnreadable(file, Reason.NUMBER_FORMAT_TOO_LONG);
            assertThat(List.of(refused.row(), refused.column())).containsExactly(1, 1);
        }
    }

    @Test
    void formatsThatAreNotNeededCanHaveAnyLength() {
        String formula = "<c r=\"F1\" s=\"1\"><f>1</f></c>";
        ReadSheet sheet = read(ofSheet("<cols><col min=\"4\" max=\"4\" hidden=\"1\"/></cols><sheetData><row r=\"1\">"
                + text("A1", "a") + number("B1", 1, "1") + number("D1", 1, "1") + "<c r=\"E1\" s=\"1\"/>" + formula
                + "</row><row r=\"2\" hidden=\"1\">" + number("A2", 1, "1") + "</row></sheetData>" + merges("A1:B1"))
                .part(XlsxFile.STYLES, formats(TOO_LONG)));

        assertThat(sheet.cells()).extracting(ReadCell::text).containsExactly("a");
    }

    // ---- length of the text -----------------------------------------------------------------------

    @Test
    void theTextOfTextCanHaveAThousandCharacters() {
        // each @ stands for all of it
        for (String part : List.of("t".repeat(250), "\uD83D\uDE00".repeat(250))) {
            String cell = "<c s=\"%d\" t=\"inlineStr\"><is><t>" + part + "</t></is></c>";
            XlsxFile file = ofRows("<row>" + cell.formatted(1) + "</row>").part(XlsxFile.STYLES, formats("@@@@", "@@@@\\-"));
            assertThat(read(file).cells().getFirst().text()).isEqualTo(part.repeat(4));

            SheetUnreadableException refused = assertUnreadable(ofRows("<row>" + cell.formatted(1) + cell.formatted(2)
                    + "</row>").part(XlsxFile.STYLES, formats("@@@@", "@@@@\\-")), Reason.CELL_TEXT_TOO_LONG);
            assertThat(List.of(refused.row(), refused.column())).containsExactly(1, 2);
        }
    }

    @Test
    void theTextOfANumberCanHaveAThousandCharacters() {
        // 77 times the seconds of two million days, which are 12 digits
        String longest = "[s]" + "/s".repeat(76);
        String text = read(ofRows("<row>" + styled(1, 2_000_000) + "</row>").part(XlsxFile.STYLES, formats(longest)))
                .cells().getFirst().text();
        assertThat(text).hasSize(1000).startsWith("172800000000/172800000000/");

        SheetUnreadableException refused = assertUnreadable(ofRows("<row>" + styled(1, 2_000_000) + styled(2, 2_000_000)
                + "</row>").part(XlsxFile.STYLES, formats(longest, longest + "-")), Reason.CELL_TEXT_TOO_LONG);
        assertThat(List.of(refused.row(), refused.column())).containsExactly(1, 2);
    }

    @Test
    void allTextIsMeasuredAsItIsShown() {
        // 500 * 1000 characters of text, and 96 numbers of 253
        String styles = formats("\"" + "x".repeat(252) + "\"0");
        String full = text("A1", "t".repeat(1000)).replace(" r=\"A1\"", "");
        IntFunction<String> cells = i -> i < 500 ? full : styled(1, 7);

        ReadSheet sheet = read(ofRows(rows(596, cells)).part(XlsxFile.STYLES, styles));
        assertThat(sheet.cells().stream().mapToInt(cell -> cell.text().length()).sum()).isEqualTo(524_288);

        assertTooLarge(ofRows(rows(596, i -> i == 595 ? styled(1, 10) : cells.apply(i))).part(XlsxFile.STYLES, styles),
                Limit.TOTAL_TEXT, 524_288, null, null);
    }

    @Test
    void allTextIsMeasuredInUtf16() {
        // 262 * 2000 and 288, half as many characters
        String full = "<c t=\"inlineStr\"><is><t>" + "\uD83D\uDE00".repeat(1000) + "</t></is></c>";
        IntFunction<String> last = length -> "<c t=\"inlineStr\"><is><t>" + "t".repeat(length) + "</t></is></c>";

        assertThat(read(ofRows(rows(263, i -> i < 262 ? full : last.apply(288)))).cells()).hasSize(263);
        assertTooLarge(ofRows(rows(263, i -> i < 262 ? full : last.apply(289))), Limit.TOTAL_TEXT, 524_288, null, null);
    }

    @Test
    void thousandsOfLongFormatsAreReadFast() {
        List<String> patterns = List.of("mmmm\\ ", "/s", "#,##0.0;", "0.0E+0\\ ", "?/?\\ ", "\\x", "yyyy\\年",
                "[>5]0;[<3]0;", "General\\ ", "_(*x", "AM/PM", "\"x\"0", "[Red]", "@", "0000", "#,", ",", "%",
                "[$x-804]");
        for (String pattern : patterns) {
            // others each time, as POI keeps formats it has read
            IntFunction<byte[]> files = attempt -> longFormats(pattern, attempt * CELLS);
            assertReadFast("formats " + pattern, files, outcome -> {
                switch (outcome.thrown()) {
                    case null -> assertThat(outcome.sheet().cells()).as(pattern).hasSize(CELLS);
                    case SheetTooLargeException e -> assertThat(e.limit()).as(pattern).isEqualTo(Limit.TOTAL_TEXT);
                    case SheetUnreadableException e ->
                            assertThat(e.reason()).as(pattern).isEqualTo(Reason.CELL_TEXT_TOO_LONG);
                    default -> throw new AssertionError(pattern, outcome.thrown());
                }
            });
        }
    }

    /** A cell for each format, which has 255 characters and ends with its number. */
    private static byte[] longFormats(String pattern, int firstNumber) {
        List<String> formats = new ArrayList<>();
        for (int i = 0; i < CELLS; i++) {
            String number = "\"" + (firstNumber + i) + "\"";
            String repeated = pattern.repeat(255 / pattern.length()).substring(0,
                    (255 - number.length()) / pattern.length() * pattern.length());
            formats.add(switch (pattern) {
                case "/s" -> "[s]" + repeated.substring(3);
                case "," -> "#" + repeated.substring(1);
                default -> repeated;
            } + "x".repeat(255 - number.length() - repeated.length()) + number);
        }
        assertThat(formats).allMatch(format -> format.length() == 255);
        return ofRows(rows(CELLS, i -> styled(i + 1, "46174.7"))).part(XlsxFile.STYLES,
                formats(formats.toArray(String[]::new))).build();
    }

    // ---- traces -----------------------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"SECRET\"", "[SECRET]0", "0.0.0 SECRET", "yyyy SECRET #", "#/# SECRET ?/?", "[<SECRET]0;0",
            "0;SECRET 0E0;[", "[$SECRET", "[>1]SECRET;[>2]0;[>3]0", "SECRET E+", "#\\"})
    void strangeFormatsLeaveNothingInTheLog(String format) {
        ListAppender<ILoggingEvent> events = new ListAppender<>();
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        events.start();
        root.addAppender(events);
        try {
            // the borders keep the cells whose text is not shown
            String styles = formats(format, format + ";" + format, format + ";;").replace("numFmtId", "borderId=\"0\" numFmtId")
                    .replace("<numFmt borderId=\"0\"", "<numFmt")
                    .replace("</styleSheet>", "<borders><border><top style=\"thin\"/></border></borders></styleSheet>");
            assertThat(read(ofRows(rows(CELLS, i -> styled(i % 3 + 1, i % 2 == 0 ? "46174.5" : "-3")))
                    .part(XlsxFile.STYLES, styles)).cells()).hasSize(CELLS);
        } finally {
            root.detachAppender(events);
        }

        assertThat(events.list).extracting(ILoggingEvent::getFormattedMessage).isEmpty();
    }

    @Test
    void formatsPoiCannotFollowAreCountedForEachCell() {
        ReadSheet sheet = read(ofRows(rows(CELLS, i -> styled(1, i + 1))).part(XlsxFile.STYLES, formats("b1yyyy")));

        assertThat(sheet.notices()).containsExactly(new ReadNotice(Code.NUMBER_FORMATS, CELLS));
        assertThat(sheet.cells().getLast().text()).isEqualTo("2000");
    }
}
