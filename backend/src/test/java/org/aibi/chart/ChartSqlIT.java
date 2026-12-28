package org.aibi.chart;

import static org.aibi.support.PublicSamples.publicChart;
import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.LinkedHashMap;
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
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.testcontainers.postgresql.PostgreSQLContainer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code POST /api/charts/preview/sql} and {@code GET /api/charts/{id}/sql} over HTTP (PRD US-94, 架构 §2.6.4): the
 * statement is the one the data endpoints execute, who may see it, the order of the checks, no trace of a SQL
 * dataset's SQL for an EDITOR, and that a datasource that is down does not matter.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfig.class)
@ExtendWith(OutputCaptureExtension.class)
class ChartSqlIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String USER_PASSWORD = "Pass-word-1";
    private static final String PREVIEW_SQL = "/api/charts/preview/sql";
    private static final String SQL_DATASET_MESSAGE = "SQL 数据集的查询语句只有管理员能查看";
    private static final String ROLE_MESSAGE = "没有权限执行此操作";
    /** Only in the SQL of the SQL dataset. */
    private static final String LITERAL = "leak_literal_371";
    /** Only in the filter of the chart. */
    private static final String FILTER_VALUE = "50%_371";
    /** {@code %s}: the quoted table; JSqlParser takes a bare {@code sample} for a keyword. */
    private static final String DATASET_SQL = "SELECT region, amount FROM %s WHERE city <> '" + LITERAL + "'";
    private static final String UNPARSABLE_SQL = "SELECT region, amount FROM WHERE city = '" + LITERAL + "'";

    private static Long pgDatasource;
    private static Long mysqlDatasource;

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

    ApiClient admin;
    ApiClient editor;
    ApiClient viewer;

    record DatasetFixture(long id, long region, long amount) {
    }

    @BeforeEach
    void setUp() throws Exception {
        if (pgDatasource == null) {
            pgDatasource = saveDatasource("POSTGRESQL", SamplePg.host(), SamplePg.port(), SamplePg.READER,
                    SamplePg.READER_PASSWORD);
            mysqlDatasource = saveDatasource("MYSQL", SampleMysql.host(), SampleMysql.port(), SampleMysql.READER,
                    SampleMysql.READER_PASSWORD);
            sync.sync(pgDatasource);
            sync.sync(mysqlDatasource);
        }
        admin = login(TestcontainersConfig.ADMIN_USERNAME, TestcontainersConfig.ADMIN_PASSWORD);
        editor = login(createUser("EDITOR"), USER_PASSWORD);
        viewer = login(createUser("VIEWER"), USER_PASSWORD);
    }

    // ---- result --------------------------------------------------------------------------------

    @Test
    void bothEndpointsReturnTheStatementTheDataEndpointsExecute(CapturedOutput output) throws Exception {
        for (Map.Entry<Long, String> datasource : Map.of(pgDatasource, "POSTGRESQL", mysqlDatasource, "MYSQL")
                .entrySet()) {
            DatasetFixture dataset = tableDataset(datasource.getKey());
            Map<String, Object> spec = spec(dataset);
            long chart = createPublicChart(admin, spec);

            // The chart belongs to the ADMIN: there is no owner check.
            HttpResponse<String> preview = editor.send(post(PREVIEW_SQL, Map.of("spec", spec)));
            HttpResponse<String> saved = editor.send(get(sqlPath(chart)));

            JsonNode generated = ok(preview);
            assertThat(ok(saved)).isEqualTo(generated);
            assertThat(generated.propertyNames()).containsExactlyInAnyOrder("sql", "params", "datasourceType",
                    "timezone", "limit", "sqlSha256");
            assertThat(generated.get("sql").asString()).contains("sales_orders", "?", "LIMIT 21")
                    .doesNotContain(FILTER_VALUE, "50!%");
            assertThat(generated.get("params")).isEqualTo(JSON.readTree("""
                    [{"index": 1, "type": "STRING", "value": "%50!%!_371%"},
                     {"index": 2, "type": "DECIMAL", "value": "12345678901.25"}]"""));
            assertThat(generated.get("datasourceType").asString()).isEqualTo(datasource.getValue());
            assertThat(generated.get("timezone").asString()).isEqualTo("Asia/Shanghai");
            assertThat(generated.get("limit").asInt()).isEqualTo(20);

            String sha256 = generated.get("sqlSha256").asString();
            assertThat(sha256).matches("[0-9a-f]{16}");
            assertQueryLog(output, preview, "query.sql_viewed entry=CHART_PREVIEW ", "chartId=-", sha256);
            assertQueryLog(output, saved, "query.sql_viewed entry=CHART_DATA ", "chartId=" + chart, sha256);
            HttpResponse<String> previewData = editor.send(post("/api/charts/preview", Map.of("spec", spec)));
            HttpResponse<String> savedData = editor.send(get("/api/charts/" + chart + "/data"));
            ok(previewData);
            ok(savedData);
            assertQueryLog(output, previewData, "query.executed entry=CHART_PREVIEW ", "chartId=-", sha256);
            assertQueryLog(output, savedData, "query.executed entry=CHART_DATA ", "chartId=" + chart, sha256);
        }
        assertThat(output.getAll()).doesNotContain(FILTER_VALUE, "50!%");
    }

    // ---- who may look (PRD §2.3) ---------------------------------------------------------------

    @Test
    void rejectsMissingCsrfAnonymousAndViewer() throws Exception {
        Map<String, Object> body = Map.of("spec", spec(tableDataset(pgDatasource)));
        long chart = createChart(editor, spec(tableDataset(pgDatasource)));

        assertError(new ApiClient(port).send(post(PREVIEW_SQL, body)), 403, "CSRF_INVALID");
        assertError(new ApiClient(port).withCsrf().send(post(PREVIEW_SQL, body)), 401, "UNAUTHENTICATED");
        assertError(new ApiClient(port).send(get(sqlPath(chart))), 401, "UNAUTHENTICATED");
        assertForbidden(viewer.send(post(PREVIEW_SQL, body)), ROLE_MESSAGE);
        assertForbidden(viewer.send(get(sqlPath(chart))), ROLE_MESSAGE);
    }

    @Test
    void anEditorLearnsNothingAboutASqlDatasetsSqlEvenWhenItNoLongerParses(CapturedOutput output) throws Exception {
        for (long datasource : List.of(pgDatasource, mysqlDatasource)) {
            DatasetFixture dataset = sqlDataset(datasource);
            Map<String, Object> spec = spec(dataset);
            // The EDITOR's own chart: owning it does not help.
            long chart = createChart(editor, spec);

            JsonNode generated = ok(admin.send(post(PREVIEW_SQL, Map.of("spec", spec))));
            assertThat(generated.get("sql").asString()).contains(LITERAL);
            assertThat(ok(admin.send(get(sqlPath(chart))))).isEqualTo(generated);
            assertEditorAndViewerRefused(chart, spec);

            storeSql(dataset, UNPARSABLE_SQL);
            assertError(admin.send(post(PREVIEW_SQL, Map.of("spec", spec))), 422, "SQL_PARSE_ERROR");
            assertError(admin.send(get(sqlPath(chart))), 422, "SQL_PARSE_ERROR");
            assertEditorAndViewerRefused(chart, spec);

            storeSql(dataset, "DELETE FROM " + table(datasource) + " WHERE city = '" + LITERAL + "'");
            assertError(admin.send(post(PREVIEW_SQL, Map.of("spec", spec))), 422, "SQL_NOT_ALLOWED");
            assertError(admin.send(get(sqlPath(chart))), 422, "SQL_NOT_ALLOWED");
            assertEditorAndViewerRefused(chart, spec);
        }
        assertThat(output.getAll()).doesNotContain(LITERAL);
    }

    @Test
    void exportAndDataMaskSqlFailuresAlikeForViewerAndEditorWithoutAGrant() throws Exception {
        DatasetFixture dataset = sqlDataset(pgDatasource);
        long chart = createPublicChart(admin, spec(dataset));
        storeSql(dataset, UNPARSABLE_SQL);
        String path = "/api/charts/" + chart;
        jdbc.sql("UPDATE datasource SET access_mode = 'GRANTED' WHERE id = ?").param(pgDatasource).update();
        try {
            JsonNode expected = null;
            for (ApiClient reader : List.of(viewer, editor)) {
                for (var response : List.of(reader.send(get(path + "/data")),
                        reader.send(reader.request(path + "/export").POST(HttpRequest.BodyPublishers.noBody())))) {
                    assertError(response, 422, "SQL_PARSE_ERROR");
                    assertThat(response.body()).doesNotContain(LITERAL, FILTER_VALUE);
                    var error = (tools.jackson.databind.node.ObjectNode) JSON.readTree(response.body());
                    error.remove("requestId");
                    if (expected == null) {
                        expected = error;
                    }
                    assertThat(error).isEqualTo(expected);
                }
            }
        } finally {
            jdbc.sql("UPDATE datasource SET access_mode = 'ALL_EDITORS' WHERE id = ?").param(pgDatasource).update();
        }
    }

    private void assertEditorAndViewerRefused(long chart, Map<String, Object> spec) throws Exception {
        assertForbidden(editor.send(post(PREVIEW_SQL, Map.of("spec", spec))), SQL_DATASET_MESSAGE);
        assertForbidden(editor.send(get(sqlPath(chart))), SQL_DATASET_MESSAGE);
        assertForbidden(viewer.send(post(PREVIEW_SQL, Map.of("spec", spec))), ROLE_MESSAGE);
        assertForbidden(viewer.send(get(sqlPath(chart))), ROLE_MESSAGE);
    }

    // ---- order of the checks (openapi GeneratedSql) --------------------------------------------

    @Test
    void malformedRequestsAre400BeforeTheRoleAndTheRoleComesBeforeNotFound() throws Exception {
        long missing = 999_999_999L;
        for (ApiClient client : List.of(admin, viewer)) {
            assertError(client.send(post(PREVIEW_SQL, Map.of())), 400, "VALIDATION_FAILED");
            assertError(client.send(get("/api/charts/abc/sql")), 400, "BAD_REQUEST");
        }
        assertError(admin.send(new ApiClient(port).request(PREVIEW_SQL).header("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))), 415, "UNSUPPORTED_MEDIA_TYPE");

        assertForbidden(viewer.send(get(sqlPath(missing))), ROLE_MESSAGE);
        HttpResponse<String> notFound = editor.send(get(sqlPath(missing)));
        assertError(notFound, 404, "NOT_FOUND");
        assertThat(JSON.readTree(notFound.body()).at("/details/resourceType").asString()).isEqualTo("CHART");
    }

    /** 422 for the spec comes before the 403 of the SQL dataset, which comes before the 422 of its SQL. */
    @Test
    void anInvalidSpecIs422ForAnEditorEvenOnASqlDataset() throws Exception {
        DatasetFixture dataset = sqlDataset(pgDatasource);
        long chart = createChart(editor, spec(dataset));
        storeSql(dataset, UNPARSABLE_SQL);
        Map<String, Object> invalid = new LinkedHashMap<>(spec(dataset));
        invalid.put("dimensions", List.of(Map.of("fieldId", 999_999_999L)));
        jdbc.sql("UPDATE chart SET spec = ?::jsonb WHERE id = ?").params(JSON.writeValueAsString(invalid), chart)
                .update();

        for (HttpResponse<String> response : List.of(editor.send(post(PREVIEW_SQL, Map.of("spec", invalid))),
                editor.send(get(sqlPath(chart))))) {
            assertError(response, 422, "CHART_SPEC_INVALID");
            assertThat(JSON.readTree(response.body()).at("/details/reason").asString()).isEqualTo("FIELD_NOT_FOUND");
            assertThat(response.body()).doesNotContain(LITERAL);
        }
    }

    // ---- not executed --------------------------------------------------------------------------

    /** A database of its own, because it gets stopped. */
    @Test
    void theSqlIsStillReturnedWhenTheDatasourceIsDown() throws Exception {
        try (PostgreSQLContainer source = new PostgreSQLContainer("postgres:18.7").withDatabaseName("sample")) {
            source.start();
            try (Connection connection = DriverManager.getConnection(source.getJdbcUrl(), source.getUsername(),
                    source.getPassword()); Statement statement = connection.createStatement()) {
                statement.execute("CREATE SCHEMA sample");
                statement.execute("CREATE TABLE sample.sales_orders (region varchar(20), city varchar(20),"
                        + " amount numeric(12,2))");
                statement.execute("CREATE ROLE reader_371 LOGIN PASSWORD 'reader-pw'");
                statement.execute("GRANT USAGE ON SCHEMA sample TO reader_371");
                statement.execute("GRANT SELECT ON sample.sales_orders TO reader_371");
            }
            long datasource = saveDatasource("POSTGRESQL", source.getHost(),
                    source.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT), "reader_371", "reader-pw");
            sync.sync(datasource);
            Map<String, Object> tableSpec = spec(tableDataset(datasource));
            Map<String, Object> sqlSpec = spec(sqlDataset(datasource));
            long tableChart = createChart(editor, tableSpec);
            long sqlChart = createChart(editor, sqlSpec);
            ok(editor.send(get("/api/charts/" + tableChart + "/data")));
            JsonNode tableSql = ok(editor.send(get(sqlPath(tableChart))));
            JsonNode sqlSql = ok(admin.send(get(sqlPath(sqlChart))));

            source.stop();

            // Control: the same charts cannot be queried any more.
            assertError(editor.send(get("/api/charts/" + tableChart + "/data")), 502, "DATASOURCE_UNAVAILABLE");
            assertError(admin.send(get("/api/charts/" + sqlChart + "/data")), 502, "DATASOURCE_UNAVAILABLE");

            assertThat(ok(editor.send(get(sqlPath(tableChart))))).isEqualTo(tableSql);
            assertThat(ok(editor.send(post(PREVIEW_SQL, Map.of("spec", tableSpec))))).isEqualTo(tableSql);
            assertThat(ok(admin.send(get(sqlPath(sqlChart))))).isEqualTo(sqlSql);
            assertThat(ok(admin.send(post(PREVIEW_SQL, Map.of("spec", sqlSpec))))).isEqualTo(sqlSql);
            assertForbidden(editor.send(get(sqlPath(sqlChart))), SQL_DATASET_MESSAGE);
        }
    }

    // ---- assertions ----------------------------------------------------------------------------

    /** Exactly the 403 body: no {@code details}, hence no SQL, length, fingerprint or parse error. */
    private static void assertForbidden(HttpResponse<String> response, String message) {
        assertError(response, 403, "FORBIDDEN");
        JsonNode body = JSON.readTree(response.body());
        assertThat(body.get("message").asString()).isEqualTo(message);
        assertThat(body.path("details").isMissingNode() || body.path("details").isNull()).as(response.body()).isTrue();
        assertThat(body.propertyNames()).isSubsetOf("code", "message", "details", "requestId");
        assertThat(response.body()).doesNotContainIgnoringCase(LITERAL, "select", "sales_orders", "sha256",
                "length");
    }

    private static void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        JsonNode body = JSON.readTree(response.body());
        assertThat(body.get("code").asString()).as(response.body()).isEqualTo(code);
        assertThat(body.get("requestId").asString())
                .isEqualTo(response.headers().firstValue("X-Request-Id").orElseThrow());
    }

    private static JsonNode ok(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    /** The request logged exactly one {@code query.*} line, with this start, chart and fingerprint. */
    private static void assertQueryLog(CapturedOutput output, HttpResponse<String> response, String start, String chart,
            String sha256) {
        String requestId = response.headers().firstValue("X-Request-Id").orElseThrow();
        List<String> messages = output.getAll().lines()
                .filter(line -> line.startsWith("{") && line.contains(requestId))
                .map(line -> JSON.readTree(line).path("message").asString())
                .filter(message -> message.startsWith("query."))
                .toList();
        assertThat(messages).singleElement().asString().startsWith(start);
        assertThat(messages.getFirst().split(" ")).contains(chart, "dashboardId=-", "sqlSha256=" + sha256);
    }

    // ---- fixtures ------------------------------------------------------------------------------

    private static Map<String, Object> spec(DatasetFixture dataset) {
        return Map.of("specVersion", 1, "datasetId", dataset.id(), "chartType", "BAR",
                "dimensions", List.of(Map.of("fieldId", dataset.region())),
                "measures", List.of(Map.of("fieldId", dataset.amount(), "aggregation", "SUM")),
                "filters", List.of(
                        Map.of("fieldId", dataset.region(), "operator", "CONTAINS", "values", List.of(FILTER_VALUE)),
                        Map.of("fieldId", dataset.amount(), "operator", "LT", "values",
                                List.of(new BigDecimal("12345678901.25")))),
                "limit", 20);
    }

    private DatasetFixture tableDataset(long datasource) throws Exception {
        return fixture(created(admin.send(post("/api/datasets",
                Map.of("name", name(), "datasourceId", datasource, "schema", "sample", "table", "sales_orders")))));
    }

    private DatasetFixture sqlDataset(long datasource) throws Exception {
        return fixture(created(admin.send(post("/api/datasets/sql",
                Map.of("name", name(), "datasourceId", datasource, "sql", DATASET_SQL.formatted(table(datasource)))))));
    }

    private static String table(long datasource) {
        return datasource == mysqlDatasource ? "`sample`.`sales_orders`" : "\"sample\".\"sales_orders\"";
    }

    /** Past the API, which would refuse it: like a dataset saved under older {@code SqlGuard} rules. */
    private void storeSql(DatasetFixture dataset, String sql) {
        assertThat(jdbc.sql("UPDATE dataset SET sql_text = ? WHERE id = ?").params(sql, dataset.id()).update())
                .isEqualTo(1);
    }

    private static DatasetFixture fixture(JsonNode dataset) {
        Map<String, Long> fields = new LinkedHashMap<>();
        dataset.get("fields").forEach(f -> fields.put(f.get("columnName").asString(), f.get("id").asLong()));
        return new DatasetFixture(dataset.get("id").asLong(), fields.get("region"), fields.get("amount"));
    }

    private long createChart(ApiClient client, Map<String, Object> spec) throws Exception {
        return createdChart(client, spec).get("id").asLong();
    }

    /** For readers other than its owner and the ADMIN. */
    private long createPublicChart(ApiClient client, Map<String, Object> spec) throws Exception {
        return publicChart(client, createdChart(client, spec)).get("id").asLong();
    }

    private JsonNode createdChart(ApiClient client, Map<String, Object> spec) throws Exception {
        return created(client.send(post("/api/charts", Map.of("name", name(), "spec", spec))));
    }

    private static JsonNode created(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return JSON.readTree(response.body());
    }

    private static String sqlPath(long chart) {
        return "/api/charts/" + chart + "/sql";
    }

    private static String name() {
        return "t371-" + SEQUENCE.incrementAndGet();
    }

    private long saveDatasource(String type, String host, int dbPort, String username, String password) {
        return jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                VALUES (?, ?, ?, ?, 'sample', ?, ?, 'Asia/Shanghai', 'READ_ONLY', now(),
                        (SELECT id FROM app_user WHERE username = ?), now(), now())
                RETURNING id""")
                .params(name(), type, host, dbPort, username, cipher.encrypt(password),
                        TestcontainersConfig.ADMIN_USERNAME)
                .query(Long.class).single();
    }

    private String createUser(String role) {
        String username = "u371_" + role.toLowerCase() + "_" + SEQUENCE.incrementAndGet();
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
