package org.aibi.export;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.usermodel.PageMargin;
import org.apache.poi.ss.usermodel.VerticalAlignment;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Print setup and the lines below the table (架构 §2.16.3), read back from the written file. */
class ExcelPageTest {

    private static final String LONG_LINE = "这份报表的数据较多，只取了前面一部分。".repeat(10);

    private final ExcelExporter exporter = new ExcelExporter();

    @ParameterizedTest
    @CsvSource({"A3, 8", "A4, 9", "A5, 11", "LETTER, 1"})
    void thePrintSetupIsWritten(TabularPage.Paper paper, short code) throws IOException {
        boolean landscape = paper != TabularPage.Paper.A5;
        XSSFSheet sheet = read(sheet(3, 5, List.of(), new TabularPage(paper, landscape, 10, 20, 30, 40, 2, 3,
                landscape)));

        assertThat(sheet.getPrintSetup().getPaperSize()).isEqualTo(code);
        assertThat(sheet.getPrintSetup().getLandscape()).isEqualTo(landscape);
        assertThat(sheet.getFitToPage()).isTrue();
        assertThat(sheet.getPrintSetup().getFitWidth()).isEqualTo((short) 1);
        assertThat(sheet.getPrintSetup().getFitHeight()).isZero();
        assertMargin(sheet, PageMargin.TOP, 10);
        assertMargin(sheet, PageMargin.RIGHT, 20);
        assertMargin(sheet, PageMargin.BOTTOM, 30);
        assertMargin(sheet, PageMargin.LEFT, 40);
        assertMargin(sheet, PageMargin.FOOTER, 13);
        assertThat(sheet.getFooter().getCenter()).isEqualTo("第 &P 页 / 共 &N 页");
        assertThat(sheet.isPrintGridlines()).isEqualTo(landscape);
        assertThat(sheet.getRepeatingRows()).isEqualTo(CellRangeAddress.valueOf("2:3"));
    }

    private static void assertMargin(XSSFSheet sheet, PageMargin margin, double mm) {
        assertThat(sheet.getMargin(margin) * 25.4).as(margin.name()).isCloseTo(mm, within(1e-9));
    }

    @Test
    void aSmallBottomMarginLeavesNoNegativeFooterMargin() throws IOException {
        XSSFSheet sheet = read(sheet(3, 1, List.of(),
                new TabularPage(TabularPage.Paper.A4, false, 1, 1, 3, 1, null, null, false)));

        assertMargin(sheet, PageMargin.FOOTER, 0);
        assertThat(sheet.getRepeatingRows()).isNull();
        assertThat(sheet.isPrintGridlines()).isFalse();
    }

    @Test
    void repeatedRowsWorkWithASheetNameThatNeedsQuotes() throws IOException {
        XSSFSheet sheet = read(new TabularSheet("2026 年'月 (1)", 2, 1, null,
                List.of(new TabularCell(1, 1, "x", TabularCellStyle.DEFAULT_STRING)), List.of(), List.of(),
                page(1, 1)));

        assertThat(sheet.getSheetName()).isEqualTo("2026 年'月 (1)");
        assertThat(sheet.getRepeatingRows()).isEqualTo(CellRangeAddress.valueOf("1:1"));
    }

    // ---- lines below the table -----------------------------------------------------------------------

    @Test
    void withAPageTheLinesBelowAreMergedWrappedAndHighEnough() throws IOException {
        XSSFSheet sheet = read(sheet(4, 2, List.of("取数时间：x", LONG_LINE, "=1+1"), page(null, null)));

        assertThat(sheet.getMergedRegions()).containsExactlyInAnyOrder(CellRangeAddress.valueOf("A4:D4"),
                CellRangeAddress.valueOf("A5:D5"), CellRangeAddress.valueOf("A6:D6"));
        for (int row = 3; row <= 5; row++) {
            XSSFCell cell = sheet.getRow(row).getCell(0);
            assertThat(cell.getCellStyle().getWrapText()).isTrue();
            assertThat(cell.getCellStyle().getVerticalAlignment()).isEqualTo(VerticalAlignment.TOP);
            assertThat(cell.getCellStyle().getAlignment()).isEqualTo(HorizontalAlignment.LEFT);
        }
        assertThat(sheet.getRow(3).getHeightInPoints()).isEqualTo(15f);
        assertThat(sheet.getRow(4).getCell(0).getStringCellValue()).isEqualTo(LONG_LINE);
        // 190 wide characters, 4 columns of 14 digits: at least 7 lines.
        assertThat(sheet.getRow(4).getHeightInPoints()).isEqualTo(8 * 15f);
        assertThat(sheet.getRow(5).getCell(0).getCellType()).isEqualTo(CellType.STRING);
        assertThat(sheet.getRow(5).getCell(0).getCellStyle().getQuotePrefixed()).isTrue();
    }

    @Test
    void theAutomaticNoticesAreWrappedToo() throws IOException {
        TabularSheet sheet = new TabularSheet("s", 1, 2, null, List.of(
                new TabularCell(1, 1, new BigDecimal("1234567890123.4567"), TabularCellStyle.DEFAULT_DECIMAL),
                new TabularCell(1, 2, "a\u0001", TabularCellStyle.DEFAULT_STRING)), List.of(), List.of(),
                page(null, null));

        XSSFSheet written = read(sheet);

        assertThat(written.getMergedRegions()).containsExactlyInAnyOrder(CellRangeAddress.valueOf("A3:B3"),
                CellRangeAddress.valueOf("A4:B4"));
        assertThat(written.getRow(2).getCell(0).getStringCellValue()).contains("15 位");
        assertThat(written.getRow(3).getCell(0).getStringCellValue()).contains("控制字符");
    }

    @Test
    void inASingleColumnTheLinesAreOnlyWrapped() throws IOException {
        XSSFSheet sheet = read(sheet(1, 1, List.of(LONG_LINE), page(null, null)));

        assertThat(sheet.getMergedRegions()).isEmpty();
        assertThat(sheet.getRow(2).getCell(0).getCellStyle().getWrapText()).isTrue();
        // Not merged, so the program that opens the file fits the height itself.
        assertThat(sheet.getRow(2).getCTRow().isSetHt()).isFalse();
    }

    @Test
    void withoutAPageTheLinesBelowStayAsTheyWere() throws IOException {
        XSSFSheet sheet = read(sheet(4, 2, List.of(LONG_LINE), null));

        assertThat(sheet.getMergedRegions()).isEmpty();
        assertThat(sheet.getRow(3).getCell(0).getCellStyle().getWrapText()).isFalse();
        assertThat(sheet.getRow(3).getCTRow().isSetHt()).isFalse();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            // 100 digits wide, 93 of them used
            "''                    | 1",
            "a*93                  | 1",
            "a*94                  | 2",
            "中*46                 | 1",
            "中*47                 | 2",
            "中*138                | 3",
            "中*100000             | 409",
    })
    void theHeightFollowsFromTheTextWidth(String pattern, int expected) {
        String text = pattern.contains("*")
                ? pattern.substring(0, pattern.indexOf('*'))
                        .repeat(Integer.parseInt(pattern.substring(pattern.indexOf('*') + 1)))
                : pattern;

        assertThat(PageSetup.wrappedHeight(text, 100 * 256))
                .isEqualTo(expected == 409 ? 409f : expected * 15f);
    }

    @Test
    void lineBreaksAndNarrowTablesCountToo() {
        assertThat(PageSetup.wrappedHeight("a\n\nb", 100 * 256)).isEqualTo(45f);
        assertThat(PageSetup.wrappedHeight("中文字", 1)).isEqualTo(45f);
    }

    // ---- nothing set ---------------------------------------------------------------------------------

    @Test
    void withoutStylesAndPageTheFileIsTheSameAsBefore() throws IOException {
        Map<String, String> parts = PlainSheet.parts(exporter.exportXlsx(PlainSheet.create()));

        assertThat(parts).containsOnlyKeys("[Content_Types].xml", "_rels/.rels", "docProps/app.xml",
                "xl/_rels/workbook.xml.rels", "xl/sharedStrings.xml", "xl/styles.xml", "xl/workbook.xml",
                "xl/worksheets/sheet1.xml");
        assertThat(parts.get("xl/worksheets/sheet1.xml")).isEqualTo(recorded("sheet1.xml"));
        assertThat(parts.get("xl/styles.xml")).isEqualTo(recorded("styles.xml"));
        assertThat(parts.get("xl/workbook.xml")).isEqualTo(recorded("workbook.xml"));
    }

    private static String recorded(String name) throws IOException {
        try (InputStream in = ExcelPageTest.class.getResourceAsStream("/export/plain/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    // ---- helpers -------------------------------------------------------------------------------------

    /** Body of {@code rows} rows and {@code columns} default-width columns; footer lines start two rows below. */
    private static TabularSheet sheet(int columns, int rows, List<String> footer, TabularPage page) {
        return new TabularSheet("s", rows, columns, Arrays.asList(new Integer[columns]),
                List.of(new TabularCell(1, 1, "x", TabularCellStyle.DEFAULT_STRING)), List.of(), footer, page);
    }

    private static TabularPage page(Integer firstHeaderRow, Integer lastHeaderRow) {
        return new TabularPage(TabularPage.Paper.A4, true, 10, 10, 15, 10, firstHeaderRow, lastHeaderRow, false);
    }

    private XSSFSheet read(TabularSheet sheet) throws IOException {
        try (XSSFWorkbook book = new XSSFWorkbook(new ByteArrayInputStream(exporter.exportXlsx(sheet)))) {
            return book.getSheetAt(0);
        }
    }
}
