package org.aibi.dashboard;

import static org.aibi.support.PublicSamples.publicChart;
import static org.aibi.support.PublicSamples.publicDashboard;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Arrays;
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

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code POST /api/dashboards/{id}/charts/{chartId}/sql} over HTTP (PRD US-94, 架构 §2.6.4): the statement is the one
 * the data endpoint executes for the same filter values, {@code ignoredFilterIds}, who may see it, the order of the
 * checks (openapi {@code GeneratedSql}), no trace of a SQL dataset's SQL for an EDITOR, and that nothing is executed.
 * Also that none of the three "view SQL" endpoints writes to {@code audit_log}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfig.class)
@ExtendWith(OutputCaptureExtension.class)
class DashboardChartSqlIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String USER_PASSWORD = "Pass-word-1";
    private static final String SQL_DATASET_MESSAGE = "SQL 数据集的查询语句只有管理员能查看";
    private static final String ROLE_MESSAGE = "没有权限执行此操作";
    private static final long MISSING = 999_999_999L;
    /** Only in the SQL of the SQL dataset. */
    private static final String LITERAL = "leak_literal_372";
    /** Only in the submitted filter values. */
    private static final String REGION = "region_372";
    private static final String IGNORED_VALUE = "ignored_372";
    /** {@code %s}: the quoted table; JSqlParser takes a bare {@code sample} for a keyword. */
    private static final String DATASET_SQL = "SELECT region, amount, order_date FROM %s WHERE city <> '" + LITERAL
            + "'";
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

    record DatasetFixture(long id, long region, long amount, long orderDate) {
    }

    /** A chart on a dashboard with the filters of {@link #dashboardWith}. */
    record Fixture(long dashboard, long chart, Map<String, Object> spec) {

        String sqlPath() {
            return path(dashboard, chart, "sql");
        }

        String dataPath() {
            return path(dashboard, chart, "data");
        }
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
    void returnsTheStatementTheDataEndpointExecutesForTheSameFilterValues(CapturedOutput output) throws Exception {
        for (Map.Entry<Long, String> datasource : Map.of(pgDatasource, "POSTGRESQL", mysqlDatasource, "MYSQL")
                .entrySet()) {
            // Everything belongs to the ADMIN: there is no owner check.
            Fixture fixture = publicDashboardWith(admin, tableDataset(datasource.getKey()));
            Object applying = body(value("region", REGION), value("date", null, "2024-07-31"));
            Object all = body(value("other", IGNORED_VALUE), value("region", REGION),
                    value("excluded", IGNORED_VALUE), value("date", null, "2024-07-31"));

            HttpResponse<String> response = editor.send(post(fixture.sqlPath(), all));
            JsonNode generated = ok(response);

            assertThat(generated.propertyNames()).containsExactlyInAnyOrder("sql", "params", "datasourceType",
                    "timezone", "limit", "sqlSha256", "ignoredFilterIds", "ignoredCrossFilterChartIds");
            assertThat(strings(generated.get("ignoredFilterIds"))).containsExactly("other", "excluded");
            assertThat(generated.get("sql").asString()).contains("sales_orders", "LIMIT 21")
                    .doesNotContain(REGION, IGNORED_VALUE, "2024");
            assertThat(generated.get("params")).isEqualTo(JSON.readTree("""
                    [{"index": 1, "type": "STRING", "value": "region_372"},
                     {"index": 2, "type": "DATE", "value": "2024-07-31"}]"""));
            assertThat(generated.get("datasourceType").asString()).isEqualTo(datasource.getValue());
            assertThat(generated.get("timezone").asString()).isEqualTo("Asia/Shanghai");
            assertThat(generated.get("limit").asInt()).isEqualTo(20);

            HttpResponse<String> data = editor.send(post(fixture.dataPath(), all));
            assertThat(ok(data).get("ignoredFilterIds")).isEqualTo(generated.get("ignoredFilterIds"));
            String sha256 = generated.get("sqlSha256").asString();
            assertThat(sha256).matches("[0-9a-f]{16}");
            assertQueryLog(output, response, "query.sql_viewed", fixture, sha256);
            assertQueryLog(output, data, "query.executed", fixture, sha256);

            // Ignored filters change nothing but ignoredFilterIds, which stays in the response when it is empty.
            JsonNode withoutIgnored = ok(editor.send(post(fixture.sqlPath(), applying)));
            assertThat(withoutIgnored.get("ignoredFilterIds").isArray()).isTrue();
            assertThat(withoutIgnored.get("ignoredFilterIds")).isEmpty();
            for (String property : List.of("sql", "params", "limit", "sqlSha256")) {
                assertThat(withoutIgnored.get(property)).as(property).isEqualTo(generated.get(property));
            }

            // Empty values do not filter, exactly like no values at all.
            JsonNode unfiltered = ok(editor.send(post(fixture.sqlPath(), Map.of())));
            assertThat(unfiltered.get("params")).isEmpty();
            assertThat(unfiltered.get("ignoredFilterIds")).isEmpty();
            assertThat(ok(editor.send(post(fixture.sqlPath(), body(value("region"), value("date", null, null))))))
                    .isEqualTo(unfiltered);
        }
        assertThat(output.getAll()).doesNotContain(REGION, IGNORED_VALUE);
    }

    /** The datasource is moved to a port nobody listens on; the data endpoint is the control. */
    @Test
    void theSqlIsStillReturnedWhenTheDatasourceIsDown() throws Exception {
        long datasource = saveDatasource("POSTGRESQL", SamplePg.host(), SamplePg.port(), SamplePg.READER,
                SamplePg.READER_PASSWORD);
        sync.sync(datasource);
        Fixture table = dashboardWith(editor, tableDataset(datasource));
        Fixture sql = dashboardWith(editor, sqlDataset(datasource));
        Object body = body(value("region", REGION));
        ok(editor.send(post(table.dataPath(), body)));
        JsonNode tableSql = ok(editor.send(post(table.sqlPath(), body)));
        JsonNode sqlSql = ok(admin.send(post(sql.sqlPath(), body)));

        jdbc.sql("UPDATE datasource SET port = 1 WHERE id = ?").param(datasource).update();

        assertError(editor.send(post(table.dataPath(), body)), 502, "DATASOURCE_UNAVAILABLE");
        assertThat(ok(editor.send(post(table.sqlPath(), body)))).isEqualTo(tableSql);
        assertThat(ok(admin.send(post(sql.sqlPath(), body)))).isEqualTo(sqlSql);
        assertForbidden(editor.send(post(sql.sqlPath(), body)), SQL_DATASET_MESSAGE);
    }

    @Test
    void noneOfTheThreeViewSqlEndpointsWritesAnAuditRecord() throws Exception {
        Fixture table = dashboardWith(editor, tableDataset(pgDatasource));
        Fixture sql = dashboardWith(editor, sqlDataset(pgDatasource));
        long before = auditRecords();

        for (Fixture fixture : List.of(table, sql)) {
            for (HttpRequest.Builder request : List.of(
                    post("/api/charts/preview/sql", Map.of("spec", fixture.spec())),
                    get("/api/charts/" + fixture.chart() + "/sql"),
                    post(fixture.sqlPath(), body(value("region", REGION))))) {
                ok(admin.send(request));
                assertThat(editor.send(request).statusCode()).isEqualTo(fixture == table ? 200 : 403);
                assertForbidden(viewer.send(request), ROLE_MESSAGE);
            }
        }

        assertThat(auditRecords()).isEqualTo(before);
    }

    // ---- who may look (PRD §2.3) ---------------------------------------------------------------

    @Test
    void rejectsMissingCsrfAnonymousAndViewer() throws Exception {
        Fixture fixture = publicDashboardWith(editor, tableDataset(pgDatasource));
        Object body = body(value("region", REGION));

        assertError(new ApiClient(port).send(post(fixture.sqlPath(), body)), 403, "CSRF_INVALID");
        assertError(editor.sendRaw(post(fixture.sqlPath(), body)), 403, "CSRF_INVALID");
        assertError(new ApiClient(port).withCsrf().send(post(fixture.sqlPath(), body)), 401, "UNAUTHENTICATED");
        // The VIEWER gets the data, but not the SQL.
        ok(viewer.send(post(fixture.dataPath(), body)));
        assertForbidden(viewer.send(post(fixture.sqlPath(), body)), ROLE_MESSAGE);
    }

    @Test
    void anEditorLearnsNothingAboutASqlDatasetsSqlEvenWhenItNoLongerParses(CapturedOutput output) throws Exception {
        for (long datasource : List.of(pgDatasource, mysqlDatasource)) {
            DatasetFixture dataset = sqlDataset(datasource);
            // The EDITOR's own chart and dashboard: owning them does not help.
            Fixture fixture = dashboardWith(editor, dataset);
            Object body = body(value("region", REGION), value("other", IGNORED_VALUE));

            JsonNode generated = ok(admin.send(post(fixture.sqlPath(), body)));
            assertThat(generated.get("sql").asString()).contains(LITERAL);
            assertThat(strings(generated.get("ignoredFilterIds"))).containsExactly("other");
            assertForbidden(editor.send(post(fixture.sqlPath(), body)), SQL_DATASET_MESSAGE);
            assertForbidden(viewer.send(post(fixture.sqlPath(), body)), ROLE_MESSAGE);

            for (Map.Entry<String, String> broken : Map.of(UNPARSABLE_SQL, "SQL_PARSE_ERROR",
                    "DELETE FROM " + table(datasource) + " WHERE city = '" + LITERAL + "'", "SQL_NOT_ALLOWED")
                    .entrySet()) {
                storeSql(dataset, broken.getKey());
                assertError(admin.send(post(fixture.sqlPath(), body)), 422, broken.getValue());
                assertForbidden(editor.send(post(fixture.sqlPath(), body)), SQL_DATASET_MESSAGE);
                assertForbidden(viewer.send(post(fixture.sqlPath(), body)), ROLE_MESSAGE);
            }
        }
        assertThat(output.getAll()).doesNotContain(LITERAL, REGION, IGNORED_VALUE);
    }

    @Test
    void exportLogsTheCardAndAuditsOnlyAppliedIdsInOrder(CapturedOutput output) throws Exception {
        Fixture fixture = publicDashboardWith(admin, tableDataset(pgDatasource));
        Object request = body(value("region", REGION), value("excluded", IGNORED_VALUE),
                value("date", null, null), value("amount", 12345));
        var file = editor.send(post(path(fixture.dashboard(), fixture.chart(), "export"), request),
                HttpResponse.BodyHandlers.ofByteArray());
        assertThat(file.statusCode()).isEqualTo(200);
        String requestId = file.headers().firstValue("X-Request-Id").orElseThrow();
        assertThat(output.getAll().lines()).anySatisfy(line -> assertThat(line).contains(requestId,
                "query.executed entry=DASHBOARD_CHART_EXPORT ",
                " chartId=" + fixture.chart() + " dashboardId=" + fixture.dashboard() + " "));
        String row = jdbc.sql("SELECT to_jsonb(a)::text FROM audit_log a WHERE request_id = ?")
                .param(requestId).query(String.class).single();
        assertThat(row).doesNotContain(REGION, IGNORED_VALUE);
        assertThat(strings(JSON.readTree(row).at("/details/filterIds"))).containsExactly("amount", "region");
    }

    @Test
    void exportMasksBrokenSqlLikeDataForViewerAndEditorWithoutAGrant() throws Exception {
        DatasetFixture dataset = sqlDataset(pgDatasource);
        Fixture fixture = publicDashboardWith(admin, dataset);
        storeSql(dataset, UNPARSABLE_SQL);
        Object request = body(value("region", REGION));
        jdbc.sql("UPDATE datasource SET access_mode = 'GRANTED' WHERE id = ?").param(pgDatasource).update();
        try {
            JsonNode expected = null;
            for (ApiClient reader : List.of(viewer, editor)) {
                for (String operation : List.of("data", "export")) {
                    var response = reader.send(post(path(fixture.dashboard(), fixture.chart(), operation), request));
                    assertError(response, 422, "SQL_PARSE_ERROR");
                    assertThat(response.body()).doesNotContain(LITERAL, REGION);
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

    @Test
    void exportRequiresSessionCsrfMembershipValidConditionsAndCommittedAudit() throws Exception {
        Fixture fixture = publicDashboardWith(editor, tableDataset(pgDatasource));
        String export = path(fixture.dashboard(), fixture.chart(), "export");
        long elsewhere = createChart(editor, fixture.spec());
        assertError(viewer.sendRaw(post(export, body())), 403, "CSRF_INVALID");
        assertError(new ApiClient(port).withCsrf().send(post(export, body())), 401, "UNAUTHENTICATED");
        assertNotFound(viewer.send(post(path(fixture.dashboard(), elsewhere, "export"), body())), "CHART");
        assertFieldError(viewer.send(post(export, body(value("date", "2024-07-01", "31/07/2024")))),
                "filterValues[0].values[1]", "TYPE_MISMATCH");
        jdbc.sql("ALTER TABLE audit_log ADD CONSTRAINT ck_616 CHECK (action <> 'CHART_EXPORTED') NOT VALID").update();
        try {
            var response = viewer.send(post(export, body()));
            assertError(response, 500, "INTERNAL_ERROR");
            assertThat(response.headers().firstValue("Content-Disposition")).isEmpty();
            assertThat(response.body()).doesNotContain("ck_616", "audit_log");
        } finally {
            jdbc.sql("ALTER TABLE audit_log DROP CONSTRAINT ck_616").update();
        }
    }

    // ---- order of the checks (openapi GeneratedSql) --------------------------------------------

    /** Steps 1 to 4: malformed request, role, 404, filter values that do not belong here or have the wrong shape. */
    @Test
    void malformedRequestsThenRoleThenNotFoundThenFilterValues() throws Exception {
        Fixture fixture = publicDashboardWith(editor, tableDataset(pgDatasource));
        long chartElsewhere = createChart(editor, fixture.spec());
        Object unknownFilter = body(value("not-here", REGION));

        for (ApiClient client : List.of(admin, viewer)) {
            assertError(client.send(post("/api/dashboards/abc/charts/1/sql", Map.of())), 400, "BAD_REQUEST");
            assertError(client.send(post("/api/dashboards/1/charts/abc/sql", Map.of())), 400, "BAD_REQUEST");
            assertFieldError(client.send(post(path(MISSING, MISSING, "sql"),
                    Map.of("filterValues", List.of(Map.of("filterId", "region"))))), "filterValues[0].values", null);
        }
        assertError(admin.send(new ApiClient(port).request(fixture.sqlPath()).header("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))), 415, "UNSUPPORTED_MEDIA_TYPE");

        assertForbidden(viewer.send(post(path(MISSING, MISSING, "sql"), unknownFilter)), ROLE_MESSAGE);

        assertNotFound(editor.send(post(path(MISSING, fixture.chart(), "sql"), unknownFilter)), "DASHBOARD");
        assertNotFound(editor.send(post(path(fixture.dashboard(), chartElsewhere, "sql"), unknownFilter)), "CHART");
        assertNotFound(editor.send(post(path(fixture.dashboard(), MISSING, "sql"), unknownFilter)), "CHART");

        assertFieldError(editor.send(post(fixture.sqlPath(), unknownFilter)), "filterValues[0].filterId", "NOT_FOUND");
        assertFieldError(editor.send(post(fixture.sqlPath(), body(value("region", "a"), value("region", "b")))),
                "filterValues[1].filterId", "DUPLICATE");
        assertFieldError(editor.send(post(fixture.sqlPath(), body(value("region", "a", "b")))),
                "filterValues[0].values", "SIZE");
        assertFieldError(editor.send(post(fixture.sqlPath(), body(value("date", "2024-07-01", "31/07/2024")))),
                "filterValues[0].values[1]", "TYPE_MISMATCH");

        // Cross filters come after the filter values.
        Object crossFilter = Map.of("crossFilters", List.of(Map.of("sourceChartId", chartElsewhere,
                "selections", List.of(Map.of("fieldId", 1, "value", "x")))));
        assertNotFound(editor.send(post(path(MISSING, fixture.chart(), "sql"), crossFilter)), "DASHBOARD");
        assertFieldError(editor.send(post(fixture.sqlPath(), crossFilter)), "crossFilters[0].sourceChartId",
                "NOT_FOUND");
        assertFieldError(viewer.send(post(fixture.dataPath(), crossFilter)), "crossFilters[0].sourceChartId",
                "NOT_FOUND");
        Map<String, Object> both = new LinkedHashMap<>(body(value("not-here", REGION)));
        both.put("crossFilters", ((Map<?, ?>) crossFilter).get("crossFilters"));
        assertFieldError(editor.send(post(fixture.sqlPath(), both)), "filterValues[0].filterId", "NOT_FOUND");
        for (String what : List.of(fixture.sqlPath(), fixture.dataPath())) {
            JsonNode body = ok(editor.send(post(what, Map.of("crossFilters", List.of()))));
            assertThat(body.get("ignoredCrossFilterChartIds")).isEqualTo(JSON.readTree("[]"));
            assertThat(body.has("totals") || body.has("additionalStatements")).isFalse();
        }
    }

    /** Steps 4 to 8, each request failing at its step and at every later one it can. */
    @Test
    void filterShapeThenSpecThenSqlDatasetThenItsSqlThenFilterType() throws Exception {
        DatasetFixture dataset = sqlDataset(pgDatasource);
        Fixture fixture = dashboardWith(editor, dataset);
        Object wrongShape = body(value("region", "a", "b"));
        Object wrongType = body(value("amount", "not a number"));
        storeSql(dataset, UNPARSABLE_SQL);
        Map<String, Object> invalid = new LinkedHashMap<>(fixture.spec());
        invalid.put("dimensions", List.of(Map.of("fieldId", MISSING)));
        storeSpec(fixture.chart(), invalid);

        assertFieldError(editor.send(post(fixture.sqlPath(), wrongShape)), "filterValues[0].values", "SIZE");
        HttpResponse<String> specInvalid = editor.send(post(fixture.sqlPath(), wrongType));
        assertError(specInvalid, 422, "CHART_SPEC_INVALID");
        assertThat(specInvalid.body()).doesNotContain(LITERAL);

        storeSpec(fixture.chart(), fixture.spec());
        assertForbidden(editor.send(post(fixture.sqlPath(), wrongType)), SQL_DATASET_MESSAGE);
        assertError(admin.send(post(fixture.sqlPath(), wrongType)), 422, "SQL_PARSE_ERROR");

        storeSql(dataset, DATASET_SQL.formatted(table(pgDatasource)));
        assertForbidden(editor.send(post(fixture.sqlPath(), wrongType)), SQL_DATASET_MESSAGE);
        assertFieldError(admin.send(post(fixture.sqlPath(), wrongType)), "filterValues[0].values[0]",
                "TYPE_MISMATCH");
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

    private static void assertNotFound(HttpResponse<String> response, String resourceType) {
        assertError(response, 404, "NOT_FOUND");
        assertThat(JSON.readTree(response.body()).at("/details/resourceType").asString()).isEqualTo(resourceType);
    }

    /** @param code {@code null}: any */
    private static void assertFieldError(HttpResponse<String> response, String field, String code) {
        assertError(response, 400, "VALIDATION_FAILED");
        JsonNode errors = JSON.readTree(response.body()).get("fieldErrors");
        assertThat(errors).as(response.body()).hasSize(1);
        assertThat(errors.get(0).get("field").asString()).isEqualTo(field);
        if (code != null) {
            assertThat(errors.get(0).get("code").asString()).isEqualTo(code);
        }
    }

    private static void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(JSON.readTree(response.body()).get("code").asString()).as(response.body()).isEqualTo(code);
    }

    private static JsonNode ok(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    /** The request logged exactly one {@code query.*} line, with this event, chart, dashboard and fingerprint. */
    private static void assertQueryLog(CapturedOutput output, HttpResponse<String> response, String event,
            Fixture fixture, String sha256) {
        String requestId = response.headers().firstValue("X-Request-Id").orElseThrow();
        List<String> messages = output.getAll().lines()
                .filter(line -> line.startsWith("{") && line.contains(requestId))
                .map(line -> JSON.readTree(line).path("message").asString())
                .filter(message -> message.startsWith("query."))
                .toList();
        assertThat(messages).singleElement().asString().startsWith(event + " entry=DASHBOARD_CHART_DATA ");
        assertThat(messages.getFirst().split(" ")).contains("chartId=" + fixture.chart(),
                "dashboardId=" + fixture.dashboard(), "sqlSha256=" + sha256);
    }

    private long auditRecords() {
        return jdbc.sql("SELECT count(*) FROM audit_log").query(Long.class).single();
    }

    // ---- fixtures ------------------------------------------------------------------------------

    /**
     * One chart on {@code dataset}. Filters {@code region}, {@code amount} and {@code date} apply to it;
     * {@code excluded} excludes it and {@code other} is on another dataset.
     */
    private Fixture dashboardWith(ApiClient owner, DatasetFixture dataset) throws Exception {
        return dashboardWith(owner, dataset, false);
    }

    /** {@link #dashboardWith} for readers other than its owner and the ADMIN. */
    private Fixture publicDashboardWith(ApiClient owner, DatasetFixture dataset) throws Exception {
        return dashboardWith(owner, dataset, true);
    }

    private Fixture dashboardWith(ApiClient owner, DatasetFixture dataset, boolean open) throws Exception {
        DatasetFixture other = tableDataset(pgDatasource);
        Map<String, Object> spec = Map.of("specVersion", 1, "datasetId", dataset.id(), "chartType", "BAR",
                "dimensions", List.of(Map.of("fieldId", dataset.region())),
                "measures", List.of(Map.of("fieldId", dataset.amount(), "aggregation", "SUM")),
                "limit", 20);
        JsonNode createdChart = createdChart(owner, spec);
        long chart = (open ? publicChart(owner, createdChart) : createdChart).get("id").asLong();
        JsonNode dashboard = created(owner.send(post("/api/dashboards", Map.of("name", name(),
                "layout", List.of(Map.of("chartId", chart, "x", 0, "y", 0, "w", 6, "h", 4)),
                "filters", List.of(
                        filter("region", "SELECT", dataset.id(), dataset.region(), List.of()),
                        filter("amount", "SELECT", dataset.id(), dataset.amount(), List.of()),
                        filter("date", "DATE_RANGE", dataset.id(), dataset.orderDate(), List.of()),
                        filter("excluded", "SELECT", dataset.id(), dataset.region(), List.of(chart)),
                        filter("other", "SELECT", other.id(), other.region(), List.of()))))));
        return new Fixture((open ? publicDashboard(owner, dashboard) : dashboard).get("id").asLong(), chart, spec);
    }

    private static Map<String, Object> filter(String id, String type, long dataset, long field, List<Long> excluded) {
        return Map.of("id", id, "name", id, "type", type, "datasetId", dataset, "fieldId", field,
                "excludedChartIds", excluded);
    }

    private static Map<String, Object> value(String filterId, Object... values) {
        return Map.of("filterId", filterId, "values", Arrays.asList(values));
    }

    @SafeVarargs
    private static Map<String, Object> body(Map<String, Object>... filterValues) {
        return Map.of("filterValues", List.of(filterValues));
    }

    private static String path(long dashboard, long chart, String what) {
        return "/api/dashboards/" + dashboard + "/charts/" + chart + "/" + what;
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

    private void storeSpec(long chart, Map<String, Object> spec) {
        assertThat(jdbc.sql("UPDATE chart SET spec = ?::jsonb WHERE id = ?")
                .params(JSON.writeValueAsString(spec), chart).update()).isEqualTo(1);
    }

    private static DatasetFixture fixture(JsonNode dataset) {
        Map<String, Long> fields = new LinkedHashMap<>();
        dataset.get("fields").forEach(f -> fields.put(f.get("columnName").asString(), f.get("id").asLong()));
        return new DatasetFixture(dataset.get("id").asLong(), fields.get("region"), fields.get("amount"),
                fields.get("order_date"));
    }

    private long createChart(ApiClient client, Map<String, Object> spec) throws Exception {
        return createdChart(client, spec).get("id").asLong();
    }

    private JsonNode createdChart(ApiClient client, Map<String, Object> spec) throws Exception {
        return created(client.send(post("/api/charts", Map.of("name", name(), "spec", spec))));
    }

    private static JsonNode created(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return JSON.readTree(response.body());
    }

    private static List<String> strings(JsonNode array) {
        return array.values().stream().map(JsonNode::asString).toList();
    }

    private static String name() {
        return "t372-" + SEQUENCE.incrementAndGet();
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
        String username = "u372_" + role.toLowerCase() + "_" + SEQUENCE.incrementAndGet();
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
