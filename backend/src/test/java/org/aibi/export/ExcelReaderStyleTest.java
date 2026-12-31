package org.aibi.export;

import static org.aibi.export.ReaderSupport.assertTooLarge;
import static org.aibi.export.ReaderSupport.assertUnreadable;
import static org.aibi.export.ReaderSupport.read;
import static org.aibi.export.XlsxFile.formats;
import static org.aibi.export.XlsxFile.merges;
import static org.aibi.export.XlsxFile.number;
import static org.aibi.export.XlsxFile.ofRows;
import static org.aibi.export.XlsxFile.ofSheet;
import static org.aibi.export.XlsxFile.styles;
import static org.aibi.export.XlsxFile.text;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.aibi.common.type.DataType;
import org.aibi.export.ReadNotice.Code;
import org.aibi.export.SheetTooLargeException.Limit;
import org.aibi.export.SheetUnreadableException.Reason;
import org.aibi.export.TabularBorder.Line;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/** What {@link ExcelReader} takes from the styles, how it shows values, and what it says is missing. */
class ExcelReaderStyleTest {

    private static final String RED = "<color rgb=\"FFFF0000\"/>";
    /** Styles 1 to 5 have a border on the left, right, top and bottom, and a red background. */
    private static final String SIDES = styles("<fills><fill/><fill>" + solid("rgb=\"FFFF0000\"") + "</fill></fills>"
            + "<borders><border/><border><left style=\"thin\"/></border>"
            + "<border><right style=\"medium\">" + RED + "</right></border>"
            + "<border><top style=\"thick\"/></border><border><bottom style=\"thin\"/></border></borders>"
            + "<cellXfs><xf/><xf borderId=\"1\"/><xf borderId=\"2\"/><xf borderId=\"3\"/><xf borderId=\"4\"/>"
            + "<xf fillId=\"1\"/></cellXfs>");
    private static final int LEFT = 1;
    private static final int RIGHT = 2;
    private static final int TOP = 3;
    private static final int BOTTOM = 4;
    private static final int BACKGROUND = 5;

    private static final TabularBorder THIN = new TabularBorder(Line.THIN, null);
    private static final TabularBorder MEDIUM_RED = new TabularBorder(Line.MEDIUM, "#FF0000");
    private static final TabularBorder THICK = new TabularBorder(Line.THICK, null);

    private static String solid(String color) {
        return "<patternFill patternType=\"solid\"><fgColor " + color + "/><bgColor indexed=\"64\"/></patternFill>";
    }

    private static String empty(String ref, int style) {
        return "<c r=\"" + ref + "\" s=\"" + style + "\"/>";
    }

    private static List<String> texts(ReadSheet sheet) {
        return sheet.cells().stream().map(cell -> cell.row() + "," + cell.column() + "=" + cell.text()).toList();
    }

    private static TabularCellStyle styleOf(String styles, String cell) {
        return read(ofRows("<row>" + cell + "</row>").part(XlsxFile.STYLES, styles)).cells().getFirst().style();
    }

    private static ReadNotice notice(Code code, int count) {
        return new ReadNotice(code, count);
    }

    // ---- borders of merged regions ----------------------------------------------------------------

    @Test
    void theFrameOfARegionIsTakenFromTheCellsAlongIt() {
        // like Excel, where the lines on the right and at the bottom are only in covered cells
        ReadSheet sheet = read(ofSheet("<sheetData><row r=\"1\">" + text("A1", "title") + empty("B1", TOP)
                + empty("C1", RIGHT) + "</row><row r=\"2\">" + empty("A2", LEFT) + empty("B2", BOTTOM)
                // not at the edge they are for
                + empty("C2", LEFT) + "</row><row r=\"3\">" + text("A3", "x") + "</row></sheetData>" + merges("A1:C2"))
                .part(XlsxFile.STYLES, SIDES));

        assertThat(texts(sheet)).containsExactly("1,1=title", "3,1=x");
        assertThat(sheet.cells().getFirst().style().borders())
                .isEqualTo(new TabularBorders(THICK, MEDIUM_RED, THIN, THIN));
        assertThat(sheet.cells().getLast().style().borders()).isNull();
        assertThat(sheet.notices()).isEmpty();
    }

    /** Style 1 has thin lines on all sides, style 2 thick ones. */
    private static final String BOXES = styles("<borders><border/>" + box("thin") + box("thick")
            + "</borders><cellXfs><xf/><xf borderId=\"1\"/><xf borderId=\"2\"/></cellXfs>");

    private static String box(String line) {
        return "<border><left style=\"L\"/><right style=\"L\"/><top style=\"L\"/><bottom style=\"L\"/></border>"
                .replace("L", line);
    }

    private static TabularBorders frameOf(String rows, String region) {
        return read(ofSheet("<sheetData>" + rows + "</sheetData>" + merges(region)).part(XlsxFile.STYLES, BOXES))
                .cells().getFirst().style().borders();
    }

    @Test
    void theFirstLineOfEachSideCounts() {
        assertThat(frameOf("<row r=\"1\">" + empty("B1", 1) + empty("C1", 2) + "</row><row r=\"2\">" + empty("A2", 1)
                + empty("D2", 1) + "</row><row r=\"3\">" + empty("A3", 2) + empty("D3", 2) + "</row><row r=\"4\">"
                + empty("B4", 1) + empty("C4", 2) + "</row>", "A1:D4"))
                .isEqualTo(new TabularBorders(THIN, THIN, THIN, THIN));
        // columns count for the bottom, not that C2 is above B3
        assertThat(frameOf("<row r=\"2\">" + empty("C2", 2) + "</row><row r=\"3\">" + empty("B3", 1) + empty("C3", 2)
                + "</row>", "A1:C3")).isEqualTo(new TabularBorders(null, THICK, THIN, null));
    }

    @Test
    void linesInsideOfARegionAreNotItsFrame() {
        assertThat(frameOf("<row r=\"2\">" + empty("B2", 1) + "</row>", "A1:C3")).isNull();
        // each at an edge, but not at the others
        assertThat(frameOf("<row r=\"1\">" + empty("B1", 1) + "</row>", "A1:C3"))
                .isEqualTo(new TabularBorders(THIN, null, null, null));
        assertThat(frameOf("<row r=\"2\">" + empty("C2", 1) + "</row>", "A1:C3"))
                .isEqualTo(new TabularBorders(null, THIN, null, null));
    }

    @Test
    void theFrameStaysWhenTheEdgesAreHidden() {
        ReadSheet sheet = read(ofSheet("<cols><col min=\"3\" max=\"3\" hidden=\"1\"/></cols><sheetData>"
                + "<row r=\"1\">" + text("A1", "a") + empty("C1", RIGHT) + "</row><row r=\"3\" hidden=\"1\">"
                + empty("A3", BOTTOM) + "</row></sheetData>" + merges("A1:C3")).part(XlsxFile.STYLES, SIDES));

        ReadCell cell = sheet.cells().getFirst();
        assertThat(List.of(cell.rowSpan(), cell.columnSpan())).containsExactly(2, 2);
        assertThat(cell.style().borders()).isEqualTo(new TabularBorders(null, MEDIUM_RED, THIN, null));
    }

    @ParameterizedTest
    @CsvSource({"A3, 4", "A3, 1", "A2, 1", "A1, 3", "A1, 5"})
    void aRegionWithOneCellLeftStaysIfItCanBeSeen(String ref, int style) {
        // only A2 is left of A1:A3, with nothing in it but the frame, or the background of A1
        StringBuilder rows = new StringBuilder("<sheetData>");
        for (int row = 1; row <= 3; row++) {
            rows.append("<row r=\"").append(row).append(row == 2 ? "\">" : "\" hidden=\"1\">")
                    .append(ref.equals("A" + row) ? empty(ref, style) : "").append("</row>");
        }
        ReadSheet sheet = read(ofSheet(rows + "</sheetData>" + merges("A1:A3")).part(XlsxFile.STYLES, SIDES));

        assertThat(texts(sheet)).containsExactly("1,1=");
        ReadCell cell = sheet.cells().getFirst();
        assertThat(cell.rowSpan() * cell.columnSpan()).isEqualTo(1);
        assertThat(cell.style().borders() != null).isEqualTo(style != BACKGROUND);
        assertThat(cell.style().backgroundColor()).isEqualTo(style == BACKGROUND ? "#FF0000" : null);
        assertThat(sheet.notices()).containsExactly(notice(Code.HIDDEN_ROWS, 2));
    }

    @Test
    void aRegionWithOneCellLeftIsSkippedIfNothingCanBeSeen() {
        // the line is not at an edge
        assertUnreadable(ofSheet("<cols><col min=\"2\" max=\"3\" hidden=\"1\"/></cols><sheetData><row>"
                + empty("B1", LEFT) + "</row></sheetData>" + merges("A1:C1")).part(XlsxFile.STYLES, SIDES),
                Reason.NO_CONTENT);
    }

    @Test
    void aRegionKeepsTheStyleOfAHiddenTopLeftButNotItsText() {
        ReadSheet sheet = read(ofSheet("<sheetData><row r=\"1\" hidden=\"1\"><c r=\"A1\" s=\"5\" t=\"inlineStr\"><is>"
                + "<t>SECRET</t></is></c></row></sheetData>" + merges("A1:B3")).part(XlsxFile.STYLES, SIDES));

        assertThat(texts(sheet)).containsExactly("1,1=");
        assertThat(sheet.cells().getFirst().style().backgroundColor()).isEqualTo("#FF0000");
    }

    @Test
    void regionsKeptForTheirFrameCountForTheLimits() {
        StringBuilder rows = new StringBuilder("<cols><col min=\"2\" max=\"2\" hidden=\"1\"/></cols><sheetData>");
        StringBuilder regions = new StringBuilder("<mergeCells>");
        for (int row = 1; row <= 201; row++) {
            rows.append("<row r=\"").append(row).append("\">").append(empty("B" + row, RIGHT)).append("</row>");
            regions.append("<mergeCell ref=\"A").append(row).append(":B").append(row).append("\"/>");
        }
        assertTooLarge(ofSheet(rows + "</sheetData>" + regions + "</mergeCells>").part(XlsxFile.STYLES, SIDES),
                Limit.ROWS, 200, 201, 1);
    }

    // ---- cells that are only seen -----------------------------------------------------------------

    @Test
    void emptyCellsAreImportedIfTheyHaveABackgroundOrBorders() {
        String styles = styles("<fonts><font/><font><b/></font></fonts><fills><fill/><fill>" + solid("theme=\"0\"")
                + "</fill></fills><borders><border/><border><top style=\"thin\"/></border>"
                + "<border><top/><left style=\"none\"/></border></borders><cellXfs><xf/>"
                + "<xf fontId=\"1\"><alignment horizontal=\"center\"/></xf><xf fillId=\"1\"/><xf borderId=\"1\"/>"
                + "<xf borderId=\"2\"/></cellXfs>");
        ReadSheet sheet = read(ofRows("<row>" + empty("A1", 1) + empty("B1", 2) + empty("C1", 3) + empty("D1", 4)
                + "</row><row r=\"9\">" + empty("A9", 1) + "</row>").part(XlsxFile.STYLES, styles));

        assertThat(texts(sheet)).containsExactly("1,2=", "1,3=");
        assertThat(List.of(sheet.rowCount(), sheet.columnCount())).containsExactly(1, 3);
        assertThat(sheet.cells().getFirst().style().backgroundColor()).isEqualTo("#FFFFFF");
        assertThat(sheet.cells().getLast().style().borders()).isEqualTo(new TabularBorders(THIN, null, null, null));
    }

    @Test
    void hiddenCellsWithABackgroundOrBordersCountAsUsed() {
        String rows = "<row r=\"1\">" + text("A1", "a") + "</row><row r=\"2\" hidden=\"1\"/><row r=\"3\" hidden=\"1\">"
                + "%s</row><row r=\"4\" hidden=\"1\"/>";
        for (int style : List.of(BOTTOM, BACKGROUND)) {
            assertThat(read(ofRows(rows.formatted(empty("A3", style))).part(XlsxFile.STYLES, SIDES)).notices())
                    .containsExactly(notice(Code.HIDDEN_ROWS, 2));
        }
        assertThat(read(ofRows(rows.formatted(empty("A3", 0))).part(XlsxFile.STYLES, SIDES)).notices()).isEmpty();
    }

    @Test
    void formulasLeaveTheirStyleAndAreCountedAnyway() {
        String styles = SIDES.replace("<fills>", "<fonts><font/><font><b/></font></fonts><fills>")
                .replace("</cellXfs>", "<xf fontId=\"1\"/></cellXfs>");
        String formula = "<c r=\"%s\" s=\"%d\" t=\"str\"><f>1+1</f><v>RESULT</v></c>";
        ReadSheet sheet = read(ofRows("<row r=\"1\">" + formula.formatted("A1", BACKGROUND) + formula.formatted("B1", 6)
                + formula.formatted("C1", 0) + "</row><row r=\"2\">" + formula.formatted("A2", 0) + "</row>")
                .part(XlsxFile.STYLES, styles));

        assertThat(texts(sheet)).containsExactly("1,1=");
        assertThat(sheet.cells().getFirst().style().backgroundColor()).isEqualTo("#FF0000");
        assertThat(List.of(sheet.rowCount(), sheet.columnCount())).containsExactly(1, 1);
        assertThat(sheet.notices()).containsExactly(notice(Code.FORMULAS, 4));
        assertThat(sheet.toString()).doesNotContain("RESULT");

        // the other way around it is not valid, but still a formula
        ReadSheet reversed = read(ofRows("<row><c s=\"5\"><v>424242</v><f>1</f></c><c><v>424242</v><f>1</f></c>"
                + "<c s=\"5\" t=\"inlineStr\"><is><t>RESULT</t></is><f>1</f></c></row>").part(XlsxFile.STYLES, styles));
        assertThat(texts(reversed)).containsExactly("1,1=", "1,3=");
        assertThat(reversed.notices()).containsExactly(notice(Code.FORMULAS, 3));
    }

    // ---- colors -----------------------------------------------------------------------------------

    /** Those with a tint as LibreOffice shows them, see ADR-009. */
    @ParameterizedTest
    @CsvSource({
            "rgb=\"FF1A2B3C\", #1A2B3C", "rgb=\"001a2b3c\", #1A2B3C", "rgb=\"1A2B3C\", #1A2B3C",
            "theme=\"0\", #FFFFFF", "theme=\"1\", #000000", "theme=\"2\", #E7E6E6", "theme=\"3\", #44546A",
            "theme=\"4\", #4472C4", "theme=\"9\", #70AD47", "theme=\"10\", #0563C1", "theme=\"11\", #954F72",
            "theme=\"10\" tint=\"0.249977111117893\", #1B8AF9",
            "theme=\"4\" tint=\"0.79998168889431442\", #DAE3F3",
            "theme=\"4\" tint=\"-0.249977111117893\", #2F5597",
            "theme=\"0\" tint=\"-0.14999847407452621\", #D9D9D9",
            "theme=\"1\" tint=\"0.499984740745262\", #7F7F7F",
            "theme=\"4\" tint=\"1\", #FFFFFF", "theme=\"4\" tint=\"-1\", #000000",
            "indexed=\"0\", #000000", "indexed=\"2\", #FF0000", "indexed=\"10\", #FF0000", "indexed=\"25\", #993366",
            "indexed=\"27\", #CCFFFF", "indexed=\"63\", #333333", "indexed=\"65\", #FFFFFF",
            // automatic, which is black for a background
            "indexed=\"64\", #000000", "auto=\"1\", #000000", "indexed=\"81\", #000000", "theme=\"12\", #000000"})
    void colorsAreWrittenOut(String color, String expected) {
        assertThat(styleOf(styles("<fills><fill>" + solid(color) + "</fill></fills><cellXfs><xf/></cellXfs>"),
                text("A1", "a")).backgroundColor()).isEqualTo(expected);
    }

    @Test
    void theThemeAndPaletteOfTheFileAreUsed() {
        String theme = "<a:theme xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\"><a:themeElements>"
                + "<a:clrScheme name=\"x\"><a:dk1><a:sysClr val=\"windowText\" lastClr=\"111111\"/></a:dk1><a:lt1>"
                + "<a:srgbClr val=\"222222\"/></a:lt1><a:dk2><a:srgbClr val=\"333333\"/></a:dk2><a:accent1>"
                + "<a:srgbClr val=\"444444\"><a:lumMod val=\"1\"/></a:srgbClr></a:accent1><a:accent2>"
                + "<a:sysClr val=\"window\"/></a:accent2></a:clrScheme></a:themeElements></a:theme>";
        String palette = "<colors><indexedColors><rgbColor rgb=\"00555555\"/><rgbColor rgb=\"00666666\"/></indexedColors>"
                + "</colors>";
        List<String> colors = new ArrayList<>();
        for (String color : List.of("theme=\"0\"", "theme=\"1\"", "theme=\"3\"", "theme=\"4\"", "theme=\"5\"",
                "indexed=\"0\"", "indexed=\"1\"", "indexed=\"2\"")) {
            colors.add(read(ofRows("<row>" + text("A1", "a") + "</row>").part(XlsxFile.THEME, theme)
                    .part(XlsxFile.STYLES, styles("<fills><fill>" + solid(color) + "</fill></fills><cellXfs><xf/>"
                            + "</cellXfs>" + palette))).cells().getFirst().style().backgroundColor());
        }

        // without a color in the theme or palette the default one is used
        assertThat(colors).containsExactly("#222222", "#111111", "#333333", "#444444", "#ED7D31", "#555555", "#666666",
                "#FF0000");
    }

    @Test
    void morePaletteColorsThanThereAreNumbersAreIgnored() {
        String colors = "<rgbColor rgb=\"00111111\"/>".repeat(63) + "<rgbColor rgb=\"00222222\"/>"
                + "<rgbColor rgb=\"00333333\"/>".repeat(2);
        assertThat(styleOf(styles("<fills><fill>" + solid("indexed=\"63\"") + "</fill></fills><cellXfs><xf/></cellXfs>"
                + "<colors><indexedColors>" + colors + "</indexedColors></colors>"), text("A1", "a")).backgroundColor())
                .isEqualTo("#222222");
    }

    @ParameterizedTest
    @CsvSource({"<color auto=\"1\"/>,", "'',", "<color theme=\"1\"/>,", "<color indexed=\"64\"/>,",
            "<color rgb=\"FF000000\"/>, #000000", "<color theme=\"1\" tint=\"-0.5\"/>, #000000",
            "<color theme=\"0\"/>, #FFFFFF", "<color indexed=\"8\"/>, #000000", "<color rgb=\"FF00FF00\"/>, #00FF00"})
    void textHasAColorUnlessItIsTheDefault(String color, String expected) {
        assertThat(styleOf(styles("<fonts><font>" + color + "</font></fonts><cellXfs><xf/></cellXfs>"),
                text("A1", "a")).color()).isEqualTo(expected);
    }

    @Test
    void exportedStylesComeBackUnchanged() {
        TabularBorders all = new TabularBorders(new TabularBorder(Line.THICK, "#123456"), MEDIUM_RED, THIN, THICK);
        List<TabularCellStyle> styles = new ArrayList<>(List.of(
                style(TabularAlign.LEFT, false, false, null, null, null, null),
                style(TabularAlign.CENTER, true, false, 6, "#1A2B3C", null, null),
                style(TabularAlign.RIGHT, false, true, 72, null, "#FFFFFF", all),
                style(TabularAlign.LEFT, true, true, 18, "#000000", "#000000", new TabularBorders(null, null, THIN, null))));
        for (int i = 0; i < 200; i++) {
            styles.add(style(TabularAlign.values()[i % 3], i % 2 == 0, i % 3 == 0, i % 60 + 12,
                    "#%06X".formatted(i * 83_521), "#%06X".formatted(0xFFFFFF - i * 65_537), null));
        }
        List<TabularCell> cells = new ArrayList<>();
        for (int i = 0; i < styles.size(); i++) {
            // apart from each other, as neighbors share their borders
            cells.add(new TabularCell(i / 10 * 2 + 1, i % 10 * 2 + 1, "text " + i, styles.get(i)));
        }
        cells.add(new TabularCell(60, 2, "merged", style(TabularAlign.CENTER, true, false, null, null, "#ABCDEF", all)));
        TabularSheet written = new TabularSheet("S", 62, 20, null, cells, List.of(TabularMerge.ofSpan(60, 2, 3, 4)), null);

        ReadSheet sheet = read(new ExcelExporter().exportXlsx(written));

        // POI says black in its default font, not automatic
        cells.set(0, new TabularCell(1, 1, "text 0", style(TabularAlign.LEFT, false, false, null, "#000000", null, null)));
        assertThat(sheet.cells().stream().map(cell -> new TabularCell(cell.row(), cell.column(), cell.text(),
                cell.style())).toList()).isEqualTo(cells);
        assertThat(List.of(sheet.cells().getLast().rowSpan(), sheet.cells().getLast().columnSpan())).containsExactly(3, 4);
        assertThat(sheet.notices()).isEmpty();
    }

    private static TabularCellStyle style(TabularAlign align, boolean bold, boolean italic, Integer size, String color,
            String background, TabularBorders borders) {
        return new TabularCellStyle(DataType.STRING, null, null, align, bold, italic, size, color, background, borders);
    }

    // ---- fonts, alignment -------------------------------------------------------------------------

    @Test
    void switchesOfFontsHaveManySpellings() {
        String fonts = Stream.of("<b/><i/>", "<b val=\"1\"/><i val=\"true\"/>", "<b val=\"0\"/><i val=\"false\"/>", "")
                .map(font -> "<font>" + font + "</font>").reduce("", String::concat);
        String styles = styles("<fonts>" + fonts + "</fonts><cellXfs><xf fontId=\"0\"/><xf fontId=\"1\"/>"
                + "<xf fontId=\"2\"/><xf fontId=\"3\"/><xf fontId=\"9\"/></cellXfs>");
        ReadSheet sheet = read(ofRows("<row>" + number("A1", 0, "1") + number("B1", 1, "1") + number("C1", 2, "1")
                + number("D1", 3, "1") + number("E1", 4, "1") + number("F1", 99, "1") + "</row>")
                .part(XlsxFile.STYLES, styles));

        assertThat(sheet.cells()).extracting(cell -> cell.style().bold()).containsExactly(true, true, false, false,
                false, true);
        assertThat(sheet.cells()).extracting(cell -> cell.style().italic()).containsExactly(true, true, false, false,
                false, true);
    }

    @Test
    void fontSizesAreRoundedAndLimited() {
        List<String> sizes = List.of("10.5", "11", "10.5", "5.9", "5", "6", "72", "72.4", "409", "11.5", "0");
        String styles = styles("<fonts>" + sizes.stream().map(size -> "<font><sz val=\"" + size + "\"/></font>")
                .reduce("<font><sz val=\"10.5\"/></font><font/>", String::concat) + "</fonts><cellXfs>"
                + Stream.iterate(0, i -> i + 1).limit(sizes.size() + 2).map(i -> "<xf fontId=\"" + i + "\"/>")
                        .reduce("", String::concat) + "</cellXfs>");
        StringBuilder cells = new StringBuilder("<row>");
        for (int i = 0; i < sizes.size() + 2; i++) {
            cells.append("<c s=\"").append(i).append("\"><v>1</v></c>");
        }
        ReadSheet sheet = read(ofRows(cells + "</row>").part(XlsxFile.STYLES, styles));

        // the same as the first font is the default
        assertThat(sheet.cells()).extracting(cell -> cell.style().fontSizePt())
                .containsExactly(null, null, null, 11, null, 6, 6, 6, 72, 72, 72, 12, 6);
        assertThat(sheet.notices()).containsExactly(notice(Code.FONT_SIZES, 6));
    }

    @Test
    void valuesAreAlignedAsInExcel() {
        String aligned = Stream.of("general", "left", "center", "right", "justify", "fill", "distributed",
                "centerContinuous").map(name -> "<xf><alignment horizontal=\"" + name + "\"/></xf>")
                .reduce("<xf><alignment vertical=\"top\" wrapText=\"1\"/></xf>", String::concat);
        ReadSheet sheet = read(ofRows("<row r=\"1\"><c><v>1</v></c><c t=\"b\"><v>1</v></c><c t=\"e\"><v>#N/A</v></c>"
                + text("D1", "a") + "<c t=\"d\"><v>2026-06-01</v></c></row><row r=\"2\">" + number("A2", 1, "1")
                + number("B2", 2, "1") + number("C2", 3, "1") + number("D2", 4, "1") + number("E2", 5, "1")
                + number("F2", 6, "1") + number("G2", 7, "1") + number("H2", 8, "1") + empty("I2", 5) + "</row>")
                .part(XlsxFile.STYLES, styles("<cellXfs>" + aligned + "</cellXfs>")));

        assertThat(sheet.cells()).extracting(cell -> cell.style().align()).containsExactly(TabularAlign.RIGHT,
                TabularAlign.CENTER, TabularAlign.CENTER, null, TabularAlign.RIGHT, TabularAlign.RIGHT, TabularAlign.LEFT,
                TabularAlign.CENTER, TabularAlign.RIGHT, TabularAlign.LEFT, TabularAlign.LEFT, TabularAlign.CENTER,
                TabularAlign.CENTER);
        assertThat(sheet.notices()).containsExactly(notice(Code.ALIGNMENTS, 4));
    }

    // ---- values -----------------------------------------------------------------------------------

    @Test
    void valuesAreReadAsTheyAreShown() {
        ReadSheet sheet = read(ofRows("<row>" + number("A1", 1, "1234.5") + number("B1", 2, "46174") + number("C1", 3, "1")
                + "<c r=\"D1\" t=\"b\"><v>0</v></c><c r=\"E1\" t=\"b\"><v>1</v></c><c r=\"F1\" t=\"e\"><v>#DIV/0!</v></c>"
                + "<c r=\"G1\" t=\"n\"><v> 1.5E3 </v></c><c r=\"H1\" t=\"d\" s=\"2\"><v>2026-06-01T09:30:00</v></c>"
                + "<c r=\"I1\" t=\"d\" s=\"4\"><v>T18:00:00</v></c><c r=\"J1\" s=\"5\" t=\"inlineStr\"><is><t> a </t></is></c>"
                + "</row>").part(XlsxFile.STYLES, formats("#,##0.00", "yyyy-mm-dd", "\"第\"0\"季度\"", "h:mm", "_(@_)")));

        assertThat(texts(sheet)).containsExactly("1,1=1,234.50", "1,2=2026-06-01", "1,3=第1季度", "1,4=FALSE", "1,5=TRUE",
                "1,6=#DIV/0!", "1,7=1500", "1,8=2026-06-01", "1,9=18:00", "1,10= a ");
        assertThat(sheet.notices()).isEmpty();
    }

    @Test
    void valuesThatAreNotShownAreNotThere() {
        String cells = number("A1", 1, "424242") + "<c r=\"B1\" s=\"1\" t=\"inlineStr\"><is><t>SECRET</t></is></c>"
                + "<c r=\"C1\" s=\"1\" t=\"b\"><v>1</v></c>";
        String formats = formats(";;;").replace("</styleSheet>", "");
        ReadSheet sheet = read(ofRows("<row>" + cells + number("D1", 0, "1") + "</row>")
                .part(XlsxFile.STYLES, formats + "</styleSheet>"));

        assertThat(texts(sheet)).containsExactly("1,4=1");
        // with a background they are empty cells
        ReadSheet seen = read(ofRows("<row>" + cells + "</row>").part(XlsxFile.STYLES,
                formats.replace("numFmtId=\"200\"/></cellXfs>", "numFmtId=\"200\" fillId=\"0\"/></cellXfs>")
                        + "<fills><fill>" + solid("theme=\"4\"") + "</fill></fills></styleSheet>"));
        assertThat(texts(seen)).containsExactly("1,1=", "1,2=", "1,3=");
        assertThat(seen.cells()).allMatch(cell -> cell.style().align() == null);
    }

    @Test
    void builtInFormatsAreNotInTheFile() {
        Map<Integer, String> shown = new java.util.LinkedHashMap<>();
        for (int id : List.of(0, 1, 2, 3, 4, 9, 10, 11, 12, 14, 15, 18, 20, 21, 22, 31, 32, 34, 37, 39, 45, 46, 47, 48, 49,
                57, 58)) {
            shown.put(id, texts(read(ofRows("<row>" + number("A1", 0, "46174.396") + "</row>").part(XlsxFile.STYLES,
                    styles("<cellXfs><xf numFmtId=\"" + id + "\"/></cellXfs>")))).getFirst().substring(4));
        }
        assertThat(shown.toString()).isEqualTo("{0=46174.396, 1=46174, 2=46174.40, 3=46,174, 4=46,174.40, 9=4617440%, "
                + "10=4617439.60%, 11=4.62E+04, 12=46174 2/5, 14=2026/6/1, 15=1-Jun-26, 18=9:30 AM, 20=9:30, "
                + "21=9:30:14, 22=2026/6/1 9:30, 31=2026年6月1日, 32=9时30分, 34=上午9时30分, 37=46,174, "
                + "39=46,174.40, 45=30:14, 46=1108185:30:14, 47=30:14.4, 48=46.2E+3, 49=46174.396, 57=2026年6月, "
                + "58=6月1日}");
    }

    @Test
    void formatsThatAreNotKnownAreReported() {
        String styles = formats("b1yyyy", "0.0").replace("</cellXfs>", "<xf numFmtId=\"23\"/><xf numFmtId=\"70\"/>"
                + "<xf numFmtId=\"65546\"/><xf numFmtId=\"14\"/></cellXfs>");
        ReadSheet sheet = read(ofRows("<row>" + number("A1", 1, "46174") + number("B1", 2, "1") + number("C1", 3, "1")
                + number("D1", 4, "1") + number("E1", 5, "1.5") + number("F1", 6, "-5") + "</row>")
                .part(XlsxFile.STYLES, styles));

        assertThat(texts(sheet)).containsExactly("1,1=46174", "1,2=1.0", "1,3=1", "1,4=1", "1,5=1.5", "1,6=-5");
        assertThat(sheet.notices()).containsExactly(notice(Code.NUMBER_FORMATS, 5));
    }

    @Test
    void theSectionForTextDecoratesOnlyText() {
        String cells = "";
        for (int style = 1; style <= 3; style++) {
            cells += "<row><c s=\"S\" t=\"b\"><v>1</v></c><c s=\"S\" t=\"b\"><v>0</v></c><c s=\"S\" t=\"e\"><v>#N/A</v></c><c s=\"S\" t=\"str\"><v>a</v></c></row>"
                    .replace("S", String.valueOf(style));
        }
        ReadSheet sheet = read(ofRows(cells).part(XlsxFile.STYLES, formats("0;0;0;\"label: \"@", "@@", ";;;")));

        assertThat(texts(sheet)).containsExactly("1,1=TRUE", "1,2=FALSE", "1,3=#N/A", "1,4=label: a",
                "2,1=TRUE", "2,2=FALSE", "2,3=#N/A", "2,4=aa");
        assertThat(sheet.notices()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"e", "e\"年\"", "ggge\"年\"", "G/通用格式\"元\"", "[$-411]ggge\"年\"m\"月\""})
    void lettersThatAreNotKnownAreReported(String format) {
        ReadSheet sheet = read(ofRows("<row>" + number("A1", 1, "46174.5") + "</row>")
                .part(XlsxFile.STYLES, formats(format)));

        assertThat(texts(sheet)).containsExactly("1,1=46174.5");
        assertThat(sheet.notices()).containsExactly(notice(Code.NUMBER_FORMATS, 1));
    }

    @ParameterizedTest
    @ValueSource(strings = {"date1904=\"1\"", "date1904=\"true\""})
    void datesCanCountFrom1904(String attribute) {
        XlsxFile file = ofRows("<row>" + number("A1", 1, "44712") + "<c r=\"B1\" s=\"1\" t=\"d\"><v>2026-06-01</v></c>"
                + "<c r=\"C1\" s=\"2\" t=\"d\"><v>2026-06-01T09:30:00</v></c>"
                + number("D1", 3, "1") + "</row>")
                .part(XlsxFile.STYLES, formats("yyyy-mm-dd", "yyyy-mm-dd h:mm", "0;yyyy"));
        String workbook = "<workbook xmlns=\"" + XlsxFile.MAIN + "\" xmlns:r=\"" + XlsxFile.RELATIONSHIPS + "\"><workbookPr "
                + "%s/><sheets><sheet name=\"a\" r:id=\"rId1\"/></sheets></workbook>";

        assertThat(texts(read(file.part(XlsxFile.WORKBOOK, workbook.formatted(attribute)))))
                .containsExactly("1,1=2026-06-01", "1,2=2026-06-01", "1,3=2026-06-01 9:30", "1,4=1");
        assertThat(texts(read(file.part(XlsxFile.WORKBOOK, workbook.formatted("date1904=\"0\"")))))
                .containsExactly("1,1=2022-05-31", "1,2=2026-06-01", "1,3=2026-06-01 9:30", "1,4=1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"<c><v>x</v></c>", "<c><v>0x1p3</v></c>", "<c><v>NaN</v></c>", "<c><v>1e999</v></c>",
            "<c><v>1.2.3</v></c>", "<c><v>1d</v></c>", "<c t=\"n\"><v>1 2</v></c>", "<c t=\"d\"><v>yesterday</v></c>",
            "<c t=\"z\"><v>1</v></c>", "<c s=\"x\"/>", "<c s=\"-1\"/>"})
    void wrongValuesAreRefused(String cell) {
        assertUnreadable(ofRows("<row>" + cell + "</row>"), Reason.CORRUPTED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"<fonts><font><sz val=\"x\"/></font></fonts>", "<fonts>",
            "<fonts><font><color rgb=\"red\"/></font></fonts>", "<numFmts><numFmt numFmtId=\"200\"/></numFmts>",
            "<numFmts><numFmt formatCode=\"0\"/></numFmts>", "<cellXfs><xf fontId=\"-1\"/></cellXfs>",
            "<cellXfs><xf><alignment horizontal=\"up\"/></xf></cellXfs>",
            "<borders><border><left style=\"wavy\"/></border></borders>",
            "<fonts><font><color theme=\"1\" tint=\"NaN\"/></font></fonts>"})
    void wrongStylesAreRefused(String content) {
        assertUnreadable(ofRows("<row>" + text("A1", "a") + "</row>").part(XlsxFile.STYLES, styles(content)),
                Reason.CORRUPTED);
    }

    // ---- notices ----------------------------------------------------------------------------------

    @Test
    void nothingIsReportedWhenNothingIsMissing() {
        // as LibreOffice writes it: switches that are off, and an empty drawing
        XlsxFile file = ofSheet("<sheetFormatPr customHeight=\"false\" defaultRowHeight=\"15\" zeroHeight=\"false\"/>"
                + "<cols><col collapsed=\"false\" customWidth=\"true\" hidden=\"false\" style=\"0\" min=\"1\" max=\"1\""
                + " width=\"11.53\"/></cols><sheetData><row r=\"1\" customFormat=\"false\" s=\"5\" hidden=\"false\">"
                + text("A1", "a") + "</row></sheetData><drawing r:id=\"rId1\" xmlns:r=\"" + XlsxFile.RELATIONSHIPS + "\"/>")
                .part(XlsxFile.STYLES, SIDES)
                .part("xl/worksheets/_rels/sheet1.xml.rels", XlsxFile.relationships(Map.of(
                        "rId1", "drawing ../drawings/drawing1.xml", "rId2", "comments ../comments1.xml",
                        "rId3", "printerSettings ../printerSettings/printerSettings1.bin")))
                .part("xl/drawings/drawing1.xml", drawing("")).part("xl/comments1.xml", comments(""));

        assertThat(read(file).notices()).isEmpty();
    }

    private static String drawing(String content) {
        return "<xdr:wsDr xmlns:xdr=\"http://schemas.openxmlformats.org/drawingml/2006/spreadsheetDrawing\""
                + " xmlns:mc=\"http://schemas.openxmlformats.org/markup-compatibility/2006\">" + content + "</xdr:wsDr>";
    }

    private static String comments(String content) {
        return "<comments xmlns=\"" + XlsxFile.MAIN + "\"><authors/><commentList>" + content + "</commentList></comments>";
    }

    static Stream<Arguments> notices() {
        String x14 = " xmlns:x14=\"http://schemas.microsoft.com/office/spreadsheetml/2009/9/main\"";
        String cell = "<sheetData><row r=\"1\">" + text("A1", "a") + "</row></sheetData>";
        String bar = "<conditionalFormatting sqref=\"A1\"><cfRule type=\"dataBar\"><dataBar/><extLst><ext" + x14
                + "><x14:id>{1}</x14:id></ext></extLst></cfRule></conditionalFormatting>";
        String extended = "<extLst><ext" + x14 + "><x14:conditionalFormattings><x14:conditionalFormatting>"
                + "<x14:cfRule type=\"dataBar\" id=\"{1}\"/></x14:conditionalFormatting><x14:conditionalFormatting>"
                + "<x14:cfRule type=\"iconSet\" id=\"{2}\"/></x14:conditionalFormatting></x14:conditionalFormattings>"
                + "</ext></extLst>";
        return Stream.of(
                Arguments.of("formula", ofSheet(cell.replace("</row>", "<c><f>1</f></c></row>")),
                        notice(Code.FORMULAS, 1)),
                Arguments.of("covered text", ofSheet(cell.replace("</row>", number("B1", 0, "1")
                        + "<c r=\"C1\"><f>1</f></c>" + empty("D1", 0) + "</row>") + merges("A1:D1")),
                        notice(Code.COVERED_TEXT, 2)),
                Arguments.of("other sheets", ofSheet(cell).part(XlsxFile.WORKBOOK, XlsxFile.workbook(
                        "<sheet name=\"a\" state=\"hidden\" r:id=\"rId2\"/><sheet name=\"b\" r:id=\"rId1\"/>"
                                + "<sheet name=\"c\" r:id=\"rId3\"/>")), notice(Code.OTHER_SHEETS, 2)),
                Arguments.of("conditional formats", ofSheet(cell + "<conditionalFormatting sqref=\"A1\"><cfRule/><cfRule/>"
                        + "</conditionalFormatting><conditionalFormatting sqref=\"B1\"><cfRule/></conditionalFormatting>"),
                        notice(Code.CONDITIONAL_FORMATS, 3)),
                // a data bar is in both places, the icons only in the second one
                Arguments.of("conditional formats of Excel 2010", ofSheet(cell + bar + extended),
                        notice(Code.CONDITIONAL_FORMATS, 2)),
                Arguments.of("image", related(cell, "drawing ../drawings/drawing1.xml").part("xl/drawings/drawing1.xml",
                        drawing("<xdr:twoCellAnchor/>")), new ReadNotice(Code.IMAGES_OR_CHARTS, null)),
                Arguments.of("shape of Excel 2010", related(cell, "drawing ../drawings/drawing1.xml")
                        .part("xl/drawings/drawing1.xml", drawing("<mc:AlternateContent/>")),
                        new ReadNotice(Code.IMAGES_OR_CHARTS, null)),
                Arguments.of("object", related(cell, "oleObject ../embeddings/oleObject1.bin"),
                        new ReadNotice(Code.IMAGES_OR_CHARTS, null)),
                Arguments.of("background", related(cell, "image ../media/image1.png"),
                        new ReadNotice(Code.IMAGES_OR_CHARTS, null)),
                Arguments.of("comment", related(cell, "comments ../comments1.xml").part("xl/comments1.xml",
                        comments("<comment ref=\"A1\"><text><t>SECRET</t></text></comment>")),
                        new ReadNotice(Code.COMMENTS, null)),
                Arguments.of("validation", ofSheet(cell + "<dataValidations><dataValidation/></dataValidations>"),
                        new ReadNotice(Code.DATA_VALIDATIONS, null)),
                Arguments.of("validation of Excel 2010", ofSheet(cell + "<extLst><ext" + x14 + "><x14:dataValidations>"
                        + "<x14:dataValidation/></x14:dataValidations></ext></extLst>"),
                        new ReadNotice(Code.DATA_VALIDATIONS, null)),
                Arguments.of("row with a background", ofSheet(cell.replace("</sheetData>",
                        "<row r=\"5\" s=\"5\" customFormat=\"1\"/></sheetData>")).part(XlsxFile.STYLES, SIDES),
                        new ReadNotice(Code.ROW_COLUMN_STYLES, null)),
                Arguments.of("column with borders", ofSheet("<cols><col min=\"5\" max=\"16384\" style=\"1\"/></cols>" + cell)
                        .part(XlsxFile.STYLES, SIDES), new ReadNotice(Code.ROW_COLUMN_STYLES, null)));
    }

    private static XlsxFile related(String sheet, String typeAndTarget) {
        return ofSheet(sheet).part("xl/worksheets/_rels/sheet1.xml.rels",
                XlsxFile.relationships(Map.of("rId1", typeAndTarget)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource
    void notices(String name, XlsxFile file, ReadNotice expected) {
        ReadSheet sheet = read(file);

        assertThat(texts(sheet)).containsExactly("1,1=a");
        assertThat(sheet.notices()).containsExactly(expected);
        assertThat(sheet.toString()).doesNotContain("SECRET");
    }

    @Test
    void hiddenAndPlainRowsAndColumnsAreNoLostStyles() {
        assertThat(read(ofSheet("<cols><col min=\"5\" max=\"5\" style=\"5\" hidden=\"1\"/><col min=\"6\" max=\"6\""
                + " style=\"0\"/></cols><sheetData><row r=\"1\">" + text("A1", "a") + "</row><row r=\"2\" s=\"5\""
                + " customFormat=\"1\" hidden=\"1\"/><row r=\"3\" s=\"5\"/></sheetData>").part(XlsxFile.STYLES, SIDES))
                .notices()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"<u/>, ''", "<u val=\"double\"/>, ''", "<strike/>, ''", "<vertAlign val=\"superscript\"/>, ''",
            "'', textRotation=\"45\"", "'', textRotation=\"255\""})
    void textEffectsAreReported(String font, String alignment) {
        String styles = styles("<fonts><font/><font>" + font + "</font></fonts><cellXfs><xf/><xf fontId=\"1\"><alignment "
                + alignment + "/></xf></cellXfs>");
        assertThat(read(ofRows("<row>" + number("A1", 1, "1") + "</row>").part(XlsxFile.STYLES, styles)).notices())
                .containsExactly(new ReadNotice(Code.TEXT_EFFECTS, null));
        // not if the cell is not imported
        assertThat(read(ofRows("<row>" + number("A1", 0, "1") + empty("B1", 1) + "</row>")
                .part(XlsxFile.STYLES, styles)).notices()).isEmpty();
        String none = styles.replace("<u/>", "<u val=\"none\"/>").replace("double", "none")
                .replace("<strike/>", "<strike val=\"0\"/>").replace("superscript", "baseline")
                .replaceAll("textRotation=\"\\d+\"", "textRotation=\"0\"");
        assertThat(read(ofRows("<row>" + number("A1", 1, "1") + "</row>").part(XlsxFile.STYLES, none)).notices())
                .isEmpty();
    }

    /** The font of the cell is red, bold, of size 12. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "<r><t>a</t></r><r><rPr><b/><sz val=\"12\"/>RED<rFont val=\"SimSun\"/></rPr><t>b</t></r> | false",
            "<r><rPr><b/>RED</rPr><t>ab</t></r> | false",
            "<r><t>a</t></r><r><rPr><sz val=\"12\"/>RED</rPr><t>b</t></r> | true",
            "<r><t>a</t></r><r><rPr><b/><sz val=\"13\"/>RED</rPr><t>b</t></r> | true",
            "<r><t>a</t></r><r><rPr><b/><i/>RED</rPr><t>b</t></r> | true",
            "<r><t>a</t></r><r><rPr><b/></rPr><t>b</t></r> | true",
            "<r><t>a</t></r><r><rPr><b/><u/>RED</rPr><t>b</t></r> | true",
            // all of it is the same, but not as the cell says
            "<r><rPr><i/></rPr><t>a</t></r><r><rPr><i/></rPr><t>b</t></r> | true",
            // the first run looks like the cell
            "<r><rPr><b/>RED</rPr><t>a</t></r><r><rPr><b/></rPr><t>b</t></r> | true",
            // no text in it
            "<r><t>ab</t></r><r><rPr><i/></rPr><t></t></r> | false"})
    void partsOfTextWithAnotherLookAreReported(String runs, boolean isReported) {
        String content = runs.replace("RED", "<color indexed=\"10\"/>");
        String styles = styles("<fonts><font/><font><b/><sz val=\"12\"/>" + RED + "</font></fonts>"
                + "<cellXfs><xf/><xf fontId=\"1\"/></cellXfs>");
        ReadNotice[] expected = isReported ? new ReadNotice[] {new ReadNotice(Code.TEXT_EFFECTS, null)} : new ReadNotice[0];

        ReadSheet inline = read(ofRows("<row><c t=\"inlineStr\" s=\"1\"><is>" + content + "</is></c></row>")
                .part(XlsxFile.STYLES, styles));
        ReadSheet shared = read(ofRows("<row><c t=\"s\" s=\"1\"><v>1</v></c></row>").part(XlsxFile.STYLES, styles)
                .part(XlsxFile.STRINGS, "<sst xmlns=\"" + XlsxFile.MAIN + "\"><si><r><rPr><u/></rPr><t>x</t></r></si><si>"
                        + content + "</si></sst>"));

        for (ReadSheet sheet : List.of(inline, shared)) {
            assertThat(texts(sheet)).containsExactly("1,1=ab");
            assertThat(sheet.notices()).containsExactly(expected);
        }
    }

    /** The cell before has parts in italics, but is hidden, covered or a formula. */
    @Test
    void theLookOfPartsStaysInTheirCell() {
        String parts = "t=\"inlineStr\"><is><r><rPr><i/></rPr><t>x</t></r></is>";
        assertThat(read(ofSheet("<cols><col min=\"1\" max=\"1\" hidden=\"1\"/></cols><sheetData><row><c r=\"A1\" "
                + parts + "</c>" + text("B1", "a") + "</row></sheetData>")).notices())
                .containsExactly(notice(Code.HIDDEN_COLUMNS, 1));
        assertThat(read(ofSheet("<sheetData><row>" + text("A1", "a") + "<c r=\"B1\" " + parts + "</c>" + text("C1", "b")
                + "</row></sheetData>" + merges("A1:B1"))).notices()).containsExactly(notice(Code.COVERED_TEXT, 1));
        assertThat(read(ofRows("<row><c r=\"A1\" " + parts + "<f>1</f></c>" + text("B1", "a") + "</row>")).notices())
                .containsExactly(notice(Code.FORMULAS, 1));
    }

    @Test
    void blackIsTheSameHoweverItIsStored() {
        ReadSheet sheet = read(ofRows("<row><c t=\"inlineStr\"><is><r><t>a</t></r><r><rPr><color theme=\"1\"/></rPr>"
                + "<t>b</t></r><r><rPr><color auto=\"1\"/></rPr><t>c</t></r></is></c></row>").part(XlsxFile.STYLES,
                styles("<fonts><font><color indexed=\"8\"/></font></fonts><cellXfs><xf/></cellXfs>")));

        assertThat(texts(sheet)).containsExactly("1,1=abc");
        assertThat(sheet.notices()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"thin, THIN, false", "hair, THIN, true", "dotted, THIN, true", "dashed, THIN, true", "dashDot, THIN, true",
            "dashDotDot, THIN, true", "medium, MEDIUM, false", "mediumDashed, MEDIUM, true",
            "mediumDashDot, MEDIUM, true", "mediumDashDotDot, MEDIUM, true", "slantDashDot, MEDIUM, true",
            "thick, THICK, false", "double, THICK, true"})
    void linesBecomeTheClosestOnes(String style, Line expected, boolean isReported) {
        String styles = styles("<borders><border/><border><left style=\"" + style + "\"/><right style=\"" + style
                + "\"/></border></borders><cellXfs><xf/><xf borderId=\"1\"/></cellXfs>");
        TabularBorder line = new TabularBorder(expected, null);
        ReadNotice[] notices = isReported ? new ReadNotice[] {notice(Code.BORDER_STYLES, 1)} : new ReadNotice[0];

        ReadSheet cell = read(ofRows("<row>" + empty("A1", 1) + "</row>").part(XlsxFile.STYLES, styles));
        assertThat(cell.cells().getFirst().style().borders()).isEqualTo(new TabularBorders(null, line, null, line));
        assertThat(cell.notices()).containsExactly(notices);
        // a region is one cell; the line in the middle does not count
        ReadSheet region = read(ofSheet("<sheetData><row>" + empty("B1", 1) + empty("C1", 1) + "</row></sheetData>"
                + merges("A1:C1")).part(XlsxFile.STYLES, styles));
        assertThat(region.cells().getFirst().style().borders()).isEqualTo(new TabularBorders(null, line, null, null));
        assertThat(region.notices()).containsExactly(notices);
    }

    @Test
    void diagonalLinesAreReported() {
        String styles = styles("<borders><border/><border diagonalUp=\"1\"><diagonal style=\"thin\"/></border>"
                + "<border><diagonal style=\"thin\"/></border><border diagonalDown=\"1\"><diagonal/></border></borders>"
                + "<cellXfs><xf/><xf borderId=\"1\"/><xf borderId=\"2\"/><xf borderId=\"3\"/></cellXfs>");
        ReadSheet sheet = read(ofRows("<row>" + number("A1", 1, "1") + number("B1", 2, "1") + number("C1", 3, "1")
                + empty("D1", 1) + "</row>").part(XlsxFile.STYLES, styles));

        // D1 is not imported because of that, so it is reported as well
        assertThat(texts(sheet)).containsExactly("1,1=1", "1,2=1", "1,3=1");
        assertThat(sheet.notices()).containsExactly(notice(Code.BORDER_STYLES, 2));
        // of a region that of its top left cell
        ReadSheet region = read(ofSheet("<sheetData><row>" + empty("A1", 1) + empty("B1", 1) + "</row></sheetData>"
                + merges("A1:B1")).part(XlsxFile.STYLES, styles));
        assertThat(region.notices()).containsExactly(notice(Code.BORDER_STYLES, 1));
    }

    @Test
    void whatIsLostOfSkippedCellsIsReported() {
        // a pattern without a background, a diagonal line, and a dashed one that is inside of the region
        String styles = styles("<fills><fill/><fill><patternFill patternType=\"gray125\"/></fill></fills><borders>"
                + "<border/><border diagonalUp=\"1\"><right style=\"dashed\"/><diagonal style=\"thin\"/></border><border>"
                + "<right style=\"dashed\"/></border></borders><cellXfs><xf/><xf fillId=\"1\"/><xf borderId=\"1\"/>"
                + "<xf borderId=\"2\"/></cellXfs>");
        String hiddenColumn = "<cols><col min=\"2\" max=\"2\" hidden=\"1\"/></cols>";
        String rows = "<sheetData><row r=\"1\">" + empty("A1", 1) + "</row><row r=\"2\">%s</row><row r=\"3\">"
                + text("A3", "a") + "</row></sheetData>";
        String cells = rows.formatted("");
        String regions = rows.formatted(empty("A2", 2));

        assertThat(read(ofSheet(cells).part(XlsxFile.STYLES, styles)).notices())
                .containsExactly(notice(Code.FILL_PATTERNS, 1));
        // the same if each is a region of which one cell is left
        ReadSheet sheet = read(ofSheet(hiddenColumn + regions + merges("A1:B1", "A2:B2")).part(XlsxFile.STYLES, styles));
        assertThat(texts(sheet)).containsExactly("3,1=a");
        assertThat(sheet.notices()).containsExactly(notice(Code.BORDER_STYLES, 1), notice(Code.FILL_PATTERNS, 1));
        assertThat(read(ofSheet(hiddenColumn + rows.formatted(empty("A2", 3)) + merges("A1:B1", "A2:B2"))
                .part(XlsxFile.STYLES, styles)).notices()).containsExactly(notice(Code.FILL_PATTERNS, 1));
    }

    @Test
    void patternsAndGradientsBecomeOneColor() {
        List<String> fills = List.of("<patternFill patternType=\"none\"/>", "<patternFill/>",
                "<patternFill patternType=\"solid\"/>", solid("theme=\"4\""),
                "<patternFill patternType=\"gray125\"><fgColor theme=\"4\"/><bgColor rgb=\"FF00FF00\"/></patternFill>",
                "<patternFill patternType=\"lightUp\"><fgColor theme=\"4\"/><bgColor indexed=\"65\"/></patternFill>",
                "<patternFill patternType=\"gray125\"/>",
                "<gradientFill degree=\"90\"><stop position=\"0\"><color theme=\"5\"/></stop><stop position=\"1\">"
                        + "<color theme=\"4\"/></stop></gradientFill>");
        StringBuilder cells = new StringBuilder("<row>");
        StringBuilder styles = new StringBuilder("<cellXfs>");
        for (int i = 0; i < fills.size(); i++) {
            cells.append("<c s=\"").append(i).append("\"><v>1</v></c>");
            styles.append("<xf fillId=\"").append(i).append("\"/>");
        }
        ReadSheet sheet = read(ofRows(cells + "</row>").part(XlsxFile.STYLES, styles("<fills><fill>"
                + String.join("</fill><fill>", fills) + "</fill></fills>" + styles + "</cellXfs>")));

        assertThat(sheet.cells()).extracting(cell -> cell.style().backgroundColor())
                .containsExactlyElementsOf(Arrays.asList(null, null, "#000000", "#4472C4", "#00FF00", null, null, "#ED7D31"));
        assertThat(sheet.notices()).containsExactly(notice(Code.FILL_PATTERNS, 4));
    }

    @Test
    void noticesHaveTheOrderOfTheContract() {
        ReadSheet sheet = read(ofSheet("<cols><col min=\"1\" max=\"1\" width=\"1\" customWidth=\"1\"/></cols>"
                + "<sheetData><row><c><f>1</f></c>" + text("B1", "_x0001_") + "<c s=\"1\"><v>1</v></c></row></sheetData>"
                + "<dataValidations><dataValidation/></dataValidations>")
                .part(XlsxFile.STYLES, styles("<fonts><font/><font><u/><sz val=\"99\"/></font></fonts><cellXfs><xf/>"
                        + "<xf fontId=\"1\" numFmtId=\"99\"><alignment horizontal=\"justify\"/></xf></cellXfs>")));

        assertThat(sheet.notices()).containsExactly(notice(Code.FORMULAS, 1), new ReadNotice(Code.DATA_VALIDATIONS, null),
                new ReadNotice(Code.TEXT_EFFECTS, null), notice(Code.ALIGNMENTS, 1), notice(Code.FONT_SIZES, 1),
                notice(Code.COLUMN_WIDTHS, 1), notice(Code.NUMBER_FORMATS, 1), notice(Code.CONTROL_CHARACTERS, 1));
    }
}
