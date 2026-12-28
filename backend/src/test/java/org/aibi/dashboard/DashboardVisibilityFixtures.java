package org.aibi.dashboard;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.TestcontainersConfig;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.common.security.Role;
import org.aibi.datasource.metadata.MetadataSyncService;
import org.aibi.support.ApiClient;
import org.aibi.support.SamplePg;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Users, datasets, charts and dashboards for the tests of who sees which dashboard. The two datasets are on the sample
 * database, each through a datasource of its own that every editor may use until a test closes it.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension.class)
@Import(TestcontainersConfig.class)
abstract class DashboardVisibilityFixtures {

    static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    /** Of every name written here, and in no answer that refuses. */
    static final String PREFIX = "t639-";
    static final String PASSWORD = "Pass-word-1";
    static final long MISSING = 999_999_999L;
    static final String DASHBOARD_REFUSED = "你没有权限查看这个仪表盘";
    static final String CHART_REFUSED = "你没有权限查看这张图表";
    static final String FILTER_REFUSED = "当前仪表盘上没有你可查看的相关图表，无法获取该筛选器的候选值";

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

    record Dataset(long id, long datasource, Map<String, Long> fields) {

        long field(String column) {
            return fields.get(column);
        }
    }

    ApiClient admin;
    long adminId;
    /** {@code sample.sales_orders}. */
    Dataset orders;
    /** {@code sample.products}, on another datasource. */
    Dataset products;

    @BeforeEach
    void setUpDatasets() throws Exception {
        adminId = insertUser(Role.ADMIN);
        admin = login(adminId);
        orders = createDataset("sales_orders");
        products = createDataset("products");
    }

    // ---- users -------------------------------------------------------------------------------------------

    static String uniqueName() {
        return PREFIX + SEQUENCE.incrementAndGet() + "-";
    }

    long insertUser(Role role) {
        return insertUser(uniqueName(), role);
    }

    long insertUser(String username, Role role) {
        return jdbc.sql("""
                INSERT INTO app_user (username, display_name, role, enabled, password_hash, password_changed_at,
                                      created_at, updated_at)
                VALUES (?, 'Somebody', ?, true, ?, now(), now(), now()) RETURNING id""")
                .params(username, role.name(), passwords.encode(PASSWORD)).query(Long.class).single();
    }

    void setRole(long user, Role role) {
        jdbc.sql("UPDATE app_user SET role = ? WHERE id = ?").params(role.name(), user).update();
    }

    String username(long user) {
        return jdbc.sql("SELECT username FROM app_user WHERE id = ?").param(user).query(String.class).single();
    }

    /** Each login comes from its own client IP (rate limit). */
    ApiClient login(long user) throws Exception {
        ApiClient client = new ApiClient(port).withCsrf();
        int n = SEQUENCE.incrementAndGet();
        json(client.send(request("/api/auth/login").header("X-Forwarded-For", "198.29." + n / 250 + "." + (n % 250 + 1))
                .POST(body(Map.of("username", username(user), "password", PASSWORD)))), 200);
        return client.withCsrf();
    }

    // ---- datasets and charts -----------------------------------------------------------------------------

    private Dataset createDataset(String table) throws Exception {
        long datasource = jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, access_mode, owner_id, created_at,
                                        updated_at)
                VALUES (?, 'POSTGRESQL', ?, ?, ?, ?, ?, 'UTC', 'READ_ONLY', now(), 'ALL_EDITORS', ?, now(), now())
                RETURNING id""")
                .params(uniqueName(), SamplePg.host(), SamplePg.port(), SamplePg.DATABASE, SamplePg.READER,
                        cipher.encrypt(SamplePg.READER_PASSWORD), adminId)
                .query(Long.class).single();
        sync.sync(datasource);
        JsonNode created = json(admin.send(request("/api/datasets").POST(body(Map.of("name", uniqueName(),
                "datasourceId", datasource, "schema", "sample", "table", table)))), 201);
        Map<String, Long> fields = new HashMap<>();
        created.get("fields").forEach(f -> fields.put(f.get("columnName").asString(), f.get("id").asLong()));
        return new Dataset(created.get("id").asLong(), datasource, fields);
    }

    void close(Dataset dataset) {
        jdbc.sql("UPDATE datasource SET access_mode = 'GRANTED' WHERE id = ?").param(dataset.datasource()).update();
    }

    void grant(Dataset dataset, long user) {
        jdbc.sql("INSERT INTO datasource_grant VALUES (?, ?, ?, 'grantor', now())").params(dataset.datasource(), user,
                adminId).update();
    }

    /** Counts the rows of the dataset by the column, for everybody and owned by the ADMIN. */
    long insertChart(Dataset dataset, String column) {
        return insertChart(uniqueName(), dataset, column, adminId, "ALL_USERS");
    }

    /** Only for the ADMIN until somebody is put on its list. */
    long insertHiddenChart(Dataset dataset, String column) {
        return insertChart(uniqueName(), dataset, column, adminId, "SPECIFIC_USERS");
    }

    long insertChart(String name, Dataset dataset, String column, long owner, String visibility) {
        long key = dataset.fields().containsKey("order_id") ? dataset.field("order_id") : dataset.field("product_name");
        Map<String, Object> spec = Map.of("specVersion", 1, "chartType", "TABLE", "mode", "AGGREGATE", "datasetId",
                dataset.id(), "dimensions", List.of(dimension(dataset, column)), "measures",
                List.of(Map.of("fieldId", key, "aggregation", "COUNT")));
        long id = jdbc.sql("""
                INSERT INTO chart (name, chart_type, dataset_id, spec_version, spec, visibility, owner_id, created_at,
                                   updated_at)
                VALUES (?, 'TABLE', ?, 1, ?::jsonb, ?, ?, now(), now()) RETURNING id""")
                .params(name, dataset.id(), JSON.writeValueAsString(spec), visibility, owner).query(Long.class).single();
        jdbc.sql("INSERT INTO chart_field_usage (chart_id, field_id) VALUES (?, ?), (?, ?)")
                .params(id, dataset.field(column), id, key).update();
        return id;
    }

    void listOnChart(long chart, long user) {
        jdbc.sql("INSERT INTO chart_visibility_user VALUES (?, ?, ?, 'grantor', now())").params(chart, user, adminId)
                .update();
    }

    // ---- dashboards --------------------------------------------------------------------------------------

    /** Saved by the ADMIN, who sees everything, then handed over. Version 0. */
    long insertDashboard(String name, long owner, String visibility, List<?> layout, List<?> filters) throws Exception {
        long id = json(admin.send(request("/api/dashboards").POST(body(
                Map.of("name", name, "layout", layout, "filters", filters)))), 201).get("id").asLong();
        jdbc.sql("UPDATE dashboard SET owner_id = ?, visibility = ? WHERE id = ?").params(owner, visibility, id).update();
        return id;
    }

    void list(long dashboard, long... users) {
        for (long user : users) {
            jdbc.sql("INSERT INTO dashboard_visibility_user VALUES (?, ?, ?, 'grantor', now())")
                    .params(dashboard, user, adminId).update();
        }
    }

    /** Everything of the dashboard but what is derived from it. */
    Map<String, Object> row(long dashboard) {
        return jdbc.sql("""
                SELECT id, name, visibility, owner_id, version, layout::text, filters::text, updated_at FROM dashboard
                 WHERE id = ?""").param(dashboard).query().singleRow();
    }

    List<Map<String, Object>> members(long dashboard) {
        return jdbc.sql("SELECT * FROM dashboard_visibility_user WHERE dashboard_id = ? ORDER BY user_id")
                .param(dashboard).query().listOfRows();
    }

    int auditCount() {
        return jdbc.sql("SELECT count(*) FROM audit_log WHERE action NOT LIKE 'LOG%'").query(Integer.class).single();
    }

    static Map<String, Object> dimension(Dataset dataset, String column) {
        return Map.of("fieldId", dataset.field(column));
    }

    static Map<String, Object> item(long chart) {
        return new LinkedHashMap<>(Map.of("chartId", chart, "x", 0, "y", 0, "w", 6, "h", 4));
    }

    /** With a cross filter by these fields. */
    static Map<String, Object> source(long chart, List<?> fields, Long... excluded) {
        Map<String, Object> item = item(chart);
        item.put("crossFilter", Map.of("fields", fields, "excludedChartIds", List.of(excluded)));
        return item;
    }

    static Map<String, Object> select(String id, Dataset dataset, String column, List<?> defaults, Long... excluded) {
        return Map.of("id", id, "name", PREFIX + id, "type", "SELECT", "multiple", true, "datasetId", dataset.id(),
                "fieldId", dataset.field(column), "excludedChartIds", List.of(excluded), "defaultValues", defaults);
    }

    static Map<String, Object> range(String id, Dataset dataset, String column) {
        return Map.of("id", id, "name", PREFIX + id, "type", "DATE_RANGE", "multiple", false, "datasetId", dataset.id(),
                "fieldId", dataset.field(column), "excludedChartIds", List.of(), "defaultValues", List.of());
    }

    // ---- requests and answers ----------------------------------------------------------------------------

    JsonNode detail(ApiClient client, long dashboard) throws Exception {
        return json(client.send(request("/api/dashboards/" + dashboard).GET()), 200);
    }

    HttpRequest.Builder update(long dashboard, Object layout, Object filters, long version) {
        return request("/api/dashboards/" + dashboard).PUT(body(Map.of("name", uniqueName(), "layout", layout, "filters",
                filters, "version", version)));
    }

    HttpRequest.Builder saveVisibility(long dashboard, String visibility, List<Long> userIds, long version) {
        return request("/api/dashboards/" + dashboard + "/visibility")
                .PUT(body(Map.of("visibility", visibility, "userIds", userIds, "version", version)));
    }

    HttpRequest.Builder post(String path, Map<String, ?> body) {
        return request(path).POST(body(body));
    }

    HttpRequest.Builder request(String path) {
        return new ApiClient(port).request(path).header("Content-Type", "application/json");
    }

    static HttpRequest.BodyPublisher body(Map<String, ?> body) {
        return HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body));
    }

    static JsonNode json(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        return JSON.readTree(response.body());
    }

    static void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(json(response, status).get("code").asString()).as(response.body()).isEqualTo(code);
        assertThat(response.body()).doesNotContain(PREFIX);
    }

    /** 403 with the fixed message and nothing about the dashboard, the chart or the filter. */
    static void assertNotVisible(HttpResponse<String> response, String message) {
        JsonNode body = json(response, 403);
        assertThat(body.get("code").asString()).isEqualTo("RESOURCE_NOT_VISIBLE");
        assertThat(body.get("message").asString()).isEqualTo(message);
        assertThat(body.has("details")).isFalse();
        assertThat(body.has("fieldErrors")).isFalse();
        assertThat(response.body()).doesNotContain(PREFIX);
        assertThat(response.headers().firstValue("Content-Disposition")).isEmpty();
    }

    /** Exactly these, each as {@code field code}, in this order. */
    static void assertFieldErrors(HttpResponse<String> response, String... errors) {
        JsonNode body = json(response, 400);
        assertThat(body.get("code").asString()).isEqualTo("VALIDATION_FAILED");
        assertThat(body.get("fieldErrors").valueStream()
                .map(e -> e.get("field").asString() + " " + e.get("code").asString())).containsExactly(errors);
        assertThat(response.body()).doesNotContain(PREFIX);
    }

    static void assertPage(JsonNode page, long total, List<Long> ids) {
        assertThat(page.get("items").valueStream().map(item -> item.get("id").asLong())).containsExactlyElementsOf(ids);
        assertThat(page.get("total").asLong()).isEqualTo(total);
    }

    /** Dashboards of this name, by ID. */
    JsonNode page(ApiClient client, String q, String parameters) throws Exception {
        return json(client.send(request("/api/dashboards?sort=name,asc&q=" + q + parameters).GET()), 200);
    }
}
