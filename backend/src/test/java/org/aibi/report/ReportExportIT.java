package org.aibi.report;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.net.URLDecoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.aibi.common.security.Role;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.export.ExcelExporter;
import org.aibi.report.render.ReportSlots;
import org.aibi.report.template.TemplateParser;
import org.aibi.report.template.Templates;
import org.aibi.report.template.Templates.Sample;
import org.aibi.support.ApiClient;
import org.apache.poi.ss.usermodel.BorderStyle;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.usermodel.PageMargin;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@code POST /api/reports/{id}/export} over real HTTP (PRD US-93, US-95, US-97, CR-008 §6.3, §7.2): the file is read
 * back and compared with what {@code render} answers, and a request that gets no file leaves no audit row.
 */
@ExtendWith(OutputCaptureExtension.class)
class ReportExportIT extends SalesReportHttp {

    private static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    private static final Duration TIMEOUT = Duration.ofSeconds(60);

    @Autowired
    ReportSlots slots;

    static List<Sample> pageSamples() {
        return Templates.implementedSamples("valid").stream().filter(s -> s.expect().has("page")).toList();
    }

    @ParameterizedTest
    @MethodSource("pageSamples")
    void thePreviewPublishedPageAndFileHaveTheExpectedPrintSettings(Sample sample) throws Exception {
        JsonNode template = remapSample(sample.template(),
                Map.of(1L, sales(DatabaseKind.POSTGRESQL), 2L, regions(DatabaseKind.POSTGRESQL)));
        JsonNode page = sample.expect().get("page");
        assertThat(json(admin.send(preview(template, Map.of())), 200).get("page")).isEqualTo(page);
        long report = createPublished(template);
        ApiClient viewer = loginAs(insertUser(Role.VIEWER));
        JsonNode result = json(viewer.send(post(report, "render", Map.of())), 200);
        assertThat(result.get("page")).isEqualTo(page);
        assertThat(result.get("rowCount")).isEqualTo(sample.expect().get("rowCount"));
        assertThat(result.get("columnCount")).isEqualTo(sample.expect().get("columnCount"));
        assertThat(result.toString()).doesNotContain("template", "sources", "datasetId", "fieldId", "expression");
        XSSFSheet sheet = sheet(export(viewer, report, Map.of()));
        assertThat(sheet.isPrintGridlines()).isEqualTo(page.get("gridLines").asBoolean());
        assertThat(sheet.getPrintSetup().getLandscape()).isEqualTo(page.get("orientation").asString().equals("LANDSCAPE"));
        assertThat((int) sheet.getPrintSetup().getPaperSize()).isEqualTo(
                Map.of("A3", 8, "A4", 9, "A5", 11, "LETTER", 1).get(page.get("paper").asString()));
        page.get("margins").forEachEntry((edge, mm) ->
                assertThat(sheet.getMargin(PageMargin.valueOf(edge.toUpperCase(Locale.ROOT))) * 25.4)
                        .isCloseTo(mm.asDouble(), within(1e-9)));
        JsonNode header = page.get("headerRows");
        assertThat(sheet.getRepeatingRows()).isEqualTo(header == null ? null
                : CellRangeAddress.valueOf(header.get("from") + ":" + header.get("to")));
        for (JsonNode cell : result.get("cells")) {
            int row = cell.get("row").asInt();
            int column = cell.get("column").asInt();
            JsonNode expected = sample.expect().path("styles").get(TemplateParser.cellName(row, column));
            if (expected != null) {
                ObjectNode style = (ObjectNode) result.get("styles").get(cell.get("style").asInt()).deepCopy();
                style.remove("dataType");
                assertThat(style).isEqualTo(expected);
            }
        }
    }

    @Test
    void eachQuarterCityAndMergedRegionUsesItsStyleInBothOutputs() throws Exception {
        ObjectNode raw = sample("style-crosstab-every-copy.json").template();
        raw.get("cells").forEach(c -> {
            if (c.get("id").asString().equals("c-a3")) {
                ((ObjectNode) c).putObject("style").put("fontSize", 14).put("italic", true);
            }
        });
        long report = createPublished(remapSample(raw, sales(DatabaseKind.POSTGRESQL)));
        JsonNode rendered = json(admin.send(post(report, "render", Map.of())), 200);
        XSSFSheet sheet = sheet(export(admin, report, Map.of()));
        int regions = 0;
        int amounts = 0;
        int headers = 0;
        for (JsonNode c : rendered.get("cells")) {
            int row = c.get("row").asInt();
            int column = c.get("column").asInt();
            JsonNode style = rendered.get("styles").get(c.get("style").asInt());
            var actual = sheet.getRow(row - 1).getCell(column - 1).getCellStyle();
            if (row == 2) {
                headers++;
                assertThat(style.get("bold").asBoolean()).isTrue();
                assertThat(actual.getFont().getBold()).isTrue();
                assertThat(actual.getFillForegroundColorColor().getARGBHex()).isEqualTo("FFD9E1F2");
                assertThat(actual.getBorderBottom()).isEqualTo(BorderStyle.THIN);
            } else if (row > 2 && row < 24 && column == 1) {
                regions++;
                assertThat(c.get("rowSpan").asInt()).isGreaterThan(1);
                assertThat(style.get("fontSize").asInt()).isEqualTo(14);
                assertThat(style.get("italic").asBoolean()).isTrue();
                assertThat(actual.getFont().getItalic()).isTrue();
                assertThat(actual.getFont().getFontHeightInPoints()).isEqualTo((short) 14);
            } else if (row > 2 && row < 24 && column >= 3 && column <= 10) {
                if (style.has("italic")) {
                    assertThat(actual.getFillForegroundColorColor().getARGBHex()).isEqualTo("FFF2F2F2");
                } else {
                    amounts++;
                    assertThat(style.get("color").asString()).isEqualTo("#1F4E79");
                    assertThat(actual.getFont().getXSSFColor().getARGBHex()).isEqualTo("FF1F4E79");
                }
            }
        }
        assertThat(headers).isEqualTo(11);
        assertThat(regions).isEqualTo(5);
        assertThat(amounts).isEqualTo((24 - 3 - regions) * 8);
    }

    @Test
    void theTitleBottomBorderIsRepeatedOnlyByTheFile() throws Exception {
        JsonNode template = remapSample(sample("page-header-below-title.json").template(), sales(DatabaseKind.POSTGRESQL));
        ((ObjectNode) template.at("/cells/0")).putObject("style").putObject("borders")
                .putObject("bottom").put("style", "THICK");
        long report = createPublished(template);
        JsonNode result = json(admin.send(post(report, "render", Map.of())), 200);
        assertThat(result.at("/page/gridLines").asBoolean()).isFalse();
        int style = result.at("/cells/1/style").asInt();
        assertThat(result.get("styles").get(style).has("borders")).isFalse();
        XSSFSheet sheet = sheet(export(admin, report, Map.of()));
        assertThat(sheet.getRepeatingRows()).isEqualTo(CellRangeAddress.valueOf("2:2"));
        assertThat(sheet.getRow(1).getCell(0).getCellStyle().getBorderTop()).isEqualTo(BorderStyle.THICK);
    }

    @Test
    void tenRowsBeforeTheFirstBlockStillRepeat() throws Exception {
        ObjectNode raw = sample("page-auto-header-block-from-first-row.json").template();
        raw.put("rowCount", 12);
        raw.get("cells").forEach(c -> ((ObjectNode) c).put("row", c.get("row").asInt() + 10));
        JsonNode template = remapSample(raw, Map.of(2L, regions(DatabaseKind.POSTGRESQL)));
        assertThat(json(admin.send(preview(template, Map.of())), 200).at("/page/headerRows"))
                .isEqualTo(Templates.json("{'from':1,'to':10}"));
    }

    @Test
    void createUpdateAndPreviewReportBothPageAndStyleProblems() throws Exception {
        ObjectNode raw = sample("style-fonts-fill-borders.json").template();
        String name = uniqueName();
        long report = json(admin.send(create(name, raw)), 201).get("id").asLong();
        raw.putObject("page").put("orientation", "90deg");
        ((ObjectNode) raw.at("/cells/0/style/borders/top")).put("color", "#000000;display:none");
        for (HttpRequest.Builder request : List.of(create(uniqueName(), raw), update(report, name, raw, 0),
                preview(raw, Map.of()))) {
            JsonNode errors = assertError(admin.send(request), 422, "REPORT_INVALID").at("/details/problems");
            assertThat(errors).extracting(e -> e.get("path").asString())
                    .containsExactly("page.orientation", "cells[0].style.borders.top.color");
            assertThat(errors).allSatisfy(e -> assertThat(e.get("reason").asString()).isEqualTo("INVALID_STRUCTURE"));
        }
    }

    // ---- the file ------------------------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void theFileHoldsWhatThePageShowsOnAllThreeDatabases(DatabaseKind kind) throws Exception {
        SalesDataset sales = sales(kind);
        long orders = createPublished(remapSample(sample("t1-group-detail-subtotal.json").template(), sales));
        ApiClient viewer = loginAs(insertUser(Role.VIEWER));

        JsonNode rendered = json(viewer.send(post(orders, "render", Map.of())), 200);
        assertThat(rendered.get("rowCount").asInt()).isEqualTo(150);
        assertThat(rendered.get("page")).isEqualTo(JSON.readTree("""
                {"paper":"A4","orientation":"LANDSCAPE","margins":{"top":10,"right":10,"bottom":15,"left":10},
                 "headerRows":{"from":1,"to":2},"gridLines":true}"""));
        XSSFSheet sheet = sheet(export(viewer, orders, Map.of()));
        assertSameAsRendered(sheet, rendered);
        // The group cells: 43, 41, 51 and 8 order lines (CR-008 §3.5).
        assertThat(sheet.getMergedRegions()).filteredOn(region -> region.getFirstColumn() == 0
                && region.getLastColumn() == 0).extracting(region -> region.getLastRow() - region.getFirstRow() + 1)
                .containsExactlyInAnyOrder(43, 41, 51, 8);
        assertThat(sheet.getRow(149).getCell(4).getNumericCellValue()).isEqualTo(103974.7);

        // MySQL and MariaDB return averages with 30 decimals (ADR-007): numbers all the same, not texts.
        long averages = createPublished(averageByCity(sales));
        XSSFSheet averageSheet = sheet(export(viewer, averages, Map.of()));
        assertSameAsRendered(averageSheet, json(viewer.send(post(averages, "render", Map.of())), 200));
        List<Double> values = new ArrayList<>();
        for (int row = 0; averageSheet.getRow(row) != null; row++) {
            XSSFCell cell = averageSheet.getRow(row).getCell(1);
            assertThat(cell.getCellType()).as("average in row %d", row + 1).isEqualTo(CellType.NUMERIC);
            values.add(cell.getNumericCellValue());
        }
        // Subtotal / order lines of each city.
        assertThat(values).hasSize(4);
        for (double expected : new double[] {29638.8 / 43, 23104.3 / 41, 39595.2 / 51, 11636.4 / 8}) {
            assertThat(values).anySatisfy(value -> assertThat(value).isCloseTo(expected, within(1e-7)));
        }
    }

    /** The sample T2 with widths and formats set: down and right at once, the file as a reader opens it. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void aCrosstabKeepsItsMergesWidthsAndFormatsInTheFile(DatabaseKind kind) throws Exception {
        ObjectNode template = (ObjectNode) remapSample(sample("t2-crosstab.json").template(), sales(kind));
        template.putArray("columnWidths").add(JSON.readTree("{\"column\":1,\"width\":140}"))
                .add(JSON.readTree("{\"column\":3,\"width\":90}"));
        for (JsonNode cell : template.get("cells")) {
            String style = switch (cell.get("id").asString()) {
                case "c-a1" -> "{\"align\":\"CENTER\"}";
                case "c-c3" -> "{\"numberFormat\":{\"type\":\"PERCENT\",\"decimals\":1}}";
                case "c-d5" -> "{\"numberFormat\":{\"type\":\"DECIMAL\",\"decimals\":2,\"grouping\":true}}";
                default -> null;
            };
            if (style != null) {
                ((ObjectNode) cell).set("style", JSON.readTree(style));
            }
        }
        long report = createPublished(template);
        ApiClient viewer = loginAs(insertUser(Role.VIEWER));

        JsonNode rendered = json(viewer.send(post(report, "render", Map.of())), 200);
        XSSFSheet sheet = sheet(export(viewer, report, Map.of()));

        // Values, places and merged regions.
        assertSameAsRendered(sheet, rendered);
        assertThat(sheet.getMergedRegions()).extracting(CellRangeAddress::formatAsString).contains("A1:K1");
        assertThat(sheet.getMergedRegions()).filteredOn(region -> region.getFirstRow() > 0
                && region.getFirstRow() < rendered.get("rowCount").asInt()).isNotEmpty()
                .allSatisfy(region -> assertThat(region.getFirstColumn()).isZero())
                .allSatisfy(region -> assertThat(region.getLastColumn()).isZero());
        XSSFCell total = sheet.getRow(23).getCell(10);
        assertThat(total.getNumericCellValue()).isEqualTo(7802233.5);

        // Column C of the template is the 8 quarters.
        for (int column = 0; column < 11; column++) {
            int expected = column == 0 ? width(140) : column >= 2 && column <= 9 ? width(90)
                    : ExcelExporter.DEFAULT_COLUMN_WIDTH;
            assertThat(sheet.getColumnWidth(column)).as("width of column %d", column + 1).isEqualTo(expected);
        }

        DataFormatter formatter = new DataFormatter(Locale.ROOT);
        assertThat(total.getCellStyle().getDataFormatString()).isEqualTo("#,##0.00");
        assertThat(formatter.formatCellValue(total)).isEqualTo("7,802,233.50");
        // A percentage stays the number it is, only shown a hundred times as large.
        XSSFCell percent = sheet.getRow(2).getCell(2);
        assertThat(percent.getCellStyle().getDataFormatString()).isEqualTo("0.0%");
        assertThat(formatter.formatCellValue(percent)).isEqualTo(
                BigDecimal.valueOf(percent.getNumericCellValue()).movePointRight(2).setScale(1).toPlainString() + "%");
        assertThat(sheet.getRow(0).getCell(0).getCellStyle().getAlignment()).isEqualTo(HorizontalAlignment.CENTER);
    }

    /** June minus one month is all of May, with the 31st, and the same in all three places (#584). */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void aWholeMonthShiftedByAMonthIsWholeInPreviewPageAndFile(DatabaseKind kind) throws Exception {
        SalesDataset sales = sales(kind);
        long orderDate = sales.fieldsByColumn().get("order_date");
        Map<String, Object> shifted = paidAndUnpaid(sales, Map.of("fieldId", orderDate, "operator", "BETWEEN",
                "parameterId", "p-days", "dateOffset", Map.of("unit", "MONTH", "amount", -1)));
        Map<String, Object> may = paidAndUnpaid(sales, Map.of("fieldId", orderDate, "operator", "BETWEEN",
                "values", List.of("2026-05-01", "2026-05-31")));
        Map<String, Object> june = Map.of("p-days", List.of("2026-06-01", "2026-06-30"));
        long report = createPublished(shifted);
        ApiClient viewer = loginAs(insertUser(Role.VIEWER));

        JsonNode expected = json(admin.send(preview(may, Map.of())), 200).get("cells");
        JsonNode rendered = json(viewer.send(post(report, "render", june)), 200);
        assertThat(rendered.get("cells")).isEqualTo(expected);
        assertThat(json(admin.send(preview(shifted, june)), 200).get("cells")).isEqualTo(expected);

        XSSFSheet sheet = sheet(export(viewer, report, june));
        assertSameAsRendered(sheet, rendered);
        assertThat(sheet.getRow(0).getCell(0).getStringCellValue()).isEqualTo("否");
        assertThat(sheet.getRow(1).getCell(0).getStringCellValue()).isEqualTo("是");
        assertThat(sheet.getRow(1).getCell(1).getLocalDateTimeCellValue().toLocalDate()).hasToString("2026-05-31");
    }

    /** Per value of "已付款" the last order date and the amount. */
    private static Map<String, Object> paidAndUnpaid(SalesDataset sales, Map<String, Object> filter) {
        Map<String, Long> fields = sales.fieldsByColumn();
        return Map.of("templateVersion", 1, "rowCount", 1, "columnCount", 3,
                "parameters", List.of(Map.of("id", "p-days", "name", "日期", "type", "DATE_RANGE")),
                "sources", List.of(Map.of("id", "s1", "name", "订单", "datasetId", sales.datasetId(),
                        "filters", List.of(filter))),
                "cells", List.of(
                        Map.of("id", "c-a1", "row", 1, "column", 1, "expand", "DOWN", "content",
                                Map.of("type", "GROUP", "sourceId", "s1", "fieldId", fields.get("is_paid"))),
                        Map.of("id", "c-b1", "row", 1, "column", 2, "content", Map.of("type", "AGGREGATE",
                                "sourceId", "s1", "fieldId", fields.get("order_date"), "aggregation", "MAX")),
                        Map.of("id", "c-c1", "row", 1, "column", 3, "content", Map.of("type", "AGGREGATE",
                                "sourceId", "s1", "fieldId", fields.get("amount"), "aggregation", "SUM"))));
    }

    /** As ExcelExporter sets it, from pixels to 1/256 of a character. */
    private static int width(int pixels) {
        return (int) Math.round(pixels * 36.57);
    }

    private static Map<String, Object> averageByCity(SalesDataset sales) {
        Map<String, Long> fields = sales.fieldsByColumn();
        return Map.of("templateVersion", 1, "rowCount", 1, "columnCount", 2,
                "sources", List.of(Map.of("id", "s1", "name", "订单", "datasetId", sales.datasetId(), "filters",
                        List.of(Map.of("fieldId", fields.get("region"), "operator", "EQ", "values", List.of("华东")),
                                Map.of("fieldId", fields.get("order_date"), "operator", "BETWEEN", "values",
                                        List.of("2026-06-01", "2026-06-30"))))),
                "cells", List.of(
                        Map.of("id", "c-a1", "row", 1, "column", 1, "expand", "DOWN", "content",
                                Map.of("type", "GROUP", "sourceId", "s1", "fieldId", fields.get("city"))),
                        Map.of("id", "c-b1", "row", 1, "column", 2, "content", Map.of("type", "AGGREGATE",
                                "sourceId", "s1", "fieldId", fields.get("amount"), "aggregation", "AVG"))));
    }

    /** Every cell of the page is at the same place with the same value and type, and the file has no others. */
    private static void assertSameAsRendered(XSSFSheet sheet, JsonNode rendered) {
        Set<String> merges = new TreeSet<>();
        int cells = 0;
        for (JsonNode expected : rendered.get("cells")) {
            int row = expected.get("row").asInt();
            int column = expected.get("column").asInt();
            XSSFCell actual = sheet.getRow(row - 1).getCell(column - 1);
            JsonNode value = expected.get("value");
            String place = row + ":" + column;
            switch (rendered.at("/styles/" + expected.get("style").asInt() + "/dataType").asString()) {
                case String ignored when value.isNull() ->
                        assertThat(actual.getCellType()).as(place).isEqualTo(CellType.BLANK);
                case "INTEGER", "DECIMAL" -> {
                    assertThat(actual.getCellType()).as(place).isEqualTo(CellType.NUMERIC);
                    assertThat(actual.getNumericCellValue()).as(place).isEqualTo(Double.parseDouble(value.asString()));
                }
                // Excel has no format for quarters: a text.
                case String type when type.equals("DATE") && rendered.at(
                        "/styles/" + expected.get("style").asInt() + "/timeGrain").asString("").equals("QUARTER") -> {
                    LocalDate start = LocalDate.parse(value.asString());
                    assertThat(actual.getStringCellValue()).as(place)
                            .isEqualTo(start.getYear() + " Q" + (start.getMonthValue() / 3 + 1));
                }
                // The text that the page shows, not Excel's own TRUE.
                case "BOOLEAN" -> {
                    assertThat(actual.getCellType()).as(place).isEqualTo(CellType.STRING);
                    assertThat(actual.getStringCellValue()).as(place).isEqualTo(value.booleanValue() ? "是" : "否");
                }
                case "DATE" -> assertThat(actual.getLocalDateTimeCellValue().toLocalDate()).as(place)
                        .hasToString(value.asString());
                default -> {
                    assertThat(actual.getCellType()).as(place).isEqualTo(CellType.STRING);
                    assertThat(actual.getStringCellValue()).as(place).isEqualTo(value.asString());
                }
            }
            int rowSpan = expected.has("rowSpan") ? expected.get("rowSpan").asInt() : 1;
            int columnSpan = expected.has("columnSpan") ? expected.get("columnSpan").asInt() : 1;
            if (rowSpan > 1 || columnSpan > 1) {
                merges.add(row + ":" + column + "-" + (row + rowSpan - 1) + ":" + (column + columnSpan - 1));
            }
            cells++;
        }
        int rowCount = rendered.get("rowCount").asInt();
        int written = 0;
        for (int row = 0; row < rowCount; row++) {
            written += sheet.getRow(row) == null ? 0 : sheet.getRow(row).getPhysicalNumberOfCells();
        }
        assertThat(written).isEqualTo(cells);
        int width = rendered.get("columnCount").asInt();
        if (width > 1) {
            merges.add((rowCount + 2) + ":1-" + (rowCount + 2) + ":" + width);
        }
        assertThat(new TreeSet<>(sheet.getMergedRegions().stream().map(region -> (region.getFirstRow() + 1) + ":"
                + (region.getFirstColumn() + 1) + "-" + (region.getLastRow() + 1) + ":" + (region.getLastColumn() + 1))
                .toList())).isEqualTo(merges);
        // One empty row, then the query time, which is that of this request and not of the page.
        assertThat((Object) sheet.getRow(rowCount)).isNull();
        String queryTime = sheet.getRow(rowCount + 1).getCell(0).getStringCellValue();
        assertThat(queryTime).matches(
                "取数时间：\\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d（Asia/Shanghai，UTC\\+08:00）");
        // The time is in the zone it names, not only labelled so.
        assertThat(LocalDateTime.parse(queryTime.substring(5, 24).replace(' ', 'T')).toInstant(ZoneOffset.ofHours(8)))
                .isCloseTo(Instant.now(), within(5, ChronoUnit.MINUTES));
        assertThat(sheet.getLastRowNum()).isEqualTo(rowCount + 1);
    }

    // ---- parameters, the headers and the audit row -----------------------------------------------------

    @Test
    void aViewerExportsWithParametersAndTheAuditRowNamesThemWithoutTheirValues(CapturedOutput output)
            throws Exception {
        SalesDataset sales = sales(DatabaseKind.POSTGRESQL);
        long report = createPublished(parameterized(sales));
        String name = jdbc.sql("SELECT name FROM report WHERE id = ?").param(report).query(String.class).single();
        long viewerId = insertUser(Role.VIEWER);
        ApiClient viewer = loginAs(viewerId);
        long rowsBefore = state().auditRows();
        int logStart = output.getAll().length();
        Map<String, Object> parameters = Map.of("p-region", "华北", "p-text", "=1+1", "p-empty", List.of());

        HttpResponse<byte[]> response = export(viewer, report, parameters);

        assertThat(response.headers().firstValue("Content-Type")).contains(XLSX);
        assertThat(response.headers().allValues("Cache-Control")).containsExactly("no-store");
        assertThat(response.headers().firstValue("Content-Length")).contains(Integer.toString(response.body().length));
        assertThat(response.headers().firstValue("Content-Disposition"))
                .contains("attachment; filename=\"" + name + ".xlsx\"; filename*=UTF-8''" + name + ".xlsx");
        JsonNode rendered = json(viewer.send(post(report, "render", parameters)), 200);
        XSSFSheet sheet = sheet(response);
        assertSameAsRendered(sheet, rendered);
        assertThat(sheet.getSheetName()).isEqualTo(name);
        // The user's text stays a text that Excel does not calculate.
        XSSFCell text = sheet.getRow(0).getCell(0);
        assertThat(text.getStringCellValue()).isEqualTo("=1+1 华北");
        assertThat(text.getCellStyle().getQuotePrefixed()).isTrue();
        assertThat(sheet.getRow(0).getCell(1).getNumericCellValue()).isPositive();

        assertThat(state().auditRows()).isEqualTo(rowsBefore + 1);
        Map<String, Object> row = auditRow(response);
        assertThat(row).containsEntry("action", "REPORT_EXPORTED").containsEntry("actor_id", viewerId)
                .containsEntry("actor_role", "VIEWER").containsEntry("target_type", "REPORT")
                .containsEntry("target_id", report).containsEntry("target_name", name);
        // "月份" has a default, "空" has no value; ascending.
        assertThat(JSON.readTree(row.get("details").toString())).isEqualTo(JSON.valueToTree(Map.of("rowCount", 1,
                "columnCount", 2, "cellCount", 2, "parameterNames", List.of("区域", "文字", "月份"),
                "fileBytes", response.body().length)));
        assertThat(row.toString()).doesNotContain("华北", "=1+1", "2026-06");
        assertThat(output.getAll().substring(logStart)).contains("entry=REPORT_EXPORT", "report exported id=" + report)
                .doesNotContain("华北", "=1+1");
    }

    /** One row: a text with two parameters, and a sum filtered by region and month. */
    private static Map<String, Object> parameterized(SalesDataset sales) {
        Map<String, Long> fields = sales.fieldsByColumn();
        return Map.of("templateVersion", 1, "rowCount", 1, "columnCount", 2,
                "parameters", List.of(
                        Map.of("id", "p-text", "name", "文字", "type", "SINGLE_SELECT", "valueType", "STRING"),
                        Map.of("id", "p-region", "name", "区域", "type", "SINGLE_SELECT", "valueType", "STRING"),
                        Map.of("id", "p-month", "name", "月份", "type", "MONTH",
                                "defaultValue", Map.of("mode", "FIXED", "value", "2026-06")),
                        Map.of("id", "p-empty", "name", "空", "type", "MULTI_SELECT", "valueType", "STRING")),
                "sources", List.of(Map.of("id", "s1", "name", "订单", "datasetId", sales.datasetId(), "filters",
                        List.of(Map.of("fieldId", fields.get("region"), "operator", "EQ", "parameterId", "p-region"),
                                Map.of("fieldId", fields.get("order_date"), "operator", "BETWEEN",
                                        "parameterId", "p-month")))),
                "cells", List.of(
                        Map.of("id", "c-a1", "row", 1, "column", 1, "content", Map.of("type", "TEXT", "text", "",
                                "parts", List.of(Map.of("type", "PARAMETER", "parameterId", "p-text"),
                                        Map.of("type", "LITERAL", "text", " "),
                                        Map.of("type", "PARAMETER", "parameterId", "p-region")))),
                        Map.of("id", "c-b1", "row", 1, "column", 2, "content", Map.of("type", "AGGREGATE",
                                "sourceId", "s1", "fieldId", fields.get("amount"), "aggregation", "SUM"))));
    }

    @Test
    void anUnsafeNameCannotAddHeadersOrBreakTheFileName() throws Exception {
        long report = createPublished(textOnly(sales(DatabaseKind.POSTGRESQL)));
        String name = jdbc.sql("SELECT name FROM report WHERE id = ?").param(report).query(String.class).single();
        Map<String, String> fileNames = new LinkedHashMap<>();
        fileNames.put("季度\"报表\"; a/b\\c", "季度 报表   a b c.xlsx");
        fileNames.put("报表\r\nX-Injected: yes\r\n\r\nbody", "报表  X-Injected: yes    body.xlsx");
        fileNames.put("/\\;\"\r\n", "report.xlsx");
        try {
            for (Map.Entry<String, String> fileName : fileNames.entrySet()) {
                jdbc.sql("UPDATE report SET name = ? WHERE id = ?").params(fileName.getKey(), report).update();

                HttpResponse<byte[]> response = export(admin, report, Map.of());

                String header = response.headers().firstValue("Content-Disposition").orElseThrow();
                assertThat(header).matches("attachment; filename=\"[^\"\\\\;/]+\\.xlsx\"; filename\\*=UTF-8''[^\"; ]+");
                assertThat(URLDecoder.decode(header.substring(header.indexOf("''") + 2), StandardCharsets.UTF_8))
                        .isEqualTo(fileName.getValue());
                assertThat(response.headers().firstValue("X-Injected")).isEmpty();
                assertThat(sheet(response).getRow(0).getCell(0).getStringCellValue()).isEqualTo("ok");
            }
        } finally {
            // cleanUp finds it by its name.
            jdbc.sql("UPDATE report SET name = ? WHERE id = ?").params(name, report).update();
        }
    }

    // ---- who ------------------------------------------------------------------------------------------

    @Test
    void whoMayExportIsWhoMayView() throws Exception {
        SalesDataset sales = sales(DatabaseKind.POSTGRESQL);
        long ownerId = insertUser(Role.EDITOR);
        insertGrant(sales.datasourceId(), ownerId);
        ApiClient owner = loginAs(ownerId);
        ApiClient otherEditor = loginAs(insertUser(Role.EDITOR));
        ApiClient viewer = loginAs(insertUser(Role.VIEWER));
        long report = json(owner.send(create(uniqueName(), textOnly(sales))), 201).get("id").asLong();

        assertNoFile(new ApiClient(port).withCsrf(), report, Map.of(), 401, "UNAUTHENTICATED");
        assertNoFile(new ApiClient(port), report, Map.of(), 403, "CSRF_INVALID");
        assertNoFile(admin, MISSING, Map.of(), 404, "NOT_FOUND");
        assertNoFile(viewer, report, Map.of(), 403, "RESOURCE_NOT_VISIBLE");
        assertNoFile(otherEditor, report, Map.of(), 403, "RESOURCE_NOT_VISIBLE");
        for (ApiClient allowed : List.of(owner, admin)) {
            assertThat(sheet(export(allowed, report, Map.of())).getRow(0).getCell(0).getStringCellValue())
                    .isEqualTo("ok");
        }
        // The source has no cell, but its grant counts.
        revokeGrants(ownerId);
        assertNoFile(owner, report, Map.of(), 403, "DATASOURCE_NOT_GRANTED");

        publish(report);
        for (ApiClient allowed : List.of(viewer, otherEditor, owner, admin)) {
            assertThat(sheet(export(allowed, report, Map.of())).getRow(0).getCell(0).getStringCellValue())
                    .isEqualTo("ok");
        }
    }

    // ---- no file, no audit row --------------------------------------------------------------------------

    @Test
    void aBadRequestGetsJsonEvenFromAClientThatOnlyAcceptsTheFile() throws Exception {
        long report = createPublished(parameterized(sales(DatabaseKind.POSTGRESQL)));

        JsonNode unknown = assertNoFile(admin, report, Map.of("p-unknown", "x"), 400, "VALIDATION_FAILED");
        assertThat(unknown.at("/fieldErrors/0/field").asString()).isEqualTo("parameters.p-unknown");
        assertRefused(admin, request("/api/reports/" + report + "/export").header("Accept", XLSX)
                .POST(HttpRequest.BodyPublishers.ofString("[]")), 400, "BAD_REQUEST");
        assertRefused(admin, request("/api/reports/" + report + "/export").setHeader("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofString("{}")), 415, "UNSUPPORTED_MEDIA_TYPE");
    }

    @Test
    void returns503WhileTheSlotsAreFullAndRecovers() throws Exception {
        SalesDataset sales = sales(DatabaseKind.POSTGRESQL);
        long report = createPublished(averageByCity(sales));

        try (var first = slots.acquire(List.of(sales.datasourceId()));
             var second = slots.acquire(List.of(sales.datasourceId()))) {
            assertNoFile(admin, report, Map.of(), 503, "QUERY_BUSY");
        }

        // More often than there are slots: each export gives its own back.
        for (int i = 0; i < 5; i++) {
            export(admin, report, Map.of());
        }
    }

    @Test
    void aTextTooLongForExcelIs422OnlyForTheExportAndItsPlaceIsShownToWhoMaySeeIt() throws Exception {
        SalesDataset sales = sales(DatabaseKind.POSTGRESQL);
        ObjectNode template = (ObjectNode) JSON.readTree(JSON.writeValueAsString(textOnly(sales)));
        template.put("rowCount", 3).put("columnCount", 2);
        template.set("parameters", JSON.readTree(
                "[{\"id\":\"p1\",\"name\":\"城市\",\"type\":\"MULTI_SELECT\",\"valueType\":\"STRING\"}]"));
        template.withArray("/cells").add(JSON.readTree("""
                {"id":"c-b3","row":3,"column":2,"content":{"type":"TEXT","text":"",
                 "parts":[{"type":"PARAMETER","parameterId":"p1"}]}}"""));
        long report = createPublished(template);
        long ownerId = insertUser(Role.EDITOR);
        jdbc.sql("UPDATE report SET owner_id = ? WHERE id = ?").params(ownerId, report).update();
        ApiClient owner = loginAs(ownerId);
        ApiClient viewer = loginAs(insertUser(Role.VIEWER));
        List<String> values = new ArrayList<>();
        for (int i = 0; i < 33; i++) {
            values.add((char) ('A' + i) + "z".repeat(999));
        }
        Map<String, Object> tooLong = Map.of("p1", values);

        assertThat(json(viewer.send(post(report, "render", tooLong)), 200).at("/cells/1/value").asString())
                .hasSizeGreaterThan(32_767);
        for (ApiClient masked : List.of(viewer, owner)) {
            JsonNode error = assertNoFile(masked, report, tooLong, 422, "REPORT_TOO_LARGE");
            assertThat(error.get("message").asString()).isEqualTo("数据太多，请缩小参数范围");
            assertThat(error.has("details")).isFalse();
        }
        insertGrant(sales.datasourceId(), ownerId);
        for (ApiClient privileged : List.of(owner, admin)) {
            JsonNode error = assertNoFile(privileged, report, tooLong, 422, "REPORT_TOO_LARGE");
            assertThat(error.get("message").asString()).contains("第 3 行第 2 列").doesNotContain("zzz");
            assertThat(error.get("details")).isEqualTo(JSON.readTree(
                    "{\"limit\":\"CELL_TEXT_LENGTH\",\"max\":32767,\"row\":3,\"column\":2}"));
        }
    }

    @Test
    void queryErrorsAndLimitsAreThoseOfTheViewAndMaskedAlike() throws Exception {
        SalesDataset sales = sales(DatabaseKind.POSTGRESQL);
        ApiClient viewer = loginAs(insertUser(Role.VIEWER));

        // 10,952 orders, QUERY_ROWS allows 10,000.
        long tooMany = createPublished(Map.of("templateVersion", 1, "rowCount", 1, "columnCount", 1,
                "sources", List.of(Map.of("id", "s1", "name", "订单", "datasetId", sales.datasetId())),
                "cells", List.of(Map.of("id", "c1", "row", 1, "column", 1, "expand", "DOWN", "content",
                        Map.of("type", "DETAIL", "sourceId", "s1",
                                "fieldId", sales.fieldsByColumn().get("order_id"), "sorts",
                                List.of(Map.of("fieldId", sales.fieldsByColumn().get("order_id"), "direction",
                                        "ASC")))))));
        assertThat(assertNoFile(admin, tooMany, Map.of(), 422, "REPORT_TOO_LARGE").at("/details/limit").asString())
                .isEqualTo("QUERY_ROWS");
        JsonNode masked = assertNoFile(viewer, tooMany, Map.of(), 422, "REPORT_TOO_LARGE");
        assertThat(masked.get("message").asString()).isEqualTo("数据太多，请缩小参数范围");
        assertThat(masked.has("details")).isFalse();

        long broken = createPublished(averageByCity(sales));
        jdbc.sql("UPDATE dataset SET source_table = 'no_such_table' WHERE id = ?").param(sales.datasetId()).update();
        assertThat(assertNoFile(admin, broken, Map.of(), 502, "QUERY_FAILED").at("/details/dbCode").asString())
                .isEqualTo("42P01");
        JsonNode maskedFailure = assertNoFile(viewer, broken, Map.of(), 502, "QUERY_FAILED");
        assertThat(maskedFailure.get("message").asString()).isEqualTo("报表取数失败，请联系报表所有者");
        assertThat(maskedFailure.has("details")).isFalse();
    }

    @Test
    void withoutItsAuditRowThereIsNoFile() throws Exception {
        long report = createPublished(textOnly(sales(DatabaseKind.POSTGRESQL)));
        // NOT VALID: rows of earlier tests stay. cleanUp drops it.
        jdbc.sql("ALTER TABLE audit_log ADD CONSTRAINT ck_test_reject CHECK (action NOT LIKE 'REPORT%') NOT VALID")
                .update();

        assertNoFile(admin, report, Map.of(), 500, "INTERNAL_ERROR");
    }

    // ---- helpers ----------------------------------------------------------------------------------------

    /** The text {@code ok}, and a source that no cell uses. */
    private static Map<String, Object> textOnly(SalesDataset sales) {
        return Map.of("templateVersion", 1, "rowCount", 1, "columnCount", 1,
                "sources", List.of(Map.of("id", "s1", "name", "订单", "datasetId", sales.datasetId())),
                "cells", List.of(Map.of("id", "c1", "row", 1, "column", 1,
                        "content", Map.of("type", "TEXT", "text", "ok"))));
    }

    private long createPublished(Object template) throws Exception {
        long report = json(admin.send(create(uniqueName(), template)), 201).get("id").asLong();
        publish(report);
        return report;
    }

    private HttpRequest.Builder post(long report, String action, Map<String, ?> parameters) {
        return request("/api/reports/" + report + "/" + action).timeout(TIMEOUT)
                .POST(body(Map.of("parameters", parameters)));
    }

    private HttpRequest.Builder preview(Object template, Map<String, ?> parameters) {
        return request("/api/reports/preview").timeout(TIMEOUT)
                .POST(body(Map.of("template", template, "parameters", parameters)));
    }

    private HttpResponse<byte[]> export(ApiClient client, long report, Map<String, ?> parameters) throws Exception {
        HttpResponse<byte[]> response = client.send(post(report, "export", parameters).header("Accept", XLSX),
                HttpResponse.BodyHandlers.ofByteArray());
        assertThat(response.statusCode()).as(() -> new String(response.body(), StandardCharsets.UTF_8)).isEqualTo(200);
        assertThat(auditRow(response)).containsEntry("action", "REPORT_EXPORTED");
        return response;
    }

    /** The error as JSON, and neither an audit row nor any other change. */
    private JsonNode assertNoFile(ApiClient client, long report, Map<String, ?> parameters, int status, String code)
            throws Exception {
        return assertRefused(client, post(report, "export", parameters).header("Accept", XLSX), status, code);
    }

    private Map<String, Object> auditRow(HttpResponse<?> response) {
        return jdbc.sql("SELECT * FROM audit_log WHERE request_id = ?")
                .param(response.headers().firstValue("X-Request-Id").orElseThrow()).query().singleRow();
    }

    private static XSSFSheet sheet(HttpResponse<byte[]> response) throws Exception {
        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(response.body()))) {
            assertThat(workbook.getNumberOfSheets()).isOne();
            return workbook.getSheetAt(0);
        }
    }
}
