package org.aibi.query;

import static org.aibi.support.PublicSamples.publicChart;
import static org.aibi.support.PublicSamples.publicDashboard;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.TestcontainersConfig;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.aibi.datasource.metadata.MetadataSyncService;
import org.aibi.datasource.metadata.SyncStatus;
import org.aibi.support.ApiClient;
import org.aibi.support.SamplePg;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * An EDITOR without the right to use a restricted datasource, over HTTP on the endpoints that go through
 * {@code QueryService} (PRD US-95, 架构 §2.14.3): previews and "view SQL" are refused, published charts and filter values
 * are not, and fail with what a VIEWER is told. The queries are the application's, on PostgreSQL.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfig.class)
@ExtendWith(OutputCaptureExtension.class)
class QueryAccessIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String USER_PASSWORD = "Pass-word-1";
    private static final String TABLE = "t486_orders";
    private static final String NOT_GRANTED_MESSAGE = "你没有这个数据源的使用授权，请联系管理员";
    private static final String VIEWER_MESSAGE = "图表取数失败，请联系图表所有者";

    /** One for all tests: every datasource has a pool, and the sample database only so many connections. */
    private static Long datasource;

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
    QueryService queries;

    ApiClient admin;
    ApiClient editor;
    ApiClient viewer;
    long editorId;

    /** Requests on one dataset, with a chart and a dashboard that somebody else has saved. */
    record Requests(JsonNode spec, Map<String, HttpRequest.Builder> guarded, Map<String, HttpRequest.Builder> published) {
    }

    @BeforeEach
    void setUp() throws Exception {
        SamplePg.asSuperuser("DROP TABLE IF EXISTS sample." + TABLE,
                "CREATE TABLE sample." + TABLE + " (region varchar(20), amount int)",
                "INSERT INTO sample." + TABLE + " VALUES ('east', 10), ('west', 20)",
                "GRANT SELECT ON sample." + TABLE + " TO " + SamplePg.READER);
        if (datasource == null) {
            long saved = saveRestrictedDatasource();
            // A failed sync does not throw. Try again in the next test instead of failing all of them for want of a table.
            assertThat(sync.sync(saved).status()).isEqualTo(SyncStatus.SUCCEEDED);
            datasource = saved;
        }
        jdbc.sql("DELETE FROM datasource_grant WHERE datasource_id = ?").param(datasource).update();
        admin = login(TestcontainersConfig.ADMIN_USERNAME, TestcontainersConfig.ADMIN_PASSWORD);
        String editorName = createUser("EDITOR");
        editorId = jdbc.sql("SELECT id FROM app_user WHERE username = ?").param(editorName).query(Long.class).single();
        editor = login(editorName, USER_PASSWORD);
        viewer = login(createUser("VIEWER"), USER_PASSWORD);
    }

    @AfterEach
    void dropTable() throws SQLException {
        SamplePg.asSuperuser("DROP TABLE IF EXISTS sample." + TABLE);
    }

    // ---- refused or not ------------------------------------------------------------------------

    /** The same EDITOR and the same saved chart: its data, but not its SQL, on the chart page and on the dashboard. */
    @Test
    void withoutAGrantPublishedDataIsShownButNoPreviewAndNoSql(CapturedOutput output) throws Exception {
        Requests requests = requests(tableDataset(), "BAR");
        SoftAssertions softly = new SoftAssertions();

        for (Map.Entry<String, HttpRequest.Builder> request : requests.guarded().entrySet()) {
            assertNotGranted(softly, request.getKey(), editor.send(request.getValue()));
        }
        for (Map.Entry<String, HttpRequest.Builder> request : requests.published().entrySet()) {
            JsonNode toEditor = ok(editor.send(request.getValue()));
            softly.assertThat(toEditor).as(request.getKey()).isEqualTo(ok(viewer.send(request.getValue())));
            softly.assertThat(toEditor.toString()).as(request.getKey()).contains("east", "west");
        }
        softly.assertThat(output.getAll().lines().filter(l -> l.contains("datasource.access_denied datasourceId="
                + datasource + " entry="))).hasSize(requests.guarded().size());

        // A grant counts from the next request on, and so does taking it away.
        grant();
        for (Map.Entry<String, HttpRequest.Builder> request : requests.guarded().entrySet()) {
            softly.assertThat(editor.send(request.getValue()).statusCode()).as(request.getKey() + " granted").isEqualTo(200);
        }
        jdbc.sql("DELETE FROM datasource_grant WHERE datasource_id = ?").param(datasource).update();
        for (Map.Entry<String, HttpRequest.Builder> request : requests.guarded().entrySet()) {
            assertNotGranted(softly, request.getKey() + " revoked", editor.send(request.getValue()));
        }
        softly.assertAll();
    }

    /** The check is on the datasource as stored, whatever dataset or table a request names. */
    @Test
    void withoutAGrantAMissingTableOrFieldIsNotTold() throws Exception {
        JsonNode dataset = tableDataset();
        long id = dataset.get("id").asLong();
        Map<String, HttpRequest.Builder> requests = new LinkedHashMap<>();
        requests.put("table", get("/api/datasources/" + datasource + "/table-preview?schema=sample&table=nope"));
        requests.put("field", get("/api/datasets/" + id + "/fields/999999999/values"));
        requests.put("spec", post("/api/charts/preview", Map.of("spec", Map.of("specVersion", 1, "datasetId", id,
                "chartType", "KPI", "measures", List.of(Map.of("fieldId", 999999999, "aggregation", "SUM"))))));
        SoftAssertions softly = new SoftAssertions();

        for (Map.Entry<String, HttpRequest.Builder> request : requests.entrySet()) {
            assertNotGranted(softly, request.getKey(), editor.send(request.getValue()));
        }
        grant();
        softly.assertThat(editor.send(requests.get("table")).statusCode()).isEqualTo(404);
        softly.assertThat(editor.send(requests.get("field")).statusCode()).isEqualTo(404);
        softly.assertThat(editor.send(requests.get("spec")).statusCode()).isEqualTo(422);
        softly.assertAll();
    }

    /** What saving a chart calls. */
    @Test
    void aSpecToSaveNeedsAGrant() throws Exception {
        JsonNode spec = requests(tableDataset(), "BAR").spec();
        CurrentUser user = new CurrentUser(editorId, Role.EDITOR);

        assertThat(catchThrowableOfType(ApiException.class, () -> queries.validateSpec(spec, user)).code())
                .isEqualTo(ErrorCode.DATASOURCE_NOT_GRANTED);
        grant();
        assertThat(queries.validateSpec(spec, user).datasetId()).isEqualTo(spec.get("datasetId").asLong());
    }

    // ---- errors of published queries -----------------------------------------------------------

    /** Table gone (42P01): an EDITOR with the right is told which one, and to sync again. */
    @Test
    void withoutAGrantAMissingTableReadsAsForAViewer() throws Exception {
        List<Requests> all = List.of(requests(tableDataset(), "BAR"), requests(tableDataset(), "PIVOT"),
                requests(sqlDataset(), "BAR"));
        SamplePg.asSuperuser("DROP TABLE sample." + TABLE);

        assertErrorsReadAsForAViewer(all, "42P01");
    }

    /** Any other error of the database, here a permission taken away (42501). */
    @Test
    void withoutAGrantADatabaseErrorReadsAsForAViewer() throws Exception {
        List<Requests> all = List.of(requests(tableDataset(), "BAR"), requests(tableDataset(), "PIVOT"),
                requests(sqlDataset(), "BAR"));
        SamplePg.asSuperuser("REVOKE SELECT ON sample." + TABLE + " FROM " + SamplePg.READER);

        assertErrorsReadAsForAViewer(all, "42501");
    }

    private void assertErrorsReadAsForAViewer(List<Requests> all, String dbCode) throws Exception {
        SoftAssertions softly = new SoftAssertions();
        for (Requests requests : all) {
            for (Map.Entry<String, HttpRequest.Builder> request : requests.published().entrySet()) {
                String who = requests.spec().get("chartType").asString() + " " + request.getKey();
                HttpResponse<String> response = editor.send(request.getValue());
                softly.assertThat(response.statusCode()).as(who).isEqualTo(502);
                softly.assertThat(withoutRequestId(response)).as(who)
                        .isEqualTo(JSON.valueToTree(Map.of("code", "QUERY_FAILED", "message", VIEWER_MESSAGE)))
                        .isEqualTo(withoutRequestId(viewer.send(request.getValue())));
            }
        }
        // It is the missing grant that hides it, not the role.
        grant();
        for (Requests requests : all) {
            for (Map.Entry<String, HttpRequest.Builder> request : requests.published().entrySet()) {
                softly.assertThat(JSON.readTree(editor.send(request.getValue()).body()).at("/details/dbCode").asString())
                        .as(request.getKey() + " granted").isEqualTo(dbCode);
            }
        }
        softly.assertAll();
    }

    // ---- assertions ----------------------------------------------------------------------------

    private static void assertNotGranted(SoftAssertions softly, String who, HttpResponse<String> response) {
        softly.assertThat(response.statusCode()).as(who + " " + response.body()).isEqualTo(403);
        softly.assertThat(withoutRequestId(response)).as(who).isEqualTo(
                JSON.valueToTree(Map.of("code", "DATASOURCE_NOT_GRANTED", "message", NOT_GRANTED_MESSAGE)));
    }

    private static JsonNode withoutRequestId(HttpResponse<String> response) {
        ObjectNode body = (ObjectNode) JSON.readTree(response.body());
        assertThat(body.remove("requestId")).as(response.body()).isNotNull();
        return body;
    }

    private static JsonNode ok(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    // ---- fixtures ------------------------------------------------------------------------------

    /** On a chart and a dashboard of the ADMIN's, both for everybody. */
    private Requests requests(JsonNode dataset, String chartType) throws Exception {
        long id = dataset.get("id").asLong();
        long region = field(dataset, "region");
        JsonNode spec = JSON.valueToTree(Map.of("specVersion", 1, "datasetId", id, "chartType", chartType,
                "dimensions", List.of(Map.of("fieldId", region)),
                "measures", List.of(Map.of("fieldId", field(dataset, "amount"), "aggregation", "SUM"))));
        long chart = publicChart(admin, created(admin.send(post("/api/charts", Map.of("name", name(), "spec", spec)))))
                .get("id").asLong();
        long dashboard = publicDashboard(admin, created(admin.send(post("/api/dashboards", Map.of("name", name(),
                "layout", List.of(Map.of("chartId", chart, "x", 0, "y", 0, "w", 6, "h", 4)),
                "filters", List.of(Map.of("id", "f-region", "name", "region", "type", "SELECT", "multiple", true,
                        "datasetId", id, "fieldId", region, "excludedChartIds", List.of(),
                        "defaultValues", List.of()))))))).get("id").asLong();
        String card = "/api/dashboards/" + dashboard + "/charts/" + chart;
        Map<String, Object> noFilters = Map.of("filterValues", List.of());

        Map<String, HttpRequest.Builder> guarded = new LinkedHashMap<>();
        guarded.put("table preview",
                get("/api/datasources/" + datasource + "/table-preview?schema=sample&table=" + TABLE));
        guarded.put("dataset preview", get("/api/datasets/" + id + "/preview"));
        guarded.put("field values", get("/api/datasets/" + id + "/fields/" + region + "/values"));
        guarded.put("chart preview", post("/api/charts/preview", Map.of("spec", spec)));
        guarded.put("chart preview sql", post("/api/charts/preview/sql", Map.of("spec", spec)));
        guarded.put("chart sql", get("/api/charts/" + chart + "/sql"));
        guarded.put("dashboard chart sql", post(card + "/sql", noFilters));
        Map<String, HttpRequest.Builder> published = new LinkedHashMap<>();
        published.put("chart data", get("/api/charts/" + chart + "/data"));
        published.put("dashboard chart data", post(card + "/data", noFilters));
        published.put("dashboard filter values", get("/api/dashboards/" + dashboard + "/filters/f-region/values"));
        return new Requests(spec, guarded, published);
    }

    private JsonNode tableDataset() throws Exception {
        return created(admin.send(post("/api/datasets",
                Map.of("name", name(), "datasourceId", datasource, "schema", "sample", "table", TABLE))));
    }

    private JsonNode sqlDataset() throws Exception {
        return created(admin.send(post("/api/datasets/sql", Map.of("name", name(), "datasourceId", datasource,
                "sql", "SELECT region, amount FROM \"sample\".\"" + TABLE + "\""))));
    }

    private static long field(JsonNode dataset, String column) {
        return dataset.get("fields").valueStream().filter(f -> column.equals(f.get("columnName").asString()))
                .findFirst().orElseThrow().get("id").asLong();
    }

    private static JsonNode created(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return JSON.readTree(response.body());
    }

    private static String name() {
        return "t486-" + SEQUENCE.incrementAndGet();
    }

    private void grant() {
        jdbc.sql("""
                INSERT INTO datasource_grant (datasource_id, user_id, granted_by_id, granted_by_name, granted_at)
                VALUES (?, ?, 1, 'admin', now())""").params(datasource, editorId).update();
    }

    /** Limited to the editors named, of whom there are none. */
    private long saveRestrictedDatasource() {
        return jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, owner_id, access_mode, created_at,
                                        updated_at)
                VALUES (?, 'POSTGRESQL', ?, ?, ?, ?, ?, 'UTC', 'READ_ONLY', now(),
                        (SELECT id FROM app_user WHERE username = ?), 'GRANTED', now(), now())
                RETURNING id""")
                .params(name(), SamplePg.host(), SamplePg.port(), SamplePg.DATABASE, SamplePg.READER,
                        cipher.encrypt(SamplePg.READER_PASSWORD), TestcontainersConfig.ADMIN_USERNAME)
                .query(Long.class).single();
    }

    private String createUser(String role) {
        String username = "u486_" + role.toLowerCase() + "_" + SEQUENCE.incrementAndGet();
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
        return new ApiClient(port).request(path).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }
}
