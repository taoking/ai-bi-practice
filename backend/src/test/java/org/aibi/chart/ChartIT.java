package org.aibi.chart;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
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
import org.aibi.common.persistence.IntegrityViolations;
import org.aibi.dataset.api.DatasetDirectory;
import org.aibi.datasource.metadata.MetadataSyncService;
import org.aibi.support.ApiClient;
import org.aibi.support.SamplePg;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code /api/charts*} V5 migration, CRUD, {@code chart_field_usage} consistency, US-70 pagination/sort/search/filter,
 * optimistic locking & concurrent updates, FK reference protection (US-72), and PRD §2.3 authorization over real HTTP.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfig.class, ChartIT.SaveHooks.class})
class ChartIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String USER_PASSWORD = "Pass-word-1";

    static Long pgDatasourceId;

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

    @Autowired
    DatasetDirectory datasetDirectory;

    @Autowired
    SaveHooks hooks;

    ApiClient admin;

    @BeforeEach
    void setUp() throws Exception {
        admin = login(TestcontainersConfig.ADMIN_USERNAME, TestcontainersConfig.ADMIN_PASSWORD);
        if (pgDatasourceId == null) {
            pgDatasourceId = saveDatasource();
            sync.sync(pgDatasourceId);
        }
    }

    @AfterEach
    void disarmHooks() {
        hooks.disarm();
    }

    // ---- V5 migration verification -------------------------------------------------------------

    @Test
    void v5MigrationCreatesChartTablesConstraintsAndIndexes() {
        List<String> tables = jdbc.sql("""
                SELECT tablename FROM pg_tables
                 WHERE schemaname = 'public' AND tablename IN ('chart', 'chart_field_usage')
                 ORDER BY tablename""")
                .query(String.class).list();
        assertThat(tables).containsExactly("chart", "chart_field_usage");

        List<String> constraints = jdbc.sql("""
                SELECT conname FROM pg_constraint
                 WHERE conrelid IN ('chart'::regclass, 'chart_field_usage'::regclass)
                 ORDER BY conname""")
                .query(String.class).list();
        assertThat(constraints).contains(
                "pk_chart",
                "fk_chart_dataset_id",
                "fk_chart_owner_id",
                "ck_chart_name",
                "ck_chart_type",
                "ck_chart_spec_object",
                "pk_chart_field_usage",
                "fk_chart_field_usage_chart_id",
                "fk_chart_field_usage_field_id");

        // Foreign-key delete actions: r = RESTRICT, c = CASCADE
        Map<String, String> fkDeleteActions = new LinkedHashMap<>();
        jdbc.sql("""
                SELECT conname, confdeltype::text AS action
                  FROM pg_constraint
                 WHERE contype = 'f' AND conrelid IN ('chart'::regclass, 'chart_field_usage'::regclass)""")
                .query((rs, n) -> Map.entry(rs.getString("conname"), rs.getString("action")))
                .list()
                .forEach(e -> fkDeleteActions.put(e.getKey(), e.getValue()));
        assertThat(fkDeleteActions)
                .containsEntry("fk_chart_dataset_id", "r")
                .containsEntry("fk_chart_owner_id", "r")
                .containsEntry("fk_chart_field_usage_chart_id", "c")
                .containsEntry("fk_chart_field_usage_field_id", "r");

        List<String> indexes = jdbc.sql("""
                SELECT indexname FROM pg_indexes
                 WHERE schemaname = 'public' AND tablename IN ('chart', 'chart_field_usage')""")
                .query(String.class).list();
        assertThat(indexes).contains(
                "ix_chart_dataset_id",
                "ix_chart_owner_id",
                "ix_chart_field_usage_field_id");
    }

    // ---- US-51: CRUD, spec errors, DatasetDirectory --------------------------------------------

    @Test
    void crudCreatesGetsUpdatesAcrossDatasetsAndDeletesCharts() throws Exception {
        long editorId = createUser("EDITOR");
        ApiClient editor = loginAs(editorId);

        // Dataset owned by ADMIN; EDITOR can build a chart on another user's dataset (openapi createChart)
        DatasetFixture orders = createDataset(admin, "订单数据集", "sales_orders");
        DatasetFixture regions = createDataset(admin, "区域数据集", "regions");

        assertThat(datasetDirectory.findNames(List.of(orders.id(), regions.id(), orders.id() + 99999L)))
                .containsOnly(Map.entry(orders.id(), "订单数据集"), Map.entry(regions.id(), "区域数据集"));
        assertThat(datasetDirectory.findNames(List.of())).isEmpty();

        Map<String, Object> barSpec = barSpec(orders.id(), orders.fieldId(0), orders.fieldId(1));
        Map<String, Object> createBody = new LinkedHashMap<>();
        createBody.put("name", "  区域销售额  ");
        createBody.put("description", "初始说明");
        createBody.put("spec", barSpec);
        // Unknown / read-only fields must be ignored (PRD §2.8)
        createBody.put("id", 999999);
        createBody.put("ownerId", 999999);
        createBody.put("version", 42);
        createBody.put("unknownExtra", "ignored");

        HttpResponse<String> createdResp = editor.send(postJson("/api/charts", createBody));
        assertThat(createdResp.statusCode()).as(createdResp.body()).isEqualTo(201);
        JsonNode created = JSON.readTree(createdResp.body());
        long chartId = created.get("id").asLong();

        assertThat(chartId).isPositive().isNotEqualTo(999999L);
        assertThat(created.get("name").asString()).isEqualTo("区域销售额");
        assertThat(created.get("description").asString()).isEqualTo("初始说明");
        assertThat(created.get("chartType").asString()).isEqualTo("BAR");
        assertThat(created.get("datasetId").asLong()).isEqualTo(orders.id());
        assertThat(created.get("datasetName").asString()).isEqualTo("订单数据集");
        assertThat(created.at("/spec/chartType").asString()).isEqualTo("BAR");
        assertThat(created.get("ownerId").asLong()).isEqualTo(editorId);
        assertThat(created.get("ownerName").asString()).isNotBlank();
        assertThat(created.get("version").asLong()).isZero();
        assertThat(created.get("createdAt").asString()).isNotBlank();
        assertThat(created.get("updatedAt").asString()).isNotBlank();

        // Duplicate name is allowed (PRD §2.8)
        HttpResponse<String> dupResp = editor.send(postJson("/api/charts", Map.of(
                "name", "区域销售额", "spec", kpiSpec(orders.id(), orders.fieldId(1)))));
        assertThat(dupResp.statusCode()).as(dupResp.body()).isEqualTo(201);

        // GET detail
        JsonNode detail = ok(editor.send(get("/api/charts/" + chartId)));
        assertThat(detail).isEqualTo(created);
        assertNotFound(admin.send(get("/api/charts/" + (chartId + 100_000))), "CHART");

        // PUT: change name, clear description (null), switch chartType and datasetId
        Map<String, Object> updateBody = new LinkedHashMap<>();
        updateBody.put("name", "  区域明细表  ");
        updateBody.put("description", null);
        updateBody.put("spec", detailTableSpec(regions.id(), List.of(regions.fieldId(0), regions.fieldId(1))));
        updateBody.put("version", 0);

        JsonNode updated = ok(editor.send(putJson("/api/charts/" + chartId, updateBody)));
        assertThat(updated.get("name").asString()).isEqualTo("区域明细表");
        assertThat(updated.get("description").isNull()).isTrue();
        assertThat(updated.get("chartType").asString()).isEqualTo("TABLE");
        assertThat(updated.get("datasetId").asLong()).isEqualTo(regions.id());
        assertThat(updated.get("datasetName").asString()).isEqualTo("区域数据集");
        assertThat(updated.get("ownerId").asLong()).isEqualTo(editorId);
        assertThat(updated.get("version").asLong()).isEqualTo(1);
        assertChartFieldUsageMatchesStoredSpec(chartId);

        // DELETE cascades chart_field_usage and leaves chart gone
        assertThat(editor.send(delete("/api/charts/" + chartId)).statusCode()).isEqualTo(204);
        assertNotFound(admin.send(get("/api/charts/" + chartId)), "CHART");
        assertThat(fieldUsageIds(chartId)).isEmpty();
    }

    @Test
    void validationAndSpecErrorsReturnExpected400415And422Responses() throws Exception {
        DatasetFixture ds = createDataset(admin, "校验数据集", "sales_orders");
        Map<String, Object> validSpec = kpiSpec(ds.id(), ds.fieldId(0));

        // 400 VALIDATION_FAILED
        assertError(admin.send(postJson("/api/charts", Map.of("name", "   ", "spec", validSpec))),
                400, "VALIDATION_FAILED");
        assertError(admin.send(postJson("/api/charts", Map.of("name", "a".repeat(65), "spec", validSpec))),
                400, "VALIDATION_FAILED");
        assertError(admin.send(postJson("/api/charts", Map.of(
                "name", "x", "description", "a".repeat(501), "spec", validSpec))), 400, "VALIDATION_FAILED");
        assertError(admin.send(postJson("/api/charts", Map.of("name", "x"))), 400, "VALIDATION_FAILED");

        // 415 UNSUPPORTED_MEDIA_TYPE
        HttpResponse<String> wrongType = admin.send(builder("/api/charts")
                .header("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofString("{}")));
        assertError(wrongType, 415, "UNSUPPORTED_MEDIA_TYPE");

        // 422 CHART_SPEC_INVALID: unknown specVersion (int 2 and string "1") -> SPEC_VERSION_UNSUPPORTED
        assertSpecInvalid(admin.send(postJson("/api/charts", Map.of("name", "v2", "spec", Map.of(
                "specVersion", 2, "chartType", "KPI", "datasetId", ds.id())))),
                "specVersion", "SPEC_VERSION_UNSUPPORTED");
        assertSpecInvalid(admin.send(postJson("/api/charts", Map.of("name", "vstr", "spec", Map.of(
                "specVersion", "1", "chartType", "KPI", "datasetId", ds.id())))),
                "specVersion", "SPEC_VERSION_UNSUPPORTED");

        // 422 CHART_SPEC_INVALID: missing specVersion, unknown chartType, PIE -> INVALID_STRUCTURE
        assertSpecInvalid(admin.send(postJson("/api/charts", Map.of("name", "nov", "spec", Map.of(
                "chartType", "KPI", "datasetId", ds.id())))),
                "specVersion", "INVALID_STRUCTURE");
        assertSpecInvalid(admin.send(postJson("/api/charts", Map.of("name", "badtype", "spec", Map.of(
                "specVersion", 1, "chartType", "SCATTER", "datasetId", ds.id())))),
                "chartType", "INVALID_STRUCTURE");
        assertSpecInvalid(admin.send(postJson("/api/charts", Map.of("name", "pie", "spec", Map.of(
                "specVersion", 1, "chartType", "PIE", "datasetId", ds.id())))),
                "chartType", "INVALID_STRUCTURE");

        // 422 CHART_SPEC_INVALID: non-existent datasetId -> DATASET_NOT_FOUND
        assertSpecInvalid(admin.send(postJson("/api/charts", Map.of("name", "nods", "spec", Map.of(
                "specVersion", 1, "chartType", "KPI", "datasetId", ds.id() + 999_999L)))),
                "datasetId", "DATASET_NOT_FOUND");

        // 422 CHART_SPEC_INVALID: non-existent fieldId hits fk_chart_field_usage_field_id -> FIELD_NOT_FOUND
        assertSpecInvalid(admin.send(postJson("/api/charts", Map.of("name", "nofield", "spec",
                kpiSpec(ds.id(), ds.fieldId(0) + 999_999L)))),
                "", "FIELD_NOT_FOUND");
    }

    // ---- 数据模型 §1.1 写入规则 2: chart_field_usage derived-table consistency test ----------------

    @Test
    void chartFieldUsageAlwaysMatchesFieldsExtractedIndependentlyFromStoredSpecJson() throws Exception {
        DatasetFixture orders = createDataset(admin, "一致性订单", "sales_orders");
        DatasetFixture regions = createDataset(admin, "一致性区域", "regions");

        // 1. LINE with dimensions + series + measures + filters + sorts (with duplicate fieldIds)
        Map<String, Object> lineSpec = new LinkedHashMap<>();
        lineSpec.put("specVersion", 1);
        lineSpec.put("chartType", "LINE");
        lineSpec.put("datasetId", orders.id());
        lineSpec.put("dimensions", List.of(Map.of("fieldId", orders.fieldId(0))));
        lineSpec.put("series", List.of(Map.of("fieldId", orders.fieldId(1))));
        lineSpec.put("measures", List.of(Map.of("fieldId", orders.fieldId(2), "aggregation", "SUM")));
        lineSpec.put("filters", List.of(
                Map.of("fieldId", orders.fieldId(1), "operator", "IS_NOT_NULL", "values", List.of()),
                Map.of("fieldId", orders.fieldId(3), "operator", "IS_NOT_NULL", "values", List.of())));
        lineSpec.put("sorts", List.of(Map.of("fieldId", orders.fieldId(0), "direction", "ASC")));

        long chartId = createChart(admin, "折线一致性", lineSpec).get("id").asLong();
        assertChartFieldUsageMatchesStoredSpec(chartId);
        assertThat(fieldUsageIds(chartId)).containsExactlyInAnyOrder(
                orders.fieldId(0), orders.fieldId(1), orders.fieldId(2), orders.fieldId(3));

        // 2. Update: remove series/filters/sorts, keep only 1 measure (KPI)
        ok(admin.send(putJson("/api/charts/" + chartId, Map.of(
                "name", "缩减字段引用",
                "spec", kpiSpec(orders.id(), orders.fieldId(2)),
                "version", 0))));
        assertChartFieldUsageMatchesStoredSpec(chartId);
        assertThat(fieldUsageIds(chartId)).containsExactly(orders.fieldId(2));

        // 3. Update: switch to another dataset with DETAIL table columns
        ok(admin.send(putJson("/api/charts/" + chartId, Map.of(
                "name", "切换数据集",
                "spec", detailTableSpec(regions.id(), List.of(regions.fieldId(0), regions.fieldId(1))),
                "version", 1))));
        assertChartFieldUsageMatchesStoredSpec(chartId);
        assertThat(fieldUsageIds(chartId)).containsExactlyInAnyOrder(regions.fieldId(0), regions.fieldId(1));
    }

    // ---- US-70 / PRD §2.6: list pagination, sort, search, datasetId & chartType filters --------

    @Test
    void listSupportsPaginationSortingSpecialCharSearchAndDatasetOrChartTypeFilters() throws Exception {
        String tag = "u70c-" + SEQUENCE.incrementAndGet();
        DatasetFixture dsA = createDataset(admin, tag + "-数据集A", "sales_orders");
        DatasetFixture dsB = createDataset(admin, tag + "-数据集B", "regions");

        long c1 = createChart(admin, tag + "-Alpha 50%", barSpec(dsA.id(), dsA.fieldId(0), dsA.fieldId(1)))
                .get("id").asLong();
        long c2 = createChart(admin, tag + "-Beta_item", kpiSpec(dsA.id(), dsA.fieldId(1)))
                .get("id").asLong();
        long c3 = createChart(admin, tag + "-Gamma\\slash", detailTableSpec(dsB.id(), List.of(dsB.fieldId(0))))
                .get("id").asLong();

        // Case-insensitive search with literal %, _, \
        JsonNode pct = ok(admin.send(get("/api/charts?q=" + encode(tag + "-alpha 50%"))));
        assertThat(ids(pct.get("items"))).containsExactly(c1);
        assertThat(pct.get("total").asLong()).isEqualTo(1);
        JsonNode item = pct.get("items").get(0);
        assertThat(item.get("chartType").asString()).isEqualTo("BAR");
        assertThat(item.get("datasetId").asLong()).isEqualTo(dsA.id());
        assertThat(item.get("datasetName").asString()).isEqualTo(tag + "-数据集A");
        assertThat(item.get("ownerName").asString()).isNotBlank();
        assertThat(item.has("spec")).isFalse();

        assertThat(ids(ok(admin.send(get("/api/charts?q=" + encode(tag + "-beta_")))).get("items")))
                .containsExactly(c2);
        assertThat(ids(ok(admin.send(get("/api/charts?q=" + encode(tag + "-gamma\\")))).get("items")))
                .containsExactly(c3);

        // Sort by name,asc and chartType,asc + pagination
        JsonNode page1 = ok(admin.send(get("/api/charts?q=" + encode(tag) + "&sort=name,asc&page=1&size=2")));
        assertThat(ids(page1.get("items"))).containsExactly(c1, c2);
        assertThat(page1.get("total").asLong()).isEqualTo(3);

        JsonNode page2 = ok(admin.send(get("/api/charts?q=" + encode(tag) + "&sort=name,asc&page=2&size=2")));
        assertThat(ids(page2.get("items"))).containsExactly(c3);

        JsonNode byType = ok(admin.send(get("/api/charts?q=" + encode(tag) + "&sort=chartType,asc")));
        assertThat(ids(byType.get("items"))).containsExactly(c1, c2, c3); // BAR < KPI < TABLE

        // Past end page -> 200 empty items with total intact
        JsonNode pastEnd = ok(admin.send(get("/api/charts?q=" + encode(tag) + "&page=9&size=2")));
        assertThat(pastEnd.get("items")).isEmpty();
        assertThat(pastEnd.get("total").asLong()).isEqualTo(3);

        // datasetId and chartType filters
        assertThat(ids(ok(admin.send(get("/api/charts?q=" + encode(tag) + "&datasetId=" + dsB.id()))).get("items")))
                .containsExactly(c3);
        assertThat(ids(ok(admin.send(get("/api/charts?q=" + encode(tag) + "&chartType=KPI"))).get("items")))
                .containsExactly(c2);
        assertThat(ids(ok(admin.send(get("/api/charts?q=" + encode(tag) + "&datasetId=" + dsA.id()
                + "&chartType=BAR"))).get("items"))).containsExactly(c1);

        // Invalid sort / datasetId / chartType -> 400
        assertError(admin.send(get("/api/charts?sort=unknown,asc")), 400, "VALIDATION_FAILED");
        assertError(admin.send(get("/api/charts?datasetId=0")), 400, "VALIDATION_FAILED");
        assertError(admin.send(get("/api/charts?datasetId=abc")), 400, "BAD_REQUEST");
        assertError(admin.send(get("/api/charts?chartType=NOPE")), 400, "BAD_REQUEST");
    }

    // ---- PRD §2.7 / US-73: optimistic locking & concurrent updates -----------------------------

    @Test
    void staleVersionAndConcurrentUpdatesReturn409WithCurrentVersion() throws Exception {
        DatasetFixture ds = createDataset(admin, "并发图表数据集", "sales_orders");
        Map<String, Object> spec = kpiSpec(ds.id(), ds.fieldId(0));
        long id = createChart(admin, "版本原名", spec).get("id").asLong();

        // Missing version -> 400 VALIDATION_FAILED
        assertError(admin.send(putJson("/api/charts/" + id, Map.of("name", "无版本", "spec", spec))),
                400, "VALIDATION_FAILED");

        // Bump version 0 -> 1
        ok(admin.send(putJson("/api/charts/" + id, Map.of("name", "版本1", "spec", spec, "version", 0))));

        // Stale version 0 with invalid spec -> 409 VERSION_CONFLICT (takes precedence over 422), data unchanged
        HttpResponse<String> stale = admin.send(putJson("/api/charts/" + id, Map.of(
                "name", "过时", "spec", Map.of("specVersion", 99), "version", 0)));
        assertError(stale, 409, "VERSION_CONFLICT");
        assertThat(JSON.readTree(stale.body()).at("/details/currentVersion").asLong()).isEqualTo(1);
        assertThat(ok(admin.send(get("/api/charts/" + id))).get("name").asString()).isEqualTo("版本1");

        // Concurrent update with same version 1 -> exactly one 200 and one 409 with currentVersion = 2
        hooks.armBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<HttpResponse<String>> f1 = pool.submit(() -> admin.send(putJson("/api/charts/" + id,
                    Map.of("name", "并发A", "spec", kpiSpec(ds.id(), ds.fieldId(0)), "version", 1))));
            Future<HttpResponse<String>> f2 = pool.submit(() -> admin.send(putJson("/api/charts/" + id,
                    Map.of("name", "并发B", "spec", kpiSpec(ds.id(), ds.fieldId(1)), "version", 1))));
            HttpResponse<String> r1 = f1.get(15, TimeUnit.SECONDS);
            HttpResponse<String> r2 = f2.get(15, TimeUnit.SECONDS);

            List<HttpResponse<String>> both = List.of(r1, r2);
            List<HttpResponse<String>> okResponses = both.stream().filter(r -> r.statusCode() == 200).toList();
            List<HttpResponse<String>> conflicts = both.stream().filter(r -> r.statusCode() == 409).toList();
            assertThat(okResponses).hasSize(1);
            assertThat(conflicts).hasSize(1);
            assertError(conflicts.getFirst(), 409, "VERSION_CONFLICT");
            assertThat(JSON.readTree(conflicts.getFirst().body()).at("/details/currentVersion").asLong()).isEqualTo(2);
            assertChartFieldUsageMatchesStoredSpec(id);
        } finally {
            pool.shutdownNow();
        }
    }

    // ---- US-72 (Sprint 3 FK): deleting dataset / field / owner referenced by a chart -----------

    @Test
    void deletingReferencedDatasetFieldOrOwnerHitsForeignKeyAndReturns409ResourceInUse() throws Exception {
        long chartOwnerId = createUser("EDITOR");
        ApiClient chartOwner = loginAs(chartOwnerId);
        // Dataset owned by ADMIN, chart owned by EDITOR so deleting EDITOR hits fk_chart_owner_id specifically
        DatasetFixture ds = createDataset(admin, "被图表引用的数据集", "sales_orders");
        long referencedFieldId = ds.fieldId(0);

        long chartId = createChart(chartOwner, "引用保护图表", kpiSpec(ds.id(), referencedFieldId))
                .get("id").asLong();

        // Deleting referenced dataset -> 409 RESOURCE_IN_USE (no references list, total = 0)
        HttpResponse<String> delDataset = admin.send(delete("/api/datasets/" + ds.id()));
        assertError(delDataset, 409, "RESOURCE_IN_USE");
        JsonNode delDatasetBody = JSON.readTree(delDataset.body());
        assertThat(delDatasetBody.at("/details/references").isMissingNode()).isTrue();
        assertThat(delDatasetBody.at("/details/total").asLong()).isZero();
        assertThat(admin.send(get("/api/datasets/" + ds.id())).statusCode()).isEqualTo(200);

        // Deleting referenced dataset_field directly -> FK fk_chart_field_usage_field_id (ON DELETE RESTRICT)
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM dataset_field WHERE id = ?").param(referencedFieldId).update())
                .isInstanceOf(DataIntegrityViolationException.class)
                .satisfies(e -> assertThat(IntegrityViolations.isForeignKeyViolation(e,
                        "fk_chart_field_usage_field_id")).isTrue());

        // Deleting chart owner -> 409 RESOURCE_IN_USE via UserService (FK fk_chart_owner_id, no list)
        HttpResponse<String> delOwner = admin.send(delete("/api/users/" + chartOwnerId));
        assertError(delOwner, 409, "RESOURCE_IN_USE");
        JsonNode delOwnerBody = JSON.readTree(delOwner.body());
        assertThat(delOwnerBody.at("/details/references").isMissingNode()).isTrue();
        assertThat(delOwnerBody.at("/details/total").asLong()).isZero();
        assertThat(admin.send(get("/api/users/" + chartOwnerId)).statusCode()).isEqualTo(200);

        // After deleting the chart, chart_field_usage cascades and dataset & owner can both be deleted
        assertThat(chartOwner.send(delete("/api/charts/" + chartId)).statusCode()).isEqualTo(204);
        assertThat(fieldUsageIds(chartId)).isEmpty();
        assertThat(admin.send(delete("/api/datasets/" + ds.id())).statusCode()).isEqualTo(204);
        assertThat(admin.send(delete("/api/users/" + chartOwnerId)).statusCode()).isEqualTo(204);
    }

    // ---- PRD §2.3: role & ownership authorization on all 5 CRUD endpoints ----------------------

    @Test
    void listAndGetRejectUnauthenticatedAndAllowViewerEditorAndAdmin() throws Exception {
        DatasetFixture ds = createDataset(admin, "读权限图表数据集", "sales_orders");
        ApiClient owner = loginAs(createUser("EDITOR"));
        ApiClient otherEditor = loginAs(createUser("EDITOR"));
        ApiClient viewer = loginAs(createUser("VIEWER"));

        long id = createChart(owner, "读权限图表", kpiSpec(ds.id(), ds.fieldId(0))).get("id").asLong();

        for (String path : List.of("/api/charts", "/api/charts/" + id)) {
            assertError(new ApiClient(port).send(get(path)), 401, "UNAUTHENTICATED");
            assertThat(viewer.send(get(path)).statusCode()).as("VIEWER on " + path).isEqualTo(200);
            assertThat(otherEditor.send(get(path)).statusCode()).as("other EDITOR on " + path).isEqualTo(200);
            assertThat(admin.send(get(path)).statusCode()).as("ADMIN on " + path).isEqualTo(200);
        }
    }

    @Test
    void createWriteAuthorizationCoversCsrf401403AndLeavesDataUnchanged() throws Exception {
        DatasetFixture ds = createDataset(admin, "新建越权数据集", "sales_orders");
        long before = countCharts();
        Map<String, Object> validBody = Map.of("name", "越权新建图表", "spec", kpiSpec(ds.id(), ds.fieldId(0)));

        // Unauthenticated without CSRF token -> 403 CSRF_INVALID
        assertError(new ApiClient(port).send(postJson("/api/charts", validBody)), 403, "CSRF_INVALID");

        // Case 1: unauthenticated with valid CSRF token -> 401 UNAUTHENTICATED
        assertError(new ApiClient(port).withCsrf().send(postJson("/api/charts", validBody)), 401, "UNAUTHENTICATED");

        // Case 2: VIEWER with valid CSRF token -> 403 FORBIDDEN
        ApiClient viewer = loginAs(createUser("VIEWER"));
        assertError(viewer.send(postJson("/api/charts", validBody)), 403, "FORBIDDEN");

        // Case 5: nothing was created
        assertThat(countCharts()).isEqualTo(before);
    }

    @Test
    void updateWriteAuthorizationCoversCases1To5AndLeavesDataUnchanged() throws Exception {
        DatasetFixture ds = createDataset(admin, "修改越权数据集", "sales_orders");
        ApiClient owner = loginAs(createUser("EDITOR"));
        ApiClient otherEditor = loginAs(createUser("EDITOR"));
        ApiClient viewer = loginAs(createUser("VIEWER"));

        long id = createChart(owner, "原图表名", kpiSpec(ds.id(), ds.fieldId(0))).get("id").asLong();
        Map<String, Object> validUpdate = Map.of(
                "name", "被篡改", "description", "hack", "spec", kpiSpec(ds.id(), ds.fieldId(1)), "version", 0);

        // Case 1: unauthenticated (with valid CSRF) -> 401
        assertError(new ApiClient(port).withCsrf().send(putJson("/api/charts/" + id, validUpdate)),
                401, "UNAUTHENTICATED");
        // Case 2: VIEWER -> 403
        assertError(viewer.send(putJson("/api/charts/" + id, validUpdate)), 403, "FORBIDDEN");
        // Case 3: non-owner EDITOR -> 403
        assertError(otherEditor.send(putJson("/api/charts/" + id, validUpdate)), 403, "FORBIDDEN");

        // Case 5: chart and chart_field_usage unchanged after cases 1-3
        JsonNode unchanged = ok(admin.send(get("/api/charts/" + id)));
        assertThat(unchanged.get("name").asString()).isEqualTo("原图表名");
        assertThat(unchanged.get("version").asLong()).isZero();
        assertThat(fieldUsageIds(id)).containsExactly(ds.fieldId(0));

        // Case 4: ADMIN modifying another user's chart -> 200
        JsonNode adminEdited = ok(admin.send(putJson("/api/charts/" + id, Map.of(
                "name", "管理员修改图表", "spec", kpiSpec(ds.id(), ds.fieldId(1)), "version", 0))));
        assertThat(adminEdited.get("name").asString()).isEqualTo("管理员修改图表");
        assertThat(adminEdited.get("version").asLong()).isEqualTo(1);
        assertThat(fieldUsageIds(id)).containsExactly(ds.fieldId(1));
    }

    @Test
    void deleteWriteAuthorizationCoversCases1To5AndLeavesDataUnchanged() throws Exception {
        DatasetFixture ds = createDataset(admin, "删除越权数据集", "sales_orders");
        ApiClient owner = loginAs(createUser("EDITOR"));
        ApiClient otherEditor = loginAs(createUser("EDITOR"));
        ApiClient viewer = loginAs(createUser("VIEWER"));

        long id = createChart(owner, "删除权限图表", kpiSpec(ds.id(), ds.fieldId(0))).get("id").asLong();

        // Case 1: unauthenticated (with valid CSRF) -> 401
        assertError(new ApiClient(port).withCsrf().send(delete("/api/charts/" + id)), 401, "UNAUTHENTICATED");
        // Case 2: VIEWER -> 403
        assertError(viewer.send(delete("/api/charts/" + id)), 403, "FORBIDDEN");
        // Case 3: non-owner EDITOR -> 403
        assertError(otherEditor.send(delete("/api/charts/" + id)), 403, "FORBIDDEN");

        // Case 5: chart still exists unchanged
        JsonNode stillThere = ok(admin.send(get("/api/charts/" + id)));
        assertThat(stillThere.get("name").asString()).isEqualTo("删除权限图表");
        assertThat(stillThere.get("version").asLong()).isZero();
        assertThat(fieldUsageIds(id)).containsExactly(ds.fieldId(0));

        // Case 4: ADMIN deleting another user's chart -> 204
        assertThat(admin.send(delete("/api/charts/" + id)).statusCode()).isEqualTo(204);
        assertNotFound(admin.send(get("/api/charts/" + id)), "CHART");
        assertThat(fieldUsageIds(id)).isEmpty();
    }

    // ---- helpers -------------------------------------------------------------------------------

    private record DatasetFixture(long id, List<Long> fieldIds) {
        long fieldId(int index) {
            return fieldIds.get(index);
        }
    }

    private DatasetFixture createDataset(ApiClient client, String name, String table) throws Exception {
        HttpResponse<String> response = client.send(postJson("/api/datasets", Map.of(
                "name", name, "datasourceId", pgDatasourceId, "schema", "sample", "table", table)));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        JsonNode ds = JSON.readTree(response.body());
        List<Long> fieldIds = new ArrayList<>();
        ds.get("fields").forEach(f -> fieldIds.add(f.get("id").asLong()));
        return new DatasetFixture(ds.get("id").asLong(), fieldIds);
    }

    private JsonNode createChart(ApiClient client, String name, Map<String, Object> spec) throws Exception {
        HttpResponse<String> response = client.send(postJson("/api/charts", Map.of("name", name, "spec", spec)));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return JSON.readTree(response.body());
    }

    /** Independent extraction from the stored JSONB spec (数据模型 §1.1 写入规则 2). */
    private void assertChartFieldUsageMatchesStoredSpec(long chartId) {
        String storedSpecText = jdbc.sql("SELECT spec::text FROM chart WHERE id = ?")
                .param(chartId).query(String.class).single();
        JsonNode storedSpec = JSON.readTree(storedSpecText);
        Set<Long> expected = new TreeSet<>();
        collectFieldIdsIndependently(storedSpec, expected);
        assertThat(fieldUsageIds(chartId)).containsExactlyElementsOf(expected);
    }

    private static void collectFieldIdsIndependently(JsonNode node, Set<Long> out) {
        if (node == null) {
            return;
        }
        if (node.isObject()) {
            node.properties().forEach(entry -> {
                if ("fieldId".equals(entry.getKey()) && entry.getValue().isIntegralNumber()) {
                    out.add(entry.getValue().asLong());
                } else {
                    collectFieldIdsIndependently(entry.getValue(), out);
                }
            });
        } else if (node.isArray()) {
            node.forEach(item -> collectFieldIdsIndependently(item, out));
        }
    }

    private List<Long> fieldUsageIds(long chartId) {
        return jdbc.sql("SELECT field_id FROM chart_field_usage WHERE chart_id = ? ORDER BY field_id")
                .param(chartId).query(Long.class).list();
    }

    private long countCharts() {
        return jdbc.sql("SELECT count(*) FROM chart").query(Long.class).single();
    }

    private static Map<String, Object> kpiSpec(long datasetId, long measureFieldId) {
        return Map.of(
                "specVersion", 1,
                "chartType", "KPI",
                "datasetId", datasetId,
                "measures", List.of(Map.of("fieldId", measureFieldId, "aggregation", "COUNT")));
    }

    private static Map<String, Object> barSpec(long datasetId, long dimFieldId, long measureFieldId) {
        return Map.of(
                "specVersion", 1,
                "chartType", "BAR",
                "datasetId", datasetId,
                "dimensions", List.of(Map.of("fieldId", dimFieldId)),
                "measures", List.of(Map.of("fieldId", measureFieldId, "aggregation", "COUNT")));
    }

    private static Map<String, Object> detailTableSpec(long datasetId, List<Long> columnFieldIds) {
        return Map.of(
                "specVersion", 1,
                "chartType", "TABLE",
                "datasetId", datasetId,
                "mode", "DETAIL",
                "columns", columnFieldIds.stream().map(id -> Map.<String, Object>of("fieldId", id)).toList());
    }

    private long saveDatasource() {
        return jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                VALUES (?, 'POSTGRESQL', ?, ?, ?, ?, ?, 'UTC', 'READ_ONLY', now(),
                        (SELECT id FROM app_user WHERE username = ?), now(), now())
                RETURNING id""")
                .params("t143-" + SEQUENCE.incrementAndGet(), SamplePg.host(), SamplePg.port(), SamplePg.DATABASE,
                        SamplePg.READER, cipher.encrypt(SamplePg.READER_PASSWORD), TestcontainersConfig.ADMIN_USERNAME)
                .query(Long.class).single();
    }

    private long createUser(String role) {
        String username = "chuser" + SEQUENCE.incrementAndGet();
        return jdbc.sql("""
                INSERT INTO app_user (username, display_name, role, enabled, password_hash, password_changed_at,
                                      created_at, updated_at)
                VALUES (?, ?, ?, true, ?, now(), now(), now()) RETURNING id""")
                .params(username, "图表用户 " + username, role, passwords.encode(USER_PASSWORD))
                .query(Long.class).single();
    }

    private ApiClient loginAs(long userId) throws Exception {
        String username = jdbc.sql("SELECT username FROM app_user WHERE id = ?")
                .param(userId).query(String.class).single();
        return login(username, USER_PASSWORD);
    }

    private ApiClient login(String username, String password) throws Exception {
        ApiClient client = new ApiClient(port).withCsrf();
        int n = SEQUENCE.incrementAndGet();
        HttpResponse<String> response = client.send(builder("/api/auth/login")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(
                        Map.of("username", username, "password", password))))
                .header("X-Forwarded-For", "198.25." + (n / 250 % 250) + "." + (n % 250 + 1)));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        client.withCsrf();
        return client;
    }

    private HttpRequest.Builder builder(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
    }

    private HttpRequest.Builder get(String path) {
        return builder(path).GET();
    }

    private HttpRequest.Builder delete(String path) {
        return builder(path).DELETE();
    }

    private HttpRequest.Builder postJson(String path, Object body) throws Exception {
        return builder(path).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }

    private HttpRequest.Builder putJson(String path, Object body) throws Exception {
        return builder(path).header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static List<Long> ids(JsonNode array) {
        List<Long> values = new ArrayList<>();
        array.forEach(node -> values.add(node.get("id").asLong()));
        return values;
    }

    private static JsonNode ok(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private static void assertNotFound(HttpResponse<String> response, String resourceType) {
        assertError(response, 404, "NOT_FOUND");
        assertThat(JSON.readTree(response.body()).at("/details/resourceType").asString()).isEqualTo(resourceType);
    }

    private static void assertSpecInvalid(HttpResponse<String> response, String path, String reason) {
        assertError(response, 422, "CHART_SPEC_INVALID");
        JsonNode json = JSON.readTree(response.body());
        assertThat(json.at("/details/path").asString()).as(response.body()).isEqualTo(path);
        assertThat(json.at("/details/reason").asString()).as(response.body()).isEqualTo(reason);
    }

    private static void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        JsonNode json = JSON.readTree(response.body());
        assertThat(json.get("code").asString()).as(response.body()).isEqualTo(code);
        assertThat(json.get("message").asString()).isNotBlank();
        assertThat(json.get("requestId").asString())
                .isEqualTo(response.headers().firstValue("X-Request-Id").orElseThrow());
    }

    /** Synchronizes concurrent {@code ChartRepository.save} calls so optimistic locking races are deterministic. */
    static class SaveHooks implements BeanPostProcessor {

        private volatile Runnable saveHook;

        void armBarrier(int parties) {
            CyclicBarrier barrier = new CyclicBarrier(parties);
            AtomicInteger remaining = new AtomicInteger(parties);
            this.saveHook = () -> {
                if (remaining.getAndDecrement() > 0) {
                    try {
                        barrier.await(15, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }
            };
        }

        void disarm() {
            this.saveHook = null;
        }

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) {
            if (!(bean instanceof ChartRepository target)) {
                return bean;
            }
            return Proxy.newProxyInstance(ChartRepository.class.getClassLoader(),
                    new Class<?>[] {ChartRepository.class}, (proxy, method, args) -> {
                        if ("save".equals(method.getName())) {
                            Runnable hook = saveHook;
                            if (hook != null) {
                                hook.run();
                            }
                        }
                        try {
                            return method.invoke(target, args);
                        } catch (InvocationTargetException e) {
                            throw e.getTargetException();
                        }
                    });
        }
    }
}
