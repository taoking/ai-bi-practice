package org.aibi.export;

import static org.aibi.export.ReaderSupport.LIMITS;
import static org.aibi.export.ReaderSupport.assertTooLarge;
import static org.aibi.export.ReaderSupport.assertUnreadable;
import static org.aibi.export.ReaderSupport.read;
import static org.aibi.export.XlsxFile.merges;
import static org.aibi.export.XlsxFile.ofRows;
import static org.aibi.export.XlsxFile.ofSheet;
import static org.aibi.export.XlsxFile.strings;
import static org.aibi.export.XlsxFile.text;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import org.aibi.export.ReadNotice.Code;
import org.aibi.export.SheetTooLargeException.Limit;
import org.aibi.export.SheetUnreadableException.Reason;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFRow;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** What {@link ExcelReader} takes from a worksheet: text, merged regions, hidden rows and columns, widths. */
class ExcelReaderTest {

    /** {@code row,column=text}, with {@code +rows x columns} for a merged region. */
    private static List<String> cells(ReadSheet sheet) {
        return sheet.cells().stream().map(cell -> cell.row() + "," + cell.column() + "=" + cell.text()
                + (cell.rowSpan() * cell.columnSpan() == 1 ? "" : "+" + cell.rowSpan() + "x" + cell.columnSpan()))
                .toList();
    }

    private static List<Integer> size(ReadSheet sheet) {
        return List.of(sheet.rowCount(), sheet.columnCount());
    }

    // ---- text -------------------------------------------------------------------------------------

    @Test
    void readsAFileOfPoi() throws IOException {
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            XSSFSheet sheet = workbook.createSheet("Data");
            sheet.createRow(0).createCell(0).setCellValue("月报");
            sheet.addMergedRegion(CellRangeAddress.valueOf("A1:C1"));
            XSSFRow secret = sheet.createRow(1);
            secret.createCell(0).setCellValue("SECRET");
            secret.setZeroHeight(true);
            XSSFRow row = sheet.createRow(2);
            row.createCell(0).setCellValue("地区");
            row.createCell(1).setCellValue("SECRET");
            row.createCell(3).setCellValue("金额");
            sheet.setColumnHidden(1, true);
            sheet.setColumnWidth(3, 20 * 256);
            workbook.write(file);
        }

        ReadSheet sheet = read(file.toByteArray());

        assertThat(cells(sheet)).containsExactly("1,1=月报+1x2", "2,1=地区", "2,3=金额");
        assertThat(size(sheet)).containsExactly(2, 3);
        assertThat(sheet.columnWidthsPx()).containsExactly(null, null, 140);
        assertThat(sheet.notices()).containsExactly(new ReadNotice(Code.HIDDEN_ROWS, 1),
                new ReadNotice(Code.HIDDEN_COLUMNS, 1));
    }

    @Test
    void widthsWrittenByTheExporterComeBackUnchanged() {
        List<Integer> widths = IntStream.rangeClosed(40, 800).boxed().toList();
        TabularSheet written = new TabularSheet("W", 1, widths.size(), widths,
                List.of(new TabularCell(1, widths.size(), "=1+1", TabularCellStyle.DEFAULT_STRING)), null, null);

        ReadSheet sheet = new ExcelReader().read(new ExcelExporter().exportXlsx(written),
                new ReadLimits(200, 1000, 2000, 2000, 1000, 524_288, Duration.ofSeconds(5)));

        assertThat(sheet.columnWidthsPx()).isEqualTo(widths);
        assertThat(sheet.notices()).isEmpty();
        assertThat(cells(sheet)).containsExactly("1,761==1+1");
    }

    @Test
    void readsEveryWayOfStoringText() {
        XlsxFile file = ofRows("<row r=\"1\"><c r=\"A1\" t=\"s\"><v>1</v></c><c r=\"B1\" t=\"s\"><v> 0 </v></c>"
                + "<c r=\"C1\" t=\"inlineStr\"><is><r><rPr><b/></rPr><t>In</t></r><r><t>line</t></r>"
                + "<rPh sb=\"0\" eb=\"1\"><t>PHONETIC</t></rPh></is></c>"
                + "<c r=\"D1\" t=\"str\"><v>plain &amp; simple</v></c><c r=\"E1\"><v>12.50</v></c>"
                + "<c r=\"F1\" t=\"s\"><v>2</v></c></row>")
                .part(XlsxFile.STRINGS, "<sst xmlns=\"" + XlsxFile.MAIN + "\"><si><t>=SUM(A1)</t></si>"
                        + "<si><r><t xml:space=\"preserve\">rich </t></r><r><rPr><b/></rPr><t>text</t></r>"
                        + "<rPh sb=\"0\" eb=\"1\"><t>PHONETIC</t></rPh></si><si/></sst>");

        // the last string is empty, so its cell is skipped
        assertThat(cells(read(file))).containsExactly("1,1=rich text", "1,2==SUM(A1)", "1,3=Inline",
                "1,4=plain & simple", "1,5=12.5");
    }

    @Test
    void readsEscapedCharactersAndReplacesThoseThatCannotBeStored() {
        ReadSheet sheet = read(ofRows("<row>" + text("A1", "a_x000D_b_x005F_x000D_") + text("B1", "x_x0001_y_xD83D_")
                + text("C1", "_xD83D__xDE00_ _x12_") + "</row>"));

        assertThat(cells(sheet)).containsExactly("1,1=a\rb_x000D_", "1,2=x?y?", "1,3=\uD83D\uDE00 _x12_");
        assertThat(sheet.notices()).containsExactly(new ReadNotice(Code.CONTROL_CHARACTERS, 1));
    }

    @Test
    void formulasHaveNoTextAndTheirResultIsNotRead() {
        ReadSheet sheet = read(ofSheet("<sheetData><row>" + text("A1", "kept")
                + "<c r=\"B1\"><f>1+1</f><v>424242</v></c><c r=\"C1\" t=\"str\"><f t=\"shared\" si=\"0\"/><v>RESULT</v></c>"
                + "<c r=\"D1\"><f>2+2</f><v>424242</v></c></row></sheetData>" + merges("B1:B2")));

        assertThat(cells(sheet)).containsExactly("1,1=kept", "1,2=+2x1");
        assertUnreadable(ofRows("<row><c><f>1+1</f><v>2</v></c></row>"), Reason.NO_CONTENT);
    }

    /** Only the first cell says that it is a formula, the others just have a result. */
    @ParameterizedTest
    @ValueSource(strings = {"array", "dataTable"})
    void theWholeRangeOfAFormulaHasNoText(String type) {
        String formula = "<f t=\"" + type + "\" ref=\"B2:C3\">1</f><v>424242</v>";
        String sheet = "<row r=\"1\">" + number("A1") + number("B1") + number("D1") + "</row>"
                + "<row r=\"2\">" + number("A2") + "<c r=\"B2\">" + formula + "</c>" + result("C2") + number("D2") + "</row>"
                + "<row r=\"3\">" + number("A3") + result("B3") + "<c r=\"C3\" t=\"str\"><v>RESULT</v></c></row>"
                + "<row r=\"4\">" + number("B4") + number("C4") + "</row>";

        assertThat(cells(read(ofRows(sheet)))).containsExactly("1,1=7", "1,2=7", "1,4=7", "2,1=7", "2,4=7", "3,1=7",
                "4,2=7", "4,3=7");
    }

    @Test
    void theRangeOfAFormulaCanBeHiddenAndMerged() {
        // the cell with the formula is hidden, and so is a result in column E
        ReadSheet sheet = read(ofSheet("<cols><col min=\"5\" max=\"5\" hidden=\"1\"/></cols><sheetData>"
                + "<row r=\"1\" hidden=\"1\"><c r=\"A1\"><f t=\"array\" ref=\"A1:E3\">1</f><v>424242</v></c></row>"
                + "<row r=\"2\">" + result("A2") + result("B2") + result("C2") + result("E2") + number("F2") + "</row>"
                + "<row r=\"3\">" + result("A3") + result("B3") + "</row>"
                + "<row r=\"4\">" + number("A4") + "</row></sheetData>" + merges("B2:C3", "D3:D5")));

        assertThat(cells(sheet)).containsExactly("1,2=+2x2", "1,5=7", "2,4=+3x1", "3,1=7");
        // A2, B2 and A3; C2 and B3 are covered
        assertThat(sheet.notices()).containsExactly(new ReadNotice(Code.FORMULAS, 3),
                new ReadNotice(Code.COVERED_TEXT, 2), new ReadNotice(Code.HIDDEN_ROWS, 1),
                new ReadNotice(Code.HIDDEN_COLUMNS, 1));
        // a cell of the range counts as used even without a result, like any formula
        assertThat(read(ofRows("<row>" + number("A1") + "<c r=\"B1\"><f t=\"array\" ref=\"B1:B2\">1</f></c></row>"
                + "<row r=\"2\" hidden=\"1\"><c r=\"B2\"/></row>")).notices())
                .containsExactly(new ReadNotice(Code.FORMULAS, 1), new ReadNotice(Code.HIDDEN_ROWS, 1));
    }

    @Test
    void sharedFormulasAreMarkedInEachCell() {
        // the range of a shared formula can have cells that do not use it
        assertThat(cells(read(ofRows("<row><c r=\"A1\"><f t=\"shared\" ref=\"A1:D1\" si=\"0\">1</f><v>424242</v></c>"
                + "<c r=\"B1\"><f t=\"shared\" si=\"0\"/><v>424242</v></c>" + number("C1")
                + "<c r=\"D1\"><f t=\"shared\" si=\"0\"/><v>424242</v></c></row>")))).containsExactly("1,3=7");
        // without a range it is that of the cell
        assertThat(cells(read(ofRows("<row><c r=\"A1\"><f t=\"array\">1</f><v>424242</v></c>" + number("B1")
                + "</row>")))).containsExactly("1,2=7");
    }

    private static String number(String ref) {
        return "<c r=\"" + ref + "\"><v>7</v></c>";
    }

    private static String result(String ref) {
        return "<c r=\"" + ref + "\"><v>424242</v></c>";
    }

    /** {@code _x0041_} is an escaped A, but not when it only comes about by joining the runs. */
    @Test
    void escapesDoNotSpanRuns() {
        String runs = "<r><t>_x00</t></r><r><t>41_ </t></r><r><t>_x0041</t></r><r><t>_ _x0042_</t></r>";
        // characters can come in several pieces within a run
        String pieces = "<r><t>_x00<!---->43_</t></r>";
        XlsxFile file = ofRows("<row><c r=\"A1\" t=\"inlineStr\"><is>" + runs + pieces + "</is></c>"
                + "<c r=\"B1\" t=\"s\"><v>0</v></c></row>")
                .part(XlsxFile.STRINGS, "<sst xmlns=\"" + XlsxFile.MAIN + "\"><si>" + runs + pieces + "</si></sst>");

        assertThat(cells(read(file))).containsExactly("1,1=_x0041_ _x0041_ BC", "1,2=_x0041_ _x0041_ BC");
    }

    @Test
    void rowsAndCellsWithoutPositionFollowThePreviousOne() {
        String cell = "<c t=\"inlineStr\"><is><t>x</t></is></c>";
        ReadSheet sheet = read(ofRows("<row>" + cell + "<c/>" + cell + "</row><row/><row>" + text("D3", "d") + cell
                + "</row><row r=\"6\">" + cell + "</row>"));

        assertThat(cells(sheet)).containsExactly("1,1=x", "1,3=x", "3,4=d", "3,5=x", "6,1=x");
        assertThat(size(sheet)).containsExactly(6, 5);
    }

    @Test
    void readsTheFirstVisibleWorksheetOnly() {
        Map<String, String> related = new LinkedHashMap<>();
        related.put("rId1", "worksheet worksheets/sheet1.xml");
        related.put("rId2", "worksheet /xl/worksheets/sheet2.xml");
        related.put("rId3", "chartsheet chartsheets/sheet1.xml");
        related.put("rId4", "worksheet ../xl/worksheets/./Sheet4.xml");
        related.put("rId5", "worksheet worksheets/sheet5.xml");
        XlsxFile file = ofRows("<row>" + text("A1", "HIDDEN") + "</row>")
                .part(XlsxFile.WORKBOOK, XlsxFile.workbook("<sheet name=\"a\" state=\"hidden\" r:id=\"rId1\"/>"
                        + "<sheet name=\"b\" state=\"veryHidden\" r:id=\"rId2\"/><sheet name=\"c\" r:id=\"rId3\"/>"
                        + "<sheet name=\"d\" state=\"visible\" r:id=\"rId4\"/><sheet name=\"e\" r:id=\"rId5\"/>"))
                .part(XlsxFile.WORKBOOK_RELATIONSHIPS, XlsxFile.relationships(related))
                .part("xl/worksheets/sheet2.xml", XlsxFile.worksheet("HIDDEN"))
                .part("xl/chartsheets/sheet1.xml", "<chartsheet/>")
                .part("xl/worksheets/sheet4.xml", XlsxFile.worksheet("<sheetData><row>" + text("A1", "fourth")
                        + "</row></sheetData>"))
                .part("xl/worksheets/sheet5.xml", XlsxFile.worksheet("OTHER"));

        assertThat(cells(read(file))).containsExactly("1,1=fourth");
    }

    // ---- merged regions ---------------------------------------------------------------------------

    @Test
    void coveredCellsAreLeftOutAndEmptyRegionsStay() {
        ReadSheet sheet = read(ofSheet("<sheetData><row r=\"1\">" + text("A1", "title") + text("B1", "COVERED")
                + "</row><row r=\"2\"><c r=\"A2\"><v>404</v></c>" + text("C2", "c") + "</row></sheetData>"
                + merges("A1:B2", "D3:F5")));

        assertThat(cells(sheet)).containsExactly("1,1=title+2x2", "2,3=c", "3,4=+3x3");
        // the empty region is in the last row and column
        assertThat(size(sheet)).containsExactly(5, 6);
        assertThat(sheet.notices()).containsExactly(new ReadNotice(Code.COVERED_TEXT, 2));
    }

    @Test
    void coveredCellsDoNotCount() {
        String covered = "<c t=\"s\"><v>0</v></c>";
        String cell = "<c t=\"s\"><v>1</v></c>";
        // one region over 158 rows of long text, then 1998 cells and another region
        String rows = "<row>" + cell + covered.repeat(49) + "</row>" + ("<row>" + covered.repeat(50) + "</row>").repeat(157)
                + ("<row>" + cell.repeat(50) + "</row>").repeat(39) + "<row>" + cell.repeat(48) + "</row>";
        String merges = merges("A1:AX158", "AW198:AX198");
        String strings = strings("y".repeat(1001), "x");

        ReadSheet sheet = read(ofSheet("<sheetData>" + rows + "</sheetData>" + merges).part(XlsxFile.STRINGS, strings));
        assertThat(sheet.cells()).hasSize(2000);
        assertThat(cells(sheet)).startsWith("1,1=x+158x50", "159,1=x").endsWith("198,49=+1x2");

        assertTooLarge(ofSheet("<sheetData>" + rows + "<row>" + cell + "</row></sheetData>" + merges)
                .part(XlsxFile.STRINGS, strings), Limit.CELLS, 2000, 199, 1);
    }

    @Test
    void aRegionOfOneCellMergesNothing() {
        assertThat(cells(read(ofSheet("<sheetData><row>" + text("A1", "a") + "</row></sheetData>"
                + merges("A1", "B2:B2"))))).containsExactly("1,1=a");
    }

    // ---- hidden rows and columns ------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"hidden=\"1\"", "hidden=\"true\"", "ht=\"0\" customHeight=\"1\"",
            "hidden=\"1\" outlineLevel=\"1\"", "ht=\"0\" hidden=\"false\""})
    void hiddenRowsAreLeftOut(String attributes) {
        ReadSheet sheet = read(ofRows("<row r=\"1\" hidden=\"false\" ht=\"15\">" + text("A1", "a") + "</row><row r=\"2\" "
                + attributes + ">" + text("A2", "SECRET") + text("F2", "SECRET") + "</row><row r=\"3\" collapsed=\"1\">"
                + text("A3", "c") + "</row>"));

        assertThat(cells(sheet)).containsExactly("1,1=a", "2,1=c");
        assertThat(size(sheet)).containsExactly(2, 1);
        assertThat(sheet.notices()).containsExactly(new ReadNotice(Code.HIDDEN_ROWS, 1));
    }

    @ParameterizedTest
    @ValueSource(strings = {"hidden=\"1\"", "hidden=\"true\" width=\"9\"", "width=\"0\" customWidth=\"1\"",
            "hidden=\"1\" outlineLevel=\"1\"", "width=\"0\""})
    void hiddenColumnsAreLeftOut(String attributes) {
        ReadSheet sheet = read(ofSheet("<cols><col min=\"1\" max=\"1\" width=\"10\" customWidth=\"true\"/>"
                + "<col min=\"2\" max=\"3\" " + attributes + "/><col min=\"4\" max=\"4\" width=\"20\" customWidth=\"1\"/>"
                + "</cols><sheetData><row>" + text("A1", "a") + text("B1", "SECRET") + text("D1", "d")
                + "</row></sheetData>"));

        assertThat(cells(sheet)).containsExactly("1,1=a", "1,2=d");
        assertThat(sheet.columnWidthsPx()).containsExactly(70, 140);
        assertThat(sheet.notices()).containsExactly(new ReadNotice(Code.HIDDEN_COLUMNS, 2));
    }

    @Test
    void rowsHiddenByAFilterAreLeftOut() throws IOException {
        ReadSheet sheet = read(ofSheet("<sheetData><row>" + text("A1", "head") + "</row><row hidden=\"1\">"
                + text("A2", "SECRET") + "</row><row>" + text("A3", "shown") + "</row></sheetData>"
                + "<autoFilter ref=\"A1:A3\"><filterColumn colId=\"0\"><filters><filter val=\"shown\"/></filters>"
                + "</filterColumn></autoFilter>"));

        assertThat(cells(sheet)).containsExactly("1,1=head", "2,1=shown");
    }

    @Test
    void rowsAndColumnsCanBeHiddenByDefault() {
        String rows = "<sheetData><row r=\"1\">" + text("A1", "a") + text("C1", "SECRET") + "</row></sheetData>"
                + merges("A1:A9");
        for (String hidden : List.of("defaultRowHeight=\"15\" zeroHeight=\"1\"",
                "defaultRowHeight=\"0\" customHeight=\"1\"")) {
            ReadSheet sheet = read(ofSheet("<sheetFormatPr defaultColWidth=\"0\" " + hidden + "/>"
                    + "<cols><col min=\"1\" max=\"1\" width=\"9\"/></cols>" + rows));

            assertThat(cells(sheet)).as(hidden).containsExactly("1,1=a");
            assertThat(sheet.notices()).containsExactly(new ReadNotice(Code.HIDDEN_ROWS, 8),
                    new ReadNotice(Code.HIDDEN_COLUMNS, 2));
        }
        // a height that is not custom is ignored
        assertThat(cells(read(ofSheet("<sheetFormatPr defaultRowHeight=\"0\"/>" + rows))))
                .containsExactly("1,1=a+9x1", "1,3=SECRET");
    }

    @Test
    void regionsShrinkByTheirHiddenRowsAndColumns() {
        ReadSheet sheet = read(ofSheet("<cols><col min=\"3\" max=\"3\" hidden=\"1\"/></cols>"
                + "<sheetData><row r=\"1\">" + text("A1", "a") + "</row><row r=\"2\" hidden=\"1\"/><row r=\"3\">"
                + text("C3", "SECRET") + "</row><row r=\"5\" hidden=\"1\">" + text("A5", "SECRET") + "</row></sheetData>"
                + merges("A1:D3", "A5:B6", "C7:C9", "D5:E5")));

        // A5:B6 has lost its top left and with it the text; C7:C9 and D5:E5 are hidden completely
        assertThat(cells(sheet)).containsExactly("1,1=a+2x3", "4,1=+1x2");
        assertThat(size(sheet)).containsExactly(4, 3);
        assertThat(sheet.notices()).containsExactly(new ReadNotice(Code.HIDDEN_ROWS, 2),
                new ReadNotice(Code.HIDDEN_COLUMNS, 1));
    }

    @Test
    void aRegionWithOneCellLeftIsAnOrdinaryCell() {
        String rows = "<sheetData><row r=\"1\">%s</row><row r=\"2\" hidden=\"1\"/><row r=\"3\" hidden=\"1\"/>"
                + "<row r=\"4\">" + text("B4", "b") + "</row></sheetData>" + merges("A1:A3");

        assertThat(cells(read(ofSheet(rows.formatted(text("A1", "a")))))).containsExactly("1,1=a", "2,2=b");
        assertThat(cells(read(ofSheet(rows.formatted("<c r=\"A1\"/>"))))).containsExactly("2,2=b");
        // the text went with the top left
        assertThat(cells(read(ofSheet("<sheetData><row hidden=\"1\">" + text("A1", "SECRET") + "</row><row>"
                + text("A2", "COVERED") + text("B2", "b") + "</row></sheetData>" + merges("A1:A2")))))
                .containsExactly("1,2=b");
    }

    @Test
    void theUsedRangeIncludesHiddenPartsOfRegions() {
        // contract ReportImportNotice: A1:A3 with row 3 hidden and nothing below is one hidden row
        ReadSheet sheet = read(ofSheet("<cols><col min=\"2\" max=\"9\" hidden=\"1\"/></cols><sheetData><row r=\"1\">"
                + text("A1", "a") + "</row><row r=\"3\" hidden=\"1\"/><row r=\"4\" hidden=\"1\"/></sheetData>"
                + merges("A1:A3")));
        assertThat(cells(sheet)).containsExactly("1,1=a+2x1");
        assertThat(sheet.notices()).containsExactly(new ReadNotice(Code.HIDDEN_ROWS, 1));

        // also when only one cell is left
        assertThat(read(ofSheet("<sheetData><row r=\"1\">" + text("A1", "a") + "</row><row r=\"2\" hidden=\"1\"/>"
                + "<row r=\"3\" hidden=\"1\"/></sheetData>" + merges("A1:A2"))).notices())
                .containsExactly(new ReadNotice(Code.HIDDEN_ROWS, 1));

        // hidden cells with a value, or a formula, are used; empty ones and skipped formulas are not
        assertThat(read(ofRows("<row r=\"1\">" + text("A1", "a") + "</row><row r=\"2\" hidden=\"1\"/>"
                + "<row r=\"3\" hidden=\"1\"><c><f>1</f></c></row><row r=\"4\" hidden=\"1\"><c r=\"A4\"/></row>"
                + "<row r=\"5\"><c><f>1</f></c></row>")).notices())
                .containsExactly(new ReadNotice(Code.FORMULAS, 1), new ReadNotice(Code.HIDDEN_ROWS, 2));
    }

    @Test
    void hiddenRowsAndColumnsDoNotCountForTheLimits() {
        StringBuilder rows = new StringBuilder("<cols><col min=\"1\" max=\"16000\" hidden=\"1\"/></cols><sheetData>");
        for (int row = 1; row <= 5000; row++) {
            rows.append("<row hidden=\"1\">").append(text("A" + row, "s".repeat(1200))).append("</row>");
        }
        ReadSheet sheet = read(ofSheet(rows + "<row r=\"5200\">" + text("WQK5200", "last") + "</row></sheetData>"));

        assertThat(cells(sheet)).containsExactly("200,1=last");
        assertThat(sheet.notices()).containsExactly(new ReadNotice(Code.HIDDEN_ROWS, 5000),
                new ReadNotice(Code.HIDDEN_COLUMNS, 16000));
    }

    // ---- size and widths --------------------------------------------------------------------------

    @Test
    void widthsEndWithTheLastColumnAndOthersAreNotReported() {
        ReadSheet sheet = read(ofSheet("<cols><col min=\"1\" max=\"1\" width=\"200\" customWidth=\"1\"/>"
                + "<col min=\"2\" max=\"2\" width=\"30\"/><col min=\"3\" max=\"3\" width=\"1\" customWidth=\"1\"/>"
                + "<col min=\"4\" max=\"16384\" width=\"1\" customWidth=\"1\"/></cols><sheetData><row>"
                + text("C1", "c") + "<c r=\"D1\" s=\"1\"/></row></sheetData>"));

        // B has a width, but not one of its own
        assertThat(sheet.columnWidthsPx()).containsExactly(800, null, 40);
        assertThat(size(sheet)).containsExactly(1, 3);
        assertThat(sheet.notices()).containsExactly(new ReadNotice(Code.COLUMN_WIDTHS, 2));
    }

    @Test
    void theLimitsAreInclusive() {
        String last = "<row r=\"200\">" + text("AX200", "x".repeat(999) + "\uD83D\uDE00") + "</row>";
        assertThat(size(read(ofRows(last)))).containsExactly(200, 50);

        assertTooLarge(ofRows("<row r=\"201\">" + text("C201", "x") + "</row>"), Limit.ROWS, 200, 201, 3);
        assertTooLarge(ofRows("<row r=\"5\">" + text("AY5", "x") + "</row>"), Limit.COLUMNS, 50, 5, 51);
        // of a region, where it starts
        assertTooLarge(ofSheet(merges("C199:C201")), Limit.ROWS, 200, 199, 3);
        assertTooLarge(ofSheet(merges("AX7:AY7")), Limit.COLUMNS, 50, 7, 50);
        // where Excel shows it, with the hidden rows
        assertTooLarge(ofRows("<row r=\"1\" hidden=\"1\"/><row r=\"202\">" + text("A202", "x") + "</row>"),
                Limit.ROWS, 200, 202, 1);

        SheetUnreadableException tooLong = assertUnreadable(ofRows("<row r=\"9\">" + text("B9", "x".repeat(1001))
                + "</row>"), Reason.CELL_TEXT_TOO_LONG);
        assertThat(List.of(tooLong.row(), tooLong.column())).containsExactly(9, 2);
    }

    @Test
    void theTextOfAllCellsIsLimited() {
        String[] strings = {"x".repeat(1000), "y".repeat(288), "y".repeat(289)};
        String rows = ("<row>" + "<c t=\"s\"><v>0</v></c>".repeat(4) + "</row>").repeat(131);

        ReadSheet sheet = read(ofRows(rows + "<row><c t=\"s\"><v>1</v></c></row>")
                .part(XlsxFile.STRINGS, strings(strings)));
        assertThat(sheet.cells().stream().mapToInt(cell -> cell.text().length()).sum())
                .isEqualTo(LIMITS.totalTextLength());

        assertTooLarge(ofRows(rows + "<row><c t=\"s\"><v>2</v></c></row>").part(XlsxFile.STRINGS, strings(strings)),
                Limit.TOTAL_TEXT, 524_288, null, null);
    }

    @Test
    void hiddenLinesAreCountedAcrossBlocks() {
        LineVisibility lines = new LineVisibility(1000);
        lines.set(3, 3, true);
        lines.set(63, 130, true);
        lines.set(100, 100, false);
        lines.set(1000, 1000, true);
        for (int line = 0; line <= 1000; line++) {
            int expected = (int) IntStream.rangeClosed(1, line).filter(lines::isHidden).count();
            assertThat(lines.hiddenUpTo(line)).as("up to %d", line).isEqualTo(expected);
        }
        assertThat(lines.visibleBetween(99, 101)).isEqualTo(1);
        assertThat(Arrays.asList(lines.visibleUpTo(1000), lines.hiddenUpTo(1000))).containsExactly(931, 69);
    }
}
