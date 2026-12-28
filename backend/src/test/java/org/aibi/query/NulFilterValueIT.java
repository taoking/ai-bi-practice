package org.aibi.query;

import static org.aibi.support.PublicSamples.publicDashboard;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.TestcontainersConfig;
import org.aibi.common.security.Role;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.metadata.MetadataSyncExecutor;
import org.aibi.support.ApiClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A NUL character in a filter value, over real HTTP (#470): refused on all three databases before anything is sent to
 * one, wherever the value comes from, and only after the right to use the datasource. PostgreSQL would answer with
 * SQLSTATE 22021, a 502.
 *
 * <p>Nothing here connects to a datasource, and none of them could be: a value that gets through fails with a 5xx.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension.class)
@Import(TestcontainersConfig.class)
class NulFilterValueIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    /** Of every name written here; other tests on the same database search by "contains". */
    private static final String PREFIX = "t470-";
    private static final String PASSWORD = "Pass-word-1";
    private static final String NUL_MESSAGE = "包含不允许的字符";

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    PasswordEncoder passwords;

    /** Same field name as in {@code DashboardAccessIT}, so that both share one application context. */
    @MockitoBean
    MetadataSyncExecutor syncExecutor;

    private ApiClient admin;
    private long adminId;

    /** A dashboard with a source chart to click, a filter, and the chart that both apply to. */
    record Board(long datasource, long dataset, long region, long source, long target, long id) {

        String path(String what) {
            return "/api/dashboards/" + id + "/charts/" + target + "/" + what;
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        admin = login(TestcontainersConfig.ADMIN_USERNAME, TestcontainersConfig.ADMIN_PASSWORD);
        adminId = jdbc.sql("SELECT id FROM app_user WHERE username = ?").param(TestcontainersConfig.ADMIN_USERNAME)
                .query(Long.class).single();
    }

    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void refusedWhereverTheValueComesFrom(DatabaseKind kind, CapturedOutput output) throws Exception {
        Board board = board(kind, "ALL_EDITORS");
        ApiClient viewer = login(insertUser(Role.VIEWER), PASSWORD);

        // The dashboard's filter: the only value, and one of several.
        for (String what : List.of("data", "sql")) {
            assertFieldError(admin.send(post(board.path(what), filter("one", "ea\0st"))), "filterValues[0].values[0]",
                    "TYPE_MISMATCH");
            assertFieldError(admin.send(post(board.path(what), filter("many", "east", "west", "\0"))),
                    "filterValues[0].values[2]", "TYPE_MISMATCH");
            assertFieldError(admin.send(post(board.path(what), click(board, "ea\0st"))),
                    "crossFilters[0].selections[0].value", "TYPE_MISMATCH");
        }
        assertFieldError(viewer.send(post(board.path("data"), filter("many", "east", "\0"))),
                "filterValues[0].values[1]", "TYPE_MISMATCH");
        assertFieldError(viewer.send(post(board.path("data"), click(board, "ea\0st"))),
                "crossFilters[0].selections[0].value", "TYPE_MISMATCH");

        // The chart's own filters: running, viewing the SQL, saving. Before, PostgreSQL refused to store it with a 500.
        int charts = chartCount();
        long version = jdbc.sql("SELECT version FROM chart WHERE id = ?").param(board.target()).query(Long.class).single();
        Map<String, Object> spec = spec(board.dataset(), board.region(), "IN", "east", "we\0st");
        String chart = "/api/charts/" + board.target();
        assertSpecError(admin.send(post("/api/charts/preview", Map.of("spec", spec))));
        assertSpecError(admin.send(post("/api/charts/preview/sql", Map.of("spec", spec))));
        assertSpecError(admin.send(post("/api/charts", Map.of("name", uniqueName(), "spec", spec))));
        assertSpecError(admin.send(request(chart).PUT(body(Map.of("name", uniqueName(), "spec", spec, "version",
                version)))));
        assertThat(chartCount()).isEqualTo(charts);
        assertThat(jdbc.sql("SELECT version FROM chart WHERE id = ?").param(board.target()).query(Long.class).single())
                .isEqualTo(version);

        // Searching the values of a field: refused with the length of q.
        assertFieldError(admin.send(request("/api/datasets/" + board.dataset() + "/fields/" + board.region()
                + "/values?q=ea%00st").GET()), "q", null);
        assertFieldError(viewer.send(request("/api/dashboards/" + board.id() + "/filters/one/values?q=ea%00st").GET()),
                "q", null);

        assertThat(output.getAll()).doesNotContain("query.failed", "query.executed");
    }

    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void everyOtherCharacterIsPassedOn(DatabaseKind kind) throws Exception {
        Board board = board(kind, "ALL_EDITORS");

        for (String value : List.of("a\nb", "a\r\nb", "a\tb", "\u0001", "\uD83D\uDE00", "\\u0000", "\\0", "%_'\"")) {
            for (Map<String, ?> body : List.of(filter("one", value), filter("many", value), click(board, value))) {
                assertThat(ok(admin.send(post(board.path("sql"), body)), 200).at("/params/0/value").asString())
                        .isEqualTo(value);
            }
            assertThat(ok(admin.send(post("/api/charts/preview/sql",
                    Map.of("spec", spec(board.dataset(), board.region(), "EQ", value)))), 200)
                    .at("/params/0/value").asString()).isEqualTo(value);
            // Stored and read back as it is.
            long id = ok(admin.send(post("/api/charts", Map.of("name", uniqueName(),
                    "spec", spec(board.dataset(), board.region(), "EQ", value)))), 201).get("id").asLong();
            assertThat(ok(admin.send(request("/api/charts/" + id).GET()), 200)
                    .at("/spec/filters/0/values/0").asString()).isEqualTo(value);
        }
    }

    /** Whoever may not use the datasource is told that, and nothing about the values. */
    @Test
    void theRightToUseTheDatasourceComesFirst() throws Exception {
        Board board = board(DatabaseKind.POSTGRESQL, "GRANTED");
        String name = insertUser(Role.EDITOR);
        ApiClient editor = login(name, PASSWORD);
        Map<String, Object> spec = spec(board.dataset(), board.region(), "EQ", "\0");
        List<HttpRequest.Builder> guarded = List.of(post("/api/charts/preview", Map.of("spec", spec)),
                post("/api/charts/preview/sql", Map.of("spec", spec)),
                post("/api/charts", Map.of("name", uniqueName(), "spec", spec)),
                post(board.path("sql"), filter("one", "\0")), post(board.path("sql"), click(board, "\0")));

        for (HttpRequest.Builder request : guarded) {
            assertThat(ok(editor.send(request), 403).get("code").asString()).isEqualTo("DATASOURCE_NOT_GRANTED");
        }
        // Published data needs no such right, so here the value is what is wrong.
        assertFieldError(editor.send(post(board.path("data"), filter("one", "\0"))), "filterValues[0].values[0]",
                "TYPE_MISMATCH");

        jdbc.sql("INSERT INTO datasource_grant SELECT ?, id, ?, 'admin', now() FROM app_user WHERE username = ?")
                .params(board.datasource(), adminId, name).update();
        for (HttpRequest.Builder request : guarded.subList(0, 3)) {
            assertSpecError(editor.send(request));
        }
        for (HttpRequest.Builder request : guarded.subList(3, 5)) {
            assertThat(ok(editor.send(request), 400).get("code").asString()).isEqualTo("VALIDATION_FAILED");
        }
    }

    /** So no chart or dashboard saved earlier can have one: {@code jsonb} does not take it, however it is written. */
    @Test
    void theDatabaseCannotHaveStoredOne() {
        Board board = board(DatabaseKind.POSTGRESQL, "ALL_EDITORS");
        String value = "[\"ea\\u0000st\"]";

        assertThatThrownBy(() -> jdbc.sql("UPDATE chart SET spec = jsonb_set(spec, '{filters}', ?::jsonb) WHERE id = ?")
                .params(value, board.target()).update()).hasMessageContaining("unsupported Unicode escape sequence");
        assertThatThrownBy(() -> jdbc.sql("UPDATE dashboard SET filters = ?::jsonb WHERE id = ?")
                .params(value, board.id()).update()).hasMessageContaining("unsupported Unicode escape sequence");
    }

    // ---- requests ------------------------------------------------------------------------------

    private static Map<String, ?> filter(String filterId, String... values) {
        return Map.of("filterValues", List.of(Map.of("filterId", filterId, "values", List.of(values))));
    }

    private static Map<String, ?> click(Board board, String value) {
        return Map.of("crossFilters", List.of(Map.of("sourceChartId", board.source(),
                "selections", List.of(Map.of("fieldId", board.region(), "value", value)))));
    }

    private static Map<String, Object> spec(long dataset, long region, String operator, String... values) {
        return Map.of("specVersion", 1, "chartType", "TABLE", "mode", "AGGREGATE", "datasetId", dataset,
                "dimensions", List.of(Map.of("fieldId", region)),
                "filters", List.of(Map.of("fieldId", region, "operator", operator, "values", List.of(values))));
    }

    // ---- data, written past the services -------------------------------------------------------

    /** For everybody; the dashboard is the ADMIN's. */
    private Board board(DatabaseKind kind, String accessMode) {
        long datasource = jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext,
                                        privilege_level, privilege_checked_at, access_mode, owner_id, created_at,
                                        updated_at)
                VALUES (?, ?, 'db', 5432, 'shop', 'reader', 'v1:x', 'READ_ONLY', now(), ?, ?, now(), now())
                RETURNING id""").params(uniqueName(), kind.name(), accessMode, adminId).query(Long.class).single();
        long dataset = jdbc.sql("""
                INSERT INTO dataset (name, kind, datasource_id, source_schema, source_table, owner_id, created_at,
                                     updated_at)
                VALUES (?, 'TABLE', ?, 'sample', 'orders', ?, now(), now()) RETURNING id""")
                .params(uniqueName(), datasource, adminId).query(Long.class).single();
        long region = jdbc.sql("""
                INSERT INTO dataset_field (dataset_id, column_name, ordinal, db_type, data_type, tz_aware, display_name,
                                           role, default_aggregation, hidden)
                VALUES (?, 'region', 1, 'text', 'STRING', false, 'region', 'DIMENSION', NULL, false) RETURNING id""")
                .param(dataset).query(Long.class).single();
        long source = insertChart(dataset, region);
        long target = insertChart(dataset, region);
        List<?> layout = List.of(
                Map.of("chartId", source, "x", 0, "y", 0, "w", 6, "h", 4, "crossFilter",
                        Map.of("fields", List.of(Map.of("fieldId", region)), "excludedChartIds", List.of())),
                Map.of("chartId", target, "x", 6, "y", 0, "w", 6, "h", 4));
        List<?> filters = List.of(select("one", false, dataset, region), select("many", true, dataset, region));
        try {
            long id = publicDashboard(admin, ok(admin.send(post("/api/dashboards", Map.of("name", uniqueName(), "layout",
                    layout, "filters", filters))), 201)).get("id").asLong();
            return new Board(datasource, dataset, region, source, target, id);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Map<String, Object> select(String id, boolean multiple, long dataset, long field) {
        return Map.of("id", id, "name", id, "type", "SELECT", "multiple", multiple, "datasetId", dataset, "fieldId",
                field, "excludedChartIds", List.of());
    }

    private long insertChart(long dataset, long region) {
        long id = jdbc.sql("""
                INSERT INTO chart (name, chart_type, dataset_id, spec_version, spec, owner_id, created_at, updated_at)
                VALUES (?, 'TABLE', ?, 1, ?::jsonb, ?, now(), now()) RETURNING id""")
                .params(uniqueName(), dataset, JSON.writeValueAsString(Map.of("specVersion", 1, "chartType", "TABLE",
                        "mode", "AGGREGATE", "datasetId", dataset, "dimensions", List.of(Map.of("fieldId", region)))),
                        adminId).query(Long.class).single();
        jdbc.sql("INSERT INTO chart_field_usage (chart_id, field_id) VALUES (?, ?)").params(id, region).update();
        return id;
    }

    private int chartCount() {
        return jdbc.sql("SELECT count(*) FROM chart").query(Integer.class).single();
    }

    private String insertUser(Role role) {
        String name = uniqueName();
        jdbc.sql("""
                INSERT INTO app_user (username, display_name, role, enabled, password_hash, password_changed_at,
                                      created_at, updated_at)
                VALUES (?, 'Somebody', ?, true, ?, now(), now(), now())""")
                .params(name, role.name(), passwords.encode(PASSWORD)).update();
        return name;
    }

    private static String uniqueName() {
        return PREFIX + SEQUENCE.incrementAndGet();
    }

    // ---- HTTP ----------------------------------------------------------------------------------

    /** Each login comes from its own client IP (rate limit). */
    private ApiClient login(String username, String password) throws Exception {
        ApiClient client = new ApiClient(port).withCsrf();
        ok(client.send(post("/api/auth/login", Map.of("username", username, "password", password))
                .header("X-Forwarded-For", "198.29.0." + SEQUENCE.incrementAndGet())), 200);
        return client.withCsrf();
    }

    private HttpRequest.Builder request(String path) {
        return new ApiClient(port).request(path).header("Content-Type", "application/json");
    }

    private HttpRequest.Builder post(String path, Map<String, ?> body) {
        return request(path).POST(body(body));
    }

    private static HttpRequest.BodyPublisher body(Map<String, ?> body) {
        return HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body));
    }

    private static JsonNode ok(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        return JSON.readTree(response.body());
    }

    private static void assertSpecError(HttpResponse<String> response) {
        JsonNode error = ok(response, 422);
        assertThat(error.get("code").asString()).isEqualTo("CHART_SPEC_INVALID");
        assertThat(error.get("message").asString()).isEqualTo(NUL_MESSAGE);
        assertThat(error.at("/details/path").asString()).startsWith("filters[0].values[");
        assertThat(error.at("/details/reason").asString()).isEqualTo("VALUE_TYPE_MISMATCH");
    }

    /** Exactly this one. */
    private static void assertFieldError(HttpResponse<String> response, String field, String code) {
        JsonNode error = ok(response, 400);
        assertThat(error.get("code").asString()).isEqualTo("VALIDATION_FAILED");
        assertThat(error.get("fieldErrors")).as(response.body()).hasSize(1);
        JsonNode item = error.get("fieldErrors").get(0);
        assertThat(item.get("field").asString()).isEqualTo(field);
        assertThat(item.get("message").asString()).isEqualTo(NUL_MESSAGE);
        if (code != null) {
            assertThat(item.get("code").asString()).isEqualTo(code);
        }
    }
}
