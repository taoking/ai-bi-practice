package org.aibi.chart;

import static org.aibi.support.PublicSamples.publicChart;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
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
import org.aibi.chart.api.ChartDirectory;
import org.aibi.chart.api.ChartFile;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.common.persistence.IntegrityViolations;
import org.aibi.dataset.api.DatasetDirectory;
import org.aibi.datasource.SampleMariaDb;
import org.aibi.datasource.metadata.MetadataSyncService;
import org.aibi.support.ApiClient;
import org.aibi.support.SampleMysql;
import org.aibi.support.SamplePg;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code /api/charts*} V5 migration, CRUD, spec validation & normalization (via #142), {@code chart_field_usage}
 * consistency, US-70 pagination/sort/search/filter, optimistic locking & concurrent updates, FK reference protection
 * (US-72), PG & MySQL end-to-end {@code /preview} & {@code /data}, and PRD §2.3 authorization on all 7 endpoints.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfig.class, ChartIT.SaveHooks.class})
class ChartIT {

    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String USER_PASSWORD = "Pass-word-1";

    static Long pgDatasourceId;
    static Long mysqlDatasourceId;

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
    ChartDirectory chartDirectory;

    @Autowired
    SaveHooks hooks;

    ApiClient admin;

    @BeforeEach
    void setUp() throws Exception {
        admin = login(TestcontainersConfig.ADMIN_USERNAME, TestcontainersConfig.ADMIN_PASSWORD);
        if (pgDatasourceId == null) {
            pgDatasourceId = saveDatasource("POSTGRESQL", SamplePg.host(), SamplePg.port(), SamplePg.DATABASE,
                    SamplePg.READER, SamplePg.READER_PASSWORD);
            mysqlDatasourceId = saveDatasource("MYSQL", SampleMysql.host(), SampleMysql.port(), SampleMysql.DATABASE,
                    SampleMysql.READER, SampleMysql.READER_PASSWORD);
            sync.sync(pgDatasourceId);
            sync.sync(mysqlDatasourceId);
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

    // ---- US-51: CRUD, spec normalization, DatasetDirectory -------------------------------------

    @Test
    void createAndUpdatePreserveDecimalTargetAndFilterInJsonbDetailAndSnapshot() throws Exception {
        DatasetFixture orders = createDataset(admin, pgDatasourceId, "精确金额数据集", "sales_orders");
        long amount = orders.field("amount");
        // Adjacent decimals that would collapse to the same double.
        BigDecimal first = new BigDecimal("123.456789012345678901");
        BigDecimal second = new BigDecimal("123.456789012345678902");
        Map<String, Object> spec = new LinkedHashMap<>(kpiSpec(orders.id(), amount));
        spec.put("options", Map.of("target", first));
        spec.put("filters", List.of(Map.of("fieldId", amount, "operator", "EQ", "values", List.of(second))));
        JsonNode created = createChart(admin, "精确金额", spec);
        long id = created.get("id").asLong();
        assertSavedDecimals(id, created, first, second);

        spec.put("options", Map.of("target", second));
        spec.put("filters", List.of(Map.of("fieldId", amount, "operator", "EQ", "values", List.of(first))));
        JsonNode updated = ok(admin.send(putJson("/api/charts/" + id, Map.of(
                "name", "修改精确金额", "spec", spec, "version", created.get("version").asLong()))));
        assertSavedDecimals(id, updated, second, first);
    }

    private void assertSavedDecimals(long id, JsonNode response, BigDecimal target, BigDecimal filter) throws Exception {
        JsonNode stored = JSON.readTree(jdbc.sql("SELECT spec::text FROM chart WHERE id = ?")
                .param(id).query(String.class).single());
        JsonNode detail = ok(admin.send(get("/api/charts/" + id)));
        JsonNode snapshot = chartDirectory.find(id).orElseThrow().spec();
        Map.of("response", response.get("spec"), "jsonb", stored, "detail", detail.get("spec"), "snapshot", snapshot)
                .forEach((source, spec) -> {
                    assertThat(spec.at("/options/target").decimalValue()).as("%s target", source)
                            .isEqualByComparingTo(target);
                    assertThat(spec.at("/filters/0/values/0").decimalValue()).as("%s filter", source)
                            .isEqualByComparingTo(filter);
                });
    }

    @Test
    void crudCreatesNormalizesGetsUpdatesAcrossDatasetsAndDeletesCharts() throws Exception {
        long editorId = createUser("EDITOR");
        ApiClient editor = loginAs(editorId);

        // Dataset owned by ADMIN; EDITOR can build a chart on another user's dataset (openapi createChart)
        DatasetFixture orders = createDataset(admin, pgDatasourceId, "订单数据集", "sales_orders");
        DatasetFixture regions = createDataset(admin, pgDatasourceId, "区域数据集", "regions");

        assertThat(datasetDirectory.findNames(List.of(orders.id(), regions.id(), orders.id() + 99999L)))
                .containsOnly(Map.entry(orders.id(), "订单数据集"), Map.entry(regions.id(), "区域数据集"));
        assertThat(datasetDirectory.findNames(List.of())).isEmpty();

        // Include an unknown spec property and omit optional arrays to verify normalization on save
        Map<String, Object> barSpecWithExtra = new LinkedHashMap<>(
                barSpec(orders.id(), orders.field("region"), orders.field("amount")));
        barSpecWithExtra.put("unknownSpecProp", "must-be-stripped");

        Map<String, Object> createBody = new LinkedHashMap<>();
        createBody.put("name", "  区域销售额  ");
        createBody.put("description", "初始说明");
        createBody.put("spec", barSpecWithExtra);
        // Unknown / read-only top-level fields must be ignored (PRD §2.8)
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
        assertThat(created.get("spec").has("unknownSpecProp")).isFalse();
        assertThat(created.at("/spec/series").isArray()).isTrue();
        assertThat(created.at("/spec/filters").isArray()).isTrue();
        assertThat(created.at("/spec/sorts").isArray()).isTrue();
        assertThat(created.get("spec").has("limit")).isFalse();
        assertThat(created.get("ownerId").asLong()).isEqualTo(editorId);
        assertThat(created.get("ownerName").asString()).isNotBlank();
        assertThat(created.get("version").asLong()).isZero();
        assertThat(created.get("createdAt").asString()).isNotBlank();
        assertThat(created.get("updatedAt").asString()).isNotBlank();

        // Duplicate name is allowed (PRD §2.8)
        HttpResponse<String> dupResp = editor.send(postJson("/api/charts", Map.of(
                "name", "区域销售额", "spec", kpiSpec(orders.id(), orders.field("amount")))));
        assertThat(dupResp.statusCode()).as(dupResp.body()).isEqualTo(201);

        // GET detail
        JsonNode detail = ok(editor.send(get("/api/charts/" + chartId)));
        assertThat(detail).isEqualTo(created);
        assertNotFound(admin.send(get("/api/charts/" + (chartId + 100_000))), "CHART");

        // PUT: change name, clear description (null), switch chartType and datasetId
        Map<String, Object> updateBody = new LinkedHashMap<>();
        updateBody.put("name", "  区域明细表  ");
        updateBody.put("description", null);
        updateBody.put("spec", detailTableSpec(regions.id(),
                List.of(regions.field("region_code"), regions.field("region_name"))));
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
        DatasetFixture ds = createDataset(admin, pgDatasourceId, "校验数据集", "sales_orders");
        Map<String, Object> validSpec = kpiSpec(ds.id(), ds.field("amount"));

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

        // R1: unknown specVersion (int 2 and string "1") -> 422 SPEC_VERSION_UNSUPPORTED
        assertSpecInvalid(admin.send(postJson("/api/charts", Map.of("name", "v2", "spec", Map.of(
                "specVersion", 2, "chartType", "KPI", "datasetId", ds.id(),
                "measures", List.of(Map.of("fieldId", ds.field("amount"), "aggregation", "SUM")))))),
                "specVersion", "SPEC_VERSION_UNSUPPORTED");
        assertSpecInvalid(admin.send(postJson("/api/charts", Map.of("name", "vstr", "spec", Map.of(
                "specVersion", "1", "chartType", "KPI", "datasetId", ds.id(),
                "measures", List.of(Map.of("fieldId", ds.field("amount"), "aggregation", "SUM")))))),
                "specVersion", "SPEC_VERSION_UNSUPPORTED");

        // R2: missing specVersion, unknown chartType -> 422 INVALID_STRUCTURE
        assertSpecInvalid(admin.send(postJson("/api/charts", Map.of("name", "nov", "spec", Map.of(
                "chartType", "KPI", "datasetId", ds.id())))),
                "specVersion", "INVALID_STRUCTURE");
        assertSpecInvalid(admin.send(postJson("/api/charts", Map.of("name", "badtype", "spec", Map.of(
                "specVersion", 1, "chartType", "SCATTER", "datasetId", ds.id())))),
                "chartType", "INVALID_STRUCTURE");

        // A pivot table that is sorted by a measure (US-53): same answer when saving, previewing and viewing the SQL
        Map<String, Object> pivotSpec = Map.of("specVersion", 1, "chartType", "PIVOT", "datasetId", ds.id(),
                "dimensions", List.of(Map.of("fieldId", ds.field("region"))),
                "measures", List.of(Map.of("fieldId", ds.field("amount"), "aggregation", "SUM")),
                "sorts", List.of(Map.of("fieldId", ds.field("amount"), "aggregation", "SUM", "direction", "DESC")));
        assertSpecInvalid(admin.send(postJson("/api/charts", Map.of("name", "pivot", "spec", pivotSpec))),
                "sorts[0]", "SORT_KEY_INVALID");
        assertSpecInvalid(admin.send(postJson("/api/charts/preview", Map.of("spec", pivotSpec))),
                "sorts[0]", "SORT_KEY_INVALID");
        assertSpecInvalid(admin.send(postJson("/api/charts/preview/sql", Map.of("spec", pivotSpec))),
                "sorts[0]", "SORT_KEY_INVALID");
        assertThat(ok(admin.send(get("/api/charts?chartType=PIVOT"))).get("items")).isEmpty();

        // PIE is enabled from Sprint 4 (US-46): valid pie spec creates and queries cleanly
        JsonNode pieCreated = createChart(admin, "大区饼图", Map.of(
                "specVersion", 1, "chartType", "PIE", "datasetId", ds.id(),
                "dimensions", List.of(Map.of("fieldId", ds.field("region"))),
                "measures", List.of(Map.of("fieldId", ds.field("amount"), "aggregation", "SUM")),
                "options", Map.of("donut", true, "showPercent", true)));
        assertThat(pieCreated.get("chartType").asString()).isEqualTo("PIE");
        JsonNode pieData = ok(admin.send(get("/api/charts/" + pieCreated.get("id").asLong() + "/data")));
        assertThat(pieData.get("limit").asInt()).isEqualTo(50);
        assertThat(pieData.get("rowCount").asInt()).isEqualTo(5);

        // R3: non-existent datasetId -> 422 DATASET_NOT_FOUND
        assertSpecInvalid(admin.send(postJson("/api/charts", Map.of("name", "nods", "spec",
                kpiSpec(ds.id() + 999_999L, ds.field("amount"))))),
                "datasetId", "DATASET_NOT_FOUND");

        // R4: fieldId not in dataset -> 422 FIELD_NOT_FOUND
        assertSpecInvalid(admin.send(postJson("/api/charts", Map.of("name", "nofield", "spec",
                kpiSpec(ds.id(), ds.field("amount") + 999_999L)))),
                "measures[0].fieldId", "FIELD_NOT_FOUND");

        // R5: BAR without dimensions -> 422 CHANNEL_COUNT
        assertSpecInvalid(admin.send(postJson("/api/charts", Map.of("name", "nodim", "spec", Map.of(
                "specVersion", 1, "chartType", "BAR", "datasetId", ds.id(),
                "dimensions", List.of(),
                "measures", List.of(Map.of("fieldId", ds.field("amount"), "aggregation", "SUM")))))),
                "dimensions", "CHANNEL_COUNT");

        // R6: SUM on STRING field -> 422 AGGREGATION_NOT_ALLOWED
        assertSpecInvalid(admin.send(postJson("/api/charts", Map.of("name", "badagg", "spec",
                kpiSpec(ds.id(), ds.field("region"))))),
                "measures[0].aggregation", "AGGREGATION_NOT_ALLOWED");

        // R11: limit above BI_QUERY_MAX_ROWS -> 422 LIMIT_EXCEEDED
        assertSpecInvalid(admin.send(postJson("/api/charts", Map.of("name", "biglimit", "spec", Map.of(
                "specVersion", 1, "chartType", "KPI", "datasetId", ds.id(),
                "measures", List.of(Map.of("fieldId", ds.field("amount"), "aggregation", "SUM")),
                "limit", 100_000)))),
                "limit", "LIMIT_EXCEEDED");
    }

    // ---- 数据模型 §1.1 写入规则 2: chart_field_usage derived-table consistency test ----------------

    @Test
    void chartFieldUsageAlwaysMatchesFieldsExtractedIndependentlyFromStoredSpecJson() throws Exception {
        DatasetFixture orders = createDataset(admin, pgDatasourceId, "一致性订单", "sales_orders");
        DatasetFixture regions = createDataset(admin, pgDatasourceId, "一致性区域", "regions");

        // 1. LINE with dimensions + series + measures + filters + sorts (with duplicate fieldIds, valid R1-R19)
        Map<String, Object> lineSpec = new LinkedHashMap<>();
        lineSpec.put("specVersion", 1);
        lineSpec.put("chartType", "LINE");
        lineSpec.put("datasetId", orders.id());
        lineSpec.put("dimensions", List.of(Map.of("fieldId", orders.field("order_date"), "timeGrain", "MONTH")));
        lineSpec.put("series", List.of(Map.of("fieldId", orders.field("region"))));
        lineSpec.put("measures", List.of(Map.of("fieldId", orders.field("amount"), "aggregation", "SUM")));
        lineSpec.put("filters", List.of(
                Map.of("fieldId", orders.field("region"), "operator", "IS_NOT_NULL", "values", List.of()),
                Map.of("fieldId", orders.field("category"), "operator", "IS_NOT_NULL", "values", List.of())));
        lineSpec.put("sorts", List.of(Map.of("fieldId", orders.field("order_date"), "direction", "ASC")));

        long chartId = createChart(admin, "折线一致性", lineSpec).get("id").asLong();
        assertChartFieldUsageMatchesStoredSpec(chartId);
        assertThat(fieldUsageIds(chartId)).containsExactlyInAnyOrder(
                orders.field("order_date"), orders.field("region"), orders.field("amount"), orders.field("category"));

        // 2. Update: remove series/filters/sorts, keep only 1 measure (KPI)
        ok(admin.send(putJson("/api/charts/" + chartId, Map.of(
                "name", "缩减字段引用",
                "spec", kpiSpec(orders.id(), orders.field("amount")),
                "version", 0))));
        assertChartFieldUsageMatchesStoredSpec(chartId);
        assertThat(fieldUsageIds(chartId)).containsExactly(orders.field("amount"));

        // 3. Update: switch to another dataset with DETAIL table columns
        ok(admin.send(putJson("/api/charts/" + chartId, Map.of(
                "name", "切换数据集",
                "spec", detailTableSpec(regions.id(),
                        List.of(regions.field("region_code"), regions.field("region_name"))),
                "version", 1))));
        assertChartFieldUsageMatchesStoredSpec(chartId);
        assertThat(fieldUsageIds(chartId)).containsExactlyInAnyOrder(
                regions.field("region_code"), regions.field("region_name"));
    }

    // ---- US-70 / PRD §2.6: list pagination, sort, search, datasetId & chartType filters --------

    @Test
    void listSupportsPaginationSortingSpecialCharSearchAndDatasetOrChartTypeFilters() throws Exception {
        String tag = "u70c-" + SEQUENCE.incrementAndGet();
        DatasetFixture dsA = createDataset(admin, pgDatasourceId, tag + "-数据集A", "sales_orders");
        DatasetFixture dsB = createDataset(admin, pgDatasourceId, tag + "-数据集B", "regions");

        long c1 = createChart(admin, tag + "-Alpha 50%", barSpec(dsA.id(), dsA.field("region"), dsA.field("amount")))
                .get("id").asLong();
        long c2 = createChart(admin, tag + "-Beta_item", kpiSpec(dsA.id(), dsA.field("amount")))
                .get("id").asLong();
        long c3 = createChart(admin, tag + "-Gamma\\slash",
                detailTableSpec(dsB.id(), List.of(dsB.field("region_code")))).get("id").asLong();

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

    // ---- US-49 & US-51: PG and MySQL end-to-end /preview and /data -----------------------------

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void previewAndSavedChartDataMatchAcrossPostgresAndMysqlAndPreviewDoesNotPersist(CapturedOutput output)
            throws Exception {
        ApiClient editor = loginAs(createUser("EDITOR"));
        ApiClient viewer = loginAs(createUser("VIEWER"));

        DatasetFixture pgOrders = createDataset(admin, pgDatasourceId, "PG订单", "sales_orders");
        DatasetFixture mysqlOrders = createDataset(admin, mysqlDatasourceId, "MySQL订单", "sales_orders");

        Map<String, Object> pgBarSpec = sortedRegionAmountBar(pgOrders);
        Map<String, Object> mysqlBarSpec = sortedRegionAmountBar(mysqlOrders);

        long chartsBeforePreview = countCharts();
        JsonNode pgPreview = ok(editor.send(postJson("/api/charts/preview", Map.of("spec", pgBarSpec))));
        JsonNode mysqlPreview = ok(editor.send(postJson("/api/charts/preview", Map.of("spec", mysqlBarSpec))));
        assertThat(countCharts()).isEqualTo(chartsBeforePreview);

        assertThat(pgPreview.get("columns")).hasSize(2);
        assertThat(pgPreview.at("/columns/0/key").asString()).isEqualTo("d0");
        assertThat(pgPreview.at("/columns/0/kind").asString()).isEqualTo("DIMENSION");
        assertThat(pgPreview.at("/columns/0/fieldId").asLong()).isEqualTo(pgOrders.field("region"));
        assertThat(pgPreview.at("/columns/1/key").asString()).isEqualTo("m0");
        assertThat(pgPreview.at("/columns/1/kind").asString()).isEqualTo("MEASURE");
        assertThat(pgPreview.at("/columns/1/aggregation").asString()).isEqualTo("SUM");
        assertThat(pgPreview.get("rowCount").asInt()).isPositive();
        assertThat(pgPreview.get("truncated").asBoolean()).isFalse();
        assertThat(pgPreview.get("limit").asInt()).isEqualTo(1000);
        assertRowsEqualNumerically(pgPreview.get("rows"), mysqlPreview.get("rows"));

        // Save both charts and verify GET /api/charts/{id}/data matches /preview (callable by VIEWER too)
        long pgChartId = publicChart(editor, createChart(editor, "PG区域金额", pgBarSpec)).get("id").asLong();
        long mysqlChartId = publicChart(editor, createChart(editor, "MySQL区域金额", mysqlBarSpec)).get("id")
                .asLong();

        JsonNode pgData = ok(viewer.send(get("/api/charts/" + pgChartId + "/data")));
        JsonNode mysqlData = ok(viewer.send(get("/api/charts/" + mysqlChartId + "/data")));
        assertThat(pgData).isEqualTo(pgPreview);
        assertThat(mysqlData).isEqualTo(mysqlPreview);

        assertThat(output.getAll().lines().filter(line -> line.contains("query.executed entry=CHART_PREVIEW ")))
                .hasSize(2)
                .allSatisfy(line -> assertThat(line).contains(" chartId=- dashboardId=- "));
        assertThat(output.getAll().lines().filter(line -> line.contains("query.executed entry=CHART_DATA ")))
                .satisfiesExactly(
                        line -> assertThat(line).contains(" chartId=" + pgChartId + " dashboardId=- "),
                        line -> assertThat(line).contains(" chartId=" + mysqlChartId + " dashboardId=- "));

        // Preview rejects invalid spec with 422 CHART_SPEC_INVALID and missing spec with 400 VALIDATION_FAILED
        assertSpecInvalid(editor.send(postJson("/api/charts/preview", Map.of("spec", Map.of(
                "specVersion", 9, "chartType", "KPI", "datasetId", pgOrders.id())))),
                "specVersion", "SPEC_VERSION_UNSUPPORTED");
        assertError(editor.send(postJson("/api/charts/preview", Map.of())), 400, "VALIDATION_FAILED");

        // GET /data on non-existent chart -> 404 CHART
        assertNotFound(viewer.send(get("/api/charts/" + (pgChartId + 100_000) + "/data")), "CHART");
    }

    // ---- PRD §2.7 / US-73: optimistic locking & concurrent updates -----------------------------

    @Test
    void staleVersionAndConcurrentUpdatesReturn409WithCurrentVersion() throws Exception {
        DatasetFixture ds = createDataset(admin, pgDatasourceId, "并发图表数据集", "sales_orders");
        Map<String, Object> specA = kpiSpec(ds.id(), ds.field("amount"));
        Map<String, Object> specB = kpiSpec(ds.id(), ds.field("quantity"));
        long id = createChart(admin, "版本原名", specA).get("id").asLong();

        // Missing version -> 400 VALIDATION_FAILED
        assertError(admin.send(putJson("/api/charts/" + id, Map.of("name", "无版本", "spec", specA))),
                400, "VALIDATION_FAILED");

        // Bump version 0 -> 1
        ok(admin.send(putJson("/api/charts/" + id, Map.of("name", "版本1", "spec", specA, "version", 0))));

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
                    Map.of("name", "并发A", "spec", specA, "version", 1))));
            Future<HttpResponse<String>> f2 = pool.submit(() -> admin.send(putJson("/api/charts/" + id,
                    Map.of("name", "并发B", "spec", specB, "version", 1))));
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
        DatasetFixture ds = createDataset(admin, pgDatasourceId, "被图表引用的数据集", "sales_orders");
        long referencedFieldId = ds.field("amount");

        long chartId = createChart(chartOwner, "引用保护图表", kpiSpec(ds.id(), referencedFieldId))
                .get("id").asLong();

        // Deleting referenced dataset -> 409 RESOURCE_IN_USE with CHART referrer list (UX-09 / US-72)
        HttpResponse<String> delDataset = admin.send(delete("/api/datasets/" + ds.id()));
        assertError(delDataset, 409, "RESOURCE_IN_USE");
        JsonNode delDatasetBody = JSON.readTree(delDataset.body());
        assertThat(delDatasetBody.at("/details/total").asLong()).isEqualTo(1L);
        assertThat(delDatasetBody.at("/details/references")).hasSize(1);
        assertThat(delDatasetBody.at("/details/references/0/type").asString()).isEqualTo("CHART");
        assertThat(delDatasetBody.at("/details/references/0/id").asLong()).isEqualTo(chartId);
        assertThat(delDatasetBody.at("/details/references/0/name").asString()).isEqualTo("引用保护图表");
        assertThat(delDatasetBody.at("/details/references/0/ownerId").asLong()).isEqualTo(chartOwnerId);
        assertThat(delDatasetBody.at("/details/references/0/ownerName").asString()).isNotBlank();
        assertThat(admin.send(get("/api/datasets/" + ds.id())).statusCode()).isEqualTo(200);

        // Deleting referenced dataset_field directly -> FK fk_chart_field_usage_field_id (ON DELETE RESTRICT)
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM dataset_field WHERE id = ?").param(referencedFieldId).update())
                .isInstanceOf(DataIntegrityViolationException.class)
                .satisfies(e -> assertThat(IntegrityViolations.isForeignKeyViolation(e,
                        "fk_chart_field_usage_field_id")).isTrue());

        // Deleting chart owner -> 409 RESOURCE_IN_USE via UserService with CHART referrer list (UX-09 / US-72)
        HttpResponse<String> delOwner = admin.send(delete("/api/users/" + chartOwnerId));
        assertError(delOwner, 409, "RESOURCE_IN_USE");
        JsonNode delOwnerBody = JSON.readTree(delOwner.body());
        assertThat(delOwnerBody.at("/details/total").asLong()).isEqualTo(1L);
        assertThat(delOwnerBody.at("/details/references")).hasSize(1);
        assertThat(delOwnerBody.at("/details/references/0/type").asString()).isEqualTo("CHART");
        assertThat(delOwnerBody.at("/details/references/0/id").asLong()).isEqualTo(chartId);
        assertThat(delOwnerBody.at("/details/references/0/name").asString()).isEqualTo("引用保护图表");
        assertThat(delOwnerBody.at("/details/references/0/ownerId").asLong()).isEqualTo(chartOwnerId);
        assertThat(admin.send(get("/api/users/" + chartOwnerId)).statusCode()).isEqualTo(200);

        // After deleting the chart, chart_field_usage cascades and dataset & owner can both be deleted
        assertThat(chartOwner.send(delete("/api/charts/" + chartId)).statusCode()).isEqualTo(204);
        assertThat(fieldUsageIds(chartId)).isEmpty();
        assertThat(admin.send(delete("/api/datasets/" + ds.id())).statusCode()).isEqualTo(204);
        assertThat(admin.send(delete("/api/users/" + chartOwnerId)).statusCode()).isEqualTo(204);
    }

    // ---- PRD §2.3: role & ownership authorization on ALL 7 endpoints ---------------------------

    @Test
    void listGetAndDataRejectUnauthenticatedAndAllowViewerEditorAndAdmin() throws Exception {
        DatasetFixture ds = createDataset(admin, pgDatasourceId, "读权限图表数据集", "sales_orders");
        ApiClient owner = loginAs(createUser("EDITOR"));
        ApiClient otherEditor = loginAs(createUser("EDITOR"));
        ApiClient viewer = loginAs(createUser("VIEWER"));

        long id = publicChart(owner, createChart(owner, "读权限图表", kpiSpec(ds.id(), ds.field("amount")))).get("id")
                .asLong();

        for (String path : List.of("/api/charts", "/api/charts/" + id, "/api/charts/" + id + "/data")) {
            assertError(new ApiClient(port).send(get(path)), 401, "UNAUTHENTICATED");
            assertThat(viewer.send(get(path)).statusCode()).as("VIEWER on " + path).isEqualTo(200);
            assertThat(otherEditor.send(get(path)).statusCode()).as("other EDITOR on " + path).isEqualTo(200);
            assertThat(admin.send(get(path)).statusCode()).as("ADMIN on " + path).isEqualTo(200);
        }
    }

    @Test
    void previewAuthorizationRejectsCsrf401AndViewerAndAllowsEditorAndAdmin() throws Exception {
        DatasetFixture ds = createDataset(admin, pgDatasourceId, "预览权限数据集", "sales_orders");
        ApiClient editor = loginAs(createUser("EDITOR"));
        ApiClient viewer = loginAs(createUser("VIEWER"));
        Map<String, Object> validBody = Map.of("spec", kpiSpec(ds.id(), ds.field("amount")));

        // No CSRF -> 403 CSRF_INVALID
        assertError(new ApiClient(port).send(postJson("/api/charts/preview", validBody)), 403, "CSRF_INVALID");
        // Unauthenticated with CSRF -> 401 UNAUTHENTICATED
        assertError(new ApiClient(port).withCsrf().send(postJson("/api/charts/preview", validBody)),
                401, "UNAUTHENTICATED");
        // VIEWER with CSRF -> 403 FORBIDDEN
        assertError(viewer.send(postJson("/api/charts/preview", validBody)), 403, "FORBIDDEN");
        // EDITOR & ADMIN -> 200
        assertThat(editor.send(postJson("/api/charts/preview", validBody)).statusCode()).isEqualTo(200);
        assertThat(admin.send(postJson("/api/charts/preview", validBody)).statusCode()).isEqualTo(200);
    }

    @Test
    void createWriteAuthorizationCoversCsrf401403AndLeavesDataUnchanged() throws Exception {
        DatasetFixture ds = createDataset(admin, pgDatasourceId, "新建越权数据集", "sales_orders");
        long before = countCharts();
        Map<String, Object> validBody = Map.of("name", "越权新建图表", "spec", kpiSpec(ds.id(), ds.field("amount")));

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
        DatasetFixture ds = createDataset(admin, pgDatasourceId, "修改越权数据集", "sales_orders");
        ApiClient owner = loginAs(createUser("EDITOR"));
        ApiClient otherEditor = loginAs(createUser("EDITOR"));
        ApiClient viewer = loginAs(createUser("VIEWER"));

        JsonNode chart = publicChart(owner, createChart(owner, "原图表名", kpiSpec(ds.id(), ds.field("amount"))));
        long id = chart.get("id").asLong();
        long version = chart.get("version").asLong();
        Map<String, Object> validUpdate = Map.of("name", "被篡改", "description", "hack",
                "spec", kpiSpec(ds.id(), ds.field("quantity")), "version", version);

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
        assertThat(unchanged.get("version").asLong()).isEqualTo(version);
        assertThat(fieldUsageIds(id)).containsExactly(ds.field("amount"));

        // Case 4: ADMIN modifying another user's chart -> 200
        JsonNode adminEdited = ok(admin.send(putJson("/api/charts/" + id, Map.of(
                "name", "管理员修改图表", "spec", kpiSpec(ds.id(), ds.field("quantity")), "version", version))));
        assertThat(adminEdited.get("name").asString()).isEqualTo("管理员修改图表");
        assertThat(adminEdited.get("version").asLong()).isEqualTo(version + 1);
        assertThat(fieldUsageIds(id)).containsExactly(ds.field("quantity"));
    }

    @Test
    void deleteWriteAuthorizationCoversCases1To5AndLeavesDataUnchanged() throws Exception {
        DatasetFixture ds = createDataset(admin, pgDatasourceId, "删除越权数据集", "sales_orders");
        ApiClient owner = loginAs(createUser("EDITOR"));
        ApiClient otherEditor = loginAs(createUser("EDITOR"));
        ApiClient viewer = loginAs(createUser("VIEWER"));

        JsonNode chart = publicChart(owner, createChart(owner, "删除权限图表", kpiSpec(ds.id(), ds.field("amount"))));
        long id = chart.get("id").asLong();

        // Case 1: unauthenticated (with valid CSRF) -> 401
        assertError(new ApiClient(port).withCsrf().send(delete("/api/charts/" + id)), 401, "UNAUTHENTICATED");
        // Case 2: VIEWER -> 403
        assertError(viewer.send(delete("/api/charts/" + id)), 403, "FORBIDDEN");
        // Case 3: non-owner EDITOR -> 403
        assertError(otherEditor.send(delete("/api/charts/" + id)), 403, "FORBIDDEN");

        // Case 5: chart still exists unchanged
        JsonNode stillThere = ok(admin.send(get("/api/charts/" + id)));
        assertThat(stillThere.get("name").asString()).isEqualTo("删除权限图表");
        assertThat(stillThere.get("version")).isEqualTo(chart.get("version"));
        assertThat(fieldUsageIds(id)).containsExactly(ds.field("amount"));

        // Case 4: ADMIN deleting another user's chart -> 204
        assertThat(admin.send(delete("/api/charts/" + id)).statusCode()).isEqualTo(204);
        assertNotFound(admin.send(get("/api/charts/" + id)), "CHART");
        assertThat(fieldUsageIds(id)).isEmpty();
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void exportMatchesSavedDataAndAuditsOnlyMetadataOnAllThreeDatabases(CapturedOutput output) throws Exception {
        var maria = SampleMariaDb.reader();
        long source = saveDatasource("MARIADB", maria.host(), maria.port(), maria.database(), maria.username(),
                maria.password());
        sync.sync(source);
        ApiClient viewer = loginAs(createUser("VIEWER"));
        for (long datasource : List.of(pgDatasourceId, mysqlDatasourceId, source)) {
            DatasetFixture orders = createDataset(admin, datasource, "导出订单", "sales_orders");
            Map<String, Object> spec = sortedRegionAmountBar(orders);
            spec.put("limit", 2);
            long id = publicChart(admin, createChart(admin, "区域金额", spec)).get("id").asLong();
            String path = "/api/charts/" + id;
            JsonNode data = ok(viewer.send(get(path + "/data")));
            assertThat(data.get("truncated").asBoolean()).isTrue();
            HttpResponse<byte[]> response = viewer.send(builder(path + "/export").POST(HttpRequest.BodyPublishers.noBody()),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.headers().firstValue("Content-Type")).contains(ChartFile.XLSX);
            assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");
            assertThat(response.headers().firstValue("Content-Disposition").orElseThrow())
                    .contains("filename=", "filename*=UTF-8''", ".xlsx");
            try (var workbook = new XSSFWorkbook(new ByteArrayInputStream(response.body()))) {
                assertThat(workbook.getNumberOfSheets()).isOne();
                var sheet = workbook.getSheetAt(0);
                assertThat(sheet.getSheetName()).isEqualTo("区域金额");
                assertThat(sheet.getRow(0).getCell(0).getStringCellValue()).isEqualTo(data.at("/columns/0/label").asString());
                assertThat(sheet.getRow(0).getCell(1).getStringCellValue())
                        .isEqualTo(data.at("/columns/1/label").asString() + "（求和）");
                for (int r = 0; r < 2; r++) {
                    var values = data.get("rows").get(r);
                    assertThat(sheet.getRow(r + 1).getCell(0).getStringCellValue()).isEqualTo(values.get(0).asString());
                    assertThat(sheet.getRow(r + 1).getCell(1).getNumericCellValue()).isEqualTo(values.get(1).asDouble());
                }
                assertThat(sheet.getRow(4).getCell(0).getStringCellValue()).startsWith("取数时间：");
                assertThat(sheet.getRow(5).getCell(0).getStringCellValue()).isEqualTo("只包含前 2 行");
            }
            assertThat(output.getAll().lines()).anySatisfy(line -> assertThat(line)
                    .contains("query.executed entry=CHART_EXPORT ", " chartId=" + id + " dashboardId=- "));
            String details = jdbc.sql("""
                    SELECT details::text FROM audit_log WHERE request_id = ? AND action = 'CHART_EXPORTED'
                        AND target_type = 'CHART' AND target_id = ? AND actor_role = 'VIEWER'
                    """).params(response.headers().firstValue("X-Request-Id").orElseThrow(), id).query(String.class).single();
            assertThat(JSON.readTree(details)).isEqualTo(JSON.readTree(JSON.writeValueAsString(Map.of(
                    "chartType", "BAR", "datasetId", orders.id(), "rowCount", 2, "columnCount", 2,
                    "truncated", true, "fileBytes", response.body().length))));
        }
    }

    @Test
    void exportRequiresCsrfSessionSavedChartAndCommittedAudit() throws Exception {
        DatasetFixture orders = createDataset(admin, pgDatasourceId, "导出权限", "sales_orders");
        long id = createChart(admin, "不能漏审计", sortedRegionAmountBar(orders)).get("id").asLong();
        String path = "/api/charts/" + id + "/export";
        var empty = HttpRequest.BodyPublishers.noBody();
        assertError(admin.sendRaw(builder(path).POST(empty)), 403, "CSRF_INVALID");
        assertError(new ApiClient(port).withCsrf().send(builder(path).POST(empty)), 401, "UNAUTHENTICATED");
        assertNotFound(admin.send(builder("/api/charts/99999999/export").POST(empty)), "CHART");
        jdbc.sql("ALTER TABLE audit_log ADD CONSTRAINT ck_615 CHECK (action <> 'CHART_EXPORTED') NOT VALID").update();
        try {
            var response = admin.send(builder(path).header("Accept", ChartFile.XLSX).POST(empty));
            assertError(response, 500, "INTERNAL_ERROR");
            assertThat(response.headers().firstValue("Content-Disposition")).isEmpty();
            assertThat(response.body()).doesNotContain("ck_615", "audit_log");
        } finally {
            jdbc.sql("ALTER TABLE audit_log DROP CONSTRAINT ck_615").update();
        }
    }

    // ---- helpers -------------------------------------------------------------------------------

    private record DatasetFixture(long id, Map<String, Long> fieldsByName) {
        long field(String columnName) {
            Long fieldId = fieldsByName.get(columnName);
            if (fieldId == null) {
                throw new IllegalArgumentException("unknown column " + columnName + " in " + fieldsByName.keySet());
            }
            return fieldId;
        }
    }

    private DatasetFixture createDataset(ApiClient client, long datasourceId, String name, String table)
            throws Exception {
        HttpResponse<String> response = client.send(postJson("/api/datasets", Map.of(
                "name", name, "datasourceId", datasourceId, "schema", "sample", "table", table)));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        JsonNode ds = JSON.readTree(response.body());
        Map<String, Long> byName = new LinkedHashMap<>();
        ds.get("fields").forEach(f -> byName.put(f.get("columnName").asString(), f.get("id").asLong()));
        return new DatasetFixture(ds.get("id").asLong(), byName);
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

    private static void assertRowsEqualNumerically(JsonNode left, JsonNode right) {
        assertThat(left.size()).isEqualTo(right.size());
        for (int i = 0; i < left.size(); i++) {
            JsonNode lRow = left.get(i);
            JsonNode rRow = right.get(i);
            assertThat(lRow.size()).isEqualTo(rRow.size());
            for (int j = 0; j < lRow.size(); j++) {
                JsonNode lCell = lRow.get(j);
                JsonNode rCell = rRow.get(j);
                if (lCell.isNumber() && rCell.isNumber()) {
                    assertThat(new BigDecimal(lCell.asString()))
                            .as("row %d col %d", i, j)
                            .isEqualByComparingTo(new BigDecimal(rCell.asString()));
                } else {
                    assertThat(lCell).as("row %d col %d", i, j).isEqualTo(rCell);
                }
            }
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
                "measures", List.of(Map.of("fieldId", measureFieldId, "aggregation", "SUM")));
    }

    private static Map<String, Object> barSpec(long datasetId, long dimFieldId, long measureFieldId) {
        return Map.of(
                "specVersion", 1,
                "chartType", "BAR",
                "datasetId", datasetId,
                "dimensions", List.of(Map.of("fieldId", dimFieldId)),
                "measures", List.of(Map.of("fieldId", measureFieldId, "aggregation", "SUM")));
    }

    private static Map<String, Object> sortedRegionAmountBar(DatasetFixture orders) {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("specVersion", 1);
        spec.put("chartType", "BAR");
        spec.put("datasetId", orders.id());
        spec.put("dimensions", List.of(Map.of("fieldId", orders.field("region"))));
        spec.put("measures", List.of(Map.of("fieldId", orders.field("amount"), "aggregation", "SUM")));
        spec.put("filters", List.of(Map.of("fieldId", orders.field("is_paid"), "operator", "EQ", "values", List.of(true))));
        spec.put("sorts", List.of(Map.of("fieldId", orders.field("region"), "direction", "ASC")));
        return spec;
    }

    private static Map<String, Object> detailTableSpec(long datasetId, List<Long> columnFieldIds) {
        return Map.of(
                "specVersion", 1,
                "chartType", "TABLE",
                "datasetId", datasetId,
                "mode", "DETAIL",
                "columns", columnFieldIds.stream().map(id -> Map.<String, Object>of("fieldId", id)).toList());
    }

    private long saveDatasource(String type, String host, int dsPort, String database, String username,
            String password) {
        return jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'UTC', 'READ_ONLY', now(),
                        (SELECT id FROM app_user WHERE username = ?), now(), now())
                RETURNING id""")
                .params("t143-" + SEQUENCE.incrementAndGet(), type, host, dsPort, database, username,
                        cipher.encrypt(password), TestcontainersConfig.ADMIN_USERNAME)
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
