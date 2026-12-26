package org.aibi.report;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.math.BigDecimal;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.aibi.common.crypto.CredentialCipher;
import org.aibi.common.security.Role;
import org.aibi.datasource.SampleMariaDb;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.connect.ConnectionSpec;
import org.aibi.report.render.ReportSlots;
import org.aibi.report.template.Templates;
import org.aibi.report.template.Templates.Sample;
import org.aibi.support.ApiClient;
import org.aibi.support.SampleMysql;
import org.aibi.support.SamplePg;
import org.junit.jupiter.api.BeforeEach;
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
class ReportRenderIT extends ReportHttp {

    private static final Duration TIMEOUT = Duration.ofSeconds(60);

    @Autowired
    CredentialCipher cipher;

    @Autowired
    ReportSlots slots;

    private final Map<DatabaseKind, SalesDataset> salesByKind = new EnumMap<>(DatabaseKind.class);

    private record SalesDataset(long datasourceId, long datasetId, Map<String, Long> fieldsByColumn) {
    }

    @BeforeEach
    void initSalesDatasets() {
        salesByKind.clear();
    }

    private SalesDataset sales(DatabaseKind kind) {
        return salesByKind.computeIfAbsent(kind, this::insertSalesDataset);
    }

    private SalesDataset insertSalesDataset(DatabaseKind kind) {
        ConnectionSpec spec = readerSpec(kind);
        long dsId = jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext,
                                        timezone, privilege_level, privilege_checked_at, access_mode, owner_id,
                                        created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'UTC', 'READ_ONLY', now(), 'GRANTED', ?, now(), now())
                RETURNING id""")
                .params(uniqueName(), kind.name(), spec.host(), spec.port(), spec.database(), spec.username(),
                        cipher.encrypt(spec.password()), adminId)
                .query(Long.class).single();

        long datasetId = jdbc.sql("""
                INSERT INTO dataset (name, kind, datasource_id, source_schema, source_table, owner_id, created_at,
                                     updated_at)
                VALUES (?, 'TABLE', ?, 'sample', 'sales_orders', ?, now(), now()) RETURNING id""")
                .params(uniqueName(), dsId, adminId).query(Long.class).single();

        Map<String, Long> fieldIds = new LinkedHashMap<>();
        List<String[]> cols = List.of(
                new String[] {"order_id", "INTEGER", "订单号"},
                new String[] {"order_date", "DATE", "订单日期"},
                new String[] {"created_at", "DATETIME", "创建时间"},
                new String[] {"region", "STRING", "区域"},
                new String[] {"city", "STRING", "城市"},
                new String[] {"channel", "STRING", "渠道"},
                new String[] {"customer_name", "STRING", "客户"},
                new String[] {"category", "STRING", "品类"},
                new String[] {"quantity", "INTEGER", "数量"},
                new String[] {"amount", "DECIMAL", "金额"});
        int ordinal = 1;
        for (String[] col : cols) {
            long fid = jdbc.sql("""
                    INSERT INTO dataset_field (dataset_id, column_name, ordinal, db_type, data_type, tz_aware,
                                               display_name, role, hidden)
                    VALUES (?, ?, ?, 'x', ?, false, ?, 'DIMENSION', false) RETURNING id""")
                    .params(datasetId, col[0], ordinal++, col[1], col[2]).query(Long.class).single();
            fieldIds.put(col[0], fid);
        }
        return new SalesDataset(dsId, datasetId, fieldIds);
    }

    private static ConnectionSpec readerSpec(DatabaseKind kind) {
        return switch (kind) {
            case POSTGRESQL -> SamplePg.spec(SamplePg.READER, SamplePg.READER_PASSWORD);
            case MYSQL -> SampleMysql.spec(SampleMysql.READER, SampleMysql.READER_PASSWORD);
            case MARIADB -> SampleMariaDb.reader();
        };
    }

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
        assertThat(result.get("generatedAt").asString()).isNotBlank();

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

        // 1. Remap valid/t1-with-parameter.json (strip columnSpan pending #563) and run with defaults & overrides.
        ObjectNode t1Param = (ObjectNode) remapSample(sample("t1-with-parameter.json").template(), sales);
        ((ObjectNode) t1Param.at("/cells/0")).remove("columnSpan");
        ObjectNode optSource = (ObjectNode) t1Param.at("/parameters/1/optionSource");
        optSource.put("datasetId", regionsDatasetId);
        optSource.put("fieldId", regionNameFieldId);

        JsonNode previewDefault = json(admin.send(preview(t1Param, Map.of())), 200);
        assertThat(previewDefault.get("rowCount").asInt()).isEqualTo(150);
        assertThat(previewDefault.get("columnCount").asInt()).isEqualTo(5);
        Map<String, JsonNode> defaultCells = indexCells(previewDefault);
        assertThat(defaultCells.get("1:1").get("value").asString()).isEqualTo("华东 2026-06 订单明细");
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

    private static Sample sample(String fileName) {
        return Templates.samples("valid").stream()
                .filter(s -> s.name().endsWith(fileName)).findFirst().orElseThrow();
    }

    /** Remaps fixture dataset ID (1) and field IDs (101..110) in a sample template to a live {@link SalesDataset}. */
    private static JsonNode remapSample(ObjectNode rawTemplate, SalesDataset sales) {
        Map<Long, String> fixtureColumns = Map.of(
                101L, "order_id",
                102L, "order_date",
                103L, "created_at",
                104L, "region",
                105L, "city",
                106L, "channel",
                107L, "customer_name",
                108L, "category",
                109L, "quantity",
                110L, "amount");
        ObjectNode copy = (ObjectNode) JSON.readTree(rawTemplate.toString());
        for (JsonNode src : copy.get("sources")) {
            ObjectNode s = (ObjectNode) src;
            s.put("datasetId", sales.datasetId());
            if (s.has("filters")) {
                for (JsonNode f : s.get("filters")) {
                    remapField((ObjectNode) f, fixtureColumns, sales);
                }
            }
        }
        for (JsonNode cell : copy.get("cells")) {
            ObjectNode content = (ObjectNode) cell.get("content");
            if (content.has("fieldId")) {
                remapField(content, fixtureColumns, sales);
            }
            if (content.has("sorts")) {
                for (JsonNode sort : content.get("sorts")) {
                    remapField((ObjectNode) sort, fixtureColumns, sales);
                }
            }
        }
        return copy;
    }

    private static void remapField(ObjectNode node, Map<Long, String> fixtureColumns, SalesDataset sales) {
        long oldId = node.get("fieldId").asLong();
        String column = fixtureColumns.get(oldId);
        assertThat(column).as("unknown fixture fieldId %d", oldId).isNotNull();
        node.put("fieldId", sales.fieldsByColumn().get(column));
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
            int span = cell.has("rowSpan") ? cell.get("rowSpan").asInt() : 1;
            assertThat(r).isBetween(1, rows);
            assertThat(c).isBetween(1, cols);
            assertThat(r + span - 1).isLessThanOrEqualTo(rows);
            for (int rr = r; rr < r + span; rr++) {
                assertThat(occupied.add(rr + ":" + c)).as("overlap at %d:%d", rr, c).isTrue();
            }
        }
    }
}
