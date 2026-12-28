package org.aibi.query;

import static org.aibi.support.PublicSamples.publicChart;
import static org.aibi.support.PublicSamples.publicDashboard;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.TestcontainersConfig;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.datasource.SampleMariaDb;
import org.aibi.datasource.metadata.MetadataSyncService;
import org.aibi.support.ApiClient;
import org.aibi.support.SampleMysql;
import org.aibi.support.SamplePg;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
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

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What a database error during execution (#355) and a saved SQL that no longer passes the safety check (#380) tell each
 * role, over HTTP on PG, MySQL and MariaDB (PRD §2.4, US-19, US-33): an EDITOR must not learn anything about a SQL
 * dataset's SQL, on any of the 6 endpoints that query one, nor a VIEWER on the 3 open to them.
 *
 * <p>The failing statement works on 0 rows, so the SQL dataset can be created through the API, and quotes
 * {@link #LITERAL} in its error once it reads a row. A view with the same statement is the single-table counterpart.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfig.class)
@ExtendWith(OutputCaptureExtension.class)
class SqlDatasetErrorRedactionIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String USER_PASSWORD = "Pass-word-1";
    private static final String VIEW = "t355_failing_view";
    private static final String LITERAL = "leak_literal_355";
    private static final String MISSING_COLUMN = "leak_column_355";
    private static final String VIEWER_MESSAGE = "图表取数失败，请联系图表所有者";
    private static final String STORED_SQL_REJECTED_MESSAGE = "SQL 数据集的查询语句没有通过安全校验，请联系管理员处理";

    /** PG quotes the value that does not convert; MySQL and MariaDB quote the expression that overflows. */
    private static final String PG_FAILING_SQL = "SELECT region, CAST(CAST(CONCAT('" + LITERAL
            + "', region) AS integer) AS varchar) AS bad FROM \"sample\".\"sales_orders\"";
    private static final String MYSQL_FAILING_SQL = "SELECT region, CONCAT('v', EXP(700 + CHAR_LENGTH(CONCAT('" + LITERAL
            + "', region)))) AS bad FROM `sample`.`sales_orders`";

    enum Db {
        PG(PG_FAILING_SQL, "\"sample\".\"sales_orders\"", "22P02", "42703"),
        MYSQL(MYSQL_FAILING_SQL, "`sample`.`sales_orders`", "1690", "1054"),
        MARIADB(MYSQL_FAILING_SQL, "`sample`.`sales_orders`", "1690", "1054");

        final String failingSql;
        final String table;
        final String failingCode;
        final String missingColumnCode;

        Db(String failingSql, String table, String failingCode, String missingColumnCode) {
            this.failingSql = failingSql;
            this.table = table;
            this.failingCode = failingCode;
            this.missingColumnCode = missingColumnCode;
        }
    }

    record DatasetFixture(long id, long region, long bad) {
    }

    private static final Map<Db, Long> DATASOURCES = new EnumMap<>(Db.class);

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

    @BeforeAll
    static void createFailingViews() throws SQLException {
        SamplePg.asSuperuser(
                "DROP VIEW IF EXISTS sample." + VIEW,
                "CREATE VIEW sample." + VIEW + " AS " + PG_FAILING_SQL,
                "GRANT SELECT ON sample." + VIEW + " TO " + SamplePg.READER);
        String[] mysqlFamily = {
                "DROP VIEW IF EXISTS sample." + VIEW,
                "CREATE VIEW sample." + VIEW + " AS " + MYSQL_FAILING_SQL };
        SampleMysql.asSuperuser(mysqlFamily);
        mariaAsSuperuser(mysqlFamily);
    }

    @AfterAll
    static void dropFailingViews() throws SQLException {
        String drop = "DROP VIEW IF EXISTS sample." + VIEW;
        SamplePg.asSuperuser(drop);
        SampleMysql.asSuperuser(drop);
        mariaAsSuperuser(drop);
    }

    private static void mariaAsSuperuser(String... statements) throws SQLException {
        try (Connection connection = SampleMariaDb.admin(); Statement statement = connection.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        if (DATASOURCES.isEmpty()) {
            var maria = SampleMariaDb.reader();
            DATASOURCES.put(Db.PG, saveDatasource("POSTGRESQL", SamplePg.host(), SamplePg.port(), SamplePg.READER,
                    SamplePg.READER_PASSWORD));
            DATASOURCES.put(Db.MYSQL, saveDatasource("MYSQL", SampleMysql.host(), SampleMysql.port(),
                    SampleMysql.READER, SampleMysql.READER_PASSWORD));
            DATASOURCES.put(Db.MARIADB, saveDatasource("MARIADB", maria.host(), maria.port(), maria.username(),
                    maria.password()));
            DATASOURCES.values().forEach(sync::sync);
        }
        admin = login(TestcontainersConfig.ADMIN_USERNAME, TestcontainersConfig.ADMIN_PASSWORD);
        editor = login(createUser("EDITOR"), USER_PASSWORD);
        viewer = login(createUser("VIEWER"), USER_PASSWORD);
    }

    // ---- SQL datasets --------------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(Db.class)
    void onlyAnAdminSeesTheTextOfASqlDatasetsError(Db db, CapturedOutput output) throws Exception {
        Map<String, HttpRequest.Builder> all = endpoints(sqlDataset(db));
        SoftAssertions softly = new SoftAssertions();

        for (Map.Entry<String, HttpRequest.Builder> endpoint : all.entrySet()) {
            assertRedactedForEditor(softly, db + " EDITOR " + endpoint.getKey(), editor.send(endpoint.getValue()),
                    db.failingCode);
            assertText(softly, db + " ADMIN " + endpoint.getKey(), admin.send(endpoint.getValue()), db.failingCode,
                    LITERAL);
        }
        for (String endpoint : VIEWER_ENDPOINTS) {
            assertViewer(softly, db + " VIEWER " + endpoint, viewer.send(all.get(endpoint)));
        }
        softly.assertThat(output.getAll()).doesNotContain(LITERAL);
        softly.assertAll();
    }

    /** The text names a column of the SQL; the "sync again" hint is for single-table datasets only. */
    @ParameterizedTest
    @EnumSource(Db.class)
    void aColumnGoneFromTheSourceIsNamedToTheAdminOnly(Db db) throws Exception {
        DatasetFixture dataset = sqlDataset(db);
        Map<String, HttpRequest.Builder> all = endpoints(dataset);
        jdbc.sql("UPDATE dataset SET sql_text = ? WHERE id = ?")
                .params("SELECT region, " + MISSING_COLUMN + " AS bad FROM " + db.table, dataset.id()).update();
        SoftAssertions softly = new SoftAssertions();

        for (Map.Entry<String, HttpRequest.Builder> endpoint : all.entrySet()) {
            assertRedactedForEditor(softly, db + " EDITOR " + endpoint.getKey(), editor.send(endpoint.getValue()),
                    db.missingColumnCode);
            assertText(softly, db + " ADMIN " + endpoint.getKey(), admin.send(endpoint.getValue()),
                    db.missingColumnCode, MISSING_COLUMN);
        }
        softly.assertAll();
    }

    /** The position of the syntax error is in the guard's message as well as in its details. */
    @ParameterizedTest
    @EnumSource(Db.class)
    void onlyAnAdminSeesWhereAStoredSqlNoLongerParses(Db db, CapturedOutput output) throws Exception {
        String sql = "SELECT region AS bad\nFROM WHERE region = '" + LITERAL + "'";

        assertStoredSqlRejection(db, sql, "SQL_PARSE_ERROR", (softly, who, body) -> {
            softly.assertThat(body.path("message").asString()).as(who).contains("第 2 行");
            softly.assertThat(body.at("/details/line").asInt()).as(who).isEqualTo(2);
            softly.assertThat(body.at("/details/column").asInt()).as(who).isPositive();
        });
        assertThat(output.getAll()).doesNotContain(LITERAL);
    }

    /** What happens to a saved SQL when a function leaves the whitelist. */
    @ParameterizedTest
    @EnumSource(Db.class)
    void onlyAnAdminSeesWhichFunctionOfAStoredSqlIsNotAllowed(Db db, CapturedOutput output) throws Exception {
        String function = db == Db.PG ? "pg_sleep" : "sleep";
        String sql = "SELECT region, " + function + "(1) AS bad FROM " + db.table + " WHERE region = '" + LITERAL + "'";

        assertStoredSqlRejection(db, sql, "SQL_NOT_ALLOWED", (softly, who, body) -> {
            softly.assertThat(body.path("message").asString()).as(who).contains(function);
            softly.assertThat(body.at("/details/reason").asString()).as(who).isEqualTo("FUNCTION_NOT_ALLOWED");
            softly.assertThat(body.at("/details/function").asString()).as(who).isEqualTo(function);
        });
        assertThat(output.getAll()).doesNotContain(LITERAL);
    }

    // ---- single-table datasets: unchanged ------------------------------------------------------

    @ParameterizedTest
    @EnumSource(Db.class)
    void aSingleTableDatasetsErrorKeepsItsTextForEditors(Db db) throws Exception {
        Map<String, HttpRequest.Builder> all = endpoints(tableDataset(db));
        SoftAssertions softly = new SoftAssertions();

        for (Map.Entry<String, HttpRequest.Builder> endpoint : all.entrySet()) {
            HttpResponse<String> toEditor = editor.send(endpoint.getValue());
            HttpResponse<String> toAdmin = admin.send(endpoint.getValue());
            assertText(softly, db + " EDITOR " + endpoint.getKey(), toEditor, db.failingCode, LITERAL);
            assertText(softly, db + " ADMIN " + endpoint.getKey(), toAdmin, db.failingCode, LITERAL);
        }
        for (String endpoint : VIEWER_ENDPOINTS) {
            assertViewer(softly, db + " VIEWER " + endpoint, viewer.send(all.get(endpoint)));
        }
        softly.assertAll();
    }

    // ---- assertions ----------------------------------------------------------------------------

    @FunctionalInterface
    private interface GuardErrorCheck {

        void accept(SoftAssertions softly, String who, JsonNode body);
    }

    /**
     * Writes {@code sql} into a saved SQL dataset, as if the rules had been tightened since, and queries it as each role.
     * An ADMIN also gets the full error when saving or dry-running the same SQL.
     */
    private void assertStoredSqlRejection(Db db, String sql, String code, GuardErrorCheck fullError) throws Exception {
        DatasetFixture dataset = sqlDataset(db);
        Map<String, HttpRequest.Builder> all = endpoints(dataset);
        jdbc.sql("UPDATE dataset SET sql_text = ? WHERE id = ?").params(sql, dataset.id()).update();
        SoftAssertions softly = new SoftAssertions();

        for (Map.Entry<String, HttpRequest.Builder> endpoint : all.entrySet()) {
            assertRejectionRedacted(softly, db + " EDITOR " + endpoint.getKey(), editor.send(endpoint.getValue()), code);
        }
        for (String endpoint : VIEWER_ENDPOINTS) {
            assertRejectionRedacted(softly, db + " VIEWER " + endpoint, viewer.send(all.get(endpoint)), code);
        }

        Map<String, HttpRequest.Builder> asAdmin = new LinkedHashMap<>(all);
        asAdmin.put("dry run", post("/api/datasets/sql/dry-run", Map.of("datasourceId", DATASOURCES.get(db), "sql", sql)));
        asAdmin.put("create", post("/api/datasets/sql",
                Map.of("name", name(), "datasourceId", DATASOURCES.get(db), "sql", sql)));
        asAdmin.put("update", put("/api/datasets/" + dataset.id() + "/sql", Map.of("sql", sql, "version", 0)));
        for (Map.Entry<String, HttpRequest.Builder> endpoint : asAdmin.entrySet()) {
            String who = db + " ADMIN " + endpoint.getKey();
            fullError.accept(softly, who, assertError(softly, who, admin.send(endpoint.getValue()), 422, code));
        }
        softly.assertAll();
    }

    /** Nothing but the code, the fixed message and the request ID: no position, function name or reason anywhere. */
    private static void assertRejectionRedacted(SoftAssertions softly, String who, HttpResponse<String> response,
            String code) {
        JsonNode body = assertError(softly, who, response, 422, code);
        softly.assertThat(body.path("message").asString()).as(who).isEqualTo(STORED_SQL_REJECTED_MESSAGE);
        softly.assertThat(body.propertyNames()).as(who).containsExactlyInAnyOrder("code", "message", "requestId");
    }

    private static void assertRedactedForEditor(SoftAssertions softly, String who, HttpResponse<String> response,
            String dbCode) {
        JsonNode body = assertQueryFailed(softly, who, response);
        softly.assertThat(body.path("message").asString()).as(who)
                .isEqualTo("SQL 数据集查询失败（数据库错误码 " + dbCode + "），请联系管理员处理");
        softly.assertThat(body.path("details")).as(who).isEqualTo(JSON.readTree("{\"dbCode\": \"" + dbCode + "\"}"));
        softly.assertThat(response.body()).as(who)
                .doesNotContainIgnoringCase("leak_", "sales_orders", "concat", "exp(", "integer", "region");
    }

    private static void assertText(SoftAssertions softly, String who, HttpResponse<String> response, String dbCode,
            String text) {
        JsonNode body = assertQueryFailed(softly, who, response);
        softly.assertThat(body.path("message").asString()).as(who).contains(text);
        softly.assertThat(body.at("/details/dbCode").asString()).as(who).isEqualTo(dbCode);
    }

    private static void assertViewer(SoftAssertions softly, String who, HttpResponse<String> response) {
        JsonNode body = assertQueryFailed(softly, who, response);
        softly.assertThat(body.path("message").asString()).as(who).isEqualTo(VIEWER_MESSAGE);
        softly.assertThat(response.body()).as(who).doesNotContain("dbCode", LITERAL);
    }

    private static JsonNode assertQueryFailed(SoftAssertions softly, String who, HttpResponse<String> response) {
        return assertError(softly, who, response, 502, "QUERY_FAILED");
    }

    private static JsonNode assertError(SoftAssertions softly, String who, HttpResponse<String> response, int status,
            String code) {
        softly.assertThat(response.statusCode()).as(who + " " + response.body()).isEqualTo(status);
        JsonNode body = JSON.readTree(response.body());
        softly.assertThat(body.path("code").asString()).as(who).isEqualTo(code);
        softly.assertThat(body.path("requestId").asString()).as(who).isNotBlank()
                .isEqualTo(response.headers().firstValue("X-Request-Id").orElseThrow());
        return body;
    }

    // ---- fixtures ------------------------------------------------------------------------------

    private static final List<String> VIEWER_ENDPOINTS = List.of("chart data", "dashboard chart data",
            "dashboard filter values");

    /** The 6 endpoints of PRD §2.4 on this dataset; the chart and the dashboard are the EDITOR's, for everybody. */
    private Map<String, HttpRequest.Builder> endpoints(DatasetFixture dataset) throws Exception {
        Map<String, Object> spec = Map.of(
                "specVersion", 1, "datasetId", dataset.id(), "chartType", "BAR",
                "dimensions", List.of(Map.of("fieldId", dataset.region())),
                "measures", List.of(Map.of("fieldId", dataset.bad(), "aggregation", "COUNT_DISTINCT")));
        long chart = publicChart(editor, created(editor.send(post("/api/charts", Map.of("name", name(), "spec", spec)))))
                .get("id").asLong();
        long dashboard = publicDashboard(editor, created(editor.send(post("/api/dashboards", Map.of("name", name(),
                "layout", List.of(Map.of("chartId", chart, "x", 0, "y", 0, "w", 6, "h", 4)),
                "filters", List.of(Map.of("id", "f-bad", "name", "bad", "type", "SELECT", "multiple", true,
                        "datasetId", dataset.id(), "fieldId", dataset.bad(), "excludedChartIds", List.of(),
                        "defaultValues", List.of()))))))).get("id").asLong();

        Map<String, HttpRequest.Builder> endpoints = new LinkedHashMap<>();
        endpoints.put("chart preview", post("/api/charts/preview", Map.of("spec", spec)));
        endpoints.put("chart data", get("/api/charts/" + chart + "/data"));
        endpoints.put("dashboard chart data", post("/api/dashboards/" + dashboard + "/charts/" + chart + "/data",
                Map.of("filterValues", List.of())));
        endpoints.put("dataset preview", get("/api/datasets/" + dataset.id() + "/preview"));
        endpoints.put("field values", get("/api/datasets/" + dataset.id() + "/fields/" + dataset.bad() + "/values"));
        endpoints.put("dashboard filter values", get("/api/dashboards/" + dashboard + "/filters/f-bad/values"));
        return endpoints;
    }

    private DatasetFixture sqlDataset(Db db) throws Exception {
        return fixture(created(admin.send(post("/api/datasets/sql",
                Map.of("name", name(), "datasourceId", DATASOURCES.get(db), "sql", db.failingSql)))));
    }

    private DatasetFixture tableDataset(Db db) throws Exception {
        return fixture(created(admin.send(post("/api/datasets",
                Map.of("name", name(), "datasourceId", DATASOURCES.get(db), "schema", "sample", "table", VIEW)))));
    }

    private static DatasetFixture fixture(JsonNode dataset) {
        List<Long> ids = new ArrayList<>();
        for (String column : List.of("region", "bad")) {
            for (JsonNode field : dataset.get("fields")) {
                if (column.equals(field.get("columnName").asString())) {
                    ids.add(field.get("id").asLong());
                }
            }
        }
        assertThat(ids).hasSize(2);
        return new DatasetFixture(dataset.get("id").asLong(), ids.get(0), ids.get(1));
    }

    private static JsonNode created(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return JSON.readTree(response.body());
    }

    private static String name() {
        return "t355-" + SEQUENCE.incrementAndGet();
    }

    private long saveDatasource(String type, String host, int dbPort, String username, String password) {
        return jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                VALUES (?, ?, ?, ?, 'sample', ?, ?, 'UTC', 'READ_ONLY', now(),
                        (SELECT id FROM app_user WHERE username = ?), now(), now())
                RETURNING id""")
                .params(name(), type, host, dbPort, username, cipher.encrypt(password),
                        TestcontainersConfig.ADMIN_USERNAME)
                .query(Long.class).single();
    }

    private String createUser(String role) {
        String username = "u355_" + role.toLowerCase() + "_" + SEQUENCE.incrementAndGet();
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

    private HttpRequest.Builder put(String path, Object body) {
        return new ApiClient(port).request(path).header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }
}
