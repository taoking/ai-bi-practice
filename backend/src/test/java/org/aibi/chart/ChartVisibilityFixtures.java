package org.aibi.chart;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HashMap;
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
 * Users, a dataset and charts for the tests of who sees which chart. The dataset is on the sample database, through a
 * datasource of its own that every editor may use until a test closes it.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension.class)
@Import(TestcontainersConfig.class)
abstract class ChartVisibilityFixtures {

    static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    /** Of every name written here, and in no answer that refuses. */
    static final String PREFIX = "t638-";
    static final String PASSWORD = "Pass-word-1";
    static final long MISSING = 999_999_999L;
    static final String CHART_REFUSED = "你没有权限查看这张图表";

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
    /** {@code sample.regions}. */
    Dataset regions;

    @BeforeEach
    void setUpDataset() throws Exception {
        adminId = insertUser(Role.ADMIN);
        admin = login(adminId);
        regions = createDataset("regions");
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
        json(client.send(request("/api/auth/login").header("X-Forwarded-For", "198.28." + n / 250 + "." + (n % 250 + 1))
                .POST(body(Map.of("username", username(user), "password", PASSWORD)))), 200);
        return client.withCsrf();
    }

    // ---- datasets ----------------------------------------------------------------------------------------

    /** Of this table of the sample database, on a datasource of its own. */
    Dataset createDataset(String table) throws Exception {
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

    void revoke(Dataset dataset, long user) {
        jdbc.sql("DELETE FROM datasource_grant WHERE datasource_id = ? AND user_id = ?").params(dataset.datasource(),
                user).update();
    }

    // ---- charts ------------------------------------------------------------------------------------------

    /** A KPI of {@link #regions}, version 0. */
    long insertChart(String name, long owner, String visibility) {
        long id = jdbc.sql("""
                INSERT INTO chart (name, chart_type, dataset_id, spec_version, spec, visibility, owner_id, created_at,
                                   updated_at)
                VALUES (?, 'KPI', ?, 1, ?::jsonb, ?, ?, now(), now()) RETURNING id""")
                .params(name, regions.id(), JSON.writeValueAsString(spec(regions)), visibility, owner).query(Long.class)
                .single();
        jdbc.sql("INSERT INTO chart_field_usage (chart_id, field_id) VALUES (?, ?)")
                .params(id, regions.field("region_name")).update();
        return id;
    }

    /** A KPI that counts the rows of regions or products. */
    static Map<String, Object> spec(Dataset dataset) {
        long field = dataset.fields().containsKey("region_name") ? dataset.field("region_name")
                : dataset.field("product_name");
        return Map.of("specVersion", 1, "chartType", "KPI", "datasetId", dataset.id(), "measures",
                List.of(Map.of("fieldId", field, "aggregation", "COUNT")));
    }

    /** Puts them on the visibility list, past the service: they may be ADMINs or disabled. */
    void list(long chart, long... users) {
        for (long user : users) {
            jdbc.sql("INSERT INTO chart_visibility_user VALUES (?, ?, ?, 'grantor', now())")
                    .params(chart, user, adminId).update();
        }
    }

    Map<String, Object> row(long chart) {
        return jdbc.sql("""
                SELECT id, name, visibility, dataset_id, owner_id, version, spec::text, updated_at FROM chart
                 WHERE id = ?""").param(chart).query().singleRow();
    }

    List<Map<String, Object>> members(long chart) {
        return jdbc.sql("SELECT * FROM chart_visibility_user WHERE chart_id = ? ORDER BY user_id").param(chart).query()
                .listOfRows();
    }

    int auditCount() {
        return jdbc.sql("SELECT count(*) FROM audit_log WHERE action NOT LIKE 'LOG%'").query(Integer.class).single();
    }

    // ---- requests and answers ----------------------------------------------------------------------------

    HttpRequest.Builder detail(long chart) {
        return request("/api/charts/" + chart).GET();
    }

    HttpRequest.Builder update(long chart, long version) {
        return update(chart, regions, version);
    }

    HttpRequest.Builder update(long chart, Dataset dataset, long version) {
        return request("/api/charts/" + chart).PUT(body(Map.of("name", uniqueName(), "spec", spec(dataset), "version",
                version)));
    }

    HttpRequest.Builder visibility(long chart) {
        return request("/api/charts/" + chart + "/visibility").GET();
    }

    HttpRequest.Builder saveVisibility(long chart, String visibility, List<Long> userIds, long version) {
        return request("/api/charts/" + chart + "/visibility")
                .PUT(body(Map.of("visibility", visibility, "userIds", userIds, "version", version)));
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

    /** 403 with the fixed message and nothing about the chart. */
    static void assertNotVisible(HttpResponse<String> response) {
        assertNotVisible(response, CHART_REFUSED);
    }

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

    /** Charts of this name, by ID. */
    JsonNode page(ApiClient client, String q, String parameters) throws Exception {
        return json(client.send(request("/api/charts?sort=name,asc&q=" + q + parameters).GET()), 200);
    }
}
