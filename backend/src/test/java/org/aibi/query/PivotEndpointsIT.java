package org.aibi.query;

import static org.aibi.support.PublicSamples.publicChart;
import static org.aibi.support.PublicSamples.publicDashboard;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import org.aibi.TestcontainersConfig;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.metadata.MetadataSyncService;
import org.aibi.support.ApiClient;
import org.aibi.support.SamplePg;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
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

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Pivot tables over HTTP on PostgreSQL, MySQL and MariaDB (PRD US-53, US-94; 架构 §2.6.4, §2.6.5): saving, data and
 * "view SQL", from the chart and from the dashboard, and who may do it. {@code PivotQueryIT} has the odd data.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfig.class)
@ExtendWith(OutputCaptureExtension.class)
class PivotEndpointsIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String USER_PASSWORD = "Pass-word-1";
    private static final String SQL_DATASET_MESSAGE = "SQL 数据集的查询语句只有管理员能查看";
    private static final String ROLE_MESSAGE = "没有权限执行此操作";
    /** Only in the SQL of the SQL datasets. */
    private static final String LITERAL = "leak_literal_438";
    private static final Map<DatabaseKind, Long> DATASOURCES = new EnumMap<>(DatabaseKind.class);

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

    record DatasetFixture(long id, Map<String, Long> fields) {

        long field(String column) {
            return fields.get(column);
        }
    }

    /** A pivot table on a dashboard whose filter {@code region} applies to it. */
    record Fixture(long chart, long dashboard, Map<String, Object> spec) {

        String chartPath() {
            return "/api/charts/" + chart;
        }

        String dashboardPath() {
            return "/api/dashboards/" + dashboard + "/charts/" + chart;
        }
    }

    // ---- setup -------------------------------------------------------------------------------------------------

    @BeforeAll
    static void createTables() throws SQLException {
        for (DatabaseKind kind : DatabaseKind.values()) {
            PivotQueryIT.asSuperuser(kind, "DROP TABLE IF EXISTS sample.t438_sales",
                    "CREATE TABLE sample.t438_sales (region varchar(20), city varchar(20), channel varchar(20), amount int,"
                            + " customer varchar(20))",
                    // Distinct customers do not add up from the cells; the last row is what the chart's filter leaves out.
                    "INSERT INTO sample.t438_sales VALUES ('east', 'nj', 'shop', 10, 'ann'), ('east', 'nj', 'web', 20, 'bob'),"
                            + " ('east', 'hz', 'web', 5, 'ann'), ('west', 'cd', 'shop', 40, 'cid'),"
                            + " ('west', 'cd', 'web', 7, 'ann'), ('west', 'xa', 'web', 1000, 'dan')");
            if (kind == DatabaseKind.POSTGRESQL) {
                PivotQueryIT.asSuperuser(kind, "GRANT SELECT ON sample.t438_sales TO " + SamplePg.READER);
            }
        }
    }

    @AfterAll
    static void dropTables() throws SQLException {
        for (DatabaseKind kind : DatabaseKind.values()) {
            PivotQueryIT.asSuperuser(kind, "DROP TABLE IF EXISTS sample.t438_sales");
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        if (DATASOURCES.isEmpty()) {
            for (DatabaseKind kind : DatabaseKind.values()) {
                long id = saveDatasource(kind);
                sync.sync(id);
                DATASOURCES.put(kind, id);
            }
        }
        admin = login(TestcontainersConfig.ADMIN_USERNAME, TestcontainersConfig.ADMIN_PASSWORD);
        editor = login(createUser("EDITOR"), USER_PASSWORD);
        viewer = login(createUser("VIEWER"), USER_PASSWORD);
    }

    // ---- the same expected values on all databases -------------------------------------------------------------------

    /** Level to rows, in the order of the response; {@code cells} is the finest level. Written by hand. */
    private static final Map<String, List<List<String>>> ALL_REGIONS = levels(
            "0/true", List.of(List.of("shop", "50", "2"), List.of("web", "32", "2")),
            "cells", List.of(List.of("east", "hz", "web", "5", "1"), List.of("east", "nj", "shop", "10", "1"),
                    List.of("east", "nj", "web", "20", "1"), List.of("west", "cd", "shop", "40", "1"),
                    List.of("west", "cd", "web", "7", "1")),
            "2/false", List.of(List.of("east", "hz", "5", "1"), List.of("east", "nj", "30", "2"),
                    List.of("west", "cd", "47", "2")),
            "1/true", List.of(List.of("east", "shop", "10", "1"), List.of("east", "web", "25", "2"),
                    List.of("west", "shop", "40", "1"), List.of("west", "web", "7", "1")),
            "1/false", List.of(List.of("east", "35", "2"), List.of("west", "47", "2")),
            "0/false", List.of(List.of("82", "3")));

    /** With the dashboard's filter on {@code east}. */
    private static final Map<String, List<List<String>>> EAST = levels(
            "0/true", List.of(List.of("shop", "10", "1"), List.of("web", "25", "2")),
            "cells", List.of(List.of("east", "hz", "web", "5", "1"), List.of("east", "nj", "shop", "10", "1"),
                    List.of("east", "nj", "web", "20", "1")),
            "2/false", List.of(List.of("east", "hz", "5", "1"), List.of("east", "nj", "30", "2")),
            "1/true", List.of(List.of("east", "shop", "10", "1"), List.of("east", "web", "25", "2")),
            "1/false", List.of(List.of("east", "35", "2")),
            "0/false", List.of(List.of("35", "2")));

    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void aTableDatasetIsSavedQueriedAndItsSqlShown(DatabaseKind kind, CapturedOutput output) throws Exception {
        assertSavedQueriedAndShown(kind, tableDataset(kind, "t438_sales"), editor, output);
    }

    /** Only an ADMIN may see the SQL of these, everyone the data. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void aSqlDatasetIsSavedQueriedAndItsSqlShown(DatabaseKind kind, CapturedOutput output) throws Exception {
        assertSavedQueriedAndShown(kind, sqlDataset(kind), admin, output);
        assertThat(output.getAll()).doesNotContain(LITERAL);
    }

    private void assertSavedQueriedAndShown(DatabaseKind kind, DatasetFixture dataset, ApiClient client,
            CapturedOutput output) throws Exception {
        Fixture pivot = publicDashboardWith(editor, dataset);
        JsonNode saved = ok(viewer.send(get(pivot.chartPath())));
        assertThat(saved.get("chartType").asString()).isEqualTo("PIVOT");
        assertThat(saved.get("spec")).isEqualTo(asJson(pivot.spec()));

        Map<String, Object> preview = Map.of("spec", pivot.spec());
        Map<String, Object> east = Map.of("filterValues", List.of(Map.of("filterId", "region", "values", List.of("east"))));

        JsonNode previewSql = assertDataAndSql(kind, client, post("/api/charts/preview", preview),
                post("/api/charts/preview/sql", preview), ALL_REGIONS, output);
        JsonNode chartSql = assertDataAndSql(kind, client, get(pivot.chartPath() + "/data"),
                get(pivot.chartPath() + "/sql"), ALL_REGIONS, output);
        JsonNode dashboardSql = assertDataAndSql(kind, client, post(pivot.dashboardPath() + "/data", east),
                post(pivot.dashboardPath() + "/sql", east), EAST, output);

        assertThat(chartSql).isEqualTo(previewSql);
        assertThat(chartSql.has("ignoredFilterIds")).isFalse();
        assertThat(dashboardSql.get("ignoredFilterIds")).isEmpty();
        assertThat(chartSql.get("params")).isEqualTo(JSON.readTree("[{\"index\": 1, \"type\": \"INTEGER\", \"value\": \"500\"}]"));
        assertThat(dashboardSql.get("params")).isEqualTo(JSON.readTree("""
                [{"index": 1, "type": "INTEGER", "value": "500"}, {"index": 2, "type": "STRING", "value": "east"}]"""));
    }

    /**
     * The data has the expected values on every level; the SQL shown is the SQL logged for the data request, and each
     * statement, run on its own, returns the rows of the level it is labelled with.
     *
     * @return the response to {@code sql}
     */
    private JsonNode assertDataAndSql(DatabaseKind kind, ApiClient client, HttpRequest.Builder data, HttpRequest.Builder sql,
            Map<String, List<List<String>>> expected, CapturedOutput output) throws Exception {
        HttpResponse<String> dataResponse = client.send(data);
        JsonNode result = ok(dataResponse);
        assertThat(strings(result.get("columns"), "key")).containsExactly("d0", "d1", "s0", "m0", "m1");
        assertThat(result.get("truncated").asBoolean()).isFalse();
        assertThat(result.get("limit").asInt()).isEqualTo(50);
        Map<String, List<List<String>>> actual = new LinkedHashMap<>();
        for (JsonNode total : result.get("totals")) {
            assertThat(total.get("truncated").asBoolean()).isFalse();
            actual.put(level(total), rows(total.get("rows")));
            if (actual.size() == 1) {
                actual.put("cells", rows(result.get("rows")));
            }
        }
        assertThat(actual).containsExactlyEntriesOf(expected);

        HttpResponse<String> sqlResponse = client.send(sql);
        JsonNode generated = ok(sqlResponse);
        assertThat(generated.get("datasourceType").asString()).isEqualTo(kind.name());
        assertThat(generated.get("limit").asInt()).isEqualTo(50);
        assertThat(generated.get("additionalStatements").valueStream().map(PivotEndpointsIT::level))
                .containsExactlyElementsOf(expected.keySet().stream().filter(level -> !level.equals("cells")).toList());
        String extra = String.join(",", strings(generated.get("additionalStatements"), "sqlSha256"));
        String logged = " sqlLength=" + generated.get("sql").asString().length() + " sqlSha256="
                + generated.get("sqlSha256").asString() + " statementCount=6 extraSqlSha256=" + extra;
        assertThat(queryLog(output, dataResponse)).startsWith("query.executed ").endsWith(logged);
        assertThat(queryLog(output, sqlResponse)).startsWith("query.sql_viewed ").endsWith(logged);

        assertStatement(kind, generated, 3, 50, expected.get("cells"), generated.get("params"));
        for (JsonNode statement : generated.get("additionalStatements")) {
            assertThat(statement.propertyNames()).containsExactlyInAnyOrder("rowDimensionCount", "bySeries", "sql", "params",
                    "limit", "sqlSha256");
            int dimensions = statement.get("rowDimensionCount").asInt() + (statement.get("bySeries").asBoolean() ? 1 : 0);
            assertStatement(kind, statement, dimensions, level(statement).equals("0/true") ? 100 : 50,
                    expected.get(level(statement)), generated.get("params"));
        }
        return generated;
    }

    private static void assertStatement(DatabaseKind kind, JsonNode statement, int dimensions, int limit,
            List<List<String>> expected, JsonNode params) throws SQLException {
        String sql = statement.get("sql").asString();
        assertThat(statement.get("params")).isEqualTo(params);
        assertThat(statement.get("sqlSha256").asString()).isEqualTo(QueryServiceTest.expectedSha256(sql));
        assertThat(statement.get("limit").asInt()).isEqualTo(limit);
        assertThat(sql).endsWith(" LIMIT " + (limit + 1));

        List<List<String>> rows = new ArrayList<>();
        try (Connection connection = PivotQueryIT.superuser(kind); PreparedStatement query = connection.prepareStatement(sql)) {
            for (JsonNode param : params) {
                String value = param.get("value").asString();
                int index = param.get("index").asInt();
                if (param.get("type").asString().equals("INTEGER")) {
                    query.setLong(index, Long.parseLong(value));
                } else {
                    query.setString(index, value);
                }
            }
            try (ResultSet result = query.executeQuery()) {
                // The rank of every dimension and, where the database sorts by a prefix, how many long texts it has: all
                // dimensions are texts here.
                int hidden = kind == DatabaseKind.POSTGRESQL ? dimensions : 2 * dimensions;
                assertThat(result.getMetaData().getColumnCount()).isEqualTo(dimensions + 2 + hidden);
                while (result.next()) {
                    List<String> row = new ArrayList<>();
                    for (int i = 1; i <= dimensions + 2; i++) {
                        row.add(result.getString(i));
                    }
                    rows.add(row);
                }
            }
        }
        assertThat(rows).isEqualTo(expected);
    }

    /** Only known after a query, so saving and viewing the SQL do not report it. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void tooManyColumnsFailTheDataButNotTheSql(DatabaseKind kind) throws Exception {
        DatasetFixture orders = tableDataset(kind, "sales_orders");
        Map<String, Object> spec = Map.of("specVersion", 1, "chartType", "PIVOT", "datasetId", orders.id(),
                "dimensions", List.of(Map.of("fieldId", orders.field("region"))),
                "series", List.of(Map.of("fieldId", orders.field("order_id"))),
                "measures", List.of(Map.of("fieldId", orders.field("amount"), "aggregation", "SUM")));
        Fixture pivot = dashboardWith(editor, orders, spec, false);

        for (HttpRequest.Builder data : List.of(post("/api/charts/preview", Map.of("spec", spec)),
                get(pivot.chartPath() + "/data"), post(pivot.dashboardPath() + "/data", Map.of()))) {
            HttpResponse<String> response = editor.send(data);
            assertError(response, 422, "PIVOT_TOO_MANY_COLUMNS");
            assertThat(JSON.readTree(response.body()).at("/details/maxColumns").asInt()).isEqualTo(200);
        }
        for (HttpRequest.Builder sql : sqlRequests(pivot)) {
            JsonNode columnTotals = ok(editor.send(sql)).get("additionalStatements").get(0);
            assertThat(level(columnTotals)).isEqualTo("0/true");
            assertThat(columnTotals.get("limit").asInt()).isEqualTo(200);
        }
    }

    @Test
    void withoutTotalsTheListOfOtherStatementsIsEmptyNotMissing() throws Exception {
        DatasetFixture dataset = tableDataset(DatabaseKind.POSTGRESQL, "t438_sales");
        Map<String, Object> spec = Map.of("specVersion", 1, "chartType", "PIVOT", "datasetId", dataset.id(),
                "dimensions", List.of(Map.of("fieldId", dataset.field("region"))),
                "measures", List.of(Map.of("fieldId", dataset.field("amount"), "aggregation", "SUM")),
                "options", Map.of("showColumnTotals", false));

        assertThat(ok(editor.send(post("/api/charts/preview", Map.of("spec", spec)))).get("totals"))
                .isEqualTo(JSON.readTree("[]"));
        assertThat(ok(editor.send(post("/api/charts/preview/sql", Map.of("spec", spec)))).get("additionalStatements"))
                .isEqualTo(JSON.readTree("[]"));
    }

    // ---- the columns as the contract writes them (openapi.yaml ResultColumn, #458) ------------------------------------

    /** Only {@code fieldId} may be {@code null}; {@code aggregation} and {@code timeGrain} are missing instead. */
    @Test
    void columnsLeaveOutAMissingAggregationAndTimeGrainButKeepANullFieldId() throws Exception {
        HttpResponse<String> table = editor.send(get("/api/datasources/" + DATASOURCES.get(DatabaseKind.POSTGRESQL)
                + "/table-preview?schema=sample&table=t438_sales"));

        assertThat(ok(table).get("columns")).hasSize(5).allSatisfy(column -> {
            assertThat(column.propertyNames()).containsExactlyInAnyOrder("key", "kind", "fieldId", "label", "dataType");
            assertThat(column.get("fieldId").isNull()).isTrue();
        });

        DatasetFixture orders = tableDataset(DatabaseKind.POSTGRESQL, "sales_orders");
        Map<String, Object> spec = Map.of("specVersion", 1, "chartType", "PIVOT", "datasetId", orders.id(),
                "dimensions", List.of(Map.of("fieldId", orders.field("region"))),
                "series", List.of(Map.of("fieldId", orders.field("order_date"), "timeGrain", "YEAR")),
                "measures", List.of(Map.of("fieldId", orders.field("amount"), "aggregation", "SUM")));

        JsonNode columns = ok(editor.send(post("/api/charts/preview", Map.of("spec", spec)))).get("columns");

        assertThat(columns).isEqualTo(JSON.readTree("""
                [{"key": "d0", "kind": "DIMENSION", "fieldId": %d, "label": "region", "dataType": "STRING"},
                 {"key": "s0", "kind": "SERIES", "fieldId": %d, "label": "order_date", "dataType": "DATE",
                  "timeGrain": "YEAR"},
                 {"key": "m0", "kind": "MEASURE", "fieldId": %d, "label": "amount", "dataType": "DECIMAL",
                  "aggregation": "SUM"}]""".formatted(orders.field("region"), orders.field("order_date"),
                orders.field("amount"))));
    }

    // ---- who may do what (PRD §2.3) ----------------------------------------------------------------------------------

    @Test
    void savingAPivotTableNeedsAnEditorAndChangingItItsOwner() throws Exception {
        Fixture pivot = publicDashboardWith(editor, tableDataset(DatabaseKind.POSTGRESQL, "t438_sales"));
        Map<String, Object> create = Map.of("name", name(), "spec", pivot.spec());
        Map<String, Object> changed = new LinkedHashMap<>(pivot.spec());
        changed.put("options", Map.of("showSubtotals", false));
        HttpRequest.Builder update = json(pivot.chartPath()).PUT(body(Map.of("name", name(), "spec", changed, "version",
                ok(editor.send(get(pivot.chartPath()))).get("version").asLong())));
        ApiClient other = login(createUser("EDITOR"), USER_PASSWORD);

        assertError(new ApiClient(port).withCsrf().send(post("/api/charts", create)), 401, "UNAUTHENTICATED");
        assertError(viewer.send(post("/api/charts", create)), 403, "FORBIDDEN");
        assertError(viewer.send(post("/api/charts/preview", Map.of("spec", pivot.spec()))), 403, "FORBIDDEN");
        assertError(viewer.send(update), 403, "FORBIDDEN");
        assertError(other.send(update), 403, "FORBIDDEN");
        assertThat(ok(editor.send(get(pivot.chartPath()))).get("spec")).isEqualTo(asJson(pivot.spec()));

        assertThat(ok(editor.send(update)).get("spec")).isEqualTo(asJson(changed));
        assertThat(ok(viewer.send(get(pivot.chartPath() + "/data"))).get("totals")).hasSize(3);
    }

    @Test
    void theSqlNeedsAnEditorAndTheDataAnyUser() throws Exception {
        Fixture pivot = publicDashboardWith(editor, tableDataset(DatabaseKind.MARIADB, "t438_sales"));

        for (HttpRequest.Builder sql : sqlRequests(pivot)) {
            assertError(new ApiClient(port).withCsrf().send(sql), 401, "UNAUTHENTICATED");
            assertForbidden(viewer.send(sql), ROLE_MESSAGE);
        }
        for (HttpRequest.Builder sql : List.of(sqlRequests(pivot).getFirst(), sqlRequests(pivot).getLast())) {
            assertError(editor.sendRaw(sql), 403, "CSRF_INVALID");
        }
        assertThat(ok(viewer.send(get(pivot.chartPath() + "/data"))).get("totals")).hasSize(5);
        assertThat(ok(viewer.send(post(pivot.dashboardPath() + "/data", Map.of()))).get("totals")).hasSize(5);
    }

    /** No statement at all, no length, no fingerprint, no error of the SQL: not in the response and not in the log. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void anEditorSeesNoStatementOfASqlDatasetEvenWhenItNoLongerParses(DatabaseKind kind, CapturedOutput output)
            throws Exception {
        DatasetFixture dataset = sqlDataset(kind);
        // The EDITOR's own chart and dashboard: owning them does not help.
        Fixture pivot = dashboardWith(editor, dataset);
        ok(editor.send(get(pivot.chartPath() + "/data")));

        assertRefused(pivot, output);
        for (HttpRequest.Builder sql : sqlRequests(pivot)) {
            JsonNode generated = ok(admin.send(sql));
            assertThat(generated.get("sql").asString()).contains(LITERAL);
            assertThat(strings(generated.get("additionalStatements"), "sql")).hasSize(5)
                    .allSatisfy(statement -> assertThat(statement).contains(LITERAL));
        }
        for (Map.Entry<String, String> broken : Map.of("SELECT region FROM WHERE city = '" + LITERAL + "'", "SQL_PARSE_ERROR",
                "DELETE FROM t438_sales WHERE city = '" + LITERAL + "'", "SQL_NOT_ALLOWED").entrySet()) {
            // Past the API, which would refuse it: like a dataset saved under older SqlGuard rules.
            assertThat(jdbc.sql("UPDATE dataset SET sql_text = ? WHERE id = ?").params(broken.getKey(), dataset.id()).update())
                    .isEqualTo(1);
            assertRefused(pivot, output);
            for (HttpRequest.Builder sql : sqlRequests(pivot)) {
                assertError(admin.send(sql), 422, broken.getValue());
            }
        }
        assertThat(output.getAll()).doesNotContain(LITERAL);
    }

    private void assertRefused(Fixture pivot, CapturedOutput output) throws Exception {
        for (HttpRequest.Builder sql : sqlRequests(pivot)) {
            HttpResponse<String> response = editor.send(sql);
            assertForbidden(response, SQL_DATASET_MESSAGE);
            assertThat(queryLogs(output, response)).isEmpty();
            assertForbidden(viewer.send(sql), ROLE_MESSAGE);
        }
    }

    // ---- assertions ----------------------------------------------------------------------------------------------

    /** Exactly the 403 body, without {@code details}. */
    private static void assertForbidden(HttpResponse<String> response, String message) {
        assertError(response, 403, "FORBIDDEN");
        JsonNode body = JSON.readTree(response.body());
        assertThat(body.get("message").asString()).isEqualTo(message);
        assertThat(body.path("details").isMissingNode() || body.path("details").isNull()).as(response.body()).isTrue();
        assertThat(body.propertyNames()).isSubsetOf("code", "message", "details", "requestId");
    }

    private static void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(JSON.readTree(response.body()).get("code").asString()).as(response.body()).isEqualTo(code);
    }

    private static JsonNode ok(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    /** As it comes back over HTTP: {@code valueToTree} would keep the Java number types, which do not equal parsed ones. */
    private static JsonNode asJson(Object value) {
        return JSON.readTree(JSON.writeValueAsString(value));
    }

    private static List<String> queryLogs(CapturedOutput output, HttpResponse<String> response) {
        String requestId = response.headers().firstValue("X-Request-Id").orElseThrow();
        return output.getAll().lines().filter(line -> line.startsWith("{") && line.contains(requestId))
                .map(line -> JSON.readTree(line).path("message").asString())
                .filter(message -> message.startsWith("query.")).toList();
    }

    private static String queryLog(CapturedOutput output, HttpResponse<String> response) {
        List<String> logs = queryLogs(output, response);
        assertThat(logs).hasSize(1);
        return logs.getFirst();
    }

    private static String level(JsonNode level) {
        return level.get("rowDimensionCount").asInt() + "/" + level.get("bySeries").asBoolean();
    }

    private static List<List<String>> rows(JsonNode rows) {
        return rows.valueStream().map(row -> row.valueStream().map(value -> value.isNumber()
                ? value.decimalValue().stripTrailingZeros().toPlainString() : value.asString()).toList()).toList();
    }

    private static List<String> strings(JsonNode array, String property) {
        return array.valueStream().map(item -> item.get(property).asString()).collect(Collectors.toList());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, List<List<String>>> levels(Object... keysAndRows) {
        Map<String, List<List<String>>> levels = new LinkedHashMap<>();
        for (int i = 0; i < keysAndRows.length; i += 2) {
            levels.put((String) keysAndRows[i], (List<List<String>>) keysAndRows[i + 1]);
        }
        return levels;
    }

    // ---- fixtures ------------------------------------------------------------------------------------------------

    /** The three "view SQL" endpoints: preview, saved chart, dashboard. */
    private List<HttpRequest.Builder> sqlRequests(Fixture pivot) {
        return List.of(post("/api/charts/preview/sql", Map.of("spec", pivot.spec())), get(pivot.chartPath() + "/sql"),
                post(pivot.dashboardPath() + "/sql", Map.of()));
    }

    private Fixture dashboardWith(ApiClient owner, DatasetFixture dataset) throws Exception {
        return dashboardWith(owner, dataset, spec(dataset), false);
    }

    /** {@link #dashboardWith} for readers other than its owner and the ADMIN. */
    private Fixture publicDashboardWith(ApiClient owner, DatasetFixture dataset) throws Exception {
        return dashboardWith(owner, dataset, spec(dataset), true);
    }

    private static Map<String, Object> spec(DatasetFixture dataset) {
        return Map.of("specVersion", 1, "chartType", "PIVOT", "datasetId", dataset.id(),
                "dimensions", List.of(Map.of("fieldId", dataset.field("region")), Map.of("fieldId", dataset.field("city"))),
                "series", List.of(Map.of("fieldId", dataset.field("channel"))),
                "measures", List.of(Map.of("fieldId", dataset.field("amount"), "aggregation", "SUM"),
                        Map.of("fieldId", dataset.field("customer"), "aggregation", "COUNT_DISTINCT")),
                "filters", List.of(Map.of("fieldId", dataset.field("amount"), "operator", "LT", "values", List.of(500))),
                "sorts", List.of(Map.of("fieldId", dataset.field("city"), "direction", "ASC")), "limit", 50);
    }

    private Fixture dashboardWith(ApiClient owner, DatasetFixture dataset, Map<String, Object> spec, boolean open)
            throws Exception {
        JsonNode createdChart = created(owner.send(post("/api/charts", Map.of("name", name(), "spec", spec))));
        long chart = (open ? publicChart(owner, createdChart) : createdChart).get("id").asLong();
        JsonNode dashboard = created(owner.send(post("/api/dashboards", Map.of("name", name(),
                "layout", List.of(Map.of("chartId", chart, "x", 0, "y", 0, "w", 6, "h", 4)),
                "filters", List.of(Map.of("id", "region", "name", "region", "type", "SELECT", "datasetId", dataset.id(),
                        "fieldId", dataset.field("region"), "excludedChartIds", List.of()))))));
        return new Fixture(chart, (open ? publicDashboard(owner, dashboard) : dashboard).get("id").asLong(), spec);
    }

    private DatasetFixture tableDataset(DatabaseKind kind, String table) throws Exception {
        return fixture(created(admin.send(post("/api/datasets", Map.of("name", name(), "datasourceId", DATASOURCES.get(kind),
                "schema", "sample", "table", table)))));
    }

    private DatasetFixture sqlDataset(DatabaseKind kind) throws Exception {
        return fixture(created(admin.send(post("/api/datasets/sql", Map.of("name", name(), "datasourceId",
                DATASOURCES.get(kind), "sql", "SELECT region, city, channel, amount, customer FROM "
                        // JSqlParser takes a bare sample for a keyword.
                        + (kind == DatabaseKind.POSTGRESQL ? "\"sample\".t438_sales" : "`sample`.t438_sales")
                        + " WHERE city <> '" + LITERAL + "'")))));
    }

    private static DatasetFixture fixture(JsonNode dataset) {
        Map<String, Long> fields = new LinkedHashMap<>();
        dataset.get("fields").forEach(f -> fields.put(f.get("columnName").asString(), f.get("id").asLong()));
        return new DatasetFixture(dataset.get("id").asLong(), fields);
    }

    private static JsonNode created(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return JSON.readTree(response.body());
    }

    private static String name() {
        return "t438-" + SEQUENCE.incrementAndGet();
    }

    private long saveDatasource(DatabaseKind kind) {
        var spec = PivotSqlIT.reader(kind);
        return jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'UTC', 'READ_ONLY', now(),
                        (SELECT id FROM app_user WHERE username = ?), now(), now())
                RETURNING id""")
                .params(name(), kind.name(), spec.host(), spec.port(), spec.database(), spec.username(),
                        cipher.encrypt(spec.password()), TestcontainersConfig.ADMIN_USERNAME)
                .query(Long.class).single();
    }

    private String createUser(String role) {
        String username = "u438_" + role.toLowerCase() + "_" + SEQUENCE.incrementAndGet();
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
        return json(path).POST(body(body));
    }

    private HttpRequest.Builder json(String path) {
        return new ApiClient(port).request(path).header("Content-Type", "application/json");
    }

    private static HttpRequest.BodyPublisher body(Object body) {
        return HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body));
    }
}
