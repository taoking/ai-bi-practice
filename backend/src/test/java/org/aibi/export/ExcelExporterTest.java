package org.aibi.export;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.common.type.DataType;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

/**
 * End-to-end unit tests for {@link ExcelExporter}: writes {@code .xlsx} workbooks and reads them back with Apache POI
 * {@link XSSFWorkbook} to assert every cell's type, value, style, format, merge range, column width, injection defense,
 * CR-008 §6.3 edge cases, empty/large boundaries, and SXSSF resource disposal.
 */
class ExcelExporterTest {

    private final ExcelExporter exporter = new ExcelExporter();

    @Test
    void writesAllDataTypesFormatsAlignmentsMergesWidthsAndFooters() throws IOException {
        TabularCellStyle headerCenter = new TabularCellStyle(DataType.STRING, null, null, TabularAlign.CENTER);
        TabularCellStyle intGrouped = new TabularCellStyle(DataType.INTEGER, null,
                TabularNumberFormat.integer(true), null);
        TabularCellStyle intPlain = new TabularCellStyle(DataType.INTEGER, null,
                TabularNumberFormat.integer(false), TabularAlign.CENTER);
        TabularCellStyle decTwo = new TabularCellStyle(DataType.DECIMAL, null,
                TabularNumberFormat.decimal(2, true), null);
        TabularCellStyle decEight = new TabularCellStyle(DataType.DECIMAL, null,
                TabularNumberFormat.decimal(8, false), null);
        TabularCellStyle pctOne = new TabularCellStyle(DataType.DECIMAL, null,
                TabularNumberFormat.percent(1), null);
        TabularCellStyle pctZero = new TabularCellStyle(DataType.DECIMAL, null,
                TabularNumberFormat.percent(0), null);
        TabularCellStyle stringWithIgnoredNumFmt = new TabularCellStyle(DataType.STRING, null,
                TabularNumberFormat.decimal(2, true), TabularAlign.RIGHT);

        List<TabularCell> cells = List.of(
                new TabularCell(1, 1, "销售汇总表", headerCenter),
                new TabularCell(2, 1, "文本", TabularCellStyle.DEFAULT_STRING),
                new TabularCell(2, 2, 123456L, intGrouped),
                new TabularCell(2, 3, BigInteger.valueOf(98765), intPlain),
                new TabularCell(2, 4, new BigDecimal("1234.567890126"), decEight),
                new TabularCell(2, 5, new BigDecimal("0.297"), pctOne),
                new TabularCell(2, 6, new BigDecimal("0.5"), pctZero),
                new TabularCell(3, 1, true, TabularCellStyle.DEFAULT_BOOLEAN),
                new TabularCell(3, 2, false, TabularCellStyle.DEFAULT_BOOLEAN),
                new TabularCell(3, 3, LocalDate.of(2026, 6, 15), TabularCellStyle.DEFAULT_DATE),
                new TabularCell(3, 4, LocalDateTime.of(2026, 6, 15, 14, 30, 45, 789_000_000),
                        TabularCellStyle.DEFAULT_DATETIME),
                new TabularCell(3, 5, null, decTwo),
                new TabularCell(3, 6, "00123", stringWithIgnoredNumFmt),
                new TabularCell(4, 1, new BigDecimal("-0.000000001"), TabularCellStyle.DEFAULT_DECIMAL),
                new TabularCell(4, 2, -456.78, decTwo));

        List<TabularMerge> merges = List.of(
                TabularMerge.ofSpan(1, 1, 1, 6),
                TabularMerge.ofSpan(4, 3, 2, 2));

        TabularSheet sheet = new TabularSheet(
                "2026 销售报表",
                5,
                6,
                Arrays.asList(120, null, 200, 80, 5000, 150),
                cells,
                merges,
                List.of("取数时间：2026-06-15 15:00:00", "参数：月份=2026-06"));

        byte[] xlsx = exporter.exportXlsx(sheet);
        try (XSSFWorkbook wb = readBack(xlsx)) {
            assertThat(wb.getNumberOfSheets()).isEqualTo(1);
            XSSFSheet s = wb.getSheetAt(0);
            assertThat(s.getSheetName()).isEqualTo("2026 销售报表");

            // Column widths (pixel -> 1/256 char, null -> default, oversized -> clamped at 255*256)
            assertThat(s.getColumnWidth(0)).isEqualTo((int) Math.round(120 * 36.57));
            assertThat(s.getColumnWidth(1)).isEqualTo(ExcelExporter.DEFAULT_COLUMN_WIDTH);
            assertThat(s.getColumnWidth(2)).isEqualTo((int) Math.round(200 * 36.57));
            assertThat(s.getColumnWidth(3)).isEqualTo((int) Math.round(80 * 36.57));
            assertThat(s.getColumnWidth(4)).isEqualTo(ExcelExporter.MAX_COLUMN_WIDTH);
            assertThat(s.getColumnWidth(5)).isEqualTo((int) Math.round(150 * 36.57));

            // Merged regions
            assertThat(s.getMergedRegions()).containsExactlyInAnyOrder(
                    new CellRangeAddress(0, 0, 0, 5),
                    new CellRangeAddress(3, 4, 2, 3));

            // Row 1 (0-based 0): title
            Cell a1 = s.getRow(0).getCell(0);
            assertThat(a1.getCellType()).isEqualTo(CellType.STRING);
            assertThat(a1.getStringCellValue()).isEqualTo("销售汇总表");
            assertThat(a1.getCellStyle().getAlignment()).isEqualTo(HorizontalAlignment.CENTER);

            // Row 2 (0-based 1): numbers & formats
            Row r2 = s.getRow(1);
            assertThat(r2.getCell(0).getCellType()).isEqualTo(CellType.STRING);
            assertThat(r2.getCell(0).getStringCellValue()).isEqualTo("文本");
            assertThat(r2.getCell(0).getCellStyle().getAlignment()).isEqualTo(HorizontalAlignment.LEFT);

            assertThat(r2.getCell(1).getCellType()).isEqualTo(CellType.NUMERIC);
            assertThat(r2.getCell(1).getNumericCellValue()).isEqualTo(123456.0);
            assertThat(r2.getCell(1).getCellStyle().getDataFormatString()).isEqualTo("#,##0");
            assertThat(r2.getCell(1).getCellStyle().getAlignment()).isEqualTo(HorizontalAlignment.RIGHT);

            assertThat(r2.getCell(2).getCellType()).isEqualTo(CellType.NUMERIC);
            assertThat(r2.getCell(2).getNumericCellValue()).isEqualTo(98765.0);
            assertThat(r2.getCell(2).getCellStyle().getDataFormatString()).isEqualTo("0");
            assertThat(r2.getCell(2).getCellStyle().getAlignment()).isEqualTo(HorizontalAlignment.CENTER);

            // Rounded HALF_UP to 8 decimals: 1234.567890126 -> 1234.56789013
            assertThat(r2.getCell(3).getCellType()).isEqualTo(CellType.NUMERIC);
            assertThat(r2.getCell(3).getNumericCellValue()).isCloseTo(1234.56789013, within(1e-11));
            assertThat(r2.getCell(3).getCellStyle().getDataFormatString()).isEqualTo("0.00000000");

            // Percent keeps raw decimal value
            assertThat(r2.getCell(4).getCellType()).isEqualTo(CellType.NUMERIC);
            assertThat(r2.getCell(4).getNumericCellValue()).isCloseTo(0.297, within(1e-12));
            assertThat(r2.getCell(4).getCellStyle().getDataFormatString()).isEqualTo("0.0%");

            assertThat(r2.getCell(5).getCellType()).isEqualTo(CellType.NUMERIC);
            assertThat(r2.getCell(5).getNumericCellValue()).isEqualTo(0.5);
            assertThat(r2.getCell(5).getCellStyle().getDataFormatString()).isEqualTo("0%");

            // Row 3 (0-based 2): boolean, date, datetime, blank, string ignoring numberFormat
            Row r3 = s.getRow(2);
            assertThat(r3.getCell(0).getCellType()).isEqualTo(CellType.BOOLEAN);
            assertThat(r3.getCell(0).getBooleanCellValue()).isTrue();
            assertThat(r3.getCell(1).getCellType()).isEqualTo(CellType.BOOLEAN);
            assertThat(r3.getCell(1).getBooleanCellValue()).isFalse();

            assertThat(r3.getCell(2).getCellType()).isEqualTo(CellType.NUMERIC);
            assertThat(r3.getCell(2).getLocalDateTimeCellValue().toLocalDate()).isEqualTo(LocalDate.of(2026, 6, 15));
            assertThat(r3.getCell(2).getCellStyle().getDataFormatString()).isEqualTo("yyyy-mm-dd");

            assertThat(r3.getCell(3).getCellType()).isEqualTo(CellType.NUMERIC);
            assertThat(r3.getCell(3).getLocalDateTimeCellValue())
                    .isEqualTo(LocalDateTime.of(2026, 6, 15, 14, 30, 45));
            assertThat(r3.getCell(3).getCellStyle().getDataFormatString()).isEqualTo("yyyy-mm-dd hh:mm:ss");

            assertThat(r3.getCell(4).getCellType()).isEqualTo(CellType.BLANK);
            assertThat(r3.getCell(4).getCellStyle().getAlignment()).isEqualTo(HorizontalAlignment.RIGHT);

            assertThat(r3.getCell(5).getCellType()).isEqualTo(CellType.STRING);
            assertThat(r3.getCell(5).getStringCellValue()).isEqualTo("00123");
            assertThat(r3.getCell(5).getCellStyle().getDataFormatString()).isEqualTo("General");
            assertThat(r3.getCell(5).getCellStyle().getAlignment()).isEqualTo(HorizontalAlignment.RIGHT);

            // Row 4 (0-based 3): negative zero normalized to 0, negative double stays numeric without quotePrefix
            Row r4 = s.getRow(3);
            assertThat(r4.getCell(0).getCellType()).isEqualTo(CellType.NUMERIC);
            assertThat(r4.getCell(0).getNumericCellValue()).isEqualTo(0.0);
            assertThat(Double.doubleToRawLongBits(r4.getCell(0).getNumericCellValue()))
                    .isEqualTo(Double.doubleToRawLongBits(0.0));

            assertThat(r4.getCell(1).getCellType()).isEqualTo(CellType.NUMERIC);
            assertThat(r4.getCell(1).getNumericCellValue()).isEqualTo(-456.78);
            assertThat(r4.getCell(1).getCellStyle().getQuotePrefixed()).isFalse();

            // Row 5 (0-based 4) is empty body row; row 6 (0-based 5) is blank separator; footers at 0-based 6 & 7
            assertThat((Object) s.getRow(4)).isNull();
            assertThat((Object) s.getRow(5)).isNull();
            assertThat(s.getRow(6).getCell(0).getCellType()).isEqualTo(CellType.STRING);
            assertThat(s.getRow(6).getCell(0).getStringCellValue()).isEqualTo("取数时间：2026-06-15 15:00:00");
            assertThat(s.getRow(7).getCell(0).getStringCellValue()).isEqualTo("参数：月份=2026-06");
        }
    }

    @Test
    void protectsAgainstFormulaInjectionWithoutMutatingTextOrNumericNegatives() throws IOException {
        List<String> dangerous = List.of(
                "=1+1",
                "+cmd|'/C calc'!A0",
                "-2+3",
                "@SUM(A1:A2)",
                "\t=1+1",
                "\r=1+1",
                "   =SUM(A1:B2)",
                "\n+1+1",
                "  \tsecret");
        List<String> safe = List.of(
                "normal text",
                "123-456",
                "user@example.com",
                "a=b",
                "",
                "   ");

        List<TabularCell> cells = new ArrayList<>();
        int row = 1;
        for (String text : dangerous) {
            cells.add(new TabularCell(row++, 1, text, TabularCellStyle.DEFAULT_STRING));
        }
        for (String text : safe) {
            cells.add(new TabularCell(row++, 1, text, TabularCellStyle.DEFAULT_STRING));
        }
        int numericRow = row;
        cells.add(new TabularCell(numericRow, 1, new BigDecimal("-99.5"), TabularCellStyle.DEFAULT_DECIMAL));
        cells.add(new TabularCell(numericRow, 2, -100L, TabularCellStyle.DEFAULT_INTEGER));

        TabularSheet sheet = new TabularSheet("injection", numericRow, 2, null, cells, List.of(),
                List.of("=footer_formula", "-footer_dash", "normal footer"));

        byte[] xlsx = exporter.exportXlsx(sheet);
        try (XSSFWorkbook wb = readBack(xlsx)) {
            XSSFSheet s = wb.getSheetAt(0);
            int idx = 0;
            for (String text : dangerous) {
                Cell cell = s.getRow(idx++).getCell(0);
                assertThat(cell.getCellType()).as("cell for %s", text).isEqualTo(CellType.STRING);
                assertThat(cell.getStringCellValue()).isEqualTo(text);
                assertThat(cell.getCellStyle().getQuotePrefixed()).as("quotePrefix for %s", text).isTrue();
            }
            for (String text : safe) {
                Cell cell = s.getRow(idx++).getCell(0);
                assertThat(cell.getCellType()).as("cell for %s", text).isEqualTo(CellType.STRING);
                assertThat(cell.getStringCellValue()).isEqualTo(text);
                assertThat(cell.getCellStyle().getQuotePrefixed()).as("quotePrefix for %s", text).isFalse();
            }

            // Negative numbers remain pure NUMERIC and do not get quotePrefix
            Row numRow = s.getRow(idx);
            assertThat(numRow.getCell(0).getCellType()).isEqualTo(CellType.NUMERIC);
            assertThat(numRow.getCell(0).getNumericCellValue()).isEqualTo(-99.5);
            assertThat(numRow.getCell(0).getCellStyle().getQuotePrefixed()).isFalse();
            assertThat(numRow.getCell(1).getCellType()).isEqualTo(CellType.NUMERIC);
            assertThat(numRow.getCell(1).getNumericCellValue()).isEqualTo(-100.0);
            assertThat(numRow.getCell(1).getCellStyle().getQuotePrefixed()).isFalse();

            // Footers are also protected against formula injection
            int footerStart = numericRow + 1;
            assertThat(s.getRow(footerStart).getCell(0).getStringCellValue()).isEqualTo("=footer_formula");
            assertThat(s.getRow(footerStart).getCell(0).getCellStyle().getQuotePrefixed()).isTrue();
            assertThat(s.getRow(footerStart + 1).getCell(0).getStringCellValue()).isEqualTo("-footer_dash");
            assertThat(s.getRow(footerStart + 1).getCell(0).getCellStyle().getQuotePrefixed()).isTrue();
            assertThat(s.getRow(footerStart + 2).getCell(0).getStringCellValue()).isEqualTo("normal footer");
            assertThat(s.getRow(footerStart + 2).getCell(0).getCellStyle().getQuotePrefixed()).isFalse();
        }
    }

    @Test
    void case1_cellTextLengthLimitValidatedBeforeWorkbookCreation() throws IOException {
        // Exactly 32,767 characters succeeds
        String maxText = "a".repeat(ExcelExporter.MAX_CELL_TEXT_LENGTH);
        TabularSheet okSheet = new TabularSheet("max", 1, 1, null,
                List.of(new TabularCell(1, 1, maxText, TabularCellStyle.DEFAULT_STRING)),
                List.of(), List.of());
        try (XSSFWorkbook wb = readBack(exporter.exportXlsx(okSheet))) {
            assertThat(wb.getSheetAt(0).getRow(0).getCell(0).getStringCellValue()).isEqualTo(maxText);
        }

        // 32,768 characters fails BEFORE any SXSSFWorkbook is created
        AtomicInteger workbookCreations = new AtomicInteger();
        ExcelExporter guarded = new ExcelExporter(() -> {
            workbookCreations.incrementAndGet();
            return new SXSSFWorkbook(ExcelExporter.ROW_ACCESS_WINDOW_SIZE);
        });

        TabularSheet tooLongBody = new TabularSheet("tooLong", 3, 2, null,
                List.of(new TabularCell(3, 2, "x".repeat(ExcelExporter.MAX_CELL_TEXT_LENGTH + 1),
                        TabularCellStyle.DEFAULT_STRING)),
                List.of(), List.of());
        assertThatThrownBy(() -> guarded.exportXlsx(tooLongBody))
                .isInstanceOf(CellTextTooLongException.class)
                .satisfies(e -> {
                    CellTextTooLongException ex = (CellTextTooLongException) e;
                    assertThat(ex.row()).isEqualTo(3);
                    assertThat(ex.column()).isEqualTo(2);
                    assertThat(ex.length()).isEqualTo(32_768L);
                    assertThat(ex.maxLength()).isEqualTo(32_767);
                });
        assertThat(workbookCreations.get()).isZero();

        // Huge BigDecimal (>32,767 integer digits) rejected in O(1) without creating workbook
        TabularSheet hugeNumber = new TabularSheet("hugeNum", 2, 1, null,
                List.of(new TabularCell(2, 1, new BigDecimal("1E+40000"), TabularCellStyle.DEFAULT_DECIMAL)),
                List.of(), List.of());
        assertThatThrownBy(() -> guarded.exportXlsx(hugeNumber))
                .isInstanceOf(CellTextTooLongException.class)
                .satisfies(e -> {
                    CellTextTooLongException ex = (CellTextTooLongException) e;
                    assertThat(ex.row()).isEqualTo(2);
                    assertThat(ex.column()).isEqualTo(1);
                    assertThat(ex.length()).isEqualTo(40_001L);
                });
        assertThat(workbookCreations.get()).isZero();

        // Footer line > 32,767 rejected before creating workbook
        TabularSheet tooLongFooter = new TabularSheet("longFooter", 2, 1, null, List.of(), List.of(),
                List.of("ok", "f".repeat(ExcelExporter.MAX_CELL_TEXT_LENGTH + 1)));
        assertThatThrownBy(() -> guarded.exportXlsx(tooLongFooter))
                .isInstanceOf(CellTextTooLongException.class)
                .satisfies(e -> {
                    CellTextTooLongException ex = (CellTextTooLongException) e;
                    assertThat(ex.row()).isEqualTo(5); // rowCount(2) + blank(1) + 2nd footer line
                    assertThat(ex.column()).isEqualTo(1);
                });
        assertThat(workbookCreations.get()).isZero();
    }

    @Test
    void case2_numbersExceeding15SignificantDigits() throws IOException {
        List<TabularCell> cells = List.of(
                // 15 integer digits -> stays numeric, no truncation
                new TabularCell(1, 1, 123456789012345L, TabularCellStyle.DEFAULT_INTEGER),
                // 16 integer digits -> written as plain string, no truncation notice
                new TabularCell(2, 1, 1234567890123456L, TabularCellStyle.DEFAULT_INTEGER),
                // Negative 16 integer digits -> string with quotePrefix=true
                new TabularCell(3, 1, -1234567890123456L, TabularCellStyle.DEFAULT_INTEGER),
                // 16 integer digits + fraction -> string with full plain representation (up to 8 decimals)
                new TabularCell(4, 1, new BigDecimal("1234567890123456.78"), TabularCellStyle.DEFAULT_DECIMAL),
                // 12 integer digits + 6 fraction digits = 18 digits -> trimmed HALF_UP to 3 decimals (15 total), counted (#1)
                new TabularCell(5, 1, new BigDecimal("123456789012.345678"), TabularCellStyle.DEFAULT_DECIMAL),
                // 15 integer digits + 1 fraction digit = 16 digits -> trimmed HALF_UP to 0 decimals, counted (#2)
                new TabularCell(6, 1, new BigDecimal("100000000000000.5"), TabularCellStyle.DEFAULT_DECIMAL),
                // 30-decimal MySQL AVG -> rounded to 8 decimals first (8 significant digits <= 15) -> numeric, NOT counted
                new TabularCell(7, 1, new BigDecimal("0.123456789012345678901234567890"),
                        TabularCellStyle.DEFAULT_DECIMAL),
                // 15 integer digits + 9th decimal digit only -> rounded to 8 decimals first -> exact 15 digits, NOT counted
                new TabularCell(8, 1, new BigDecimal("123456789012345.000000001"),
                        TabularCellStyle.DEFAULT_DECIMAL),
                // Long.MAX_VALUE (19 digits) -> string
                new TabularCell(9, 1, Long.MAX_VALUE, TabularCellStyle.DEFAULT_INTEGER));

        TabularSheet sheet = new TabularSheet("precision", 9, 1, null, cells, List.of(), List.of("取数时间：2026-06-15"));

        try (XSSFWorkbook wb = readBack(exporter.exportXlsx(sheet))) {
            XSSFSheet s = wb.getSheetAt(0);

            assertThat(s.getRow(0).getCell(0).getCellType()).isEqualTo(CellType.NUMERIC);
            assertThat(s.getRow(0).getCell(0).getNumericCellValue()).isEqualTo(123456789012345.0);

            assertThat(s.getRow(1).getCell(0).getCellType()).isEqualTo(CellType.STRING);
            assertThat(s.getRow(1).getCell(0).getStringCellValue()).isEqualTo("1234567890123456");
            assertThat(s.getRow(1).getCell(0).getCellStyle().getQuotePrefixed()).isFalse();
            assertThat(s.getRow(1).getCell(0).getCellStyle().getAlignment()).isEqualTo(HorizontalAlignment.RIGHT);

            assertThat(s.getRow(2).getCell(0).getCellType()).isEqualTo(CellType.STRING);
            assertThat(s.getRow(2).getCell(0).getStringCellValue()).isEqualTo("-1234567890123456");
            assertThat(s.getRow(2).getCell(0).getCellStyle().getQuotePrefixed()).isTrue();

            assertThat(s.getRow(3).getCell(0).getCellType()).isEqualTo(CellType.STRING);
            assertThat(s.getRow(3).getCell(0).getStringCellValue()).isEqualTo("1234567890123456.78");

            assertThat(s.getRow(4).getCell(0).getCellType()).isEqualTo(CellType.NUMERIC);
            assertThat(s.getRow(4).getCell(0).getNumericCellValue()).isCloseTo(123456789012.346, within(1e-6));

            assertThat(s.getRow(5).getCell(0).getCellType()).isEqualTo(CellType.NUMERIC);
            assertThat(s.getRow(5).getCell(0).getNumericCellValue()).isEqualTo(100000000000001.0);

            assertThat(s.getRow(6).getCell(0).getCellType()).isEqualTo(CellType.NUMERIC);
            assertThat(s.getRow(6).getCell(0).getNumericCellValue()).isCloseTo(0.12345679, within(1e-12));

            assertThat(s.getRow(7).getCell(0).getCellType()).isEqualTo(CellType.NUMERIC);
            assertThat(s.getRow(7).getCell(0).getNumericCellValue()).isEqualTo(123456789012345.0);

            assertThat(s.getRow(8).getCell(0).getCellType()).isEqualTo(CellType.STRING);
            assertThat(s.getRow(8).getCell(0).getStringCellValue()).isEqualTo("9223372036854775807");

            // Blank row at 9, user footer at 10, truncation notice at 11
            assertThat((Object) s.getRow(9)).isNull();
            assertThat(s.getRow(10).getCell(0).getStringCellValue()).isEqualTo("取数时间：2026-06-15");
            assertThat(s.getRow(11).getCell(0).getStringCellValue())
                    .isEqualTo("有 2 格数值因超过 Excel 15 位精度限制减少了小数位");
            assertThat((Object) s.getRow(12)).isNull();
        }
    }

    @Test
    void case3_pre1900DatesAndTimeGrains() throws IOException {
        TabularCellStyle dayStyle = new TabularCellStyle(DataType.DATE, TabularTimeGrain.DAY, null, null);
        TabularCellStyle weekStyle = new TabularCellStyle(DataType.DATE, TabularTimeGrain.WEEK, null, null);
        TabularCellStyle monthStyle = new TabularCellStyle(DataType.DATE, TabularTimeGrain.MONTH, null, null);
        TabularCellStyle quarterStyle = new TabularCellStyle(DataType.DATE, TabularTimeGrain.QUARTER, null, null);
        TabularCellStyle yearStyle = new TabularCellStyle(DataType.DATE, TabularTimeGrain.YEAR, null, null);

        List<TabularCell> cells = List.of(
                new TabularCell(1, 1, LocalDate.of(1899, 12, 31), TabularCellStyle.DEFAULT_DATE),
                new TabularCell(2, 1, LocalDate.of(999, 5, 1), TabularCellStyle.DEFAULT_DATE),
                new TabularCell(3, 1, LocalDateTime.of(1899, 12, 31, 23, 59, 59), TabularCellStyle.DEFAULT_DATETIME),
                new TabularCell(4, 1, LocalDate.of(1900, 1, 1), TabularCellStyle.DEFAULT_DATE),
                new TabularCell(5, 1, LocalDate.of(1899, 12, 31), dayStyle),
                new TabularCell(6, 1, LocalDate.of(2026, 1, 15), dayStyle),
                new TabularCell(7, 1, LocalDate.of(2025, 12, 29), weekStyle),
                new TabularCell(8, 1, LocalDate.of(2026, 6, 1), monthStyle),
                new TabularCell(9, 1, LocalDate.of(2026, 10, 1), quarterStyle),
                new TabularCell(10, 1, LocalDate.of(2026, 1, 1), yearStyle));

        TabularSheet sheet = new TabularSheet("dates", 10, 1, null, cells, List.of(), List.of());
        try (XSSFWorkbook wb = readBack(exporter.exportXlsx(sheet))) {
            XSSFSheet s = wb.getSheetAt(0);

            assertThat(s.getRow(0).getCell(0).getCellType()).isEqualTo(CellType.STRING);
            assertThat(s.getRow(0).getCell(0).getStringCellValue()).isEqualTo("1899-12-31");

            assertThat(s.getRow(1).getCell(0).getCellType()).isEqualTo(CellType.STRING);
            assertThat(s.getRow(1).getCell(0).getStringCellValue()).isEqualTo("0999-05-01");

            assertThat(s.getRow(2).getCell(0).getCellType()).isEqualTo(CellType.STRING);
            assertThat(s.getRow(2).getCell(0).getStringCellValue()).isEqualTo("1899-12-31 23:59:59");

            // 1900-01-01 boundary is written as real Excel date serial (>= 1)
            assertThat(s.getRow(3).getCell(0).getCellType()).isEqualTo(CellType.NUMERIC);
            assertThat(s.getRow(3).getCell(0).getLocalDateTimeCellValue().toLocalDate())
                    .isEqualTo(LocalDate.of(1900, 1, 1));
            assertThat(s.getRow(3).getCell(0).getCellStyle().getDataFormatString()).isEqualTo("yyyy-mm-dd");

            // DAY grain: < 1900 -> string, >= 1900 -> Excel date
            assertThat(s.getRow(4).getCell(0).getCellType()).isEqualTo(CellType.STRING);
            assertThat(s.getRow(4).getCell(0).getStringCellValue()).isEqualTo("1899-12-31");
            assertThat(s.getRow(5).getCell(0).getCellType()).isEqualTo(CellType.NUMERIC);
            assertThat(s.getRow(5).getCell(0).getLocalDateTimeCellValue().toLocalDate())
                    .isEqualTo(LocalDate.of(2026, 1, 15));

            // WEEK / MONTH / QUARTER / YEAR grains -> readable strings matching web view
            assertThat(s.getRow(6).getCell(0).getStringCellValue()).isEqualTo("2025-12-29 周");
            assertThat(s.getRow(7).getCell(0).getStringCellValue()).isEqualTo("2026-06");
            assertThat(s.getRow(8).getCell(0).getStringCellValue()).isEqualTo("2026 Q4");
            assertThat(s.getRow(9).getCell(0).getStringCellValue()).isEqualTo("2026");
        }
    }

    @Test
    void case4_illegalXmlControlCharsAndLoneSurrogatesReplacedWithNotice() throws IOException {
        String emoji = "\uD83D\uDE00"; // valid surrogate pair (😀)
        List<TabularCell> cells = List.of(
                // Multiple illegal control chars in one cell count as 1 cell (#1)
                new TabularCell(1, 1, "a\u0000b\u0007c\u000Bd\u000Ce\u001Ff", TabularCellStyle.DEFAULT_STRING),
                // Lone high and lone low surrogates replaced (#2)
                new TabularCell(2, 1, "hi\uD800mid\uDC00end", TabularCellStyle.DEFAULT_STRING),
                // Valid whitespace (\t, \n, \r) and valid emoji preserved, NOT counted
                new TabularCell(3, 1, "ok\tline1\nline2\r" + emoji, TabularCellStyle.DEFAULT_STRING),
                // Control char before '=' becomes '?=' (no quotePrefix); '=' before control char keeps quotePrefix (#3, #4)
                new TabularCell(4, 1, "\u0000=1+1", TabularCellStyle.DEFAULT_STRING),
                new TabularCell(5, 1, "=1+1\u0000", TabularCellStyle.DEFAULT_STRING),
                // Also trigger case 2 so both notices appear in order
                new TabularCell(6, 1, new BigDecimal("123456789012.345678"), TabularCellStyle.DEFAULT_DECIMAL));

        TabularSheet sheet = new TabularSheet("ctrl", 6, 1, null, cells, List.of(), List.of("说明\u0001行"));

        try (XSSFWorkbook wb = readBack(exporter.exportXlsx(sheet))) {
            XSSFSheet s = wb.getSheetAt(0);

            assertThat(s.getRow(0).getCell(0).getStringCellValue()).isEqualTo("a?b?c?d?e?f");
            assertThat(s.getRow(1).getCell(0).getStringCellValue()).isEqualTo("hi?mid?end");
            assertThat(s.getRow(2).getCell(0).getStringCellValue()).isEqualTo("ok\tline1\nline2\r" + emoji);

            assertThat(s.getRow(3).getCell(0).getStringCellValue()).isEqualTo("?=1+1");
            assertThat(s.getRow(3).getCell(0).getCellStyle().getQuotePrefixed()).isFalse();

            assertThat(s.getRow(4).getCell(0).getStringCellValue()).isEqualTo("=1+1?");
            assertThat(s.getRow(4).getCell(0).getCellStyle().getQuotePrefixed()).isTrue();

            // Footers: row 7 user line (sanitized), row 8 case 2 notice, row 9 case 4 notice (counts body cells only)
            assertThat((Object) s.getRow(6)).isNull();
            assertThat(s.getRow(7).getCell(0).getStringCellValue()).isEqualTo("说明?行");
            assertThat(s.getRow(8).getCell(0).getStringCellValue())
                    .isEqualTo("有 1 格数值因超过 Excel 15 位精度限制减少了小数位");
            assertThat(s.getRow(9).getCell(0).getStringCellValue())
                    .isEqualTo("有 4 格文本包含 Excel 不支持的控制字符，已替换为 ?");
        }
    }

    @Test
    void emptySheetBoundariesAndUnsortedCells() throws IOException {
        // 0x0 completely empty sheet
        TabularSheet zeroEmpty = new TabularSheet(null, 0, 0, null, List.of(), List.of(), List.of());
        try (XSSFWorkbook wb = readBack(exporter.exportXlsx(zeroEmpty))) {
            assertThat(wb.getSheetName(0)).isEqualTo("Sheet1");
            assertThat(wb.getSheetAt(0).getPhysicalNumberOfRows()).isZero();
        }

        // 0x0 sheet with footer only -> starts at row 0
        TabularSheet footerOnly = new TabularSheet("   ", 0, 0, null, List.of(), List.of(), List.of("空表提示"));
        try (XSSFWorkbook wb = readBack(exporter.exportXlsx(footerOnly))) {
            assertThat(wb.getSheetName(0)).isEqualTo("Sheet1");
            assertThat(wb.getSheetAt(0).getRow(0).getCell(0).getStringCellValue()).isEqualTo("空表提示");
        }

        // 3x2 sheet with no body cells and a footer -> footer at 0-based row 4 (after 3 body rows + 1 blank row)
        TabularSheet sparseEmpty = new TabularSheet("empty", 3, 2, null, List.of(), List.of(), List.of("无数据"));
        try (XSSFWorkbook wb = readBack(exporter.exportXlsx(sparseEmpty))) {
            XSSFSheet s = wb.getSheetAt(0);
            assertThat((Object) s.getRow(3)).isNull();
            assertThat(s.getRow(4).getCell(0).getStringCellValue()).isEqualTo("无数据");
        }

        // Unsorted input cells are ordered automatically for SXSSF streaming
        TabularSheet unsorted = new TabularSheet("unsorted", 150, 2, null, List.of(
                new TabularCell(150, 2, "last", TabularCellStyle.DEFAULT_STRING),
                new TabularCell(1, 1, "first", TabularCellStyle.DEFAULT_STRING),
                new TabularCell(1, 2, "second", TabularCellStyle.DEFAULT_STRING)),
                List.of(), List.of());
        try (XSSFWorkbook wb = readBack(exporter.exportXlsx(unsorted))) {
            XSSFSheet s = wb.getSheetAt(0);
            assertThat(s.getRow(0).getCell(0).getStringCellValue()).isEqualTo("first");
            assertThat(s.getRow(0).getCell(1).getStringCellValue()).isEqualTo("second");
            assertThat(s.getRow(149).getCell(1).getStringCellValue()).isEqualTo("last");
        }

        // Duplicate cell coordinates are rejected
        TabularSheet duplicate = new TabularSheet("dup", 2, 2, null, List.of(
                new TabularCell(1, 1, "a", TabularCellStyle.DEFAULT_STRING),
                new TabularCell(1, 1, "b", TabularCellStyle.DEFAULT_STRING)),
                List.of(), List.of());
        assertThatThrownBy(() -> exporter.exportXlsx(duplicate))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Duplicate cell");
    }

    @Test
    void sanitizesSheetNamesForAllExcelRestrictions() throws IOException {
        assertThat(ExcelExporter.sanitizeSheetName(null)).isEqualTo("Sheet1");
        assertThat(ExcelExporter.sanitizeSheetName("")).isEqualTo("Sheet1");
        assertThat(ExcelExporter.sanitizeSheetName("///:**?[]")).isEqualTo("Sheet1");
        assertThat(ExcelExporter.sanitizeSheetName("'Quoted'")).isEqualTo("Quoted");
        assertThat(ExcelExporter.sanitizeSheetName("Q1/Q2:Sales*?[2026]\\East")).isEqualTo("Q1 Q2 Sales   2026  East");

        // Surrogate pair straddling index 31 must not leave a lone high surrogate
        String boundaryEmoji = "a".repeat(30) + "\uD83D\uDE00";
        String sanitized = ExcelExporter.sanitizeSheetName(boundaryEmoji);
        assertThat(sanitized).isEqualTo("a".repeat(30));

        // Verify sanitized name works inside a real POI workbook
        TabularSheet sheet = new TabularSheet("'/Q1:2026*?[Sales]\\" + "x".repeat(40) + "'", 1, 1, null,
                List.of(new TabularCell(1, 1, "ok", TabularCellStyle.DEFAULT_STRING)), List.of(), List.of());
        try (XSSFWorkbook wb = readBack(exporter.exportXlsx(sheet))) {
            assertThat(wb.getSheetName(0).length()).isLessThanOrEqualTo(31);
        }
    }

    @Test
    void largeSheet100kCellsReusesStylesAndWorksWithBootBomTransitives() throws IOException {
        // ADR-009 rule 3 & style cache verification: 10,000 rows x 10 cols = 100,000 cells
        int rows = 10_000;
        int cols = 10;
        List<TabularCell> cells = new ArrayList<>(rows * cols);
        TabularCellStyle decimalFmt = new TabularCellStyle(DataType.DECIMAL, null,
                TabularNumberFormat.decimal(2, true), null);
        TabularCellStyle percentFmt = new TabularCellStyle(DataType.DECIMAL, null,
                TabularNumberFormat.percent(1), null);
        LocalDate baseDate = LocalDate.of(2026, 1, 1);

        for (int r = 1; r <= rows; r++) {
            cells.add(new TabularCell(r, 1, "Row-" + r, TabularCellStyle.DEFAULT_STRING));
            cells.add(new TabularCell(r, 2, r % 10 == 0 ? "=SUM(C" + r + ")" : "Region-" + (r % 5),
                    TabularCellStyle.DEFAULT_STRING));
            cells.add(new TabularCell(r, 3, (long) r * 100, TabularCellStyle.DEFAULT_INTEGER));
            cells.add(new TabularCell(r, 4, BigDecimal.valueOf(r * 1234L, 2), decimalFmt));
            cells.add(new TabularCell(r, 5, BigDecimal.valueOf(r % 100, 3), percentFmt));
            cells.add(new TabularCell(r, 6, baseDate.plusDays(r % 365), TabularCellStyle.DEFAULT_DATE));
            cells.add(new TabularCell(r, 7, r % 2 == 0, TabularCellStyle.DEFAULT_BOOLEAN));
            cells.add(new TabularCell(r, 8, r % 50 == 0 ? null : BigDecimal.valueOf(r, 4),
                    TabularCellStyle.DEFAULT_DECIMAL));
            cells.add(new TabularCell(r, 9, "City-" + (r % 20), TabularCellStyle.DEFAULT_STRING));
            cells.add(new TabularCell(r, 10, r, TabularCellStyle.DEFAULT_INTEGER));
        }

        List<TabularMerge> merges = List.of(
                TabularMerge.ofSpan(1, 9, 2, 1),
                TabularMerge.ofSpan(rows - 1, 9, 2, 1));

        TabularSheet sheet = new TabularSheet("100k", rows, cols, null, cells, merges, List.of("10万格实测"));

        byte[] xlsx = exporter.exportXlsx(sheet);
        assertThat(xlsx.length).isGreaterThan(10_000);

        try (XSSFWorkbook wb = readBack(xlsx)) {
            // Style reuse keeps workbook style count tiny instead of hitting Excel's 64,000 limit
            assertThat(wb.getNumCellStyles()).isLessThan(20);

            XSSFSheet s = wb.getSheetAt(0);
            assertThat(s.getMergedRegions()).hasSize(2);
            assertThat(s.getRow(0).getCell(0).getStringCellValue()).isEqualTo("Row-1");
            assertThat(s.getRow(9).getCell(1).getCellType()).isEqualTo(CellType.STRING);
            assertThat(s.getRow(9).getCell(1).getStringCellValue()).isEqualTo("=SUM(C10)");
            assertThat(s.getRow(9).getCell(1).getCellStyle().getQuotePrefixed()).isTrue();
            assertThat(s.getRow(4999).getCell(2).getNumericCellValue()).isEqualTo(500_000.0);
            assertThat(s.getRow(9999).getCell(0).getStringCellValue()).isEqualTo("Row-10000");
            assertThat(s.getRow(9999).getCell(5).getLocalDateTimeCellValue().toLocalDate())
                    .isEqualTo(baseDate.plusDays(10_000 % 365));
            assertThat(s.getRow(10_001).getCell(0).getStringCellValue()).isEqualTo("10万格实测");
        }
    }

    @Test
    void disposesAndClosesSxssfWorkbookOnSuccessAndOnIoFailure() throws IOException {
        AtomicInteger disposeCallsSuccess = new AtomicInteger();
        AtomicBoolean tempFileDeletedSuccess = new AtomicBoolean();
        AtomicBoolean closedOnSuccess = new AtomicBoolean();
        ExcelExporter successExporter = new ExcelExporter(
                () -> trackingWorkbook(disposeCallsSuccess, tempFileDeletedSuccess, closedOnSuccess));

        // Write >100 rows so SXSSF actually flushes rows to temporary disk storage
        List<TabularCell> cells = new ArrayList<>();
        for (int r = 1; r <= 250; r++) {
            cells.add(new TabularCell(r, 1, "row-" + r, TabularCellStyle.DEFAULT_STRING));
        }
        TabularSheet sheet = new TabularSheet("stream", 250, 1, null, cells, List.of(), List.of());

        byte[] bytes = successExporter.exportXlsx(sheet);
        assertThat(bytes).isNotEmpty();
        assertThat(disposeCallsSuccess.get()).isGreaterThanOrEqualTo(1);
        assertThat(tempFileDeletedSuccess).isTrue();
        assertThat(closedOnSuccess).isTrue();

        // Failure path: OutputStream throws IOException mid-write -> workbook must STILL dispose() and close()
        AtomicInteger disposeCallsError = new AtomicInteger();
        AtomicBoolean tempFileDeletedError = new AtomicBoolean();
        AtomicBoolean closedOnError = new AtomicBoolean();
        ExcelExporter failingExporter = new ExcelExporter(
                () -> trackingWorkbook(disposeCallsError, tempFileDeletedError, closedOnError));

        OutputStream failingOut = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw new IOException("simulated disk full");
            }
        };

        assertThatThrownBy(() -> failingExporter.exportXlsx(sheet, failingOut))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("simulated disk full");
        assertThat(disposeCallsError.get()).isGreaterThanOrEqualTo(1);
        assertThat(tempFileDeletedError).isTrue();
        assertThat(closedOnError).isTrue();
    }

    @Test
    void rejectsUnsupportedAndNonFiniteCellValuesBeforeWorkbookCreation() {
        AtomicInteger workbookCreations = new AtomicInteger();
        ExcelExporter guarded = new ExcelExporter(() -> {
            workbookCreations.incrementAndGet();
            return new SXSSFWorkbook(ExcelExporter.ROW_ACCESS_WINDOW_SIZE);
        });

        TabularSheet badType = new TabularSheet("bad", 1, 1, null,
                List.of(new TabularCell(1, 1, new Object(), TabularCellStyle.DEFAULT_STRING)),
                List.of(), List.of());
        assertThatThrownBy(() -> guarded.exportXlsx(badType))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unsupported cell value type");

        TabularSheet nanSheet = new TabularSheet("nan", 1, 1, null,
                List.of(new TabularCell(1, 1, Double.NaN, TabularCellStyle.DEFAULT_DECIMAL)),
                List.of(), List.of());
        assertThatThrownBy(() -> guarded.exportXlsx(nanSheet))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Non-finite");

        assertThat(workbookCreations.get()).isZero();
    }

    private static SXSSFWorkbook trackingWorkbook(AtomicInteger disposeCalls, AtomicBoolean tempFileDeleted,
            AtomicBoolean closed) {
        return new SXSSFWorkbook(ExcelExporter.ROW_ACCESS_WINDOW_SIZE) {
            @Override
            public boolean dispose() {
                disposeCalls.incrementAndGet();
                boolean deleted = super.dispose();
                // POI 6's close() calls dispose() again after our finally block already deleted the temp file.
                if (deleted) {
                    tempFileDeleted.set(true);
                }
                return deleted;
            }

            @Override
            public void close() throws IOException {
                closed.set(true);
                super.close();
            }
        };
    }

    private static XSSFWorkbook readBack(byte[] xlsx) throws IOException {
        return new XSSFWorkbook(new ByteArrayInputStream(xlsx));
    }
}
