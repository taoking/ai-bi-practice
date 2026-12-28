package org.aibi.dashboard;

import static org.aibi.support.PublicSamples.publicChart;
import static org.aibi.support.PublicSamples.publicDashboard;
import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.TestcontainersConfig;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.common.reference.ReferenceProvider;
import org.aibi.common.reference.ReferencedType;
import org.aibi.common.reference.References;
import org.aibi.common.reference.ResourceType;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.aibi.datasource.metadata.MetadataSyncService;
import org.aibi.support.ApiClient;
import org.aibi.support.SampleMysql;
import org.aibi.support.SamplePg;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * End-to-end integration tests for {@code /api/dashboards/**} (DB-01, DB-03, DB-04, UX-09, AC-01; PRD US-60～US-63,
 * US-35, US-70, US-72, US-73, §2.3):
 * <ul>
 *   <li>V6 migration schema, constraints, FK delete actions, and indexes (including absence of
 *       {@code ix_dashboard_filter_usage_dataset_id} per #19);</li>
 *   <li>CRUD, layout &amp; filter normalisation, ordered {@code charts} summary, and derived table consistency
 *       ({@code dashboard_chart} and {@code dashboard_filter_usage} match independently extracted JSONB, 数据模型 §1.1);</li>
 *   <li>Layout &amp; filter business validation (400 {@code VALIDATION_FAILED});</li>
 *   <li>US-70 pagination, sort whitelist, search &amp; wildcard escaping;</li>
 *   <li>US-73 optimistic locking &amp; concurrent update conflict;</li>
 *   <li>PostgreSQL &amp; MySQL dual-database dashboard chart data with global SELECT / DATE_RANGE filters strictly
 *       matching {@code sample-data/expected/expected.json}, {@code ignoredFilterIds}, filter candidate values, and
 *       SQL dataset support;</li>
 *   <li>US-72 reference protection blocking delete of charts, datasets, SQL fields, and users (including deduplication
 *       when one dashboard binds multiple filters to the same dataset/field);</li>
 *   <li>Full PRD §2.3 role, ownership, CSRF, and VIEWER filter injection authorisation matrix across 9 endpoints.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfig.class)
class DashboardIT {

    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();
    private static final JsonNode EXPECTED = JSON.readTree(
            Path.of("..", "sample-data", "expected", "expected.json").toFile());
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String USER_PASSWORD = "Pass-word-1";

    enum Db {
        PG, MYSQL
    }

    record DatasetFixture(long id, Map<String, Long> fields) {
        long field(String column) {
            Long id = fields.get(column);
            assertThat(id).as("field %s", column).isNotNull();
            return id;
        }
    }

    static Long pgDatasourceId;
    static Long mysqlDatasourceId;
    static DatasetFixture pgOrders;
    static DatasetFixture mysqlOrders;
    static DatasetFixture pgProducts;
    static DatasetFixture mysqlProducts;

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    CredentialCipher cipher;

    @Autowired
    MetadataSyncService sync;

    @Autowired
    List<ReferenceProvider> referenceProviders;

    ApiClient admin;
    long adminId;

    @BeforeEach
    void setUp() throws Exception {
        admin = login(TestcontainersConfig.ADMIN_USERNAME, TestcontainersConfig.ADMIN_PASSWORD);
        adminId = jdbc.sql("SELECT id FROM app_user WHERE username = ?")
                .param(TestcontainersConfig.ADMIN_USERNAME).query(Long.class).single();
        if (pgDatasourceId == null) {
            pgDatasourceId = saveDatasource("POSTGRESQL", SamplePg.host(), SamplePg.port(), SamplePg.DATABASE,
                    SamplePg.READER, SamplePg.READER_PASSWORD, adminId);
            mysqlDatasourceId = saveDatasource("MYSQL", SampleMysql.host(), SampleMysql.port(), SampleMysql.DATABASE,
                    SampleMysql.READER, SampleMysql.READER_PASSWORD, adminId);
            sync.sync(pgDatasourceId);
            sync.sync(mysqlDatasourceId);

            pgOrders = createTableDataset(admin, pgDatasourceId, "t183-pg-orders", "sales_orders");
            mysqlOrders = createTableDataset(admin, mysqlDatasourceId, "t183-mysql-orders", "sales_orders");
            pgProducts = createTableDataset(admin, pgDatasourceId, "t183-pg-products", "products");
            mysqlProducts = createTableDataset(admin, mysqlDatasourceId, "t183-mysql-products", "products");
        }
    }

    private DatasetFixture orders(Db db) {
        return db == Db.PG ? pgOrders : mysqlOrders;
    }

    private DatasetFixture products(Db db) {
        return db == Db.PG ? pgProducts : mysqlProducts;
    }

    // ---- 1. V6 migration verification ----------------------------------------------------------

    @Test
    void v6MigrationCreatesDashboardTablesConstraintsAndIndexes() {
        List<String> tables = jdbc.sql("""
                SELECT tablename FROM pg_tables
                 WHERE schemaname = 'public'
                   AND tablename IN ('dashboard', 'dashboard_chart', 'dashboard_filter_usage')
                 ORDER BY tablename""")
                .query(String.class).list();
        assertThat(tables).containsExactly("dashboard", "dashboard_chart", "dashboard_filter_usage");

        List<String> constraints = jdbc.sql("""
                SELECT conname FROM pg_constraint
                 WHERE conrelid IN ('dashboard'::regclass, 'dashboard_chart'::regclass,
                                    'dashboard_filter_usage'::regclass)
                 ORDER BY conname""")
                .query(String.class).list();
        assertThat(constraints).contains(
                "pk_dashboard",
                "fk_dashboard_owner_id",
                "ck_dashboard_name",
                "ck_dashboard_layout_array",
                "ck_dashboard_filters_array",
                "pk_dashboard_chart",
                "fk_dashboard_chart_dashboard_id",
                "fk_dashboard_chart_chart_id",
                "pk_dashboard_filter_usage",
                "fk_dashboard_filter_usage_dashboard_id",
                "fk_dashboard_filter_usage_dataset_id",
                "fk_dashboard_filter_usage_field");

        Map<String, String> fkDeleteActions = new LinkedHashMap<>();
        jdbc.sql("""
                SELECT conname, confdeltype::text AS action
                  FROM pg_constraint
                 WHERE contype = 'f'
                   AND conrelid IN ('dashboard'::regclass, 'dashboard_chart'::regclass,
                                    'dashboard_filter_usage'::regclass)""")
                .query((rs, n) -> Map.entry(rs.getString("conname"), rs.getString("action")))
                .list()
                .forEach(e -> fkDeleteActions.put(e.getKey(), e.getValue()));
        assertThat(fkDeleteActions)
                .containsEntry("fk_dashboard_owner_id", "r")
                .containsEntry("fk_dashboard_chart_dashboard_id", "c")
                .containsEntry("fk_dashboard_chart_chart_id", "r")
                .containsEntry("fk_dashboard_filter_usage_dashboard_id", "c")
                .containsEntry("fk_dashboard_filter_usage_dataset_id", "r")
                .containsEntry("fk_dashboard_filter_usage_field", "r");

        List<String> indexes = jdbc.sql("""
                SELECT indexname FROM pg_indexes
                 WHERE schemaname = 'public'
                   AND tablename IN ('dashboard', 'dashboard_chart', 'dashboard_filter_usage')""")
                .query(String.class).list();
        assertThat(indexes)
                .contains("ix_dashboard_owner_id", "ix_dashboard_chart_chart_id",
                        "ix_dashboard_filter_usage_field", "ix_dashboard_filter_usage_field_id")
                .doesNotContain("ix_dashboard_filter_usage_dataset_id");
    }

    // ---- 2. CRUD, ordered charts summary, and derived table consistency (数据模型 §1.1) -----------

    @Test
    void crudPersistsLayoutFiltersChartsSummaryAndKeepsDerivedTablesConsistent() throws Exception {
        long editorAId = createUser("EDITOR", "编辑A");
        long editorBId = createUser("EDITOR", "编辑B");
        ApiClient editorA = loginAs(editorAId);
        ApiClient editorB = loginAs(editorBId);

        // Chart 1 owned by A, Chart 2 owned by B; A can place B's chart on A's dashboard (US-62).
        long chart1 = publicChart(editorA, createChart(editorA, "A的销售额KPI",
                kpiSumSpec(pgOrders.id(), pgOrders.field("amount")))).get("id").asLong();
        long chart2 = publicChart(editorB, createChart(editorB, "B的区域柱图",
                barByRegionSpec(pgOrders.id(), pgOrders.field("region"), pgOrders.field("amount")))).get("id").asLong();
        long chart3 = createChart(editorA, "A的商品表",
                kpiCountSpec(pgProducts.id(), pgProducts.field("product_code"))).get("id").asLong();

        // Create empty dashboard (omitting layout and filters) and verify read-only/unknown fields ignored.
        Map<String, Object> emptyBody = new LinkedHashMap<>();
        emptyBody.put("name", "  空看板  ");
        emptyBody.put("description", "初始描述");
        emptyBody.put("id", 999999);
        emptyBody.put("ownerId", 999999);
        emptyBody.put("version", 42);
        emptyBody.put("unknownProp", "ignored");
        JsonNode created = okStatus(editorA.send(postJson("/api/dashboards", emptyBody)), 201);
        long dashId = created.get("id").asLong();

        assertThat(dashId).isPositive().isNotEqualTo(999999L);
        assertThat(created.get("name").asString()).isEqualTo("空看板");
        assertThat(created.get("description").asString()).isEqualTo("初始描述");
        assertThat(created.get("layout")).isEmpty();
        assertThat(created.get("filters")).isEmpty();
        assertThat(created.get("charts")).isEmpty();
        assertThat(created.get("ownerId").asLong()).isEqualTo(editorAId);
        assertThat(created.get("ownerName").asString()).isEqualTo("编辑A");
        assertThat(created.get("version").asLong()).isZero();
        assertDerivedTablesMatchJsonb(dashId);

        // B reads it later on.
        long version = publicDashboard(editorA, created).get("version").asLong();

        // Update with layout [chart2, chart1] (note order!) and two filters.
        List<Map<String, Object>> layout1 = List.of(
                layoutItem(chart2, 0, 0, 8, 6),
                layoutItem(chart1, 8, 0, 4, 6));
        List<Map<String, Object>> filters1 = List.of(
                selectFilter("f-region", "  区域  ", true, pgOrders.id(), pgOrders.field("region"),
                        List.of(chart1), List.of("华东")),
                dateRangeFilter("f-date", "下单日期", pgOrders.id(), pgOrders.field("order_date"),
                        List.of(), List.of("2025-12-29", "2026-01-04")));
        JsonNode updated1 = okStatus(editorA.send(putJson("/api/dashboards/" + dashId, Map.of(
                "name", "销售总览",
                "layout", layout1,
                "filters", filters1,
                "version", version))), 200);

        assertThat(updated1.get("version").asLong()).isEqualTo(version + 1);
        assertThat(updated1.get("description").isNull()).isTrue();
        assertThat(updated1.get("charts")).hasSize(2);
        // charts order matches layout order [chart2, chart1]
        assertThat(updated1.at("/charts/0/id").asLong()).isEqualTo(chart2);
        assertThat(updated1.at("/charts/0/name").asString()).isEqualTo("B的区域柱图");
        assertThat(updated1.at("/charts/0/chartType").asString()).isEqualTo("BAR");
        assertThat(updated1.at("/charts/0/datasetId").asLong()).isEqualTo(pgOrders.id());
        assertThat(updated1.at("/charts/0/ownerId").asLong()).isEqualTo(editorBId);
        assertThat(updated1.at("/charts/0/ownerName").asString()).isEqualTo("编辑B");
        assertThat(updated1.at("/charts/1/id").asLong()).isEqualTo(chart1);
        assertThat(updated1.at("/charts/1/ownerName").asString()).isEqualTo("编辑A");
        assertThat(updated1.at("/filters/0/name").asString()).isEqualTo("区域");
        assertDerivedTablesMatchJsonb(dashId);

        // GET returns the same layout, filters, and ordered chart summaries.
        JsonNode fetched = okStatus(editorB.send(get("/api/dashboards/" + dashId)), 200);
        assertThat(fetched.get("layout")).isEqualTo(updated1.get("layout"));
        assertThat(fetched.get("filters")).isEqualTo(updated1.get("filters"));
        assertThat(okStatus(editorA.send(get("/api/dashboards/" + dashId)), 200)).isEqualTo(updated1);
        // Somebody else is not told the visibility of the charts, not even of their own one.
        JsonNode chartsForOthers = updated1.get("charts").deepCopy();
        chartsForOthers.forEach(chart -> ((ObjectNode) chart).remove("visibility"));
        assertThat(fetched.get("charts")).isEqualTo(chartsForOthers);

        // Update again: remove chart2, add chart3, switch filter to products dataset.
        JsonNode updated2 = okStatus(editorA.send(putJson("/api/dashboards/" + dashId, Map.of(
                "name", "商品总览",
                "layout", List.of(layoutItem(chart3, 0, 0, 12, 4)),
                "filters", List.of(selectFilter("f-cat", "品类", false, pgProducts.id(), pgProducts.field("category"),
                        List.of(), List.of())),
                "version", version + 1))), 200);
        assertThat(updated2.get("version").asLong()).isEqualTo(version + 2);
        assertThat(updated2.get("charts")).hasSize(1);
        assertThat(updated2.at("/charts/0/id").asLong()).isEqualTo(chart3);
        assertDerivedTablesMatchJsonb(dashId);
        // Removed charts still exist!
        assertThat(editorB.send(get("/api/charts/" + chart2)).statusCode()).isEqualTo(200);

        // Delete dashboard: 204, derived rows cascaded, chart3 still exists!
        HttpResponse<String> deleted = editorA.send(delete("/api/dashboards/" + dashId));
        assertThat(deleted.statusCode()).isEqualTo(204);
        assertNotFound(editorA.send(get("/api/dashboards/" + dashId)), "DASHBOARD");
        assertThat(jdbc.sql("SELECT count(*) FROM dashboard_chart WHERE dashboard_id = ?")
                .param(dashId).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM dashboard_filter_usage WHERE dashboard_id = ?")
                .param(dashId).query(Long.class).single()).isZero();
        assertThat(editorA.send(get("/api/charts/" + chart3)).statusCode()).isEqualTo(200);
    }

    // ---- 3. Business validation on save --------------------------------------------------------

    @Test
    void rejectsInvalidLayoutAndFilterConfigurations() throws Exception {
        long chartId = createChart(admin, "校验图",
                kpiSumSpec(pgOrders.id(), pgOrders.field("amount"))).get("id").asLong();

        // x + w > 12 -> RANGE
        assertValidationError(admin.send(postJson("/api/dashboards", Map.of(
                "name", "超宽看板",
                "layout", List.of(layoutItem(chartId, 8, 0, 6, 4)),
                "filters", List.of()))),
                "layout[0].w", "RANGE");

        // Duplicate chartId -> DUPLICATE
        assertValidationError(admin.send(postJson("/api/dashboards", Map.of(
                "name", "重复图看板",
                "layout", List.of(layoutItem(chartId, 0, 0, 6, 4), layoutItem(chartId, 6, 0, 6, 4)),
                "filters", List.of()))),
                "layout[1].chartId", "DUPLICATE");

        // Non-existent chartId -> NOT_FOUND
        assertValidationError(admin.send(postJson("/api/dashboards", Map.of(
                "name", "缺图看板",
                "layout", List.of(layoutItem(chartId + 999_999L, 0, 0, 6, 4)),
                "filters", List.of()))),
                "layout[0].chartId", "NOT_FOUND");

        // BOOLEAN with multiple=true -> TYPE_MISMATCH on filters[0].multiple
        assertValidationError(admin.send(postJson("/api/dashboards", Map.of(
                "name", "布尔多选",
                "layout", List.of(layoutItem(chartId, 0, 0, 6, 4)),
                "filters", List.of(selectFilter("f-paid", "已支付", true, pgOrders.id(), pgOrders.field("is_paid"),
                        List.of(), List.of()))))),
                "filters[0].multiple", "TYPE_MISMATCH");

        // UNKNOWN field -> TYPE_MISMATCH
        assertValidationError(admin.send(postJson("/api/dashboards", Map.of(
                "name", "未知字段",
                "layout", List.of(),
                "filters", List.of(selectFilter("f-unk", "JSON", false, pgProducts.id(), pgProducts.field("spec_json"),
                        List.of(), List.of()))))),
                "filters[0].fieldId", "TYPE_MISMATCH");

        // Field belonging to another dataset -> NOT_FOUND
        assertValidationError(admin.send(postJson("/api/dashboards", Map.of(
                "name", "跨库字段",
                "layout", List.of(),
                "filters", List.of(selectFilter("f-wrong", "错字段", false, pgOrders.id(), pgProducts.field("category"),
                        List.of(), List.of()))))),
                "filters[0].fieldId", "NOT_FOUND");

        // excludedChartIds not in layout -> NOT_FOUND
        assertValidationError(admin.send(postJson("/api/dashboards", Map.of(
                "name", "排除错图",
                "layout", List.of(),
                "filters", List.of(selectFilter("f-ex", "区域", false, pgOrders.id(), pgOrders.field("region"),
                        List.of(chartId), List.of()))))),
                "filters[0].excludedChartIds[0]", "NOT_FOUND");

        // NUL character in string defaultValues -> 400 INVALID_VALUE (never PG jsonb 22P05 500)
        assertValidationError(admin.send(postJson("/api/dashboards", Map.of(
                "name", "含空字符默认值",
                "layout", List.of(),
                "filters", List.of(selectFilter("f-nul", "区域", false, pgOrders.id(), pgOrders.field("region"),
                        List.of(), List.of("bad\u0000value")))))),
                "filters[0].defaultValues[0]", "INVALID_VALUE");
    }

    // ---- 4. US-70 pagination, sort, search & wildcard escaping ---------------------------------

    @Test
    void listSupportsPaginationSortSearchAndWildcardEscaping() throws Exception {
        String tag = "t183list" + SEQUENCE.incrementAndGet();
        long chartId = createChart(admin, tag + "-chart",
                kpiSumSpec(pgOrders.id(), pgOrders.field("amount"))).get("id").asLong();

        long d1 = okStatus(admin.send(postJson("/api/dashboards", Map.of(
                "name", "a-" + tag + " 50% 折扣看板",
                "layout", List.of(layoutItem(chartId, 0, 0, 6, 4)),
                "filters", List.of()))), 201).get("id").asLong();
        long d2 = okStatus(admin.send(postJson("/api/dashboards", Map.of(
                "name", "b-" + tag + " 500 销售看板",
                "layout", List.of(),
                "filters", List.of()))), 201).get("id").asLong();
        long d3 = okStatus(admin.send(postJson("/api/dashboards", Map.of(
                "name", "c-" + tag + " snake_case 看板",
                "layout", List.of(),
                "filters", List.of()))), 201).get("id").asLong();

        // Escaped '%' matches only d1, not d2.
        JsonNode pct = okStatus(admin.send(get("/api/dashboards?q=" + encode(tag + " 50%"))), 200);
        assertThat(pct.get("total").asLong()).isEqualTo(1L);
        assertThat(pct.at("/items/0/id").asLong()).isEqualTo(d1);
        assertThat(pct.at("/items/0/chartCount").asInt()).isEqualTo(1);

        // Escaped '_' matches only d3.
        JsonNode underscore = okStatus(admin.send(get("/api/dashboards?q=" + encode(tag + " snake_case"))), 200);
        assertThat(underscore.get("total").asLong()).isEqualTo(1L);
        assertThat(underscore.at("/items/0/id").asLong()).isEqualTo(d3);
        assertThat(underscore.at("/items/0/chartCount").asInt()).isZero();

        // Sort by name ascending (a- < b- < c-, locale-independent) + pagination.
        JsonNode page1 = okStatus(admin.send(get("/api/dashboards?q=" + encode(tag) + "&sort=name,asc&page=1&size=2")), 200);
        assertThat(page1.get("total").asLong()).isEqualTo(3L);
        assertThat(page1.get("items")).hasSize(2);
        assertThat(page1.at("/items/0/id").asLong()).isEqualTo(d1);
        assertThat(page1.at("/items/1/id").asLong()).isEqualTo(d2);

        // Disallowed sort field -> 400 VALIDATION_FAILED
        assertError(admin.send(get("/api/dashboards?sort=ownerId,asc")), 400, "VALIDATION_FAILED");

        // Only with datasourceId, see DashboardAccessIT.
        assertThat(page1.at("/items/0").has("datasourceUsage")).isFalse();
    }

    // ---- 5. US-73 optimistic locking & concurrent updates --------------------------------------

    @Test
    void updateEnforcesOptimisticLockAndHandlesConcurrentWriters() throws Exception {
        long dashId = okStatus(admin.send(postJson("/api/dashboards", Map.of("name", "并发看板"))), 201)
                .get("id").asLong();

        // Stale version -> 409 VERSION_CONFLICT with currentVersion
        okStatus(admin.send(putJson("/api/dashboards/" + dashId, Map.of(
                "name", "版本1", "layout", List.of(), "filters", List.of(), "version", 0))), 200);
        HttpResponse<String> stale = admin.send(putJson("/api/dashboards/" + dashId, Map.of(
                "name", "过期写", "layout", List.of(), "filters", List.of(), "version", 0)));
        assertError(stale, 409, "VERSION_CONFLICT");
        assertThat(JSON.readTree(stale.body()).at("/details/currentVersion").asLong()).isEqualTo(1L);

        // Concurrent update with same version=1 -> exactly one 200 and one 409
        ApiClient secondSession = login(TestcontainersConfig.ADMIN_USERNAME, TestcontainersConfig.ADMIN_PASSWORD);
        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<HttpResponse<String>> f1 = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return admin.send(putJson("/api/dashboards/" + dashId, Map.of(
                        "name", "并发A", "layout", List.of(), "filters", List.of(), "version", 1)));
            });
            Future<HttpResponse<String>> f2 = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return secondSession.send(putJson("/api/dashboards/" + dashId, Map.of(
                        "name", "并发B", "layout", List.of(), "filters", List.of(), "version", 1)));
            });
            List<Integer> statuses = List.of(f1.get(10, TimeUnit.SECONDS).statusCode(),
                    f2.get(10, TimeUnit.SECONDS).statusCode());
            assertThat(statuses).containsExactlyInAnyOrder(200, 409);
        } finally {
            pool.shutdownNow();
        }
    }

    // ---- 6. Dual-DB (PG & MySQL) chart data, global filters, expected.json & filter values -----

    @Test
    void rejectsDecimalExpansionBeforeSavingChartOrDashboard() throws Exception {
        DatasetFixture ds = createSqlDataset(pgDatasourceId, "指数边界数据",
                "SELECT DISTINCT 1.1 AS amount FROM \"sample\".\"products\"");
        long amount = ds.field("amount");
        for (String input : List.of("1e-1001", "1e-1100", "1e-16384", "1e-2147483647", "1e309", "1e131072")) {
            BigDecimal value = new BigDecimal(input);
            Map<String, Object> spec = new HashMap<>(kpiCountSpec(ds.id(), amount));
            spec.put("filters", List.of(Map.of("fieldId", amount, "operator", "EQ", "values", List.of(value))));
            assertInvalidDecimal(spec, "filters[0].values[0]");
            spec.remove("filters");
            spec.put("options", Map.of("target", value));
            assertInvalidDecimal(spec, "options.target");
            assertValidationError(admin.send(postJson("/api/dashboards", Map.of(
                    "name", "指数默认值", "layout", List.of(), "filters", List.of(
                            selectFilter("price", "金额", false, ds.id(), amount, List.of(), List.of(value)))))),
                    "filters[0].defaultValues[0]", "TYPE_MISMATCH");
        }
    }

    private void assertInvalidDecimal(Map<String, Object> spec, String path) throws Exception {
        HttpResponse<String> response = admin.send(postJson("/api/charts", Map.of("name", "指数图表", "spec", spec)));
        assertError(response, 422, "CHART_SPEC_INVALID");
        JsonNode details = JSON.readTree(response.body()).get("details");
        assertThat(details.get("path").asString()).isEqualTo(path);
        assertThat(details.get("reason").asString()).isEqualTo("INVALID_STRUCTURE");
    }

    @ParameterizedTest
    @ValueSource(strings = {"9007199254740992.1", "-1e-1000"})
    void savedDecimalChartFilterMatchesThroughRepositoryAndDashboardSnapshot(String input) throws Exception {
        BigDecimal exact = new BigDecimal(input);
        DatasetFixture ds = createSqlDataset(pgDatasourceId, "精确图表数据",
                "SELECT DISTINCT " + exact + " AS amount FROM \"sample\".\"products\"");
        long amount = ds.field("amount");
        Map<String, Object> spec = new HashMap<>(kpiCountSpec(ds.id(), amount));
        spec.put("filters", List.of(Map.of("fieldId", amount, "operator", "EQ", "values", List.of(exact))));
        spec.put("options", Map.of("target", exact));
        long chart = createChart(admin, "精确图表", spec).get("id").asLong();
        String path = "/api/charts/" + chart;
        JsonNode saved = okStatus(admin.send(get(path)), 200);
        assertThat(saved.at("/spec/options/target").decimalValue()).isEqualByComparingTo(exact);
        assertThat(saved.at("/spec/filters/0/values/0").decimalValue()).isEqualByComparingTo(exact);
        assertThat(okStatus(admin.send(get(path + "/data")), 200).at("/rows/0/0").asLong()).isOne();

        long dash = okStatus(admin.send(postJson("/api/dashboards", Map.of(
                "name", "精确快照", "layout", List.of(layoutItem(chart, 0, 0, 4, 4)), "filters", List.of()))), 201)
                .get("id").asLong();
        JsonNode result = okStatus(admin.send(postChartData(dash, chart, List.of())), 200);
        assertThat(result.at("/rows/0/0").asLong()).isOne();
    }

    @Test
    void dashboardPreservesDecimalDefaultsAndDistinguishesAdjacentFilterValues() throws Exception {
        BigDecimal exact = new BigDecimal("9007199254740992.1");
        DatasetFixture ds = createSqlDataset(pgDatasourceId, "精确筛选数据",
                "SELECT DISTINCT 9007199254740992.1 AS amount FROM \"sample\".\"products\"");
        long amount = ds.field("amount");
        long chart = createChart(admin, "精确筛选", kpiCountSpec(ds.id(), amount)).get("id").asLong();
        long dash = okStatus(admin.send(postJson("/api/dashboards", Map.of(
                "name", "精确默认值", "layout", List.of(layoutItem(chart, 0, 0, 4, 4)),
                "filters", List.of(selectFilter("price", "金额", false, ds.id(), amount, List.of(), List.of(exact)))))),
                201).get("id").asLong();
        JsonNode saved = okStatus(admin.send(get("/api/dashboards/" + dash)), 200);
        assertThat(saved.at("/filters/0/defaultValues/0").decimalValue()).isEqualByComparingTo(exact);

        JsonNode match = okStatus(admin.send(postChartData(dash, chart,
                List.of(filterVal("price", List.of(exact))))), 200);
        JsonNode miss = okStatus(admin.send(postChartData(dash, chart,
                List.of(filterVal("price", List.of(new BigDecimal("9007199254740992.2")))))), 200);
        assertValidationError(admin.send(postChartData(dash, chart,
                List.of(filterVal("price", List.of(new BigDecimal("1e-1100")))))),
                "filterValues[0].values[0]", "TYPE_MISMATCH");
        assertThat(match.at("/rows/0/0").asLong()).isOne();
        assertThat(miss.at("/rows/0/0").asLong()).isZero();
    }

    @ParameterizedTest
    @EnumSource(Db.class)
    @ExtendWith(OutputCaptureExtension.class)
    void dualDbDashboardFiltersMatchExpectedJsonAndReportIgnoredFiltersAndValues(Db db, CapturedOutput output)
            throws Exception {
        DatasetFixture ord = orders(db);
        DatasetFixture prod = products(db);
        long viewerId = createUser("VIEWER", "看板查看者-" + db);
        ApiClient viewer = loginAs(viewerId);

        // Chart 1: KPI SUM(amount) on sales_orders
        long kpiAmount = publicChart(admin, createChart(admin, db + "-销售额KPI",
                kpiSumSpec(ord.id(), ord.field("amount")))).get("id").asLong();
        // Chart 2: Aggregate table on sales_orders (COUNT(order_id), SUM(quantity), SUM(amount))
        long aggOrders = publicChart(admin, createChart(admin, db + "-订单汇总表", Map.of(
                "specVersion", 1,
                "chartType", "TABLE",
                "datasetId", ord.id(),
                "mode", "AGGREGATE",
                "dimensions", List.of(),
                "measures", List.of(
                        Map.of("fieldId", ord.field("order_id"), "aggregation", "COUNT"),
                        Map.of("fieldId", ord.field("quantity"), "aggregation", "SUM"),
                        Map.of("fieldId", ord.field("amount"), "aggregation", "SUM"))))).get("id").asLong();
        // Chart 3: Chart on sales_orders that ALREADY has its own filter (is_paid = true) to verify AND merge
        long paidOrders = publicChart(admin, createChart(admin, db + "-已支付订单KPI", Map.of(
                "specVersion", 1,
                "chartType", "KPI",
                "datasetId", ord.id(),
                "measures", List.of(Map.of("fieldId", ord.field("order_id"), "aggregation", "COUNT")),
                "filters", List.of(Map.of("fieldId", ord.field("is_paid"), "operator", "EQ", "values", List.of(true))))))
                .get("id").asLong();
        // Chart 4: Chart on another dataset (products) to test cross-dataset ignoredFilterIds
        long prodChart = publicChart(admin, createChart(admin, db + "-商品总数KPI",
                kpiCountSpec(prod.id(), prod.field("product_code")))).get("id").asLong();

        long dashId = publicDashboard(admin, okStatus(admin.send(postJson("/api/dashboards", Map.of(
                "name", db + "-销售看板",
                "layout", List.of(
                        layoutItem(kpiAmount, 0, 0, 4, 4),
                        layoutItem(aggOrders, 4, 0, 8, 4),
                        layoutItem(paidOrders, 0, 4, 4, 4),
                        layoutItem(prodChart, 4, 4, 4, 4)),
                "filters", List.of(
                        selectFilter("f-region", "区域单选", false, ord.id(), ord.field("region"), List.of(), List.of("华东")),
                        selectFilter("f-regions", "区域多选", true, ord.id(), ord.field("region"), List.of(), List.of()),
                        selectFilter("f-excl", "仅KPI区域", false, ord.id(), ord.field("region"), List.of(aggOrders), List.of()),
                        dateRangeFilter("f-date", "下单日期", ord.id(), ord.field("order_date"), List.of(), List.of()),
                        dateRangeFilter("f-time", "下单时间", ord.id(), ord.field("order_time"), List.of(), List.of()))))), 201))
                .get("id").asLong();

        // (a) Single SELECT region = "华东" -> both sales_orders charts strictly match expected.json!
        JsonNode eastExpected = expectedFilter("filters", "region_eq_east");
        List<Map<String, Object>> eastReq = List.of(filterVal("f-region", List.of("华东")));
        JsonNode kpiEast = okStatus(viewer.send(postChartData(dashId, kpiAmount, eastReq)), 200);
        assertThat(output.getAll().lines())
                .filteredOn(line -> line.contains("query.executed entry=DASHBOARD_CHART_DATA "))
                .singleElement()
                .asString().contains(" chartId=" + kpiAmount + " dashboardId=" + dashId + " ");
        JsonNode aggEast = okStatus(viewer.send(postChartData(dashId, aggOrders, eastReq)), 200);
        assertThat(kpiEast.get("ignoredFilterIds")).isEmpty();
        assertThat(aggEast.get("ignoredFilterIds")).isEmpty();
        assertThat(kpiEast.at("/rows/0/0").decimalValue()).isEqualByComparingTo(eastExpected.get("amount").asString());
        assertThat(aggEast.at("/rows/0/0").asLong()).isEqualTo(eastExpected.get("orders").asLong());
        assertThat(aggEast.at("/rows/0/1").asLong()).isEqualTo(eastExpected.get("quantity").asLong());
        assertThat(aggEast.at("/rows/0/2").decimalValue()).isEqualByComparingTo(eastExpected.get("amount").asString());

        // (b) Multi SELECT region IN ["华东", "华北"] -> strictly matches expected.json!
        JsonNode eastNorthExpected = expectedFilter("filters", "region_in_east_north");
        JsonNode aggEastNorth = okStatus(viewer.send(postChartData(dashId, aggOrders,
                List.of(filterVal("f-regions", List.of("华东", "华北"))))), 200);
        assertThat(aggEastNorth.at("/rows/0/0").asLong()).isEqualTo(eastNorthExpected.get("orders").asLong());
        assertThat(aggEastNorth.at("/rows/0/1").asLong()).isEqualTo(eastNorthExpected.get("quantity").asLong());
        assertThat(aggEastNorth.at("/rows/0/2").decimalValue())
                .isEqualByComparingTo(eastNorthExpected.get("amount").asString());

        // (c) DATE_RANGE on DATE (order_date) AND on DATETIME (order_time) -> strictly match expected.json!
        JsonNode focusWeek = expectedFilter("filters", "order_date_between_focus_week");
        for (String dateFilterId : List.of("f-date", "f-time")) {
            List<Map<String, Object>> rangeReq = List.of(filterVal(dateFilterId, List.of("2025-12-29", "2026-01-04")));
            JsonNode kpiRange = okStatus(viewer.send(postChartData(dashId, kpiAmount, rangeReq)), 200);
            JsonNode aggRange = okStatus(viewer.send(postChartData(dashId, aggOrders, rangeReq)), 200);
            assertThat(kpiRange.at("/rows/0/0").decimalValue()).isEqualByComparingTo(focusWeek.get("amount").asString());
            assertThat(aggRange.at("/rows/0/0").asLong()).isEqualTo(focusWeek.get("orders").asLong());
            assertThat(aggRange.at("/rows/0/1").asLong()).isEqualTo(focusWeek.get("quantity").asLong());
            assertThat(aggRange.at("/rows/0/2").decimalValue()).isEqualByComparingTo(focusWeek.get("amount").asString());
        }

        // (d) Open-ended DATE_RANGE [null, "2025-12-31"] (LTE) and ["2026-01-01", null] (GTE)
        JsonNode lteExpected = expectedFilter("date_filters", "order_date_lte_new_years_eve");
        List<Object> lteValues = new ArrayList<>();
        lteValues.add(null);
        lteValues.add("2025-12-31");
        JsonNode aggLte = okStatus(viewer.send(postChartData(dashId, aggOrders,
                List.of(filterVal("f-date", lteValues)))), 200);
        assertThat(aggLte.at("/rows/0/0").asLong()).isEqualTo(lteExpected.get("orders").asLong());
        assertThat(aggLte.at("/rows/0/2").decimalValue()).isEqualByComparingTo(lteExpected.get("amount").asString());

        JsonNode gteExpected = expectedFilter("date_filters", "order_date_gt_new_years_eve");
        List<Object> gteValues = new ArrayList<>();
        gteValues.add("2026-01-01");
        gteValues.add(null);
        JsonNode aggGte = okStatus(viewer.send(postChartData(dashId, aggOrders,
                List.of(filterVal("f-date", gteValues)))), 200);
        assertThat(aggGte.at("/rows/0/0").asLong()).isEqualTo(gteExpected.get("orders").asLong());

        // (e) Chart's own filter (is_paid=true) ANDs with dashboard filter (region=华东)
        JsonNode paidAll = okStatus(viewer.send(postChartData(dashId, paidOrders, List.of())), 200);
        assertThat(paidAll.at("/rows/0/0").asLong())
                .isEqualTo(expectedFilter("filters", "is_paid_true").get("orders").asLong());
        JsonNode paidEast = okStatus(viewer.send(postChartData(dashId, paidOrders, eastReq)), 200);
        long paidEastCount = paidEast.at("/rows/0/0").asLong();
        assertThat(paidEastCount).isPositive().isLessThan(eastExpected.get("orders").asLong());

        // (f) ignoredFilterIds: cross-dataset chart ignores sales_orders filters; excluded chart ignores f-excl
        JsonNode prodRes = okStatus(viewer.send(postChartData(dashId, prodChart,
                List.of(filterVal("f-region", List.of("华东")),
                        filterVal("f-date", List.of("2025-12-29", "2026-01-04"))))), 200);
        assertThat(prodRes.at("/rows/0/0").asLong()).isEqualTo(12L);
        assertThat(asStrings(prodRes.get("ignoredFilterIds"))).containsExactly("f-region", "f-date");

        JsonNode exclRes = okStatus(viewer.send(postChartData(dashId, aggOrders,
                List.of(filterVal("f-excl", List.of("华东"))))), 200);
        assertThat(asStrings(exclRes.get("ignoredFilterIds"))).containsExactly("f-excl");
        assertThat(exclRes.at("/rows/0/0").asLong())
                .isEqualTo(EXPECTED.at("/sales_orders/totals/orders").asLong());

        // (g) Type mismatch in filterValues -> 400 VALIDATION_FAILED via ExtraFilterException
        assertValidationError(viewer.send(postChartData(dashId, aggOrders,
                List.of(filterVal("f-region", List.of(12345))))),
                "filterValues[0].values[0]", "TYPE_MISMATCH");

        // (h) Filter candidate values (US-35): SELECT returns sorted distinct non-null values, q searches,
        //     DATE_RANGE -> 400 TYPE_MISMATCH, unknown filterId -> 404 DASHBOARD_FILTER
        JsonNode regionVals = okStatus(viewer.send(get("/api/dashboards/" + dashId + "/filters/f-region/values")), 200);
        assertThat(output.getAll().lines())
                .filteredOn(line -> line.contains("query.executed entry=DASHBOARD_FILTER_VALUES "))
                .singleElement()
                .asString().contains(" chartId=- dashboardId=" + dashId + " ");
        assertThat(regionVals.get("truncated").asBoolean()).isFalse();
        assertThat(asStrings(regionVals.get("values"))).containsExactlyInAnyOrder("华东", "华中", "华北", "华南", "西部");

        JsonNode regionSearch = okStatus(viewer.send(
                get("/api/dashboards/" + dashId + "/filters/f-region/values?q=" + encode("华东"))), 200);
        assertThat(asStrings(regionSearch.get("values"))).containsExactly("华东");

        assertValidationError(viewer.send(get("/api/dashboards/" + dashId + "/filters/f-date/values")),
                "filterId", "TYPE_MISMATCH");
        assertNotFound(viewer.send(get("/api/dashboards/" + dashId + "/filters/no-such-filter/values")),
                "DASHBOARD_FILTER");
        // Chart not placed on this dashboard -> 404 CHART
        long unplacedChart = createChart(admin, db + "-未放置图",
                kpiCountSpec(prod.id(), prod.field("product_code"))).get("id").asLong();
        assertNotFound(viewer.send(postChartData(dashId, unplacedChart, List.of())), "CHART");
    }

    // ---- 7. US-72 reference protection from dashboards -----------------------------------------

    @Test
    void dashboardReferencesBlockDeletingChartDatasetSqlFieldAndUserAndDeduplicateFilters() throws Exception {
        long ownerAId = createUser("EDITOR", "引用所有者A");
        long ownerBId = createUser("EDITOR", "看板所有者B");
        ApiClient editorA = loginAs(ownerAId);
        ApiClient editorB = loginAs(ownerBId);

        long ownedDs = saveDatasource("POSTGRESQL", SamplePg.host(), SamplePg.port(), SamplePg.DATABASE,
                SamplePg.READER, SamplePg.READER_PASSWORD, ownerAId);
        sync.sync(ownedDs);

        // SQL dataset on ownedDs (owned by ADMIN) and table dataset owned by A
        DatasetFixture sqlDs = createSqlDataset(ownedDs, "t183-sql-ref",
                "SELECT region, city, amount FROM \"sample\".\"sales_orders\"");
        long chartOnSql = publicChart(editorA, createChart(editorA, "SQL图表",
                kpiSumSpec(sqlDs.id(), sqlDs.field("amount")))).get("id").asLong();

        // Dashboard owned by B places A's chart AND binds TWO filters to the SAME SQL dataset & SAME field `region`
        // (tests both DatasetRefsFromDashboards and FieldRefsFromDashboards deduplication!).
        long dashByB = okStatus(editorB.send(postJson("/api/dashboards", Map.of(
                "name", "B的引用看板",
                "layout", List.of(layoutItem(chartOnSql, 0, 0, 6, 4)),
                "filters", List.of(
                        selectFilter("f-reg-1", "区域1", false, sqlDs.id(), sqlDs.field("region"), List.of(), List.of()),
                        selectFilter("f-reg-2", "区域2", true, sqlDs.id(), sqlDs.field("region"), List.of(), List.of()))))), 201)
                .get("id").asLong();

        // 1) Deleting chart blocked by dashboard -> 409 RESOURCE_IN_USE with DASHBOARD ref
        HttpResponse<String> delChart = editorA.send(delete("/api/charts/" + chartOnSql));
        assertError(delChart, 409, "RESOURCE_IN_USE");
        JsonNode chartRefDetails = JSON.readTree(delChart.body()).get("details");
        assertThat(chartRefDetails.get("total").asLong()).isEqualTo(1L);
        assertRef(chartRefDetails.at("/references/0"), "DASHBOARD", dashByB, ownerBId, "看板所有者B");

        // 2) Deleting dataset blocked by both chart AND dashboard (deduplicated: 1 chart + 1 dashboard = 2, ordered CHART -> DASHBOARD)
        HttpResponse<String> delDataset = admin.send(delete("/api/datasets/" + sqlDs.id()));
        assertError(delDataset, 409, "RESOURCE_IN_USE");
        JsonNode dsRefDetails = JSON.readTree(delDataset.body()).get("details");
        assertThat(dsRefDetails.get("total").asLong()).isEqualTo(2L);
        assertThat(dsRefDetails.get("references")).hasSize(2);
        assertRef(dsRefDetails.at("/references/0"), "CHART", chartOnSql, ownerAId, "引用所有者A");
        assertRef(dsRefDetails.at("/references/1"), "DASHBOARD", dashByB, ownerBId, "看板所有者B");

        // 3) Dropping `region` column from SQL dataset blocked by dashboard filters -> 422 DATASET_FIELD_IN_USE (deduplicated total=1)
        HttpResponse<String> dropRegion = admin.send(putJson("/api/datasets/" + sqlDs.id() + "/sql", Map.of(
                "sql", "SELECT city, amount FROM \"sample\".\"sales_orders\"",
                "version", 0)));
        assertError(dropRegion, 422, "DATASET_FIELD_IN_USE");
        JsonNode fieldRefDetails = JSON.readTree(dropRegion.body()).get("details");
        assertThat(fieldRefDetails.get("total").asLong()).isEqualTo(1L);
        assertThat(fieldRefDetails.get("references")).hasSize(1);
        assertThat(fieldRefDetails.at("/fields/0/columnName").asString()).isEqualTo("region");
        assertRef(fieldRefDetails.at("/references/0"), "DASHBOARD", dashByB, ownerBId, "看板所有者B");

        // 4) Deleting user B (who owns dashByB) blocked -> 409 RESOURCE_IN_USE with DASHBOARD ref
        HttpResponse<String> delUserB = admin.send(delete("/api/users/" + ownerBId));
        assertError(delUserB, 409, "RESOURCE_IN_USE");
        JsonNode userBDetails = JSON.readTree(delUserB.body()).get("details");
        assertThat(userBDetails.get("total").asLong()).isEqualTo(1L);
        assertRef(userBDetails.at("/references/0"), "DASHBOARD", dashByB, ownerBId, "看板所有者B");

        // 5) Once dashboard is deleted, SQL field removal, chart delete, dataset delete, and user B delete all succeed!
        assertThat(editorB.send(delete("/api/dashboards/" + dashByB)).statusCode()).isEqualTo(204);
        assertThat(admin.send(putJson("/api/datasets/" + sqlDs.id() + "/sql", Map.of(
                "sql", "SELECT city, amount FROM \"sample\".\"sales_orders\"",
                "version", 0))).statusCode()).isEqualTo(200);
        assertThat(editorA.send(delete("/api/charts/" + chartOnSql)).statusCode()).isEqualTo(204);
        assertThat(admin.send(delete("/api/datasets/" + sqlDs.id())).statusCode()).isEqualTo(204);
        assertThat(admin.send(delete("/api/users/" + ownerBId)).statusCode()).isEqualTo(204);
    }

    @Test
    void allFourDashboardReferenceProvidersTruncateAtLimitOneAndCountDistinct() throws Exception {
        long ownerId = createUser("EDITOR", "截断测试所有者");
        ApiClient owner = loginAs(ownerId);
        DatasetFixture ds = createTableDataset(admin, pgDatasourceId, "t183-trunc-ds", "sales_orders");
        long regionFieldId = ds.field("region");
        long chartId = publicChart(admin, createChart(admin, "t183-trunc-chart",
                kpiSumSpec(ds.id(), ds.field("amount")))).get("id").asLong();

        // Create 2 dashboards owned by ownerId, each placing chartId and binding 2 filters to (ds, regionFieldId)
        // (4 dashboard_filter_usage rows across 2 distinct dashboards).
        List<Map<String, Object>> twoFiltersSameField = List.of(
                selectFilter("f1", "区域1", false, ds.id(), regionFieldId, List.of(), List.of()),
                selectFilter("f2", "区域2", true, ds.id(), regionFieldId, List.of(), List.of()));
        long d1 = okStatus(owner.send(postJson("/api/dashboards", Map.of(
                "name", "截断看板1",
                "layout", List.of(layoutItem(chartId, 0, 0, 6, 4)),
                "filters", twoFiltersSameField))), 201).get("id").asLong();
        okStatus(owner.send(postJson("/api/dashboards", Map.of(
                "name", "截断看板2",
                "layout", List.of(layoutItem(chartId, 0, 0, 6, 4)),
                "filters", twoFiltersSameField))), 201);

        Map<ReferencedType, ReferenceProvider> dashboardProviders = new HashMap<>();
        for (ReferenceProvider provider : referenceProviders) {
            if (provider.getClass().getPackageName().equals("org.aibi.dashboard.references")) {
                dashboardProviders.put(provider.referencedType(), provider);
            }
        }
        assertThat(dashboardProviders).containsOnlyKeys(
                ReferencedType.CHART, ReferencedType.DATASET, ReferencedType.DATASET_FIELD, ReferencedType.USER);

        // limit = 1 triggers the count(*) / count(DISTINCT dashboard_id) fallback on every provider.
        Map<ReferencedType, Long> targets = Map.of(
                ReferencedType.CHART, chartId,
                ReferencedType.DATASET, ds.id(),
                ReferencedType.DATASET_FIELD, regionFieldId,
                ReferencedType.USER, ownerId);
        CurrentUser viewer = new CurrentUser(ownerId, Role.EDITOR);
        for (Map.Entry<ReferencedType, Long> entry : targets.entrySet()) {
            References refs = dashboardProviders.get(entry.getKey()).find(entry.getValue(), 1, viewer);
            assertThat(refs.total()).as("distinct total for %s", entry.getKey()).isEqualTo(2L);
            assertThat(refs.references()).as("truncated list for %s", entry.getKey()).hasSize(1);
            assertThat(refs.references().getFirst().type()).isEqualTo(ResourceType.DASHBOARD);
            assertThat(refs.references().getFirst().id()).isEqualTo(d1);
            assertThat(refs.references().getFirst().ownerId()).isEqualTo(ownerId);
            assertThat(refs.references().getFirst().ownerName()).isEqualTo("截断测试所有者");
            assertThat(refs.references().getFirst().accessible()).isTrue();
        }
    }

    // ---- 8. PRD §2.3 full authorization, ownership, CSRF & VIEWER filter-injection matrix ------

    @Test
    void enforcesRoleOwnershipCsrfAndFilterInjectionMatrixOnNineEndpoints() throws Exception {
        long editorAId = createUser("EDITOR", "权限编辑A");
        long editorBId = createUser("EDITOR", "权限编辑B");
        long viewerId = createUser("VIEWER", "权限查看者");
        ApiClient editorA = loginAs(editorAId);
        ApiClient editorB = loginAs(editorBId);
        ApiClient viewer = loginAs(viewerId);
        ApiClient anonWithCsrf = new ApiClient(port).withCsrf();

        long chartId = publicChart(editorA, createChart(editorA, "权限测试图",
                kpiSumSpec(pgOrders.id(), pgOrders.field("amount")))).get("id").asLong();

        // Two dashboards so we can test VIEWER passing a filterId from dash2 to dash1.
        JsonNode dashboard1 = publicDashboard(editorA, okStatus(editorA.send(postJson("/api/dashboards", Map.of(
                "name", "A的看板",
                "layout", List.of(layoutItem(chartId, 0, 0, 6, 4)),
                "filters", List.of(selectFilter("f-dash1", "区域", false, pgOrders.id(), pgOrders.field("region"),
                        List.of(), List.of()))))), 201));
        long dash1 = dashboard1.get("id").asLong();
        long version = dashboard1.get("version").asLong();
        okStatus(editorA.send(postJson("/api/dashboards", Map.of(
                "name", "A的第二看板",
                "layout", List.of(),
                "filters", List.of(selectFilter("f-dash2-secret", "其他筛选", false, pgOrders.id(), pgOrders.field("city"),
                        List.of(), List.of()))))), 201);

        long countBefore = countDashboards();
        Map<String, Object> validCreate = Map.of("name", "越权新建", "layout", List.of(), "filters", List.of());
        Map<String, Object> validUpdate = Map.of("name", "越权修改", "layout", List.of(), "filters", List.of(),
                "version", version);
        String visibility = "/api/dashboards/" + dash1 + "/visibility";
        Map<String, Object> validVisibility = Map.of("visibility", "SPECIFIC_USERS", "userIds", List.of(viewerId),
                "version", version);

        // Missing CSRF header -> 403 CSRF_INVALID on all 5 non-GET endpoints (unauthenticated & authenticated)
        assertError(new ApiClient(port).sendRaw(postJson("/api/dashboards", validCreate)), 403, "CSRF_INVALID");
        assertError(new ApiClient(port).sendRaw(postChartData(dash1, chartId, List.of())), 403, "CSRF_INVALID");
        assertError(editorA.sendRaw(postJson("/api/dashboards", validCreate)), 403, "CSRF_INVALID");
        assertError(editorA.sendRaw(putJson("/api/dashboards/" + dash1, validUpdate)), 403, "CSRF_INVALID");
        assertError(editorA.sendRaw(putJson(visibility, validVisibility)), 403, "CSRF_INVALID");
        assertError(editorA.sendRaw(delete("/api/dashboards/" + dash1)), 403, "CSRF_INVALID");
        assertError(editorA.sendRaw(postChartData(dash1, chartId, List.of())), 403, "CSRF_INVALID");
        assertError(viewer.sendRaw(postChartData(dash1, chartId, List.of())), 403, "CSRF_INVALID");

        // Unauthenticated (with valid CSRF) -> 401 UNAUTHENTICATED on all 9 endpoints
        assertError(anonWithCsrf.send(get("/api/dashboards")), 401, "UNAUTHENTICATED");
        assertError(anonWithCsrf.send(postJson("/api/dashboards", validCreate)), 401, "UNAUTHENTICATED");
        assertError(anonWithCsrf.send(get("/api/dashboards/" + dash1)), 401, "UNAUTHENTICATED");
        assertError(anonWithCsrf.send(putJson("/api/dashboards/" + dash1, validUpdate)), 401, "UNAUTHENTICATED");
        assertError(anonWithCsrf.send(get(visibility)), 401, "UNAUTHENTICATED");
        assertError(anonWithCsrf.send(putJson(visibility, validVisibility)), 401, "UNAUTHENTICATED");
        assertError(anonWithCsrf.send(delete("/api/dashboards/" + dash1)), 401, "UNAUTHENTICATED");
        assertError(anonWithCsrf.send(postChartData(dash1, chartId, List.of())), 401, "UNAUTHENTICATED");
        assertError(anonWithCsrf.send(get("/api/dashboards/" + dash1 + "/filters/f-dash1/values")), 401, "UNAUTHENTICATED");

        // VIEWER write endpoints -> 403 FORBIDDEN
        assertError(viewer.send(postJson("/api/dashboards", validCreate)), 403, "FORBIDDEN");
        assertError(viewer.send(putJson("/api/dashboards/" + dash1, validUpdate)), 403, "FORBIDDEN");
        assertError(viewer.send(delete("/api/dashboards/" + dash1)), 403, "FORBIDDEN");

        // Non-owner EDITOR -> 403 FORBIDDEN on PUT and DELETE
        assertError(editorB.send(putJson("/api/dashboards/" + dash1, validUpdate)), 403, "FORBIDDEN");
        assertError(editorB.send(delete("/api/dashboards/" + dash1)), 403, "FORBIDDEN");

        // Verify zero state mutations after all rejected attempts (PRD §2.3 item 5)!
        assertThat(countDashboards()).isEqualTo(countBefore);
        JsonNode unchanged = okStatus(editorA.send(get("/api/dashboards/" + dash1)), 200);
        assertThat(unchanged.get("name").asString()).isEqualTo("A的看板");
        assertThat(unchanged.get("version").asLong()).isEqualTo(version);
        JsonNode unchangedVisibility = okStatus(editorA.send(get(visibility)), 200);
        assertThat(unchangedVisibility.get("visibility").asString()).isEqualTo("ALL_USERS");
        assertThat(unchangedVisibility.get("users")).isEmpty();

        // VIEWER read / chart data / filter values -> 200
        assertThat(viewer.send(get("/api/dashboards")).statusCode()).isEqualTo(200);
        assertThat(viewer.send(get("/api/dashboards/" + dash1)).statusCode()).isEqualTo(200);
        assertThat(viewer.send(postChartData(dash1, chartId,
                List.of(filterVal("f-dash1", List.of("华东"))))).statusCode()).isEqualTo(200);
        assertThat(viewer.send(get("/api/dashboards/" + dash1 + "/filters/f-dash1/values")).statusCode()).isEqualTo(200);

        // VIEWER passing filterId belonging to another dashboard -> 400 VALIDATION_FAILED (PRD US-63)
        assertValidationError(viewer.send(postChartData(dash1, chartId,
                List.of(filterVal("f-dash2-secret", List.of("上海"))))),
                "filterValues[0].filterId", "NOT_FOUND");

        // ADMIN can update and delete another user's dashboard (PRD §1, §2.3 item 4)
        JsonNode adminUpdated = okStatus(admin.send(putJson("/api/dashboards/" + dash1, Map.of(
                "name", "管理员改名",
                "layout", List.of(layoutItem(chartId, 0, 0, 6, 4)),
                "filters", List.of(),
                "version", version))), 200);
        assertThat(adminUpdated.get("name").asString()).isEqualTo("管理员改名");
        assertThat(adminUpdated.get("version").asLong()).isEqualTo(version + 1);
        assertThat(admin.send(delete("/api/dashboards/" + dash1)).statusCode()).isEqualTo(204);
    }

    // ---- helpers -------------------------------------------------------------------------------

    /** Independent extractor verifying 数据模型 §1.1 rule 2: derived tables == JSONB content. */
    private void assertDerivedTablesMatchJsonb(long dashboardId) {
        Map<String, Object> row = jdbc.sql("SELECT layout::text AS layout, filters::text AS filters FROM dashboard WHERE id = ?")
                .param(dashboardId).query().singleRow();
        JsonNode layoutJson = JSON.readTree((String) row.get("layout"));
        JsonNode filtersJson = JSON.readTree((String) row.get("filters"));

        Set<Long> expectedCharts = new TreeSet<>();
        layoutJson.forEach(item -> expectedCharts.add(item.get("chartId").asLong()));

        List<Long> actualCharts = jdbc.sql("SELECT chart_id FROM dashboard_chart WHERE dashboard_id = ? ORDER BY chart_id")
                .param(dashboardId).query(Long.class).list();
        assertThat(actualCharts).containsExactlyElementsOf(expectedCharts);

        Map<String, List<Long>> expectedFilters = new LinkedHashMap<>();
        filtersJson.forEach(f -> expectedFilters.put(f.get("id").asString(),
                List.of(f.get("datasetId").asLong(), f.get("fieldId").asLong())));

        Map<String, List<Long>> actualFilters = new LinkedHashMap<>();
        jdbc.sql("SELECT filter_id, dataset_id, field_id FROM dashboard_filter_usage WHERE dashboard_id = ? ORDER BY filter_id")
                .param(dashboardId)
                .query((rs, n) -> Map.entry(rs.getString("filter_id"),
                        List.of(rs.getLong("dataset_id"), rs.getLong("field_id"))))
                .list()
                .forEach(e -> actualFilters.put(e.getKey(), e.getValue()));
        assertThat(actualFilters).isEqualTo(expectedFilters);
    }

    private long countDashboards() {
        return jdbc.sql("SELECT count(*) FROM dashboard").query(Long.class).single();
    }

    private static JsonNode expectedFilter(String section, String name) {
        for (JsonNode f : EXPECTED.get("sales_orders").get(section)) {
            if (f.get("name").asString().equals(name)) {
                return f;
            }
        }
        throw new IllegalArgumentException("missing expected filter " + section + "/" + name);
    }

    private static Map<String, Object> layoutItem(long chartId, int x, int y, int w, int h) {
        return Map.of("chartId", chartId, "x", x, "y", y, "w", w, "h", h);
    }

    private static Map<String, Object> selectFilter(String id, String name, boolean multiple, long datasetId,
            long fieldId, List<Long> excludedChartIds, List<Object> defaultValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", id);
        map.put("name", name);
        map.put("type", "SELECT");
        map.put("multiple", multiple);
        map.put("datasetId", datasetId);
        map.put("fieldId", fieldId);
        map.put("excludedChartIds", excludedChartIds);
        map.put("defaultValues", defaultValues);
        return map;
    }

    private static Map<String, Object> dateRangeFilter(String id, String name, long datasetId, long fieldId,
            List<Long> excludedChartIds, List<Object> defaultValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", id);
        map.put("name", name);
        map.put("type", "DATE_RANGE");
        map.put("datasetId", datasetId);
        map.put("fieldId", fieldId);
        map.put("excludedChartIds", excludedChartIds);
        map.put("defaultValues", defaultValues);
        return map;
    }

    private static Map<String, Object> filterVal(String filterId, List<Object> values) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("filterId", filterId);
        map.put("values", values);
        return map;
    }

    private static Map<String, Object> kpiSumSpec(long datasetId, long fieldId) {
        return Map.of(
                "specVersion", 1,
                "chartType", "KPI",
                "datasetId", datasetId,
                "measures", List.of(Map.of("fieldId", fieldId, "aggregation", "SUM")));
    }

    private static Map<String, Object> kpiCountSpec(long datasetId, long fieldId) {
        return Map.of(
                "specVersion", 1,
                "chartType", "KPI",
                "datasetId", datasetId,
                "measures", List.of(Map.of("fieldId", fieldId, "aggregation", "COUNT")));
    }

    private static Map<String, Object> barByRegionSpec(long datasetId, long regionField, long amountField) {
        return Map.of(
                "specVersion", 1,
                "chartType", "BAR",
                "datasetId", datasetId,
                "dimensions", List.of(Map.of("fieldId", regionField)),
                "measures", List.of(Map.of("fieldId", amountField, "aggregation", "SUM")));
    }

    private HttpRequest.Builder postChartData(long dashboardId, long chartId, List<Map<String, Object>> filterValues) {
        return postJson("/api/dashboards/" + dashboardId + "/charts/" + chartId + "/data",
                Map.of("filterValues", filterValues));
    }

    private long saveDatasource(String type, String host, int dsPort, String database, String username,
            String password, long ownerId) {
        return jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'UTC', 'READ_ONLY', now(), ?, now(), now())
                RETURNING id""")
                .params("t183-ds-" + SEQUENCE.incrementAndGet(), type, host, dsPort, database, username,
                        cipher.encrypt(password), ownerId)
                .query(Long.class).single();
    }

    private DatasetFixture createTableDataset(ApiClient client, long dsId, String name, String table) throws Exception {
        JsonNode ds = okStatus(client.send(postJson("/api/datasets", Map.of(
                "name", name, "datasourceId", dsId, "schema", "sample", "table", table))), 201);
        return toFixture(ds);
    }

    private DatasetFixture createSqlDataset(long dsId, String name, String sql) throws Exception {
        JsonNode ds = okStatus(admin.send(postJson("/api/datasets/sql", Map.of(
                "name", name, "datasourceId", dsId, "sql", sql))), 201);
        return toFixture(ds);
    }

    private static DatasetFixture toFixture(JsonNode ds) {
        Map<String, Long> fields = new HashMap<>();
        for (JsonNode f : ds.get("fields")) {
            fields.put(f.get("columnName").asString(), f.get("id").asLong());
        }
        return new DatasetFixture(ds.get("id").asLong(), Map.copyOf(fields));
    }

    private JsonNode createChart(ApiClient client, String name, Map<String, Object> spec) throws Exception {
        return okStatus(client.send(postJson("/api/charts", Map.of("name", name, "spec", spec))), 201);
    }

    private long createUser(String role, String displayName) throws Exception {
        int n = SEQUENCE.incrementAndGet();
        JsonNode res = okStatus(admin.send(postJson("/api/users", Map.of(
                "username", "t183_" + n,
                "displayName", displayName,
                "role", role,
                "password", USER_PASSWORD))), 201);
        return res.get("id").asLong();
    }

    private ApiClient loginAs(long userId) throws Exception {
        String username = jdbc.sql("SELECT username FROM app_user WHERE id = ?")
                .param(userId).query(String.class).single();
        return login(username, USER_PASSWORD);
    }

    private ApiClient login(String username, String password) throws Exception {
        ApiClient client = new ApiClient(port).withCsrf();
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/api/auth/login"))
                .header("Content-Type", "application/json")
                .header("X-Forwarded-For", "198.24.183." + (SEQUENCE.incrementAndGet() % 200 + 1))
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of(
                        "username", username, "password", password)))));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return client.withCsrf();
    }

    private HttpRequest.Builder get(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET();
    }

    private HttpRequest.Builder delete(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).DELETE();
    }

    private HttpRequest.Builder postJson(String path, Object body) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }

    private HttpRequest.Builder putJson(String path, Object body) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static JsonNode okStatus(HttpResponse<String> response, int expectedStatus) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(expectedStatus);
        return JSON.readTree(response.body());
    }

    private static List<String> asStrings(JsonNode array) {
        List<String> list = new ArrayList<>();
        array.forEach(n -> list.add(n.asString()));
        return list;
    }

    private static void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(JSON.readTree(response.body()).get("code").asString()).isEqualTo(code);
    }

    private static void assertNotFound(HttpResponse<String> response, String resourceType) {
        assertError(response, 404, "NOT_FOUND");
        assertThat(JSON.readTree(response.body()).at("/details/resourceType").asString()).isEqualTo(resourceType);
    }

    private static void assertValidationError(HttpResponse<String> response, String field, String code) {
        assertError(response, 400, "VALIDATION_FAILED");
        JsonNode errors = JSON.readTree(response.body()).get("fieldErrors");
        assertThat(errors).isNotEmpty();
        assertThat(errors.get(0).get("field").asString()).isEqualTo(field);
        assertThat(errors.get(0).get("code").asString()).isEqualTo(code);
    }

    private static void assertRef(JsonNode ref, String type, long id, long ownerId, String ownerName) {
        assertThat(ref.get("type").asString()).isEqualTo(type);
        assertThat(ref.get("id").asLong()).isEqualTo(id);
        assertThat(ref.get("ownerId").asLong()).isEqualTo(ownerId);
        assertThat(ref.get("ownerName").asString()).isEqualTo(ownerName);
    }
}
