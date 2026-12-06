package org.aibi.dataset;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.TestcontainersConfig;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.datasource.metadata.MetadataSyncService;
import org.aibi.support.ApiClient;
import org.aibi.support.SampleMysql;
import org.aibi.support.SamplePg;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end integration tests for {@code GET /api/datasets/{id}/fields/{fieldId}/values} (DT-08, PRD US-35, §2.3)
 * across PostgreSQL and MySQL, covering both TABLE and SQL datasets: distinct non-null ascending values, {@code q}
 * case-insensitive contains with {@code %}, {@code _}, {@code \} escaping, non-string field types, default 1000
 * truncation, {@code UNKNOWN} → 400 {@code TYPE_MISMATCH}, 404/400 errors, and role authorization.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfig.class)
class FieldValuesIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    enum Db {
        PG, MYSQL
    }

    record DatasetFixture(long id, Map<String, Long> fields) {
        long field(String column) {
            Long fieldId = fields.get(column);
            assertThat(fieldId).as("field %s", column).isNotNull();
            return fieldId;
        }
    }

    static Long pgDs;
    static Long mysqlDs;
    static DatasetFixture pgProducts;
    static DatasetFixture mysqlProducts;
    static DatasetFixture pgOrders;
    static DatasetFixture mysqlOrders;
    static DatasetFixture pgSqlDataset;
    static DatasetFixture mysqlSqlDataset;

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    CredentialCipher cipher;

    @Autowired
    MetadataSyncService sync;

    ApiClient admin;

    @BeforeEach
    void setUp() throws Exception {
        admin = login(TestcontainersConfig.ADMIN_USERNAME, TestcontainersConfig.ADMIN_PASSWORD);
        if (pgDs == null) {
            pgDs = saveDatasource("POSTGRESQL", SamplePg.host(), SamplePg.port(), SamplePg.DATABASE,
                    SamplePg.READER, SamplePg.READER_PASSWORD);
            mysqlDs = saveDatasource("MYSQL", SampleMysql.host(), SampleMysql.port(), SampleMysql.DATABASE,
                    SampleMysql.READER, SampleMysql.READER_PASSWORD);
            sync.sync(pgDs);
            sync.sync(mysqlDs);

            pgProducts = createTableDataset(admin, pgDs, "t182-pg-products", "products");
            mysqlProducts = createTableDataset(admin, mysqlDs, "t182-mysql-products", "products");
            pgOrders = createTableDataset(admin, pgDs, "t182-pg-orders", "sales_orders");
            mysqlOrders = createTableDataset(admin, mysqlDs, "t182-mysql-orders", "sales_orders");

            pgSqlDataset = createSqlDataset(pgDs, "t182-pg-sql",
                    "SELECT product_name, unit_price, is_active, launched_on, spec_json FROM \"sample\".\"products\"");
            mysqlSqlDataset = createSqlDataset(mysqlDs, "t182-mysql-sql",
                    "SELECT product_name, unit_price, is_active, launched_on, spec_json FROM `sample`.`products`");
        }
    }

    private DatasetFixture products(Db db) {
        return db == Db.PG ? pgProducts : mysqlProducts;
    }

    private DatasetFixture orders(Db db) {
        return db == Db.PG ? pgOrders : mysqlOrders;
    }

    private DatasetFixture sqlDataset(Db db) {
        return db == Db.PG ? pgSqlDataset : mysqlSqlDataset;
    }

    // ---- STRING values, NULL exclusion, distinct, ascending, and q escaping ---------------------

    @ParameterizedTest
    @EnumSource(Db.class)
    void enumeratesDistinctNonNullStringsAndEscapesLikeWildcardsInQ(Db db) throws Exception {
        DatasetFixture ds = products(db);

        // Distinct non-null categories (12 rows -> 6 distinct categories, no nulls).
        JsonNode categories = ok(admin.send(getValues(ds.id(), ds.field("category"), null)));
        assertThat(categories.get("truncated").asBoolean()).isFalse();
        assertThat(asStrings(categories.get("values"))).containsExactlyInAnyOrder("外设", "生活", "服务", "存储", "服装", "配件");

        // Column with NULLs and spaces/Chinese in column name: only 7 non-null values returned.
        JsonNode notes = ok(admin.send(getValues(ds.id(), ds.field("备注 note"), "   ")));
        assertThat(notes.get("truncated").asBoolean()).isFalse();
        assertThat(asStrings(notes.get("values"))).hasSize(7).doesNotContainNull();

        // Case-insensitive search after trimming whitespace.
        JsonNode mouse = ok(admin.send(getValues(ds.id(), ds.field("product_name"), "  swift  ")));
        assertThat(asStrings(mouse.get("values"))).containsExactly("Mouse \"Swift\"");

        // Escaped '%' matches literally: matches '50% 折扣券' but NOT '500G 移动硬盘'.
        JsonNode pct = ok(admin.send(getValues(ds.id(), ds.field("product_name"), "50%")));
        assertThat(asStrings(pct.get("values"))).containsExactly("50% 折扣券");

        // Escaped '_' matches literally: matches 'snake_case 贴纸' but NOT 'snake-case 胶带'.
        JsonNode underscore = ok(admin.send(getValues(ds.id(), ds.field("product_name"), "snake_case")));
        assertThat(asStrings(underscore.get("values"))).containsExactly("snake_case 贴纸");

        // Escaped '\' matches literally: matches '路径 C:\data 收纳盒' only.
        JsonNode backslash = ok(admin.send(getValues(ds.id(), ds.field("product_name"), "\\")));
        assertThat(asStrings(backslash.get("values"))).containsExactly("路径 C:\\data 收纳盒");
    }

    // ---- Non-string types (INTEGER, DECIMAL, DATE, DATETIME, BOOLEAN) & q search ----------------

    @ParameterizedTest
    @EnumSource(Db.class)
    void enumeratesAndSearchesNumericTemporalAndBooleanFields(Db db) throws Exception {
        DatasetFixture ds = products(db);

        // DECIMAL: ascending numerically (6.80 before 10.00 before 1299.00).
        JsonNode prices = ok(admin.send(getValues(ds.id(), ds.field("unit_price"), null)));
        List<BigDecimal> priceList = new ArrayList<>();
        prices.get("values").forEach(v -> priceList.add(v.decimalValue()));
        assertThat(priceList).hasSize(12);
        assertThat(priceList.getFirst()).isEqualByComparingTo("6.80");
        assertThat(priceList.getLast()).isEqualByComparingTo("1299.00");
        assertThat(priceList).isSorted();

        JsonNode priceSearch = ok(admin.send(getValues(ds.id(), ds.field("unit_price"), "299")));
        List<BigDecimal> matchedPrices = new ArrayList<>();
        priceSearch.get("values").forEach(v -> matchedPrices.add(v.decimalValue()));
        assertThat(matchedPrices).hasSize(2);
        assertThat(matchedPrices.get(0)).isEqualByComparingTo("299.00");
        assertThat(matchedPrices.get(1)).isEqualByComparingTo("1299.00");

        // BOOLEAN: [false, true], q='FALSE' matches [false].
        JsonNode active = ok(admin.send(getValues(ds.id(), ds.field("is_active"), null)));
        assertThat(active.get("values")).hasSize(2);
        assertThat(active.get("values").get(0).asBoolean()).isFalse();
        assertThat(active.get("values").get(1).asBoolean()).isTrue();
        JsonNode activeFalse = ok(admin.send(getValues(ds.id(), ds.field("is_active"), "FALSE")));
        assertThat(activeFalse.get("values")).hasSize(1);
        assertThat(activeFalse.get("values").get(0).asBoolean()).isFalse();

        // DATE (with 1 NULL row excluded -> 11 dates, ascending, ISO YYYY-MM-DD).
        JsonNode dates = ok(admin.send(getValues(ds.id(), ds.field("launched_on"), null)));
        List<String> dateList = asStrings(dates.get("values"));
        assertThat(dateList).hasSize(11).isSorted();
        assertThat(dateList.getFirst()).isEqualTo("2022-11-11");
        assertThat(dateList.getLast()).isEqualTo("2025-01-01");
        JsonNode dates2024 = ok(admin.send(getValues(ds.id(), ds.field("launched_on"), "2024-")));
        assertThat(asStrings(dates2024.get("values")))
                .containsExactly("2024-01-10", "2024-02-29", "2024-03-01", "2024-05-20", "2024-07-01");

        // DATETIME (tz_aware paid_at): US-24 format YYYY-MM-DDTHH:mm:ss and q search on ISO string.
        DatasetFixture orderDs = orders(db);
        JsonNode paidAtSearch = ok(admin.send(getValues(orderDs.id(), orderDs.field("paid_at"), "2024-06-30T18:55")));
        assertThat(asStrings(paidAtSearch.get("values"))).contains("2024-06-30T18:55:14");

        // INTEGER with > 1000 distinct values: truncated = true, returns first 1000 ascending (1..1000).
        JsonNode orderIds = ok(admin.send(getValues(orderDs.id(), orderDs.field("order_id"), null)));
        assertThat(orderIds.get("truncated").asBoolean()).isTrue();
        assertThat(orderIds.get("values")).hasSize(1000);
        assertThat(orderIds.get("values").get(0).asLong()).isEqualTo(1L);
        assertThat(orderIds.get("values").get(999).asLong()).isEqualTo(1000L);
    }

    // ---- SQL dataset support -------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(Db.class)
    void worksOnSqlDatasetsAndRejectsUnknownFields(Db db) throws Exception {
        DatasetFixture ds = sqlDataset(db);

        JsonNode pct = ok(admin.send(getValues(ds.id(), ds.field("product_name"), "50%")));
        assertThat(pct.get("truncated").asBoolean()).isFalse();
        assertThat(asStrings(pct.get("values"))).containsExactly("50% 折扣券");

        // UNKNOWN field on SQL dataset -> 400 VALIDATION_FAILED (field=fieldId, code=TYPE_MISMATCH)
        HttpResponse<String> unknownRes = admin.send(getValues(ds.id(), ds.field("spec_json"), null));
        assertValidationError(unknownRes, "fieldId", "TYPE_MISMATCH");
    }

    // ---- Error cases & PRD §2.3 role authorization ---------------------------------------------

    @Test
    void rejectsUnknownFieldNotFoundInvalidParamsAndEnforcesRoles() throws Exception {
        // UNKNOWN field on TABLE dataset -> 400 VALIDATION_FAILED (field=fieldId, code=TYPE_MISMATCH)
        assertValidationError(admin.send(getValues(pgProducts.id(), pgProducts.field("spec_json"), null)),
                "fieldId", "TYPE_MISMATCH");

        // Missing dataset -> 404 DATASET; field belonging to another dataset -> 404 DATASET_FIELD
        assertNotFound(admin.send(getValues(pgProducts.id() + 999_999L, pgProducts.field("category"), null)), "DATASET");
        assertNotFound(admin.send(getValues(pgProducts.id(), pgOrders.field("region"), null)), "DATASET_FIELD");
        assertNotFound(admin.send(getValues(pgProducts.id(), -1L, null)), "DATASET_FIELD");

        // q longer than 64 characters -> 400 VALIDATION_FAILED (field=q, code=SIZE)
        assertValidationError(admin.send(getValues(pgProducts.id(), pgProducts.field("category"), "a".repeat(65))),
                "q", "SIZE");
        // Non-numeric path id -> 400 BAD_REQUEST
        assertError(admin.send(get("/api/datasets/abc/fields/1/values")), 400, "BAD_REQUEST");

        // PRD §2.3 role matrix: unauthenticated -> 401, VIEWER -> 403, ADMIN & non-owner EDITOR -> 200
        long otherEditorId = createUser("EDITOR");
        ApiClient otherEditor = loginAs(otherEditorId);
        ApiClient viewer = loginAs(createUser("VIEWER"));

        String tableValuesPath = "/api/datasets/" + pgProducts.id() + "/fields/" + pgProducts.field("category") + "/values";
        String sqlValuesPath = "/api/datasets/" + pgSqlDataset.id() + "/fields/" + pgSqlDataset.field("product_name") + "/values";

        assertError(new ApiClient(port).send(get(tableValuesPath)), 401, "UNAUTHENTICATED");
        assertError(viewer.send(get(tableValuesPath)), 403, "FORBIDDEN");
        assertError(viewer.send(get(sqlValuesPath)), 403, "FORBIDDEN");

        // Non-owner EDITOR can read field values of both TABLE and SQL datasets (owned by ADMIN).
        assertThat(otherEditor.send(get(tableValuesPath)).statusCode()).isEqualTo(200);
        assertThat(otherEditor.send(get(sqlValuesPath)).statusCode()).isEqualTo(200);
        assertThat(admin.send(get(tableValuesPath)).statusCode()).isEqualTo(200);
    }

    // ---- helpers -------------------------------------------------------------------------------

    private HttpRequest.Builder getValues(long datasetId, long fieldId, String q) {
        String path = "/api/datasets/" + datasetId + "/fields/" + fieldId + "/values";
        if (q != null) {
            path += "?q=" + URLEncoder.encode(q, StandardCharsets.UTF_8);
        }
        return get(path);
    }

    private HttpRequest.Builder get(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET();
    }

    private HttpRequest.Builder postJson(String path, Object body) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }

    private long saveDatasource(String type, String host, int dsPort, String database, String username,
            String password) {
        long adminId = jdbc.sql("SELECT id FROM app_user WHERE username = ?")
                .param(TestcontainersConfig.ADMIN_USERNAME).query(Long.class).single();
        return jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'UTC', 'READ_ONLY', now(), ?, now(), now())
                RETURNING id""")
                .params("t182-fv-" + SEQUENCE.incrementAndGet(), type, host, dsPort, database, username,
                        cipher.encrypt(password), adminId)
                .query(Long.class).single();
    }

    private DatasetFixture createTableDataset(ApiClient client, long dsId, String name, String table) throws Exception {
        HttpResponse<String> response = client.send(postJson("/api/datasets", Map.of(
                "name", name, "datasourceId", dsId, "schema", "sample", "table", table)));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return toFixture(JSON.readTree(response.body()));
    }

    private DatasetFixture createSqlDataset(long dsId, String name, String sql) throws Exception {
        HttpResponse<String> response = admin.send(postJson("/api/datasets/sql", Map.of(
                "name", name, "datasourceId", dsId, "sql", sql)));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return toFixture(JSON.readTree(response.body()));
    }

    private static DatasetFixture toFixture(JsonNode ds) {
        Map<String, Long> fields = new HashMap<>();
        for (JsonNode f : ds.get("fields")) {
            fields.put(f.get("columnName").asString(), f.get("id").asLong());
        }
        return new DatasetFixture(ds.get("id").asLong(), Map.copyOf(fields));
    }

    private long createUser(String role) throws Exception {
        int n = SEQUENCE.incrementAndGet();
        HttpResponse<String> res = admin.send(postJson("/api/users", Map.of(
                "username", "t182fv_" + n,
                "displayName", "取值测试" + n,
                "role", role,
                "password", "Pass12345")));
        assertThat(res.statusCode()).as(res.body()).isEqualTo(201);
        return JSON.readTree(res.body()).get("id").asLong();
    }

    private ApiClient loginAs(long userId) throws Exception {
        String username = jdbc.sql("SELECT username FROM app_user WHERE id = ?")
                .param(userId).query(String.class).single();
        return login(username, "Pass12345");
    }

    private ApiClient login(String username, String password) throws Exception {
        ApiClient client = new ApiClient(port).withCsrf();
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/api/auth/login"))
                .header("Content-Type", "application/json")
                .header("X-Forwarded-For", "198.24.182." + (SEQUENCE.incrementAndGet() % 200 + 1))
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of(
                        "username", username, "password", password)))));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return client.withCsrf();
    }

    private static JsonNode ok(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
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
}
