package org.aibi.chart.file;

import static org.aibi.common.security.ResourceVisibility.ALL_USERS;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;

import org.aibi.chart.api.ChartFile;
import org.aibi.chart.api.ChartSnapshot;
import org.aibi.common.time.ServerTimeZone;
import org.aibi.common.type.DataType;
import org.aibi.export.ExcelExporter;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.ColumnKind;
import org.aibi.query.result.PivotTotals;
import org.aibi.query.result.QueryResult;
import org.aibi.query.result.ResultColumn;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.spec.ChartType;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

class ChartFilesTest {

    private static final ChartFilesImpl FILES = new ChartFilesImpl(new ExcelExporter(),
            new ServerTimeZone(ZoneId.of("Asia/Shanghai")));
    private static final Instant FETCHED = Instant.parse("2026-06-30T17:00:00Z");
    private static final ResultColumn SUM = new ResultColumn("m0", ColumnKind.MEASURE, 1L, "金额",
            DataType.DECIMAL, Aggregation.SUM, null);
    private static final ResultColumn REGION = dimension("d0", "地区");
    private static final ResultColumn CITY = dimension("d1", "城市");

    private static ResultColumn dimension(String key, String label) {
        return new ResultColumn(key, key.startsWith("d") ? ColumnKind.DIMENSION : ColumnKind.SERIES, 2L,
                label, DataType.STRING, null, null);
    }

    private static ChartSnapshot chart(ChartType type, String spec) {
        return new ChartSnapshot(1L, "/;\r\n", type, 2L, ALL_USERS, 3L, JsonMapper.builder().build().readTree(spec));
    }

    private static ResultColumn column(DataType type) {
        return new ResultColumn("c", ColumnKind.COLUMN, 3L, type.name(), type, null, null);
    }

    @Test
    void flatFilePreservesTypesEscapesFormulaAndTruncatesBeforeASurrogatePair() throws Exception {
        String prefix = "a".repeat(32766);
        var fields = List.of(column(DataType.STRING), column(DataType.BOOLEAN), column(DataType.DECIMAL),
                column(DataType.UNKNOWN), column(DataType.INTEGER), column(DataType.DATE), column(DataType.STRING),
                column(DataType.STRING), column(DataType.STRING));
        var result = new QueryResult(fields, List.of(Arrays.asList("=1+2", false, new BigDecimal("3.123456789"),
                null, 1234567890123456L, LocalDate.of(1899, 1, 1), prefix + "🙂", "a\001b", null)), false, 10);
        ChartFile file = FILES.write(chart(ChartType.TABLE, "{}"), result, FETCHED, List.of("说明"));
        assertThat(file.contentDisposition()).isEqualTo("attachment; filename=\"report.xlsx\"; filename*=UTF-8''report.xlsx");
        try (var workbook = new XSSFWorkbook(new ByteArrayInputStream(file.content()))) {
            var sheet = workbook.getSheetAt(0);
            var row = sheet.getRow(1);
            assertThat(row.getCell(0).getStringCellValue()).isEqualTo("=1+2");
            assertThat(row.getCell(0).getCellStyle().getQuotePrefixed()).isTrue();
            assertThat(row.getCell(1).getStringCellValue()).isEqualTo("否");
            assertThat(row.getCell(2).getNumericCellValue()).isEqualTo(3.12345679);
            assertThat(row.getCell(3).getStringCellValue()).isEqualTo("[不支持的类型]");
            assertThat(row.getCell(4).getStringCellValue()).isEqualTo("1234567890123456");
            assertThat(row.getCell(5).getStringCellValue()).isEqualTo("1899-01-01");
            assertThat(row.getCell(6).getStringCellValue()).isEqualTo(prefix);
            assertThat(row.getCell(7).getStringCellValue()).isEqualTo("a?b");
            assertThat(row.getCell(8)).isNull();
            assertThat((Object) sheet.getRow(2)).isNull();
            assertThat(sheet.getRow(3).getCell(0).getStringCellValue())
                    .isEqualTo("取数时间：2026-07-01 01:00:00（Asia/Shanghai，UTC+08:00）");
            assertThat(sheet.getRow(4).getCell(0).getStringCellValue()).isEqualTo("说明");
            assertThat(sheet.getRow(5).getCell(0).getStringCellValue()).contains("1 个单元格", "截短");
            assertThat(sheet.getRow(6).getCell(0).getStringCellValue()).contains("控制字符");
            assertThat(sheet.getLastRowNum()).isEqualTo(6);
        }
    }

    @Test
    void allGrainsAreText() throws Exception {
        var fields = Arrays.stream(TimeGrain.values()).map(g -> new ResultColumn("d", ColumnKind.DIMENSION,
                1L, g.name(), DataType.DATE, null, g)).toList();
        var result = new QueryResult(fields, List.of(java.util.Collections.nCopies(5, LocalDate.of(2026, 6, 1))),
                false, 20);
        var file = FILES.write(chart(ChartType.LINE, "{}"), result, FETCHED, List.of());
        try (var workbook = new XSSFWorkbook(new ByteArrayInputStream(file.content()))) {
            var row = workbook.getSheetAt(0).getRow(1);
            assertThat(java.util.stream.IntStream.range(0, 5).mapToObj(i -> row.getCell(i).getStringCellValue()))
                    .containsExactly("2026-06-01", "2026-06-01 周", "2026-06", "2026 Q2", "2026");
        }
    }

    @Test
    void pivotKeepsColumnOrderMergesBothAxesAndUsesReturnedTotalsIncludingCutCells() throws Exception {
        var fields = List.of(REGION, CITY, dimension("s0", "类别"), dimension("s1", "渠道"), SUM);
        var result = new QueryResult(fields, List.of(List.of("东", "宁", "A", "网", 2L),
                List.of("东", "杭", "A", "店", 3L)), true, 2, List.of(
                new PivotTotals(0, true, false, List.of(List.of("A", "网", 10L), List.of("A", "店", 30L),
                        List.of("B", "店", 12L))),
                new PivotTotals(2, false, false, List.of(List.of("东", "宁", 2L), List.of("东", "杭", 3L))),
                new PivotTotals(1, true, true, List.of(List.of("东", "A", "网", 7L), List.of("东", "A", "店", 13L))),
                new PivotTotals(1, false, false, List.of(List.of("东", 32L))),
                new PivotTotals(0, false, false, List.of(List.of(52L)))), null, null);
        var file = FILES.write(chart(ChartType.PIVOT, "{}"), result, FETCHED, List.of());
        assertThat(file.rowCount()).isEqualTo(2);
        assertThat(file.columnCount()).isEqualTo(6);
        try (var workbook = new XSSFWorkbook(new ByteArrayInputStream(file.content()))) {
            var sheet = workbook.getSheetAt(0);
            assertThat(sheet.getMergedRegions()).extracting(CellRangeAddress::formatAsString)
                    .containsExactlyInAnyOrder("A1:B1", "A2:B2", "C1:D1", "F1:F2", "A4:A5", "A6:B6", "A7:B7");
            assertThat(sheet.getRow(0).getCell(5).getStringCellValue()).isEqualTo("总计");
            assertThat(sheet.getRow(2).getCell(2).getStringCellValue()).isEqualTo("金额（求和）");
            assertThat(sheet.getRow(2).getCell(2).getCellStyle().getFont().getBold()).isTrue();
            assertThat(sheet.getRow(3).getCell(3)).isNull();
            assertThat(sheet.getRow(4).getCell(3).getNumericCellValue()).isEqualTo(3);
            assertThat(sheet.getRow(4).getCell(3).getCellStyle().getFont().getBold()).isFalse();
            assertThat(sheet.getRow(4).getCell(5).getCellStyle().getFont().getBold()).isTrue();
            assertThat(sheet.getRow(5).getCell(0).getStringCellValue()).isEqualTo("东 小计");
            assertThat(sheet.getRow(5).getCell(2).getNumericCellValue()).isEqualTo(7);
            assertThat(sheet.getRow(5).getCell(4).getStringCellValue()).isEqualTo("未返回");
            assertThat(sheet.getRow(5).getCell(5).getNumericCellValue()).isEqualTo(32);
            assertThat(sheet.getRow(6).getCell(5).getNumericCellValue()).isEqualTo(52);
            assertThat(sheet.getRow(9).getCell(0).getStringCellValue()).isEqualTo("只包含前 2 个组合；小计和总计按全部数据计算");
        }
    }

    @Test
    void rowsOnlyPivotMergesOverNestedSubtotals() throws Exception {
        var fields = List.of(REGION, CITY, dimension("d2", "店"), SUM);
        var result = new QueryResult(fields, List.of(Arrays.asList("东", null, "甲", 12L)), false, 5, List.of(
                new PivotTotals(2, false, false, List.of(Arrays.asList("东", null, 12L))),
                new PivotTotals(1, false, false, List.of(List.of("东", 12L)))), null, null);
        var file = FILES.write(chart(ChartType.PIVOT, "{}"), result, FETCHED, List.of());
        try (var workbook = new XSSFWorkbook(new ByteArrayInputStream(file.content()))) {
            var sheet = workbook.getSheetAt(0);
            assertThat(sheet.getMergedRegions()).extracting(CellRangeAddress::formatAsString)
                    .containsExactlyInAnyOrder("A2:A3", "B3:C3", "A4:C4");
            assertThat(sheet.getRow(1).getCell(1).getStringCellValue()).isEqualTo("—");
            assertThat(sheet.getRow(2).getCell(1).getStringCellValue()).isEqualTo("— 小计");
        }
    }

    @Test
    void hiddenColumnTotalsStillDefineAllColumnsWithEachMeasureRepeated() throws Exception {
        var count = new ResultColumn("m1", ColumnKind.MEASURE, 4L, "客户", DataType.INTEGER,
                Aggregation.COUNT_DISTINCT, null);
        var fields = List.of(REGION, dimension("s0", "渠道"), SUM, count);
        var result = new QueryResult(fields, List.of(List.of("东", "网", 8L, 1L)), true, 1, List.of(
                new PivotTotals(0, true, false, List.of(List.of("店", 4L, 1L), List.of("网", 8L, 1L)))),
                null, null);
        var snapshot = chart(ChartType.PIVOT, """
                {"options":{"showColumnTotals":false,"showRowTotals":false}}
                """);
        var file = FILES.write(snapshot, result, FETCHED, List.of());
        assertThat(file.columnCount()).isEqualTo(5);
        try (var workbook = new XSSFWorkbook(new ByteArrayInputStream(file.content()))) {
            var sheet = workbook.getSheetAt(0);
            assertThat(sheet.getMergedRegions()).extracting(CellRangeAddress::formatAsString)
                    .containsExactlyInAnyOrder("B1:C1", "D1:E1");
            assertThat(sheet.getRow(1).getCell(4).getStringCellValue()).isEqualTo("客户（去重计数）");
            assertThat(sheet.getRow(2).getCell(1)).isNull();
            assertThat(sheet.getRow(2).getCell(3).getNumericCellValue()).isEqualTo(8);
            assertThat((Object) sheet.getRow(3)).isNull();
        }
    }

    @Test
    void emptyResultsHaveOneHeaderAndAReason() {
        for (boolean cut : List.of(true, false)) {
            var result = new QueryResult(List.of(REGION, SUM), List.of(), cut, 1, List.of(), null, null);
            var sheet = ChartTable.sheet(chart(ChartType.PIVOT, "{}"), result, FETCHED.atZone(ZoneId.of("UTC")), List.of());
            assertThat(sheet.rowCount()).isOne();
            assertThat(sheet.cells()).extracting(c -> c.value()).containsExactly("地区", "金额（求和）");
            assertThat(sheet.footerLines().getLast()).isEqualTo(cut ? "行数上限太小，一行都没有取全" : "没有数据");
        }
    }
}
