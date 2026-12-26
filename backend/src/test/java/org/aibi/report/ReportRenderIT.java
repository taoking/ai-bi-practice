package org.aibi.report;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.math.BigDecimal;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.aibi.common.security.Role;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.report.render.ReportSlots;
import org.aibi.report.template.Templates.Sample;
import org.aibi.support.ApiClient;
import org.aibi.support.SamplePg;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * End-to-end HTTP integration tests for report preview ({@code POST /api/reports/preview}) and rendering
 * ({@code POST /api/reports/{id}/render}) across PostgreSQL, MySQL and MariaDB (PRD US-96, US-97, CR-008 §3.4, §3.5,
 * §5.5.6, §5.6, §7.2).
 */
class ReportRenderIT extends SalesReportHttp {

    private static final Duration TIMEOUT = Duration.ofSeconds(60);

    @Autowired
    ReportSlots slots;

    // ---- 1. T1 across all three databases (CR-008 §3.5) -------------------------------------------

    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void t1NumbersMatchCr35OnAllThreeDatabases(DatabaseKind kind) throws Exception {
        SalesDataset sales = sales(kind);
        Sample sample = sample("t1-group-detail-subtotal.json");
        JsonNode template = remapSample(sample.template(), sales);

        // Preview as ADMIN
        JsonNode previewed = json(admin.send(preview(template)), 200);
        assertT1Result(previewed);

        // Save and render as ADMIN
        long reportId = json(admin.send(create(uniqueName(), template)), 201).get("id").asLong();
        JsonNode rendered = json(admin.send(render(reportId)), 200);
        assertT1Result(rendered);

        // Publish and render as VIEWER (no grant needed)
        publish(reportId);
        ApiClient viewer = loginAs(insertUser(Role.VIEWER));
        JsonNode viewerRendered = json(viewer.send(render(reportId)), 200);
        assertT1Result(viewerRendered);
    }

    private static void assertT1Result(JsonNode result) {
        assertThat(result.get("rowCount").asInt()).isEqualTo(150);
        assertThat(result.get("columnCount").asInt()).isEqualTo(5);
        assertThat(result.get("notices")).isEmpty();
        // UTC, although BI_TIME_ZONE is Asia/Shanghai here (架构 §2.8.6).
        String generatedAt = result.get("generatedAt").asString();
        assertThat(generatedAt).endsWith("Z");
        assertThat(Instant.parse(generatedAt)).isCloseTo(Instant.now(), within(5, ChronoUnit.MINUTES));

        Map<String, JsonNode> byPos = indexCells(result);
        assertNoOverlapAndOrdered(result);

        // Title and header rows.
        assertThat(byPos.get("1:1").get("value").asString()).isEqualTo("华东区 2026 年 6 月订单明细");
        assertThat(byPos.get("2:1").get("value").asString()).isEqualTo("城市");
        assertThat(byPos.get("2:5").get("value").asString()).isEqualTo("金额");

        // Extract the 4 city groups in result order by walking column 1 from row 3 until total row 150.
        record GroupActual(String city, int detailRows, String label, long customers, BigDecimal subtotal,
                BigDecimal detailSum) {
        }
        List<GroupActual> groups = new ArrayList<>();
        int row = 3;
        while (row < 150) {
            JsonNode cityCell = byPos.get(row + ":1");
            assertThat(cityCell).as("city cell at row %d", row).isNotNull();
            String city = cityCell.get("value").isNull() ? null : cityCell.get("value").asString();
            int span = cityCell.has("rowSpan") ? cityCell.get("rowSpan").asInt() : 1;

            BigDecimal detailSum = BigDecimal.ZERO;
            for (int r = row; r < row + span; r++) {
                JsonNode amt = byPos.get(r + ":5");
                assertThat(amt).as("amount at row %d", r).isNotNull();
                detailSum = detailSum.add(new BigDecimal(amt.get("value").asString()));
            }
            int subtotalRow = row + span;
            String label = byPos.get(subtotalRow + ":2").get("value").asString();
            long customers = byPos.get(subtotalRow + ":4").get("value").asLong();
            BigDecimal subtotal = new BigDecimal(byPos.get(subtotalRow + ":5").get("value").asString());
            groups.add(new GroupActual(city, span, label, customers, subtotal, detailSum));
            row = subtotalRow + 1;
        }
        assertThat(row).isEqualTo(150);
        assertThat(groups).hasSize(4);
        // Null city MUST be last on all three databases.
        assertThat(groups.getLast().city()).isNull();

        Map<String, GroupActual> byCity = new LinkedHashMap<>();
        for (GroupActual g : groups) {
            assertThat(g.label()).isEqualTo("小计");
            assertThat(g.detailSum()).isEqualByComparingTo(g.subtotal());
            byCity.put(g.city() == null ? "<NULL>" : g.city(), g);
        }
        assertGroup(byCity.get("上海"), 43, 12, "29638.8");
        assertGroup(byCity.get("南京"), 41, 12, "23104.3");
        assertGroup(byCity.get("杭州"), 51, 12, "39595.2");
        assertGroup(byCity.get("<NULL>"), 8, 5, "11636.4");

        // Total row 150.
        assertThat(byPos.get("150:1").get("value").asString()).isEqualTo("总计");
        assertThat(byPos.get("150:4").get("value").asLong()).isEqualTo(12L);
        assertThat(byPos.get("150:5").get("value").asString()).isEqualTo("103974.7");
    }

    private static void assertGroup(Object actualObj, int detailRows, long customers, String subtotal) {
        assertThat(actualObj).isNotNull();
        // Verify fields via toString / reflection-free local record check
        String text = actualObj.toString();
        assertThat(text).contains("detailRows=" + detailRows)
                .contains("customers=" + customers)
                .contains("subtotal=" + subtotal);
    }

    // ---- 2. Remaining report-samples/valid/ against live PostgreSQL -------------------------------

    @Test
    void allValidReportSamplesMatchExpectedDimensionsAndF4PlacementOnPostgres() throws Exception {
        SalesDataset sales = sales(DatabaseKind.POSTGRESQL);

        // t1-no-data
        JsonNode noData = json(admin.send(preview(remapSample(sample("t1-no-data.json").template(), sales))), 200);
        assertThat(noData.get("rowCount").asInt()).isEqualTo(4);
        assertThat(noData.get("columnCount").asInt()).isEqualTo(5);
        Map<String, JsonNode> noDataCells = indexCells(noData);
        assertThat(noData.get("cells").valueStream().filter(c -> c.get("row").asInt() == 3)).isEmpty();
        assertThat(noDataCells.get("4:1").get("value").asString()).isEqualTo("总计");
        assertThat(noDataCells.get("4:4").get("value").asLong()).isZero();
        assertThat(noDataCells.get("4:5").get("value").isNull()).isTrue();

        // t1-text-once: F4 ("含税") appears once on the exact same row as the FIRST B4 ("小计").
        JsonNode textOnce = json(admin.send(preview(remapSample(sample("t1-text-once.json").template(), sales))), 200);
        assertThat(textOnce.get("rowCount").asInt()).isEqualTo(150);
        assertThat(textOnce.get("columnCount").asInt()).isEqualTo(6);
        int firstSubtotalRow = textOnce.get("cells").valueStream()
                .filter(c -> c.get("column").asInt() == 2 && "小计".equals(c.get("value").asString()))
                .mapToInt(c -> c.get("row").asInt()).min().orElseThrow();
        List<JsonNode> f4Cells = textOnce.get("cells").valueStream()
                .filter(c -> c.get("column").asInt() == 6).toList();
        assertThat(f4Cells).hasSize(1);
        assertThat(f4Cells.getFirst().get("row").asInt()).isEqualTo(firstSubtotalRow);
        assertThat(f4Cells.getFirst().get("value").asString()).isEqualTo("含税");

        // minimal-group-total, two-blocks-side-by-side, text-follows-right-block, text-only
        for (String name : List.of("minimal-group-total.json", "two-blocks-side-by-side.json",
                "text-follows-right-block.json", "text-only.json")) {
            Sample s = sample(name);
            JsonNode res = json(admin.send(preview(remapSample(s.template(), sales))), 200);
            assertThat(res.get("rowCount").asInt()).as(name + " rowCount").isEqualTo(s.expect().get("rowCount").asInt());
            assertThat(res.get("columnCount").asInt()).as(name + " columnCount")
                    .isEqualTo(s.expect().get("columnCount").asInt());
            assertNoOverlapAndOrdered(res);
        }
    }

    // ---- 2b. T2: down and right at once, on all three databases (CR-008 §3.5) -----------------------

    /** Every number against a {@code GROUP BY} of its own on the sample data; null regions and cities included. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void t2NumbersMatchCr35OnAllThreeDatabases(DatabaseKind kind) throws Exception {
        Sample sample = sample("t2-crosstab.json");
        JsonNode result = json(admin.send(preview(remapSample(sample.template(), sales(kind)))), 200);

        assertThat(result.get("rowCount").asInt()).isEqualTo(24).isEqualTo(sample.expect().get("rowCount").asInt());
        assertThat(result.get("columnCount").asInt()).isEqualTo(11)
                .isEqualTo(sample.expect().get("columnCount").asInt());
        assertNoOverlapAndOrdered(result);
        Map<String, JsonNode> cells = indexCells(result);
        assertThat(cells.get("1:1").get("columnSpan").asInt()).isEqualTo(11);
        assertThat(cells.get("24:1").get("value").asString()).isEqualTo("总计");
        assertThat(cells.get("24:11").get("value").decimalValue()).isEqualByComparingTo("7802233.5")
                .isEqualByComparingTo(sample.expect().get("total").decimalValue());

        List<String> quarters = new ArrayList<>();
        for (int column = 3; column <= 10; column++) {
            quarters.add(cells.get("2:" + column).get("value").asString());
        }
        assertThat(quarters).isSorted().hasSize(8).doesNotHaveDuplicates();
        assertThat(cells.get("2:11").get("value").asString()).isEqualTo("合计");

        Map<List<String>, BigDecimal> expected = salesByRegionCityAndQuarter();
        int numbers = 0;
        String region = null;
        for (int row = 3; row <= 24; row++) {
            JsonNode regionCell = cells.get(row + ":1");
            if (regionCell != null) {
                region = text(regionCell);
            }
            // "*" for all of them.
            String city = row == 24 ? "*" : text(cells.get(row + ":2"));
            city = "小计".equals(city) ? "*" : city;
            for (int column = 3; column <= 11; column++) {
                List<String> key = Arrays.asList(row == 24 ? "*" : region, city,
                        column == 11 ? "*" : quarters.get(column - 3));
                JsonNode value = cells.get(row + ":" + column).get("value");
                BigDecimal sum = expected.get(key);
                if (sum == null) {
                    assertThat(value.isNull()).as("%s", key).isTrue();
                } else {
                    assertThat(value.decimalValue()).as("%s", key).isEqualByComparingTo(sum);
                    numbers++;
                }
            }
        }
        // None is left out.
        assertThat(numbers).isEqualTo(expected.size());
    }

    private static String text(JsonNode cell) {
        return cell.get("value").isNull() ? null : cell.get("value").asString();
    }

    private static Map<List<String>, BigDecimal> salesByRegionCityAndQuarter() throws SQLException {
        Map<List<String>, BigDecimal> sums = new HashMap<>();
        try (Connection connection = SamplePg.raw(SamplePg.READER, SamplePg.READER_PASSWORD);
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery("""
                        SELECT CASE WHEN GROUPING(region) = 1 THEN '*' ELSE region END,
                               CASE WHEN GROUPING(city) = 1 THEN '*' ELSE city END,
                               CASE WHEN GROUPING(date_trunc('quarter', order_date)) = 1 THEN '*'
                                    ELSE to_char(date_trunc('quarter', order_date), 'YYYY-MM-DD') END,
                               SUM(amount)
                        FROM sample.sales_orders
                        GROUP BY GROUPING SETS ((region, city, date_trunc('quarter', order_date)), (region, city),
                                 (region, date_trunc('quarter', order_date)), (region),
                                 (date_trunc('quarter', order_date)), ())""")) {
            while (rows.next()) {
                sums.put(Arrays.asList(rows.getString(1), rows.getString(2), rows.getString(3)), rows.getBigDecimal(4));
            }
        }
        return sums;
    }

    @Test
    void sprint2SamplesWithTextsCategoriesAndStyles() throws Exception {
        SalesDataset sales = sales(DatabaseKind.POSTGRESQL);

        // Two measures for each of 8 quarters; D1 and D7 once, above and below the first "订单数".
        Sample texts = sample("t2-with-text-and-submetrics.json");
        JsonNode withTexts = json(admin.send(preview(remapSample(texts.template(), sales))), 200);
        assertThat(withTexts.get("columnCount").asInt()).isEqualTo(texts.expect().get("columnCount").asInt());
        assertNoOverlapAndOrdered(withTexts);
        int firstOrders = columnsOf(withTexts, "订单数").getFirst();
        assertThat(columnsOf(withTexts, "订单数")).hasSize(8);
        assertThat(columnsOf(withTexts, "单位：元")).containsExactly(firstOrders);
        assertThat(columnsOf(withTexts, "制表人：报表组")).containsExactly(firstOrders);
        assertThat(withTexts.get("cells").valueStream().filter(cell -> cell.get("row").asInt() == 2
                && cell.get("column").asInt() >= 3)).hasSize(8)
                .allSatisfy(quarter -> assertThat(quarter.get("columnSpan").asInt()).isEqualTo(2));

        // Below the crosstab, out of its quarters: 6 categories that sum up to the total.
        Sample below = sample("t2-below-category-block.json");
        JsonNode withCategories = json(admin.send(preview(remapSample(below.template(), sales))), 200);
        assertThat(withCategories.get("columnCount").asInt()).isEqualTo(below.expect().get("columnCount").asInt());
        assertNoOverlapAndOrdered(withCategories);
        int last = withCategories.get("rowCount").asInt();
        // Row 24 is the total, 25 is empty.
        assertThat(last).isEqualTo(25 + 6 + 1);
        Map<String, JsonNode> cells = indexCells(withCategories);
        BigDecimal sum = BigDecimal.ZERO;
        for (int row = 26; row < last; row++) {
            sum = sum.add(cells.get(row + ":2").get("value").decimalValue());
        }
        assertThat(sum).isEqualByComparingTo("7802233.5");
        assertThat(cells.get(last + ":1").get("value").asString()).isEqualTo("品类合计");
        assertThat(cells.get(last + ":2").get("value").decimalValue()).isEqualByComparingTo("7802233.5");

        JsonNode styled = json(admin.send(preview(remapSample(sample("manual-merge-and-styles.json").template(),
                sales))), 200);
        assertNoOverlapAndOrdered(styled);
        assertThat(styled.get("columnWidths").valueStream().map(JsonNode::asInt)).containsExactly(140, 110, 130, 100);
        Map<String, JsonNode> styledCells = indexCells(styled);
        assertThat(styledCells.get("2:1").get("rowSpan").asInt()).isEqualTo(2);
        assertThat(styledCells.get("2:2").get("columnSpan").asInt()).isEqualTo(3);
        assertThat(styled.at("/styles/" + styledCells.get("4:4").get("style").asInt())).isEqualTo(JSON.readTree(
                "{\"dataType\":\"DECIMAL\",\"numberFormat\":{\"type\":\"PERCENT\",\"decimals\":1},\"align\":\"RIGHT\"}"));
    }

    private static List<Integer> columnsOf(JsonNode result, String text) {
        return result.get("cells").valueStream().filter(cell -> cell.get("value").isString()
                && cell.get("value").asString().equals(text)).map(cell -> cell.get("column").asInt()).toList();
    }

    // ---- 3. Decimal rounding (max 8 places, trailing zeros stripped) across all 3 DBs -------------

    @Test
    void avgDecimalsAreRoundedToAtMostEightPlacesAndMatchAcrossAllThreeDatabases() throws Exception {
        Map<DatabaseKind, Map<String, BigDecimal>> avgByKind = new EnumMap<>(DatabaseKind.class);
        for (DatabaseKind kind : DatabaseKind.values()) {
            SalesDataset sales = sales(kind);
            Map<String, Object> tpl = Map.of("templateVersion", 1, "rowCount", 1, "columnCount", 2,
                    "sources", List.of(Map.of("id", "s1", "name", "订单", "datasetId", sales.datasetId(),
                            "filters", List.of(Map.of("fieldId", sales.fieldsByColumn().get("region"),
                                    "operator", "EQ", "values", List.of("华东"))))),
                    "cells", List.of(
                            Map.of("id", "c-a1", "row", 1, "column", 1, "expand", "DOWN",
                                    "content", Map.of("type", "GROUP", "sourceId", "s1",
                                            "fieldId", sales.fieldsByColumn().get("city"))),
                            Map.of("id", "c-b1", "row", 1, "column", 2,
                                    "content", Map.of("type", "AGGREGATE", "sourceId", "s1",
                                            "fieldId", sales.fieldsByColumn().get("amount"), "aggregation", "AVG"))));
            HttpResponse<String> resp = admin.send(preview(tpl));
            JsonNode res = json(resp, 200);
            Map<String, JsonNode> byPos = indexCells(res);
            Map<String, BigDecimal> map = new LinkedHashMap<>();
            for (int r = 1; r <= res.get("rowCount").asInt(); r++) {
                JsonNode cityNode = byPos.get(r + ":1").get("value");
                String city = cityNode.isNull() ? "<NULL>" : cityNode.asString();
                String numText = byPos.get(r + ":2").get("value").asString();
                assertThat(numText).doesNotContain("E").doesNotContain("e");
                BigDecimal val = new BigDecimal(numText);
                assertThat(val.scale()).as("%s %s scale", kind, city).isLessThanOrEqualTo(8);
                if (val.scale() > 0) {
                    assertThat(numText).doesNotEndWith("0");
                }
                map.put(city, val);
            }
            avgByKind.put(kind, map);
        }

        Map<String, BigDecimal> pg = avgByKind.get(DatabaseKind.POSTGRESQL);
        for (DatabaseKind other : List.of(DatabaseKind.MYSQL, DatabaseKind.MARIADB)) {
            assertThat(avgByKind.get(other).keySet()).containsExactlyInAnyOrderElementsOf(pg.keySet());
            for (String city : pg.keySet()) {
                BigDecimal a = pg.get(city);
                BigDecimal b = avgByKind.get(other).get(city);
                BigDecimal tol = a.abs().multiply(new BigDecimal("1e-9")).max(new BigDecimal("1e-8"));
                assertThat(b).as("%s vs PG for %s", other, city).isCloseTo(a, within(tol));
            }
        }
    }

    // ---- 4. VALUE_NOT_UNIQUE, QUERY_ROWS, RESULT_CELLS & error masking ----------------------------

    @Test
    void valueNotUniqueAndSizeLimitsReturn422WithFullDetailsForOwnerAndMaskedForViewer() throws Exception {
        SalesDataset sales = sales(DatabaseKind.POSTGRESQL);
        long ownerId = insertUser(Role.EDITOR);
        long otherEditorId = insertUser(Role.EDITOR);
        long viewerId = insertUser(Role.VIEWER);
        insertGrant(sales.datasourceId(), ownerId);
        insertGrant(sales.datasourceId(), otherEditorId);
        ApiClient owner = loginAs(ownerId);
        ApiClient otherEditor = loginAs(otherEditorId);
        ApiClient viewer = loginAs(viewerId);

        // (a) VALUE_NOT_UNIQUE: VALUE(city) under GROUP(region) -> region has multiple cities.
        Map<String, Object> notUniqueTpl = Map.of("templateVersion", 1, "rowCount", 1, "columnCount", 2,
                "sources", List.of(Map.of("id", "s1", "name", "订单", "datasetId", sales.datasetId())),
                "cells", List.of(
                        Map.of("id", "c-a1", "row", 1, "column", 1, "expand", "DOWN",
                                "content", Map.of("type", "GROUP", "sourceId", "s1",
                                        "fieldId", sales.fieldsByColumn().get("region"))),
                        Map.of("id", "c-b1", "row", 1, "column", 2,
                                "content", Map.of("type", "VALUE", "sourceId", "s1",
                                        "fieldId", sales.fieldsByColumn().get("city")))));
        long notUniqueId = json(owner.send(create(uniqueName(), notUniqueTpl)), 201).get("id").asLong();
        publish(notUniqueId);

        // Owner with grant and ADMIN see full details, no actual city values in message.
        for (ApiClient privileged : List.of(owner, admin)) {
            JsonNode err = assertError(privileged.send(render(notUniqueId)), 422, "REPORT_DATA_INVALID");
            assertThat(err.get("message").asString()).contains("B1").contains("城市").doesNotContain("上海");
            assertThat(err.at("/details/reason").asString()).isEqualTo("VALUE_NOT_UNIQUE");
            assertThat(err.at("/details/cellId").asString()).isEqualTo("c-b1");
            assertThat(err.at("/details/sourceId").asString()).isEqualTo("s1");
        }
        // VIEWER and non-owner EDITOR (even with grant!) see masked message and no details.
        for (ApiClient unprivileged : List.of(viewer, otherEditor)) {
            JsonNode err = assertError(unprivileged.send(render(notUniqueId)), 422, "REPORT_DATA_INVALID");
            assertThat(err.get("message").asString()).isEqualTo("报表需要所有者处理");
            assertThat(err.has("details")).isFalse();
        }
        // Owner whose grant is revoked also gets masked on published report!
        revokeGrants(ownerId);
        JsonNode revokedErr = assertError(owner.send(render(notUniqueId)), 422, "REPORT_DATA_INVALID");
        assertThat(revokedErr.get("message").asString()).isEqualTo("报表需要所有者处理");
        assertThat(revokedErr.has("details")).isFalse();
        insertGrant(sales.datasourceId(), ownerId);

        // (b) QUERY_ROWS (> 10,000 rows: sales_orders has 10,952 rows).
        Map<String, Object> queryRowsTpl = Map.of("templateVersion", 1, "rowCount", 1, "columnCount", 1,
                "sources", List.of(Map.of("id", "s1", "name", "全部订单", "datasetId", sales.datasetId())),
                "cells", List.of(Map.of("id", "c-a1", "row", 1, "column", 1, "expand", "DOWN",
                        "content", Map.of("type", "DETAIL", "sourceId", "s1",
                                "fieldId", sales.fieldsByColumn().get("order_id"),
                                "sorts", List.of(Map.of("fieldId", sales.fieldsByColumn().get("order_id"),
                                        "direction", "ASC"))))));
        long queryRowsId = json(owner.send(create(uniqueName(), queryRowsTpl)), 201).get("id").asLong();
        publish(queryRowsId);

        JsonNode ownerRowsErr = assertError(owner.send(render(queryRowsId)), 422, "REPORT_TOO_LARGE");
        assertThat(ownerRowsErr.at("/details/limit").asString()).isEqualTo("QUERY_ROWS");
        assertThat(ownerRowsErr.at("/details/max").asInt()).isEqualTo(10_000);
        assertThat(ownerRowsErr.at("/details/sourceId").asString()).isEqualTo("s1");

        JsonNode viewerRowsErr = assertError(viewer.send(render(queryRowsId)), 422, "REPORT_TOO_LARGE");
        assertThat(viewerRowsErr.get("message").asString()).isEqualTo("数据太多，请缩小参数范围");
        assertThat(viewerRowsErr.has("details")).isFalse();

        // (c) RESULT_CELLS (> 100,000 cells while query rows <= 10,000: ~3,600 rows × 35 cols > 100,000).
        Map<String, Object> resultCellsTpl = Map.of("templateVersion", 1, "rowCount", 1, "columnCount", 35,
                "sources", List.of(Map.of("id", "s1", "name", "2025订单", "datasetId", sales.datasetId(),
                        "filters", List.of(Map.of("fieldId", sales.fieldsByColumn().get("order_date"),
                                "operator", "BETWEEN", "values", List.of("2025-01-01", "2025-12-31"))))),
                "cells", List.of(Map.of("id", "c-a1", "row", 1, "column", 1, "expand", "DOWN",
                        "content", Map.of("type", "DETAIL", "sourceId", "s1",
                                "fieldId", sales.fieldsByColumn().get("order_id"),
                                "sorts", List.of(Map.of("fieldId", sales.fieldsByColumn().get("order_id"),
                                        "direction", "ASC"))))));
        long resultCellsId = json(owner.send(create(uniqueName(), resultCellsTpl)), 201).get("id").asLong();
        publish(resultCellsId);

        JsonNode ownerCellsErr = assertError(owner.send(render(resultCellsId)), 422, "REPORT_TOO_LARGE");
        assertThat(ownerCellsErr.at("/details/limit").asString()).isEqualTo("RESULT_CELLS");
        assertThat(ownerCellsErr.at("/details/max").asInt()).isEqualTo(100_000);
        assertThat(ownerCellsErr.at("/details").has("sourceId")).isFalse();

        JsonNode viewerCellsErr = assertError(viewer.send(render(resultCellsId)), 422, "REPORT_TOO_LARGE");
        assertThat(viewerCellsErr.get("message").asString()).isEqualTo("数据太多，请缩小参数范围");
        assertThat(viewerCellsErr.has("details")).isFalse();

        // (d) Stored template becomes invalid (REPORT_INVALID): masked for VIEWER, full for ADMIN.
        jdbc.sql("UPDATE report SET template = jsonb_set(template, '{cells,0,content,fieldId}', '999999999') WHERE id = ?")
                .param(notUniqueId).update();
        JsonNode adminInvalid = assertError(admin.send(render(notUniqueId)), 422, "REPORT_INVALID");
        assertThat(adminInvalid.at("/details/problems")).isNotEmpty();
        JsonNode viewerInvalid = assertError(viewer.send(render(notUniqueId)), 422, "REPORT_INVALID");
        assertThat(viewerInvalid.get("message").asString()).isEqualTo("报表需要所有者处理");
        assertThat(viewerInvalid.has("details")).isFalse();
    }

    // ---- 5. Concurrency slots (503 QUERY_BUSY) ----------------------------------------------------

    @Test
    void returns503QueryBusyImmediatelyWhenSlotsAreFullAndRecoversAfterRelease() throws Exception {
        SalesDataset sales = sales(DatabaseKind.POSTGRESQL);
        Map<String, Object> tpl = Map.of("templateVersion", 1, "rowCount", 1, "columnCount", 1,
                "sources", List.of(Map.of("id", "s1", "name", "订单", "datasetId", sales.datasetId())),
                "cells", List.of(Map.of("id", "c1", "row", 1, "column", 1,
                        "content", Map.of("type", "AGGREGATE", "sourceId", "s1",
                                "fieldId", sales.fieldsByColumn().get("order_id"), "aggregation", "COUNT"))));
        long reportId = json(admin.send(create(uniqueName(), tpl)), 201).get("id").asLong();

        try (var l1 = slots.acquire(List.of(sales.datasourceId()));
             var l2 = slots.acquire(List.of(sales.datasourceId()))) {
            assertError(admin.send(preview(tpl)), 503, "QUERY_BUSY");
            assertError(admin.send(render(reportId)), 503, "QUERY_BUSY");
        }
        // Immediately succeeds once slots are released.
        assertThat(json(admin.send(preview(tpl)), 200).at("/cells/0/value").asLong()).isEqualTo(10_952L);
        assertThat(json(admin.send(render(reportId)), 200).at("/cells/0/value").asLong()).isEqualTo(10_952L);
    }

    // ---- 6. Authorization, genericErrors on DB failure, and bad requests (PRD §2.3, CR §7.2) ------

    @Test
    void authorizationMatrixAndDatabaseErrorMasking() throws Exception {
        SalesDataset sales = sales(DatabaseKind.POSTGRESQL);
        long ownerId = insertUser(Role.EDITOR);
        long otherEditorId = insertUser(Role.EDITOR);
        long viewerId = insertUser(Role.VIEWER);
        insertGrant(sales.datasourceId(), ownerId);

        ApiClient owner = loginAs(ownerId);
        ApiClient otherEditor = loginAs(otherEditorId);
        ApiClient viewer = loginAs(viewerId);
        ApiClient anonymous = new ApiClient(port).withCsrf();

        // Template with unused source (verifies grant check still runs for UNPUBLISHED render and preview!).
        Map<String, Object> unusedSourceTpl = Map.of("templateVersion", 1, "rowCount", 1, "columnCount", 1,
                "sources", List.of(Map.of("id", "s1", "name", "订单", "datasetId", sales.datasetId())),
                "cells", List.of(Map.of("id", "c1", "row", 1, "column", 1,
                        "content", Map.of("type", "TEXT", "text", "ok"))));
        long reportId = json(owner.send(create(uniqueName(), unusedSourceTpl)), 201).get("id").asLong();

        // 401 anonymous
        assertError(anonymous.send(preview(unusedSourceTpl)), 401, "UNAUTHENTICATED");
        assertError(anonymous.send(render(reportId)), 401, "UNAUTHENTICATED");

        // 403 CSRF missing
        ApiClient noCsrf = new ApiClient(port);
        assertError(noCsrf.send(preview(unusedSourceTpl)), 403, "CSRF_INVALID");

        // 403 VIEWER cannot preview
        assertError(viewer.send(preview(unusedSourceTpl)), 403, "FORBIDDEN");

        // 404 missing report
        assertError(admin.send(render(MISSING)), 404, "NOT_FOUND");

        // 403 REPORT_NOT_PUBLISHED for VIEWER and other EDITOR
        assertError(viewer.send(render(reportId)), 403, "REPORT_NOT_PUBLISHED");
        assertError(otherEditor.send(render(reportId)), 403, "REPORT_NOT_PUBLISHED");

        // 403 DATASOURCE_NOT_GRANTED for EDITOR without grant (preview and unpublished render, even unused source!)
        assertError(otherEditor.send(preview(unusedSourceTpl)), 403, "DATASOURCE_NOT_GRANTED");
        revokeGrants(ownerId);
        assertError(owner.send(render(reportId)), 403, "DATASOURCE_NOT_GRANTED");

        // ADMIN can render another user's unpublished report.
        assertThat(json(admin.send(render(reportId)), 200).at("/cells/0/value").asString()).isEqualTo("ok");

        // Publish via real API (owner needs grant first) -> VIEWER, ungranted EDITOR and revoked owner can all render!
        assertError(owner.send(publishReport(reportId, 0)), 403, "DATASOURCE_NOT_GRANTED");
        insertGrant(sales.datasourceId(), ownerId);
        assertThat(json(owner.send(publishReport(reportId, 0)), 200).get("visibility").asString())
                .isEqualTo("ALL_USERS");
        revokeGrants(ownerId);
        assertThat(json(viewer.send(render(reportId)), 200).at("/cells/0/value").asString()).isEqualTo("ok");
        assertThat(json(otherEditor.send(render(reportId)), 200).at("/cells/0/value").asString()).isEqualTo("ok");
        assertThat(json(owner.send(render(reportId)), 200).at("/cells/0/value").asString()).isEqualTo("ok");

        // Unpublish via real API (revoked owner needs no grant) -> VIEWER & other EDITOR lose access, revoked owner
        // is refused with DATASOURCE_NOT_GRANTED again!
        assertThat(json(owner.send(unpublishReport(reportId, 1)), 200).get("visibility").asString())
                .isEqualTo("UNPUBLISHED");
        assertError(viewer.send(render(reportId)), 403, "REPORT_NOT_PUBLISHED");
        assertError(otherEditor.send(render(reportId)), 403, "REPORT_NOT_PUBLISHED");
        assertError(owner.send(render(reportId)), 403, "DATASOURCE_NOT_GRANTED");
        // Re-publish as ADMIN so subsequent bad-request check works.
        assertThat(json(admin.send(publishReport(reportId, 2)), 200).get("visibility").asString())
                .isEqualTo("ALL_USERS");

        // Bad request body on render -> 400 BAD_REQUEST.
        assertError(admin.send(request("/api/reports/" + reportId + "/render")
                .POST(HttpRequest.BodyPublishers.ofString("[]"))), 400, "BAD_REQUEST");

        // Database execution error (division by zero on a SQL dataset) -> genericErrors=true masks for VIEWER,
        // non-owner EDITOR (even with grant), and revoked owner.
        long sqlDatasetId = jdbc.sql("""
                INSERT INTO dataset (name, kind, datasource_id, sql_text, owner_id, created_at, updated_at)
                VALUES (?, 'SQL', ?, 'SELECT 1 / 0 AS boom', ?, now(), now()) RETURNING id""")
                .params(uniqueName(), sales.datasourceId(), adminId).query(Long.class).single();
        long boomFieldId = jdbc.sql("""
                INSERT INTO dataset_field (dataset_id, column_name, ordinal, db_type, data_type, tz_aware,
                                           display_name, role, hidden)
                VALUES (?, 'boom', 1, 'int4', 'INTEGER', false, 'boom', 'MEASURE', false) RETURNING id""")
                .params(sqlDatasetId).query(Long.class).single();
        Map<String, Object> boomTpl = Map.of("templateVersion", 1, "rowCount", 1, "columnCount", 1,
                "sources", List.of(Map.of("id", "s1", "name", "除零", "datasetId", sqlDatasetId)),
                "cells", List.of(Map.of("id", "c1", "row", 1, "column", 1,
                        "content", Map.of("type", "AGGREGATE", "sourceId", "s1",
                                "fieldId", boomFieldId, "aggregation", "SUM"))));
        long boomReportId = json(admin.send(create(uniqueName(), boomTpl)), 201).get("id").asLong();
        jdbc.sql("UPDATE report SET owner_id = ? WHERE id = ?").params(ownerId, boomReportId).update();
        json(admin.send(publishReport(boomReportId, 0)), 200);

        // ADMIN gets dbCode 22012.
        JsonNode adminDbErr = assertError(admin.send(render(boomReportId)), 502, "QUERY_FAILED");
        assertThat(adminDbErr.at("/details/dbCode").asString()).isEqualTo("22012");

        // VIEWER, non-owner EDITOR (without and with grant), and revoked owner get fixed report viewer message with no details.
        for (ApiClient masked : List.of(viewer, otherEditor, owner)) {
            JsonNode err = assertError(masked.send(render(boomReportId)), 502, "QUERY_FAILED");
            assertThat(err.get("message").asString()).isEqualTo("报表取数失败，请联系报表所有者");
            assertThat(err.has("details")).isFalse();
        }
        insertGrant(sales.datasourceId(), otherEditorId);
        JsonNode grantedOtherEditorDbErr = assertError(otherEditor.send(render(boomReportId)), 502, "QUERY_FAILED");
        assertThat(grantedOtherEditorDbErr.get("message").asString()).isEqualTo("报表取数失败，请联系报表所有者");
        assertThat(grantedOtherEditorDbErr.has("details")).isFalse();

        // Stored SQL validation error (SQL_PARSE_ERROR) -> ADMIN sees line/column details, VIEWER / non-owner EDITOR /
        // revoked owner get fixed message with no details.
        jdbc.sql("UPDATE dataset SET sql_text = 'SELECT FROM' WHERE id = ?")
                .param(sqlDatasetId).update();
        JsonNode adminSqlErr = assertError(admin.send(render(boomReportId)), 422, "SQL_PARSE_ERROR");
        assertThat(adminSqlErr.at("/details/line").asInt()).isPositive();
        for (ApiClient masked : List.of(viewer, otherEditor, owner)) {
            JsonNode err = assertError(masked.send(render(boomReportId)), 422, "SQL_PARSE_ERROR");
            assertThat(err.get("message").asString()).isEqualTo("SQL 数据集的查询语句没有通过安全校验，请联系管理员处理");
            assertThat(err.has("details")).isFalse();
        }
    }

    // ---- 7. Parameters, date offsets, text interpolation & live option values across all 3 DBs -----

    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void t1WithParametersAndDateOffsetWorkAcrossAllThreeDatabases(DatabaseKind kind) throws Exception {
        SalesDataset sales = sales(kind);
        long regionsDatasetId = insertRegionsDataset(sales.datasourceId());
        long regionNameFieldId = jdbc.sql("SELECT id FROM dataset_field WHERE dataset_id = ? AND column_name = 'region_name'")
                .param(regionsDatasetId).query(Long.class).single();

        // 1. Remap valid/t1-with-parameter.json and run with defaults & overrides.
        ObjectNode t1Param = (ObjectNode) remapSample(sample("t1-with-parameter.json").template(), sales);
        ObjectNode optSource = (ObjectNode) t1Param.at("/parameters/1/optionSource");
        optSource.put("datasetId", regionsDatasetId);
        optSource.put("fieldId", regionNameFieldId);

        JsonNode previewDefault = json(admin.send(preview(t1Param, Map.of())), 200);
        assertThat(previewDefault.get("rowCount").asInt()).isEqualTo(150);
        assertThat(previewDefault.get("columnCount").asInt()).isEqualTo(5);
        Map<String, JsonNode> defaultCells = indexCells(previewDefault);
        assertThat(defaultCells.get("1:1").get("value").asString()).isEqualTo("华东 2026-06 订单明细");
        assertThat(defaultCells.get("1:1").get("columnSpan").asInt()).isEqualTo(5);
        assertNoOverlapAndOrdered(previewDefault);
        assertThat(defaultCells.get("150:4").get("value").asLong()).isEqualTo(12L);
        assertThat(defaultCells.get("150:5").get("value").asString()).isEqualTo("103974.7");

        long reportId = json(admin.send(create(uniqueName(), t1Param)), 201).get("id").asLong();
        publish(reportId);
        ApiClient viewer = loginAs(insertUser(Role.VIEWER));
        JsonNode viewerOverride = json(viewer.send(render(reportId,
                Map.of("p-month", "2026-05", "p-region", "华北"))), 200);
        Map<String, JsonNode> overrideCells = indexCells(viewerOverride);
        assertThat(overrideCells.get("1:1").get("value").asString()).isEqualTo("华北 2026-05 订单明细");
        assertThat(viewerOverride.get("rowCount").asInt()).isGreaterThan(4);

        // Runtime validation failures -> 400 VALIDATION_FAILED (not masked for VIEWER).
        JsonNode missingReq = assertError(viewer.send(render(reportId, Map.of("p-month", JSON.nullNode()))),
                400, "VALIDATION_FAILED");
        assertThat(missingReq.at("/fieldErrors/0/field").asString()).isEqualTo("parameters.p-month");
        assertThat(missingReq.at("/fieldErrors/0/code").asString()).isEqualTo("REQUIRED");

        JsonNode unknownParam = assertError(viewer.send(render(reportId, Map.of("p-unknown", "x"))),
                400, "VALIDATION_FAILED");
        assertThat(unknownParam.at("/fieldErrors/0/field").asString()).isEqualTo("parameters.p-unknown");
        assertThat(unknownParam.at("/fieldErrors/0/code").asString()).isEqualTo("NOT_FOUND");

        // 600 emoji are 1200 UTF-16 characters: over the limit of filter values, not a 500 from the query.
        JsonNode tooLong = assertError(viewer.send(render(reportId,
                Map.of("p-month", "2026-05", "p-region", "😀".repeat(600)))), 400, "VALIDATION_FAILED");
        assertThat(tooLong.at("/fieldErrors/0/field").asString()).isEqualTo("parameters.p-region");
        assertThat(tooLong.at("/fieldErrors/0/code").asString()).isEqualTo("SIZE");

        // 2. MONTH parameter with dateOffset = -1 MONTH: passing "2026-07" queries 2026-06 East China = 103974.7.
        Map<String, Object> offsetTpl = Map.of(
                "templateVersion", 1, "rowCount", 1, "columnCount", 2,
                "parameters", List.of(
                        Map.of("id", "p-month", "name", "月份", "type", "MONTH", "required", true),
                        Map.of("id", "p-region", "name", "区域", "type", "SINGLE_SELECT", "valueType", "STRING",
                                "required", false)),
                "sources", List.of(Map.of("id", "s1", "name", "上月订单", "datasetId", sales.datasetId(),
                        "filters", List.of(
                                Map.of("fieldId", sales.fieldsByColumn().get("order_date"), "operator", "BETWEEN",
                                        "parameterId", "p-month",
                                        "dateOffset", Map.of("unit", "MONTH", "amount", -1)),
                                Map.of("fieldId", sales.fieldsByColumn().get("region"), "operator", "EQ",
                                        "parameterId", "p-region")))),
                "cells", List.of(
                        Map.of("id", "c1", "row", 1, "column", 1, "content", Map.of("type", "TEXT", "text", "",
                                "parts", List.of(Map.of("type", "PARAMETER", "parameterId", "p-month")))),
                        Map.of("id", "c2", "row", 1, "column", 2, "content", Map.of("type", "AGGREGATE",
                                "sourceId", "s1", "fieldId", sales.fieldsByColumn().get("amount"),
                                "aggregation", "SUM"))));
        JsonNode shifted = json(admin.send(preview(offsetTpl, Map.of("p-month", "2026-07", "p-region", "华东"))), 200);
        Map<String, JsonNode> shiftedCells = indexCells(shifted);
        assertThat(shiftedCells.get("1:1").get("value").asString()).isEqualTo("2026-07");
        assertThat(shiftedCells.get("1:2").get("value").asString()).isEqualTo("103974.7");

        // Offset year overflow (0001-01 minus 1 month) -> 400 VALIDATION_FAILED (RANGE).
        JsonNode overflow = assertError(admin.send(preview(offsetTpl, Map.of("p-month", "0001-01"))),
                400, "VALIDATION_FAILED");
        assertThat(overflow.at("/fieldErrors/0/field").asString()).isEqualTo("parameters.p-month");
        assertThat(overflow.at("/fieldErrors/0/code").asString()).isEqualTo("RANGE");
    }

    @Test
    void parameterValuesEndpointQueriesLiveOptionsWithSearchAndMasksErrors() throws Exception {
        SalesDataset sales = sales(DatabaseKind.POSTGRESQL);
        long regionsDatasetId = insertRegionsDataset(sales.datasourceId());
        long regionNameFieldId = jdbc.sql("SELECT id FROM dataset_field WHERE dataset_id = ? AND column_name = 'region_name'")
                .param(regionsDatasetId).query(Long.class).single();

        long ownerId = insertUser(Role.EDITOR);
        long otherEditorId = insertUser(Role.EDITOR);
        long viewerId = insertUser(Role.VIEWER);
        ApiClient owner = loginAs(ownerId);
        ApiClient otherEditor = loginAs(otherEditorId);
        ApiClient viewer = loginAs(viewerId);
        insertGrant(sales.datasourceId(), ownerId);

        // Source is filtered to 华东 only, but option values must return ALL distinct regions in regions table.
        Map<String, Object> tpl = Map.of(
                "templateVersion", 1, "rowCount", 1, "columnCount", 1,
                "parameters", List.of(Map.of(
                        "id", "p-region", "name", "区域", "type", "SINGLE_SELECT",
                        "optionSource", Map.of("datasetId", regionsDatasetId, "fieldId", regionNameFieldId))),
                "sources", List.of(Map.of("id", "s1", "name", "订单", "datasetId", sales.datasetId(),
                        "filters", List.of(Map.of("fieldId", sales.fieldsByColumn().get("region"),
                                "operator", "EQ", "values", List.of("华东"))))),
                "cells", List.of());
        long reportId = json(owner.send(create(uniqueName(), tpl)), 201).get("id").asLong();

        // Unpublished with grant -> returns all regions, supports q search.
        JsonNode allRegions = json(owner.send(request("/api/reports/" + reportId + "/parameters/p-region/values").GET()),
                200);
        assertThat(allRegions.get("truncated").asBoolean()).isFalse();
        assertThat(allRegions.get("values").valueStream().map(JsonNode::asString).toList())
                .contains("华东", "华北", "华南", "华中");

        JsonNode searched = json(owner.send(request("/api/reports/" + reportId + "/parameters/p-region/values?q=东").GET()),
                200);
        assertThat(searched.get("values").valueStream().map(JsonNode::asString).toList()).containsExactly("华东");

        // Revoke owner's grant on unpublished report -> 403 DATASOURCE_NOT_GRANTED.
        revokeGrants(ownerId);
        assertError(owner.send(request("/api/reports/" + reportId + "/parameters/p-region/values").GET()),
                403, "DATASOURCE_NOT_GRANTED");

        // Publish -> VIEWER and ungranted EDITOR succeed without grant.
        json(admin.send(publishReport(reportId, 0)), 200);
        JsonNode viewerValues = json(viewer.send(request("/api/reports/" + reportId + "/parameters/p-region/values").GET()),
                200);
        assertThat(viewerValues).isEqualTo(allRegions);
        JsonNode editorValues = json(otherEditor.send(request("/api/reports/" + reportId + "/parameters/p-region/values").GET()),
                200);
        assertThat(editorValues).isEqualTo(allRegions);

        // Error masking on SQL dataset parameter optionSource (division by zero -> 502; broken SQL -> 422).
        long sqlDatasetId = jdbc.sql("""
                INSERT INTO dataset (name, kind, datasource_id, sql_text, owner_id, created_at, updated_at)
                VALUES (?, 'SQL', ?, 'SELECT 1 / 0 AS boom FROM "sample"."regions"', ?, now(), now())
                RETURNING id""").params(uniqueName(), sales.datasourceId(), adminId).query(Long.class).single();
        long boomFieldId = jdbc.sql("""
                INSERT INTO dataset_field (dataset_id, column_name, ordinal, db_type, data_type, tz_aware,
                                           display_name, role, hidden)
                VALUES (?, 'boom', 1, 'int4', 'INTEGER', false, '除零', 'MEASURE', false) RETURNING id""")
                .param(sqlDatasetId).query(Long.class).single();
        Map<String, Object> boomTpl = Map.of(
                "templateVersion", 1, "rowCount", 1, "columnCount", 1,
                "parameters", List.of(Map.of(
                        "id", "p-boom", "name", "除零", "type", "SINGLE_SELECT",
                        "optionSource", Map.of("datasetId", sqlDatasetId, "fieldId", boomFieldId))),
                "sources", List.of(), "cells", List.of());
        long boomReportId = json(admin.send(create(uniqueName(), boomTpl)), 201).get("id").asLong();
        jdbc.sql("UPDATE report SET owner_id = ? WHERE id = ?").params(ownerId, boomReportId).update();
        json(admin.send(publishReport(boomReportId, 0)), 200);
        insertGrant(sales.datasourceId(), otherEditorId);

        JsonNode adminDbErr = assertError(admin.send(
                request("/api/reports/" + boomReportId + "/parameters/p-boom/values").GET()), 502, "QUERY_FAILED");
        assertThat(adminDbErr.at("/details/dbCode").asString()).isEqualTo("22012");

        // VIEWER, non-owner EDITOR (even WITH grant!), and revoked owner get fixed report viewer message, no details.
        for (ApiClient masked : List.of(viewer, otherEditor, owner)) {
            JsonNode err = assertError(masked.send(
                    request("/api/reports/" + boomReportId + "/parameters/p-boom/values").GET()), 502, "QUERY_FAILED");
            assertThat(err.get("message").asString()).isEqualTo("报表取数失败，请联系报表所有者");
            assertThat(err.has("details")).isFalse();
        }

        // Stored SQL parse error -> ADMIN gets line/column, others get masked generic SQL error.
        jdbc.sql("UPDATE dataset SET sql_text = 'SELECT FROM' WHERE id = ?").param(sqlDatasetId).update();
        JsonNode adminSqlErr = assertError(admin.send(
                request("/api/reports/" + boomReportId + "/parameters/p-boom/values").GET()), 422, "SQL_PARSE_ERROR");
        assertThat(adminSqlErr.at("/details/line").asInt()).isPositive();
        for (ApiClient masked : List.of(viewer, otherEditor, owner)) {
            JsonNode err = assertError(masked.send(
                    request("/api/reports/" + boomReportId + "/parameters/p-boom/values").GET()),
                    422, "SQL_PARSE_ERROR");
            assertThat(err.get("message").asString()).isEqualTo("SQL 数据集的查询语句没有通过安全校验，请联系管理员处理");
            assertThat(err.has("details")).isFalse();
        }
    }

    private long insertRegionsDataset(long datasourceId) {
        long datasetId = jdbc.sql("""
                INSERT INTO dataset (name, kind, datasource_id, source_schema, source_table, owner_id, created_at,
                                     updated_at)
                VALUES (?, 'TABLE', ?, 'sample', 'regions', ?, now(), now()) RETURNING id""")
                .params(uniqueName(), datasourceId, adminId).query(Long.class).single();
        jdbc.sql("""
                INSERT INTO dataset_field (dataset_id, column_name, ordinal, db_type, data_type, tz_aware,
                                           display_name, role, hidden)
                VALUES (?, 'region_code', 1, 'x', 'STRING', false, '区域码', 'DIMENSION', false),
                       (?, 'region_name', 2, 'x', 'STRING', false, '区域', 'DIMENSION', false),
                       (?, 'manager', 3, 'x', 'STRING', false, '负责人', 'DIMENSION', false)""")
                .params(datasetId, datasetId, datasetId).update();
        return datasetId;
    }

    // ---- helpers -----------------------------------------------------------------------------------

    private HttpRequest.Builder preview(Object template) {
        return request("/api/reports/preview").timeout(TIMEOUT).POST(body(Map.of("template", template)));
    }

    private HttpRequest.Builder preview(Object template, Map<String, Object> parameters) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("template", template);
        payload.put("parameters", parameters);
        return request("/api/reports/preview").timeout(TIMEOUT).POST(body(payload));
    }

    private HttpRequest.Builder render(long reportId) {
        return request("/api/reports/" + reportId + "/render").timeout(TIMEOUT).POST(body(Map.of()));
    }

    private HttpRequest.Builder render(long reportId, Map<String, Object> parameters) {
        return request("/api/reports/" + reportId + "/render").timeout(TIMEOUT)
                .POST(body(Map.of("parameters", parameters)));
    }

    private static Map<String, JsonNode> indexCells(JsonNode result) {
        Map<String, JsonNode> byPos = new HashMap<>();
        for (JsonNode cell : result.get("cells")) {
            String key = cell.get("row").asInt() + ":" + cell.get("column").asInt();
            assertThat(byPos.put(key, cell)).as("duplicate cell at %s", key).isNull();
        }
        return byPos;
    }

    private static void assertNoOverlapAndOrdered(JsonNode result) {
        int rows = result.get("rowCount").asInt();
        int cols = result.get("columnCount").asInt();
        Set<String> occupied = new HashSet<>();
        int prevRow = 0;
        int prevCol = 0;
        for (JsonNode cell : result.get("cells")) {
            int r = cell.get("row").asInt();
            int c = cell.get("column").asInt();
            assertThat(r > prevRow || (r == prevRow && c > prevCol)).isTrue();
            prevRow = r;
            prevCol = c;
            int rowSpan = cell.has("rowSpan") ? cell.get("rowSpan").asInt() : 1;
            int columnSpan = cell.has("columnSpan") ? cell.get("columnSpan").asInt() : 1;
            assertThat(r).isBetween(1, rows);
            assertThat(c).isBetween(1, cols);
            assertThat(r + rowSpan - 1).isLessThanOrEqualTo(rows);
            assertThat(c + columnSpan - 1).isLessThanOrEqualTo(cols);
            for (int rr = r; rr < r + rowSpan; rr++) {
                for (int cc = c; cc < c + columnSpan; cc++) {
                    assertThat(occupied.add(rr + ":" + cc)).as("overlap at %d:%d", rr, cc).isTrue();
                }
            }
        }
    }
}
