package org.aibi.report;

import static org.aibi.report.SampleExpectations.assertMatches;
import static org.aibi.report.SampleExpectations.cells;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.aibi.common.security.Role;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.report.formula.RandomFormulas;
import org.aibi.report.formula.RandomFormulas.Report;
import org.aibi.report.template.Templates;
import org.aibi.report.template.Templates.Feature;
import org.aibi.report.template.Templates.Sample;
import org.aibi.support.SamplePg;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** Reports with formulas over HTTP on PostgreSQL, MySQL and MariaDB (CR-008 §5.5, 架构 §2.15.11). */
class ReportFormulaIT extends SalesReportHttp {

    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    private static final String TABLE = "t591_orders";
    private static final int RANDOM_REPORTS = 400;

    /** Not as doubles, which have fewer digits than a large number with 8 decimal places. */
    private static final JsonMapper EXACT = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();

    // ---- the samples ---------------------------------------------------------------------------------

    static Stream<Arguments> samplesWithFormulas() {
        return Templates.implementedSamples("valid").stream()
                .filter(sample -> sample.requires().contains(Feature.FORMULA))
                .flatMap(sample -> Stream.of(DatabaseKind.values()).map(kind -> Arguments.of(sample, kind)));
    }

    @Test
    void thereAreSamplesWithFormulas() {
        assertThat(samplesWithFormulas()).hasSizeGreaterThanOrEqualTo(10 * 3);
    }

    /** The preview, the saved report and the file; T3 and T4 among them. */
    @ParameterizedTest
    @MethodSource("samplesWithFormulas")
    void samplesWithFormulasShowWhatTheyExpect(Sample sample, DatabaseKind kind) throws Exception {
        JsonNode template = remapSample(sample.template(), Map.of(1L, sales(kind), 2L, regions(kind)));

        JsonNode previewed = json(admin.send(preview(template)), 200);

        assertMatches(sample, previewed);
        long report = json(admin.send(create(uniqueName(), template)), 201).get("id").asLong();
        JsonNode rendered = json(admin.send(render(report)), 200);
        for (String part : List.of("cells", "styles", "notices")) {
            assertThat(rendered.get(part)).as(part).isEqualTo(previewed.get(part));
        }
        assertFileHasNumbers(report, rendered);
    }

    /** Every number of the page is a number in the file, not a text and no formula of Excel. */
    private void assertFileHasNumbers(long report, JsonNode rendered) throws Exception {
        HttpResponse<byte[]> response = admin.send(export(report), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(response.statusCode()).isEqualTo(200);
        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(response.body()))) {
            XSSFSheet sheet = workbook.getSheetAt(0);
            int numbers = 0;
            for (JsonNode cell : rendered.get("cells")) {
                XSSFCell exported = sheet.getRow(cell.get("row").asInt() - 1).getCell(cell.get("column").asInt() - 1);
                String type = rendered.at("/styles/" + cell.get("style").asInt() + "/dataType").asString();
                if (cell.get("value").isNumber()) {
                    assertThat(exported.getCellType()).as(exported.getReference()).isEqualTo(CellType.NUMERIC);
                    assertThat(exported.getNumericCellValue()).as(exported.getReference())
                            .isEqualTo(cell.get("value").asDouble());
                    numbers += type.equals("DECIMAL") ? 1 : 0;
                } else if (type.equals("STRING") && !cell.get("value").asString("").isEmpty()) {
                    assertThat(exported.getCellType()).as(exported.getReference()).isEqualTo(CellType.STRING);
                    assertThat(exported.getStringCellValue()).isEqualTo(cell.get("value").asString());
                }
            }
            assertThat(numbers).isPositive();
        }
    }

    /** What the README of the samples only notes, as it goes by the order of the rows. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void runningAndPreviousStartAgainInEachCity(DatabaseKind kind) throws Exception {
        JsonNode result = json(admin.send(preview(
                remapSample(sample("formula-detail-rows.json").template(), sales(kind)))), 200);

        Map<String, String> cells = cells(result);
        int first = result.get("cells").valueStream().filter(cell -> cell.get("value").asString("").equals("上海"))
                .findFirst().orElseThrow().get("row").asInt();
        assertThat(cells).containsEntry("F" + first, null).containsEntry("F" + (first + 1), "2598")
                .containsEntry("G" + first, "2598").containsEntry("G" + (first + 1), "7784");
        assertThat(cells).containsEntry("H" + first, "本地").containsValues("外地", "未填城市");
    }

    // ---- random formulas -----------------------------------------------------------------------------

    /** CR-008 §5.5.4: what can be saved gives on each database what the raw rows say. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void randomFormulasGiveWhatTheRawRowsSay(DatabaseKind kind) throws Exception {
        List<Object[]> rows = RandomFormulas.rows(591);
        try {
            createTable(kind, rows);
            SalesDataset dataset = insertTable(insertDatasource(kind), TABLE, "order_id INTEGER 订单号",
                    "order_date DATE 订单日期", "region STRING 区域", "city STRING 城市", "customer_name STRING 客户",
                    "quantity INTEGER 数量", "amount DECIMAL 金额");
            Random random = new Random(591);
            Map<String, Integer> totals = new TreeMap<>();
            int values = 0;
            for (int i = 0; i < RANDOM_REPORTS; i++) {
                Report report = RandomFormulas.report(random, i);
                HttpResponse<String> response = admin.send(preview(remapSample(report.template(), dataset)));
                assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
                JsonNode result = EXACT.readTree(response.body());
                Map<String, List<String>> expected = RandomFormulas.expected(report, rows);
                assertThat(report.copies(result)).as("report %d: %s", i, report).isEqualTo(expected);
                RandomFormulas.compareTotals(report, rows, totals);
                values += expected.values().stream().mapToInt(List::size).sum();
            }
            System.out.printf("ReportFormulaIT: %s %,d values; totals compared: %s%n", kind, values, totals);
            assertThat(values).isGreaterThan(RANDOM_REPORTS * 50);
            assertThat(totals).containsOnlyKeys("RUNNING", "RUNNING of a formula", "SUM", "SUM of a formula", "nested SUM");
        } finally {
            execute(kind, "DROP TABLE IF EXISTS sample." + TABLE);
        }
    }

    private static void createTable(DatabaseKind kind, List<Object[]> rows) throws SQLException {
        execute(kind, "CREATE TABLE sample." + TABLE + " (order_id bigint, order_date date, region varchar(10), "
                + "city varchar(10), customer_name varchar(10), quantity int, amount decimal(12,2))");
        if (kind == DatabaseKind.POSTGRESQL) {
            execute(kind, "GRANT SELECT ON sample." + TABLE + " TO " + SamplePg.READER);
        }
        try (Connection connection = superuser(kind); PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO sample." + TABLE + " VALUES (?, ?, ?, ?, ?, ?, ?)")) {
            for (Object[] row : rows) {
                int parameter = 1;
                for (int column : new int[] {RandomFormulas.ID, RandomFormulas.DAY, RandomFormulas.REGION,
                        RandomFormulas.CITY, RandomFormulas.CUSTOMER, RandomFormulas.QUANTITY, RandomFormulas.AMOUNT}) {
                    insert.setObject(parameter++, row[column]);
                }
                insert.addBatch();
            }
            insert.executeBatch();
        }
    }

    // ---- problems and texts --------------------------------------------------------------------------

    /** The total of the amounts in A1, and formulas in B1, C1, ... */
    private static ObjectNode total(SalesDataset sales, String... formulas) {
        ObjectNode template = (ObjectNode) JSON.readTree("""
                {"templateVersion":1,"rowCount":1,"columnCount":%d,"sources":[{"id":"s","name":"订单","datasetId":%d}],
                 "cells":[{"id":"sum","row":1,"column":1,"content":{"type":"AGGREGATE","sourceId":"s","fieldId":%d,
                  "aggregation":"SUM"}}]}""".formatted(formulas.length + 1, sales.datasetId(), sales.field("amount")));
        for (int i = 0; i < formulas.length; i++) {
            ((ArrayNode) template.get("cells")).addObject().put("id", "f" + i).put("row", 1).put("column", i + 2)
                    .putObject("content").put("type", "FORMULA").put("expression", formulas[i]);
        }
        return template;
    }

    @Test
    void aNumberThatIsTooLargeIsTheOwnersProblem() throws Exception {
        String large = "1" + "0".repeat(33);
        ObjectNode template = total(sales(DatabaseKind.POSTGRESQL), "1", "{sum}" + (" * " + large).repeat(10));

        JsonNode error = assertError(admin.send(preview(template)), 422, "REPORT_DATA_INVALID");

        assertThat(error.get("message").asString()).isEqualTo("C1 的公式结果太大，请检查公式");
        assertThat(error.get("details")).isEqualTo(JSON.readTree("{\"reason\":\"FORMULA_OVERFLOW\",\"cellId\":\"f1\"}"));
        long report = json(admin.send(create(uniqueName(), template)), 201).get("id").asLong();
        publish(report);
        JsonNode masked = assertError(loginAs(insertUser(Role.VIEWER)).send(render(report)), 422, "REPORT_DATA_INVALID");
        assertThat(masked.get("message").asString()).isEqualTo("报表需要所有者处理");
        assertThat(masked.has("details")).isFalse();
    }

    /** A text that looks like a formula of Excel stays a text; a boolean is written as on the page. */
    @Test
    void textsAndBooleansOfFormulasInTheFile() throws Exception {
        ObjectNode template = total(sales(DatabaseKind.POSTGRESQL), "IF({sum} > 0, \"=1+1\", \"\")", "{sum} > 0",
                "1 / 3", "{sum} / 0");
        long report = json(admin.send(create(uniqueName(), template)), 201).get("id").asLong();

        JsonNode rendered = json(admin.send(render(report)), 200);
        assertThat(rendered.get("cells").valueStream().skip(1).map(cell -> cell.get("value").toString()))
                .containsExactly("\"=1+1\"", "true", "0.33333333", "null");
        assertThat(rendered.get("cells").valueStream().skip(1)
                .map(cell -> rendered.at("/styles/" + cell.get("style").asInt() + "/dataType").asString()))
                .containsExactly("STRING", "BOOLEAN", "DECIMAL", "DECIMAL");
        HttpResponse<byte[]> response = admin.send(export(report), HttpResponse.BodyHandlers.ofByteArray());
        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(response.body()))) {
            List<XSSFCell> cells = IntStream.rangeClosed(1, 4).mapToObj(workbook.getSheetAt(0).getRow(0)::getCell).toList();
            assertThat(cells.get(0).getCellType()).isEqualTo(CellType.STRING);
            assertThat(cells.get(0).getStringCellValue()).isEqualTo("=1+1");
            assertThat(cells.get(0).getCellStyle().getQuotePrefixed()).isTrue();
            assertThat(cells.get(1).getStringCellValue()).isEqualTo("是");
            assertThat(cells.get(2).getNumericCellValue()).isEqualTo(0.33333333);
            assertThat(cells.get(3) == null || cells.get(3).getCellType() == CellType.BLANK).isTrue();
        }
    }

    // ---- requests ------------------------------------------------------------------------------------

    private HttpRequest.Builder preview(Object template) {
        return request("/api/reports/preview").timeout(TIMEOUT)
                .POST(body(Map.of("template", template, "parameters", Map.of())));
    }

    private HttpRequest.Builder render(long report) {
        return request("/api/reports/" + report + "/render").timeout(TIMEOUT).POST(body(Map.of()));
    }

    private HttpRequest.Builder export(long report) {
        return request("/api/reports/" + report + "/export").timeout(TIMEOUT).header("Accept", XLSX).POST(body(Map.of()));
    }
}
