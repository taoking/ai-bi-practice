package org.aibi.dashboard;

import static org.aibi.support.PublicSamples.publicChart;
import static org.aibi.support.PublicSamples.publicDashboard;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.TestcontainersConfig;
import org.aibi.chart.api.ChartFile;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.datasource.SampleMariaDb;
import org.aibi.datasource.metadata.MetadataSyncService;
import org.aibi.support.ApiClient;
import org.aibi.support.SampleMysql;
import org.aibi.support.SamplePg;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Cross filtering over HTTP (PRD US-64, CR-006 §3.4, §3.5, 架构 §2.6.6): results on PostgreSQL, MySQL and MariaDB against
 * {@code sample-data/expected/expected.json}, "view SQL" for the same request, saving the configuration, {@code stale}
 * when the chart's owner changes it, dashboards stored before v1.3, and everything a VIEWER must not get by sending.
 * The dashboard and its charts belong to different EDITORs.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfig.class)
class DashboardCrossFilterIT {

    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();
    private static final JsonNode EXPECTED = JSON.readTree(
            Path.of("..", "sample-data", "expected", "expected.json").toFile()).get("sales_orders");
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String USER_PASSWORD = "Pass-word-1";

    enum Db {
        PG, MYSQL, MARIADB
    }

    record Dataset(long id, Map<String, Long> fields) {

        long field(String column) {
            return fields.get(column);
        }
    }

    private static Dataset pgOrders;
    private static Dataset mysqlOrders;
    private static Dataset pgProducts;

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    PasswordEncoder passwords;

    @Autowired
    CredentialCipher cipher;

    @Autowired
    MetadataSyncService sync;

    ApiClient admin;
    ApiClient chartOwner;
    ApiClient dashboardOwner;
    ApiClient viewer;

    @BeforeEach
    void setUp() throws Exception {
        admin = login(TestcontainersConfig.ADMIN_USERNAME, TestcontainersConfig.ADMIN_PASSWORD);
        chartOwner = login(createUser("EDITOR"), USER_PASSWORD);
        dashboardOwner = login(createUser("EDITOR"), USER_PASSWORD);
        viewer = login(createUser("VIEWER"), USER_PASSWORD);
        if (pgOrders == null) {
            long pg = saveDatasource("POSTGRESQL", SamplePg.host(), SamplePg.port(), SamplePg.READER,
                    SamplePg.READER_PASSWORD);
            long mysql = saveDatasource("MYSQL", SampleMysql.host(), SampleMysql.port(), SampleMysql.READER,
                    SampleMysql.READER_PASSWORD);
            sync.sync(pg);
            sync.sync(mysql);
            pgOrders = createDataset(pg, "sales_orders");
            mysqlOrders = createDataset(mysql, "sales_orders");
            pgProducts = createDataset(pg, "products");
        }
    }

    // ---- results -------------------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(Db.class)
    void aClickFiltersTheOtherChartsLikeTheExpectedData(Db db) throws Exception {
        Dataset orders = switch (db) {
            case PG -> pgOrders;
            case MYSQL -> mysqlOrders;
            case MARIADB -> {
                var maria = SampleMariaDb.reader();
                long source = saveDatasource("MARIADB", maria.host(), maria.port(), maria.username(), maria.password());
                sync.sync(source);
                yield createDataset(source, "sales_orders");
            }
        };
        long region = orders.field("region");
        long month = orders.field("order_date");
        long byRegion = createChart(bar(orders, field(region)));
        long byMonth = createChart(chart("LINE", orders, "dimensions", List.of(field(month, "MONTH")),
                "series", List.of(field(region))));
        long byChannel = createChart(chart("PIE", orders, "dimensions", List.of(field(orders.field("channel")))));
        long byWeek = createChart(chart("TABLE", orders, "mode", "AGGREGATE",
                "dimensions", List.of(field(orders.field("order_time"), "WEEK"), field(orders.field("is_paid")))));
        long totals = createChart(chart("TABLE", orders, "mode", "AGGREGATE", "dimensions", List.of()));
        long pivot = createChart(chart("PIVOT", orders, "dimensions", List.of(field(region)),
                "series", List.of(field(orders.field("is_paid")))));
        long dashboard = createDashboard(List.of(
                enabled(byRegion, List.of(field(region))),
                enabled(byMonth, List.of(field(region), field(month, "MONTH"))),
                enabled(byChannel, List.of(field(orders.field("channel")))),
                enabled(byWeek, List.of(field(orders.field("order_time"), "WEEK"), field(orders.field("is_paid")))),
                item(totals), item(pivot)), List.of(Map.of("id", "f-region", "name", "区域", "type", "SELECT",
                        "datasetId", orders.id(), "fieldId", region)));

        // A plain value.
        Map<String, Object> east = click(byRegion, selection(region, "华东"));
        JsonNode eastExpected = expected("by_region", "region", "华东");
        assertTotals(data(dashboard, totals, east), eastExpected);
        // The other source is filtered too; the clicked chart itself is asked for without the click.
        assertThat(sumOfOrders(data(dashboard, byMonth, east), 2)).isEqualTo(eastExpected.get("orders").asLong());
        assertThat(data(dashboard, byRegion).get("rows")).hasSize(5);

        // All levels of a pivot table are computed from the filtered rows.
        JsonNode pivoted = data(dashboard, pivot, east);
        assertThat(sumOfOrders(pivoted, 2)).isEqualTo(eastExpected.get("orders").asLong());
        JsonNode grandTotal = null;
        for (JsonNode level : pivoted.get("totals")) {
            if (level.get("rowDimensionCount").asInt() == 0 && !level.get("bySeries").asBoolean()) {
                grandTotal = level.get("rows").get(0);
            }
        }
        assertThat(grandTotal).isNotNull();
        assertThat(grandTotal.get(0).asLong()).isEqualTo(eastExpected.get("orders").asLong());

        // A null, a month of a DATE and a week of a DATETIME.
        assertTotals(data(dashboard, totals, click(byChannel, selection(orders.field("channel"), null))),
                expected("by_channel", "channel", null));
        assertTotals(data(dashboard, totals, click(byMonth, selection(month, "MONTH", "2026-03-01"))),
                expected("by_month", "month", "2026-03-01"));
        assertTotals(data(dashboard, totals,
                click(byWeek, selection(orders.field("order_time"), "WEEK", "2025-12-29"))),
                expected("by_week", "week", "2025-12-29"));

        // Every condition is ANDed: two selections of one source = two sources = a source and a filter.
        Map<String, Object> march = click(byMonth, selection(month, "MONTH", "2026-03-01"));
        JsonNode both = data(dashboard, totals,
                click(byMonth, selection(month, "MONTH", "2026-03-01"), selection(region, "华东")));
        assertThat(both.at("/rows/0/0").asLong()).isPositive()
                .isLessThan(expected("by_month", "month", "2026-03-01").get("orders").asLong());
        assertThat(data(dashboard, totals, east, march).get("rows")).isEqualTo(both.get("rows"));
        Map<String, Object> filterAndClick = Map.of("crossFilters", List.of(march),
                "filterValues", List.of(Map.of("filterId", "f-region", "values", List.of("华东"))));
        assertThat(ok(viewer.send(post(path(dashboard, totals, "data"), filterAndClick))).get("rows"))
                .isEqualTo(both.get("rows"));

        assertExport(dashboard, totals, filterAndClick, both, orders.id(), List.of("f-region"), List.of(byMonth), 0);

        // "View SQL" shows the same conditions, for every statement of a pivot table.
        JsonNode sql = ok(dashboardOwner.send(post(path(dashboard, totals, "sql"), filterAndClick)));
        assertThat(sql.get("params")).isEqualTo(JSON.readTree("""
                [{"index": 1, "type": "STRING", "value": "华东"}, {"index": 2, "type": "DATE", "value": "2026-03-01"},
                 {"index": 3, "type": "DATE", "value": "2026-03-31"}]"""));
        JsonNode pivotSql = ok(dashboardOwner.send(post(path(dashboard, pivot, "sql"),
                Map.of("crossFilters", List.of(east)))));
        List<JsonNode> statements = new ArrayList<>(List.of(pivotSql));
        pivotSql.get("additionalStatements").forEach(statements::add);
        assertThat(statements).hasSizeGreaterThan(1)
                .allSatisfy(s -> assertThat(s.at("/params/0/value").asString()).isEqualTo("华东"));
    }

    // ---- what a VIEWER must not get (CR-006 §3.5) ----------------------------------------------

    @Test
    void aViewerCannotFilterByAnythingTheOwnerDidNotOpen() throws Exception {
        long region = pgOrders.field("region");
        long source = createChart(bar(pgOrders, field(region)));
        long target = createChart(chart("TABLE", pgOrders, "mode", "AGGREGATE", "dimensions", List.of()));
        long excluded = createChart(chart("TABLE", pgOrders, "mode", "AGGREGATE", "dimensions", List.of()));
        long notEnabled = createChart(bar(pgOrders, field(region)));
        long elsewhere = createChart(bar(pgOrders, field(region)));
        long products = createChart(Map.of("specVersion", 1, "chartType", "KPI", "datasetId", pgProducts.id(),
                "measures", List.of(Map.of("fieldId", pgProducts.field("product_code"), "aggregation", "COUNT"))));
        createDashboard(List.of(enabled(elsewhere, List.of(field(region)))), List.of());
        Map<String, Object> sourceItem = item(source);
        sourceItem.put("crossFilter", Map.of("fields", List.of(field(region)), "excludedChartIds", List.of(excluded)));
        long dashboard = createDashboard(List.of(sourceItem, item(target), item(excluded), item(notEnabled),
                item(products)), List.of());

        // Refused: a source of another dashboard, a missing one, a field not opened, a grain not opened, a wrong value.
        Map<String, Object> valid = click(source, selection(region, "华东"));
        assertRefused(dashboard, target, "crossFilters[0].sourceChartId", "NOT_FOUND",
                click(elsewhere, selection(region, "华东")));
        assertRefused(dashboard, target, "crossFilters[1].sourceChartId", "NOT_FOUND",
                valid, click(999_999_999L, selection(region, "华东")));
        assertRefused(dashboard, target, "crossFilters[1].sourceChartId", "DUPLICATE", valid, valid);
        assertRefused(dashboard, source, "crossFilters[0].sourceChartId", "INVALID_VALUE", valid);
        assertRefused(dashboard, target, "crossFilters[0].selections[0].fieldId", "NOT_FOUND",
                click(source, selection(pgOrders.field("city"), "上海")));
        assertRefused(dashboard, target, "crossFilters[0].selections[1].fieldId", "NOT_FOUND",
                click(source, selection(region, "华东"), selection(pgOrders.field("order_date"), "DAY", "2026-01-01")));
        assertRefused(dashboard, target, "crossFilters[0].selections[1].fieldId", "DUPLICATE",
                click(source, selection(region, "华东"), selection(region, "华北")));
        for (Object wrong : List.of(5, true, "字".repeat(1001), List.of("华东"), Map.of("a", 1))) {
            assertRefused(dashboard, target, "crossFilters[0].selections[0].value", "TYPE_MISMATCH",
                    click(source, selection(region, wrong)));
        }
        assertRefused(dashboard, target, "crossFilters[0].selections[0].value", null,
                click(source, field(region)));

        // Ignored, with the unfiltered result: not enabled, target excluded, other dataset.
        JsonNode all = data(dashboard, target);
        assertThat(all.get("ignoredCrossFilterChartIds")).isEmpty();
        assertIgnored(dashboard, target, all, click(notEnabled, selection(region, "华东")));
        assertIgnored(dashboard, excluded, all, valid);
        assertIgnored(dashboard, products, data(dashboard, products), valid);
        // One ignored source does not switch off the others.
        JsonNode mixed = data(dashboard, target, click(notEnabled, selection(region, "华北")), valid);
        assertThat(mixed.get("ignoredCrossFilterChartIds")).isEqualTo(JSON.readTree("[" + notEnabled + "]"));
        assertTotals(mixed, expected("by_region", "region", "华东"));

        // "View SQL" stays closed for a VIEWER.
        assertThat(viewer.send(post(path(dashboard, target, "sql"), Map.of("crossFilters", List.of(valid))))
                .statusCode()).isEqualTo(403);
    }

    @Test
    void changingTheChartsDimensionsSuspendsTheCrossFilterUntilTheOwnerSavesTheNewOnes() throws Exception {
        long region = pgOrders.field("region");
        long date = pgOrders.field("order_date");
        long city = pgOrders.field("city");
        Map<String, Object> original = chart("BAR", pgOrders, "dimensions", List.of(field(date, "MONTH")),
                "series", List.of(field(region)));
        original.put("measures", List.of(Map.of("fieldId", pgOrders.field("amount"), "aggregation", "SUM")));
        long source = createChart(original);
        long target = createChart(chart("TABLE", pgOrders, "mode", "AGGREGATE", "dimensions", List.of()));
        List<Map<String, Object>> fields = List.of(field(region), field(date, "MONTH"));
        long dashboard = createDashboard(List.of(enabled(source, fields), item(target)), List.of());
        Map<String, Object> oldField = click(source, selection(region, "华东"));
        Map<String, Object> newField = click(source, selection(city, "上海"));
        long version = version(dashboard);
        assertThat(stale(dashboard)).isFalse();

        // Swapped channels, another measure, a filter and a title: nothing the owner confirmed has changed.
        Map<String, Object> harmless = new LinkedHashMap<>(original);
        harmless.put("dimensions", List.of(field(region)));
        harmless.put("series", List.of(field(date, "MONTH")));
        harmless.put("measures", List.of(Map.of("fieldId", pgOrders.field("quantity"), "aggregation", "SUM")));
        harmless.put("filters", List.of(Map.of("fieldId", city, "operator", "EQ", "values", List.of("上海"))));
        updateChart(source, harmless);
        assertThat(stale(dashboard)).isFalse();
        // The source's own filter does not limit the target (CR-006 §3.5).
        assertTotals(data(dashboard, target, oldField), expected("by_region", "region", "华东"));

        // Another field, one more, one less, another grain, another chart type.
        JsonNode all = data(dashboard, target);
        List<Map<String, Object>> changes = new ArrayList<>();
        for (List<List<Map<String, Object>>> channels : List.of(
                List.of(List.of(field(date, "MONTH")), List.of(field(city))),
                List.of(List.of(field(date, "MONTH")), List.<Map<String, Object>>of()),
                List.of(List.of(field(date, "YEAR")), List.of(field(region))))) {
            Map<String, Object> change = new LinkedHashMap<>(original);
            change.put("dimensions", channels.get(0));
            change.put("series", channels.get(1));
            changes.add(change);
        }
        changes.add(chart("TABLE", pgOrders, "mode", "AGGREGATE",
                "dimensions", List.of(field(region), field(date, "MONTH"), field(city))));
        changes.add(chart("PIVOT", pgOrders, "dimensions", List.of(field(date, "MONTH")),
                "series", List.of(field(region))));
        for (Map<String, Object> change : changes) {
            updateChart(source, change);
            assertThat(stale(dashboard)).as("%s", change).isTrue();
            assertIgnored(dashboard, target, all, oldField);
            assertIgnored(dashboard, target, all, newField);
        }

        // The dashboard's owner can still save the rest of the layout; the fields stay as they were.
        updateChart(source, changes.getFirst());
        JsonNode before = ok(dashboardOwner.send(get("/api/dashboards/" + dashboard)));
        JsonNode moved = JSON.readTree(before.get("layout").toString().replaceFirst("\"y\":0", "\"y\":9"));
        JsonNode saved = ok(save(dashboard, moved, version));
        assertThat(saved.at("/layout/0/y").asInt()).isEqualTo(9);
        assertThat(saved.at("/layout/0/crossFilter/stale").asBoolean()).isTrue();
        assertIgnored(dashboard, target, all, newField);

        assertExport(dashboard, target, Map.of("crossFilters", List.of(oldField)), all, pgOrders.id(),
                List.of(), List.of(), 1);

        // Saving what the chart offers now enables it again, for the new field only.
        Object current = List.of(enabled(source, List.of(field(city), field(date, "MONTH"))), item(target));
        assertThat(ok(save(dashboard, current, version + 1)).at("/layout/0/crossFilter/stale").asBoolean()).isFalse();
        assertThat(data(dashboard, target, newField).at("/rows/0/0").asLong())
                .isPositive().isLessThan(EXPECTED.at("/totals/orders").asLong());
        assertRefused(dashboard, target, "crossFilters[0].selections[0].fieldId", "NOT_FOUND", oldField);
        // The previous fields are no longer the stored ones.
        assertFieldError(save(dashboard, List.of(enabled(source, fields), item(target)), version + 2),
                "layout[0].crossFilter.fields", "INVALID_VALUE");
        assertThat(jdbc.sql("SELECT details->>'changedFields' FROM audit_log WHERE action = 'DASHBOARD_UPDATED'"
                + " AND target_id = ? ORDER BY id").param(dashboard).query(String.class).list())
                .containsExactly("[\"layout\"]", "[\"layout\"]");
    }

    // ---- saving --------------------------------------------------------------------------------

    @Test
    void savingChecksTheConfigurationAndNeverStoresStale() throws Exception {
        long region = pgOrders.field("region");
        long source = createChart(bar(pgOrders, field(region)));
        long other = createChart(bar(pgOrders, field(region)));
        long elsewhere = createChart(bar(pgOrders, field(region)));
        long pivot = createChart(chart("PIVOT", pgOrders, "dimensions", List.of(field(region)), "series", List.of()));
        long kpi = createChart(Map.of("specVersion", 1, "chartType", "KPI", "datasetId", pgOrders.id(),
                "measures", List.of(Map.of("fieldId", pgOrders.field("amount"), "aggregation", "SUM"))));
        String fieldsPath = "layout[0].crossFilter.fields";

        for (long notASource : List.of(pivot, kpi)) {
            assertFieldError(create(List.of(enabled(notASource, List.of(field(region))))), fieldsPath, "INVALID_VALUE");
        }
        assertFieldError(create(List.of(enabled(source, List.of(field(pgOrders.field("city")))))), fieldsPath,
                "INVALID_VALUE");
        assertFieldError(create(List.of(enabled(source, List.of(field(region), field(region))))), fieldsPath + "[1]",
                "DUPLICATE");
        assertFieldError(create(List.of(enabled(source, List.of()))), fieldsPath, "SIZE");
        for (Map.Entry<Long, String> excluded : Map.of(elsewhere, "NOT_FOUND", source, "INVALID_VALUE").entrySet()) {
            Map<String, Object> item = item(source);
            item.put("crossFilter", Map.of("fields", List.of(field(region)),
                    "excludedChartIds", List.of(other, excluded.getKey())));
            assertFieldError(create(List.of(item, item(other))), "layout[0].crossFilter.excludedChartIds[1]",
                    excluded.getValue());
        }

        Map<String, Object> item = item(source);
        item.put("crossFilter", Map.of("fields", List.of(field(region)), "excludedChartIds", List.of(other, other),
                "stale", true));
        JsonNode created = JSON.readTree(create(List.of(item, item(other))).body());
        String crossFilter = "\"fields\": [{\"fieldId\": " + region + "}], \"excludedChartIds\": [" + other + "]";
        assertThat(created.at("/layout/0/crossFilter")).isEqualTo(
                JSON.readTree("{" + crossFilter + ", \"stale\": false}"));
        assertThat(created.at("/layout/1/crossFilter").isNull()).isTrue();
        long id = created.get("id").asLong();
        assertThat(JSON.readTree(jdbc.sql("SELECT layout->0->>'crossFilter' FROM dashboard WHERE id = ?").param(id)
                .query(String.class).single())).isEqualTo(JSON.readTree("{" + crossFilter + "}"));

        // What the response says can be sent back; leaving the key out turns it off.
        JsonNode resaved = ok(save(id, created.get("layout"), 0));
        assertThat(resaved.get("layout")).isEqualTo(created.get("layout"));
        assertThat(ok(save(id, List.of(item(source), item(other)), 1)).at("/layout/0/crossFilter").isNull()).isTrue();
        assertThat(jdbc.sql("SELECT details->>'changedFields' FROM audit_log WHERE action = 'DASHBOARD_UPDATED'"
                + " AND target_id = ? ORDER BY id").param(id).query(String.class).list())
                .containsExactly("[]", "[\"layout\"]");
    }

    /** 数据模型 §5.2: no migration adds the key. */
    @Test
    void aLayoutStoredWithoutTheKeyReadsAsNotEnabled() throws Exception {
        long region = pgOrders.field("region");
        long source = createChart(bar(pgOrders, field(region)));
        long target = createChart(chart("TABLE", pgOrders, "mode", "AGGREGATE", "dimensions", List.of()));
        long dashboard = createDashboard(List.of(item(source), item(target)), List.of());
        jdbc.sql("""
                UPDATE dashboard SET layout = (SELECT jsonb_agg(item - 'crossFilter')
                                                 FROM jsonb_array_elements(layout) item) WHERE id = ?""")
                .param(dashboard).update();
        assertThat(jdbc.sql("SELECT layout::text FROM dashboard WHERE id = ?").param(dashboard).query(String.class)
                .single()).contains("chartId").doesNotContain("crossFilter");

        JsonNode read = ok(viewer.send(get("/api/dashboards/" + dashboard)));

        assertThat(read.get("layout")).hasSize(2).allSatisfy(item -> {
            assertThat(item.has("crossFilter")).isTrue();
            assertThat(item.get("crossFilter").isNull()).isTrue();
        });
        assertIgnored(dashboard, target, data(dashboard, target), click(source, selection(region, "华东")));
        // Saving it as it was is no change of the layout.
        ok(save(dashboard, read.get("layout"), read.get("version").asLong()));
        assertThat(jdbc.sql("SELECT details->>'changedFields' FROM audit_log WHERE action = 'DASHBOARD_UPDATED'"
                + " AND target_id = ?").param(dashboard).query(String.class).single()).isEqualTo("[]");
    }

    // ---- assertions ----------------------------------------------------------------------------

    /** The first row is orders, quantity and amount of {@link #chart}'s measures. */
    private void assertExport(long dashboard, long chart, Object body, JsonNode data, long dataset,
            List<String> filters, List<Long> sources, int ignored) throws Exception {
        HttpResponse<byte[]> response = viewer.send(post(path(dashboard, chart, "export"), body),
                HttpResponse.BodyHandlers.ofByteArray());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type")).contains(ChartFile.XLSX);
        assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");
        assertThat(response.headers().firstValue("Content-Disposition").orElseThrow())
                .contains("filename=", "filename*=UTF-8''", ".xlsx");
        try (var workbook = new XSSFWorkbook(new ByteArrayInputStream(response.body()))) {
            var sheet = workbook.getSheetAt(0);
            for (int c = 0; c < 3; c++) {
                assertThat(sheet.getRow(1).getCell(c).getNumericCellValue()).isEqualTo(data.at("/rows/0/" + c).asDouble());
            }
            assertThat(sheet.getRow(3).getCell(0).getStringCellValue()).startsWith("取数时间：");
            assertThat(sheet.getLastRowNum()).isEqualTo(ignored == 0 ? 3 : 4);
            if (ignored != 0) {
                assertThat(sheet.getRow(4).getCell(0).getStringCellValue())
                        .isEqualTo("有 " + ignored + " 个筛选或联动条件没有生效，仪表盘的配置可能已变化");
            }
        }
        String row = jdbc.sql("""
                SELECT to_jsonb(a)::text FROM audit_log a
                WHERE request_id = ? AND action = 'CHART_EXPORTED' AND target_type = 'CHART'
                    AND target_id = ? AND actor_role = 'VIEWER'
                """).params(response.headers().firstValue("X-Request-Id").orElseThrow(), chart).query(String.class).single();
        assertThat(row).doesNotContain("华东", "2026-03-01");
        String name = jdbc.sql("SELECT name FROM dashboard WHERE id = ?").param(dashboard).query(String.class).single();
        assertThat(JSON.readTree(row).get("details")).isEqualTo(JSON.readTree(JSON.writeValueAsString(Map.of(
                "chartType", "TABLE", "datasetId", dataset, "rowCount", 1, "columnCount", 3,
                "fileBytes", response.body().length, "truncated", false, "dashboardId", dashboard, "dashboardName", name,
                "filterIds", filters, "crossFilterChartIds", sources))));
    }

    private static void assertTotals(JsonNode result, JsonNode expected) {
        assertThat(result.get("rows")).hasSize(1);
        assertThat(result.at("/rows/0/0").asLong()).isEqualTo(expected.get("orders").asLong());
        assertThat(result.at("/rows/0/1").asLong()).isEqualTo(expected.get("quantity").asLong());
        assertThat(result.at("/rows/0/2").decimalValue())
                .isEqualByComparingTo(new BigDecimal(expected.get("amount").asString()));
    }

    private static long sumOfOrders(JsonNode result, int column) {
        long sum = 0;
        for (JsonNode row : result.get("rows")) {
            sum += row.get(column).asLong();
        }
        return sum;
    }

    /** All given sources are ignored and the rows are those of {@code unfiltered}. */
    @SafeVarargs
    private void assertIgnored(long dashboard, long chart, JsonNode unfiltered, Map<String, Object>... clicks)
            throws Exception {
        JsonNode result = data(dashboard, chart, clicks);
        assertThat(result.get("ignoredCrossFilterChartIds").values().stream().map(JsonNode::asLong).toList())
                .isEqualTo(Arrays.stream(clicks).map(c -> c.get("sourceChartId")).toList());
        assertThat(result.get("rows")).isEqualTo(unfiltered.get("rows"));
    }

    /** By the data endpoint for the VIEWER and by "view SQL" for the owner. */
    @SafeVarargs
    private void assertRefused(long dashboard, long chart, String field, String code, Map<String, Object>... clicks)
            throws Exception {
        Object body = Map.of("crossFilters", List.of(clicks));
        assertFieldError(viewer.send(post(path(dashboard, chart, "data"), body)), field, code);
        assertFieldError(dashboardOwner.send(post(path(dashboard, chart, "sql"), body)), field, code);
    }

    /** @param code {@code null}: any */
    private static void assertFieldError(HttpResponse<String> response, String field, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(400);
        JsonNode body = JSON.readTree(response.body());
        assertThat(body.get("code").asString()).isEqualTo("VALIDATION_FAILED");
        assertThat(body.get("fieldErrors")).as(response.body()).hasSize(1);
        assertThat(body.at("/fieldErrors/0/field").asString()).isEqualTo(field);
        if (code != null) {
            assertThat(body.at("/fieldErrors/0/code").asString()).isEqualTo(code);
        }
    }

    private static JsonNode expected(String section, String key, String value) {
        for (JsonNode row : EXPECTED.get(section)) {
            if (value == null ? row.get(key).isNull() : value.equals(row.get(key).asString())) {
                return row;
            }
        }
        throw new IllegalArgumentException("missing " + section + "/" + value);
    }

    private static JsonNode ok(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    // ---- requests ------------------------------------------------------------------------------

    @SafeVarargs
    private JsonNode data(long dashboard, long chart, Map<String, Object>... clicks) throws Exception {
        return ok(viewer.send(post(path(dashboard, chart, "data"), Map.of("crossFilters", List.of(clicks)))));
    }

    /** {@code stale} of the first card, as the VIEWER sees it. */
    private boolean stale(long dashboard) throws Exception {
        return ok(viewer.send(get("/api/dashboards/" + dashboard))).at("/layout/0/crossFilter/stale").booleanValue();
    }

    private static Map<String, Object> click(long source, Object... selections) {
        return Map.of("sourceChartId", source, "selections", List.of(selections));
    }

    private static Map<String, Object> selection(long field, Object value) {
        Map<String, Object> selection = new LinkedHashMap<>(field(field));
        selection.put("value", value);
        return selection;
    }

    private static Map<String, Object> selection(long field, String grain, Object value) {
        Map<String, Object> selection = new LinkedHashMap<>(field(field, grain));
        selection.put("value", value);
        return selection;
    }

    private static Map<String, Object> field(long id) {
        return Map.of("fieldId", id);
    }

    private static Map<String, Object> field(long id, String grain) {
        return Map.of("fieldId", id, "timeGrain", grain);
    }

    private static Map<String, Object> item(long chart) {
        return new LinkedHashMap<>(Map.of("chartId", chart, "x", 0, "y", 0, "w", 6, "h", 4));
    }

    private static Map<String, Object> enabled(long chart, List<Map<String, Object>> fields) {
        Map<String, Object> item = item(chart);
        item.put("crossFilter", Map.of("fields", fields));
        return item;
    }

    private static String path(long dashboard, long chart, String what) {
        return "/api/dashboards/" + dashboard + "/charts/" + chart + "/" + what;
    }

    // ---- fixtures ------------------------------------------------------------------------------

    private static Map<String, Object> bar(Dataset dataset, Map<String, Object> dimension) {
        return chart("BAR", dataset, "dimensions", List.of(dimension));
    }

    /**
     * Counts orders. Tables have the sums of quantity and amount too, pivot tables as well.
     *
     * @param properties names and values, on top of the common ones
     */
    private static Map<String, Object> chart(String type, Dataset orders, Object... properties) {
        List<Map<String, Object>> measures = new ArrayList<>(
                List.of(Map.of("fieldId", orders.field("order_id"), "aggregation", "COUNT")));
        if (type.equals("TABLE") || type.equals("PIVOT")) {
            measures.add(Map.of("fieldId", orders.field("quantity"), "aggregation", "SUM"));
            measures.add(Map.of("fieldId", orders.field("amount"), "aggregation", "SUM"));
        }
        Map<String, Object> spec = new LinkedHashMap<>(Map.of("specVersion", 1, "chartType", type,
                "datasetId", orders.id(), "measures", measures));
        for (int i = 0; i < properties.length; i += 2) {
            spec.put((String) properties[i], properties[i + 1]);
        }
        return spec;
    }

    /** For everybody: the charts are placed by the dashboard's owner and read by the VIEWER. */
    private long createChart(Map<String, Object> spec) throws Exception {
        return publicChart(chartOwner, created(chartOwner.send(post("/api/charts",
                Map.of("name", name(), "spec", spec))))).get("id").asLong();
    }

    /** Also renames the chart. */
    private void updateChart(long chart, Map<String, Object> spec) throws Exception {
        long version = ok(chartOwner.send(get("/api/charts/" + chart))).get("version").asLong();
        ok(chartOwner.send(put("/api/charts/" + chart, Map.of("name", name(), "spec", spec, "version", version))));
    }

    /** For everybody: the VIEWER reads it. */
    private long createDashboard(List<Map<String, Object>> layout, List<Map<String, Object>> filters)
            throws Exception {
        return publicDashboard(dashboardOwner, created(dashboardOwner.send(post("/api/dashboards",
                Map.of("name", name(), "layout", layout, "filters", filters))))).get("id").asLong();
    }

    private long version(long dashboard) throws Exception {
        return ok(dashboardOwner.send(get("/api/dashboards/" + dashboard))).get("version").asLong();
    }

    /** Only for its owner. */
    private HttpResponse<String> create(List<Map<String, Object>> layout) throws Exception {
        return dashboardOwner.send(post("/api/dashboards", Map.of("name", name(), "layout", layout)));
    }

    /** Keeps the name and has no filters. */
    private HttpResponse<String> save(long dashboard, Object layout, long version) throws Exception {
        String name = jdbc.sql("SELECT name FROM dashboard WHERE id = ?").param(dashboard).query(String.class).single();
        return dashboardOwner.send(put("/api/dashboards/" + dashboard,
                Map.of("name", name, "layout", layout, "filters", List.of(), "version", version)));
    }

    private Dataset createDataset(long datasource, String table) throws Exception {
        JsonNode dataset = created(admin.send(post("/api/datasets",
                Map.of("name", name(), "datasourceId", datasource, "schema", "sample", "table", table))));
        Map<String, Long> fields = new HashMap<>();
        dataset.get("fields").forEach(f -> fields.put(f.get("columnName").asString(), f.get("id").asLong()));
        return new Dataset(dataset.get("id").asLong(), fields);
    }

    private static JsonNode created(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return JSON.readTree(response.body());
    }

    private static String name() {
        return "t441-" + SEQUENCE.incrementAndGet();
    }

    private long saveDatasource(String type, String host, int dbPort, String username, String password) {
        return jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                VALUES (?, ?, ?, ?, 'sample', ?, ?, 'UTC', 'READ_ONLY', now(),
                        (SELECT id FROM app_user WHERE username = ?), now(), now())
                RETURNING id""")
                .params(name(), type, host, dbPort, username, cipher.encrypt(password),
                        TestcontainersConfig.ADMIN_USERNAME)
                .query(Long.class).single();
    }

    private String createUser(String role) {
        String username = "u441_" + role.toLowerCase() + "_" + SEQUENCE.incrementAndGet();
        jdbc.sql("""
                INSERT INTO app_user (username, display_name, role, enabled, password_hash, password_changed_at,
                                      created_at, updated_at)
                VALUES (?, ?, ?, true, ?, now(), now(), now())""")
                .params(username, username, role, passwords.encode(USER_PASSWORD)).update();
        return username;
    }

    private ApiClient login(String username, String password) throws Exception {
        ApiClient client = new ApiClient(port).withCsrf();
        HttpResponse<String> response = client.send(post("/api/auth/login",
                Map.of("username", username, "password", password))
                .header("X-Forwarded-For", "198.51.100." + (SEQUENCE.incrementAndGet() % 250 + 1)));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return client.withCsrf();
    }

    private HttpRequest.Builder get(String path) {
        return new ApiClient(port).request(path).GET();
    }

    private HttpRequest.Builder post(String path, Object body) {
        return json(path).POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }

    private HttpRequest.Builder put(String path, Object body) {
        return json(path).PUT(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }

    private HttpRequest.Builder json(String path) {
        return new ApiClient(port).request(path).header("Content-Type", "application/json");
    }
}
