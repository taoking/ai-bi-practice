package org.aibi.query;

import static org.aibi.query.CrossDbAssert.Mode.EXACT;
import static org.aibi.query.CrossDbAssert.Mode.NUMERIC;
import static org.aibi.query.CrossDbAssert.Mode.RELATIVE;
import static org.aibi.query.CrossDbAssert.row;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.aibi.TestcontainersConfig;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.security.Role;
import org.aibi.common.type.DataType;
import org.aibi.datasource.metadata.MetadataSyncService;
import org.aibi.query.request.ChartQuery;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.ColumnKind;
import org.aibi.query.result.GeneratedSql;
import org.aibi.query.result.QueryResult;
import org.aibi.query.result.ResultColumn;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.spec.ChartSpecErrorReason;
import org.aibi.query.spec.SpecError;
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

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * End-to-end spec entry integration test (#142, PRD US-20, US-21, US-40, US-52):
 * runs four shared specs from {@code docs/03-设计/spec-samples/valid/} ({@code bar-region-amount},
 * {@code table-aggregate}, {@code kpi-target}, {@code line-month-series}) mapped onto real {@code sample.sales_orders}
 * datasets in {@code sample-pg} and {@code sample-mysql}, verifying cross-DB equivalence ({@link CrossDbAssert}) and
 * agreement with {@code sample-data/expected/expected.json}.
 *
 * <p>Fixture-to-{@code sales_orders} field mapping (all 5 referenced columns match by name and type):
 * {@code 101 → region (STRING)}, {@code 102 → order_date (DATE)}, {@code 104 → amount (DECIMAL)},
 * {@code 105 → quantity (INTEGER)}, {@code 106 → is_paid (BOOLEAN)}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfig.class)
@ExtendWith(OutputCaptureExtension.class)
class ChartSpecQueryIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Path SAMPLES_DIR = Path.of("..", "docs", "03-设计", "spec-samples");
    private static final Map<Long, String> FIXTURE_COLUMNS = loadFixtureColumns();

    record DatasetFixture(long datasetId, Map<String, Long> fieldIdByColumn) {
    }

    static DatasetFixture pgDataset;
    static DatasetFixture mysqlDataset;
    static long adminId;

    @LocalServerPort
    int port;

    @Autowired
    QueryService queries;

    @Autowired
    MetadataSyncService sync;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    CredentialCipher cipher;

    @BeforeEach
    void setUp() throws Exception {
        if (pgDataset == null) {
            adminId = jdbc.sql("SELECT id FROM app_user WHERE username = ?")
                    .param(TestcontainersConfig.ADMIN_USERNAME).query(Long.class).single();
            long pgDs = saveDatasource("t142-pg", "POSTGRESQL", SamplePg.host(), SamplePg.port(), SamplePg.DATABASE,
                    SamplePg.READER, SamplePg.READER_PASSWORD);
            long mysqlDs = saveDatasource("t142-mysql", "MYSQL", SampleMysql.host(), SampleMysql.port(),
                    SampleMysql.DATABASE, SampleMysql.READER, SampleMysql.READER_PASSWORD);
            sync.sync(pgDs);
            sync.sync(mysqlDs);
            ApiClient admin = loginAdmin();
            pgDataset = createSalesOrdersDataset(admin, "t142-sales-pg", pgDs);
            mysqlDataset = createSalesOrdersDataset(admin, "t142-sales-mysql", mysqlDs);
        }
    }

    private long saveDatasource(String name, String type, String host, int port, String database, String username,
            String password) {
        return jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'UTC', 'READ_ONLY', now(), ?, now(), now())
                RETURNING id""")
                .params(name, type, host, port, database, username, cipher.encrypt(password), adminId)
                .query(Long.class).single();
    }

    private ApiClient loginAdmin() throws Exception {
        ApiClient client = new ApiClient(port).withCsrf();
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/api/auth/login"))
                .header("Content-Type", "application/json")
                .header("X-Forwarded-For", "198.24.142.1")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of(
                        "username", TestcontainersConfig.ADMIN_USERNAME,
                        "password", TestcontainersConfig.ADMIN_PASSWORD)))));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return client.withCsrf();
    }

    private DatasetFixture createSalesOrdersDataset(ApiClient admin, String name, long datasourceId) throws Exception {
        HttpResponse<String> response = admin.send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/api/datasets"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of(
                        "name", name, "datasourceId", datasourceId, "schema", "sample", "table", "sales_orders")))));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        JsonNode ds = JSON.readTree(response.body());
        Map<String, Long> byColumn = new HashMap<>();
        for (JsonNode f : ds.get("fields")) {
            byColumn.put(f.get("columnName").asString(), f.get("id").asLong());
        }
        return new DatasetFixture(ds.get("id").asLong(), Map.copyOf(byColumn));
    }

    private static Map<Long, String> loadFixtureColumns() {
        JsonNode root = JSON.readTree(SAMPLES_DIR.resolve("dataset-fixture.json").toFile());
        Map<Long, String> map = new HashMap<>();
        for (JsonNode field : root.get("datasets").get(0).get("fields")) {
            map.put(field.get("id").asLong(), field.get("columnName").asString());
        }
        return Map.copyOf(map);
    }

    /** Loads a valid sample spec and rewrites {@code datasetId} and every {@code fieldId} to {@code target}. */
    private static JsonNode loadMappedSpec(String fileName, DatasetFixture target) {
        JsonNode sample = JSON.readTree(SAMPLES_DIR.resolve("valid").resolve(fileName).toFile());
        return remapIds(sample.get("spec").deepCopy(), target);
    }

    private static JsonNode remapIds(JsonNode node, DatasetFixture target) {
        if (node instanceof ObjectNode obj) {
            if (obj.has("datasetId")) {
                obj.put("datasetId", target.datasetId());
            }
            if (obj.has("fieldId")) {
                long fixtureId = obj.get("fieldId").asLong();
                String column = FIXTURE_COLUMNS.get(fixtureId);
                Long mapped = target.fieldIdByColumn().get(column);
                assertThat(mapped).as("sales_orders column for fixture field %d (%s)", fixtureId, column).isNotNull();
                obj.put("fieldId", mapped);
            }
            obj.properties().forEach(entry -> remapIds(entry.getValue(), target));
        } else if (node instanceof ArrayNode arr) {
            for (JsonNode child : arr) {
                remapIds(child, target);
            }
        }
        return node;
    }

    private QueryResult runPreview(DatasetFixture target, String fileName) {
        return queries.run(ChartQuery.preview(loadMappedSpec(fileName, target)),
                new QueryContext(adminId, Role.EDITOR, QueryEntry.CHART_PREVIEW));
    }

    private QueryResult runData(DatasetFixture target, String fileName) {
        return queries.run(ChartQuery.data(loadMappedSpec(fileName, target)),
                new QueryContext(adminId, Role.VIEWER, QueryEntry.CHART_DATA));
    }

    // ---- 1. valid/bar-region-amount.json vs sales_orders.by_region ------------------------------

    @Test
    void barRegionAmountMatchesAcrossDatabasesAndExpectedJson() {
        QueryResult pg = runPreview(pgDataset, "bar-region-amount.json");
        QueryResult mysql = runData(mysqlDataset, "bar-region-amount.json");

        assertThat(pg.columns()).containsExactly(
                new ResultColumn("d0", ColumnKind.DIMENSION, pgDataset.fieldIdByColumn().get("region"), "region",
                        DataType.STRING, null, null),
                new ResultColumn("m0", ColumnKind.MEASURE, pgDataset.fieldIdByColumn().get("amount"), "amount",
                        DataType.DECIMAL, Aggregation.SUM, null));

        // Default sort for BAR without temporal dimension is first measure DESC.
        List<List<Object>> expected = new ArrayList<>();
        SampleExpected.salesOrders().get("by_region").forEach(g -> expected.add(
                row(g.get("region").asString(), SampleExpected.decimal(g.get("amount")))));
        expected.sort(Comparator.comparing((List<Object> r) -> (BigDecimal) r.get(1)).reversed());

        List<CrossDbAssert.Mode> modes = List.of(EXACT, NUMERIC);
        CrossDbAssert.assertSameRowsInOrder("bar-region-amount: PG vs MySQL", pg.rows(), mysql.rows(), modes);
        CrossDbAssert.assertSameRowsInOrder("bar-region-amount: PG vs expected.json (by_region)", expected, pg.rows(), modes);
        CrossDbAssert.assertSameRowsInOrder("bar-region-amount: MySQL vs expected.json (by_region)", expected, mysql.rows(), modes);
    }

    // ---- 2. valid/table-aggregate.json vs sales_orders.by_region --------------------------------

    @Test
    void tableAggregateMatchesAcrossDatabasesAndExpectedJson() {
        QueryResult pg = runPreview(pgDataset, "table-aggregate.json");
        QueryResult mysql = runData(mysqlDataset, "table-aggregate.json");

        assertThat(pg.columns()).containsExactly(
                new ResultColumn("d0", ColumnKind.DIMENSION, pgDataset.fieldIdByColumn().get("region"), "region",
                        DataType.STRING, null, null),
                new ResultColumn("m0", ColumnKind.MEASURE, pgDataset.fieldIdByColumn().get("amount"), "amount",
                        DataType.DECIMAL, Aggregation.SUM, null),
                new ResultColumn("m1", ColumnKind.MEASURE, pgDataset.fieldIdByColumn().get("quantity"), "quantity",
                        DataType.DECIMAL, Aggregation.AVG, null));

        List<List<Object>> expected = new ArrayList<>();
        SampleExpected.salesOrders().get("by_region").forEach(g -> expected.add(row(
                g.get("region").asString(),
                SampleExpected.decimal(g.get("amount")),
                SampleExpected.decimal(g.get("avg_quantity")))));
        expected.sort(Comparator.comparing((List<Object> r) -> (BigDecimal) r.get(1)).reversed());

        List<CrossDbAssert.Mode> modes = List.of(EXACT, NUMERIC, RELATIVE);
        CrossDbAssert.assertSameRowsInOrder("table-aggregate: PG vs MySQL", pg.rows(), mysql.rows(), modes);
        CrossDbAssert.assertSameRowsInOrder("table-aggregate: PG vs expected.json (by_region)", expected, pg.rows(), modes);
        CrossDbAssert.assertSameRowsInOrder("table-aggregate: MySQL vs expected.json (by_region)", expected, mysql.rows(), modes);
    }

    // ---- 3. valid/kpi-target.json vs sales_orders.filters[name=is_paid_true] --------------------

    @Test
    void kpiTargetMatchesAcrossDatabasesAndExpectedJson() {
        QueryResult pg = runPreview(pgDataset, "kpi-target.json");
        QueryResult mysql = runData(mysqlDataset, "kpi-target.json");

        assertThat(pg.limit()).isEqualTo(1);
        assertThat(pg.columns()).containsExactly(
                new ResultColumn("m0", ColumnKind.MEASURE, pgDataset.fieldIdByColumn().get("amount"), "amount",
                        DataType.DECIMAL, Aggregation.SUM, null));

        BigDecimal expectedAmount = SampleExpected.decimal(SampleExpected.filter("is_paid_true").get("amount"));
        List<List<Object>> expected = List.of(row(expectedAmount));
        List<CrossDbAssert.Mode> modes = List.of(NUMERIC);

        CrossDbAssert.assertSameRows("kpi-target: PG vs MySQL", pg.rows(), mysql.rows(), 0, modes);
        CrossDbAssert.assertSameRows("kpi-target: PG vs expected.json (filters.is_paid_true)", expected, pg.rows(), 0, modes);
        CrossDbAssert.assertSameRows("kpi-target: MySQL vs expected.json (filters.is_paid_true)", expected, mysql.rows(), 0, modes);
    }

    // ---- 4. valid/line-month-series.json vs sales_orders.by_month -------------------------------

    @Test
    void lineMonthSeriesMatchesAcrossDatabasesAndSumsToExpectedByMonth() {
        QueryResult pg = runPreview(pgDataset, "line-month-series.json");
        QueryResult mysql = runData(mysqlDataset, "line-month-series.json");

        assertThat(pg.columns()).containsExactly(
                new ResultColumn("d0", ColumnKind.DIMENSION, pgDataset.fieldIdByColumn().get("order_date"), "order_date",
                        DataType.DATE, null, TimeGrain.MONTH),
                new ResultColumn("s0", ColumnKind.SERIES, pgDataset.fieldIdByColumn().get("region"), "region",
                        DataType.STRING, null, null),
                new ResultColumn("m0", ColumnKind.MEASURE, pgDataset.fieldIdByColumn().get("amount"), "amount",
                        DataType.DECIMAL, Aggregation.SUM, null));

        // 2026-01 to 2026-03 across 5 regions = 15 rows, ordered by month ASC.
        assertThat(pg.rows()).hasSize(15);
        List<CrossDbAssert.Mode> modes = List.of(EXACT, EXACT, NUMERIC);
        CrossDbAssert.assertSameRows("line-month-series: PG vs MySQL", pg.rows(), mysql.rows(), 2, modes);
        assertThat(pg.rows().stream().map(r -> (LocalDate) r.get(0)).toList()).isSorted();
        assertThat(mysql.rows().stream().map(r -> (LocalDate) r.get(0)).toList()).isSorted();

        // Summing across regions per month matches expected.json sales_orders.by_month for 2026-01..2026-03.
        Map<String, BigDecimal> pgMonthTotals = new LinkedHashMap<>();
        for (List<Object> r : pg.rows()) {
            pgMonthTotals.merge(((LocalDate) r.get(0)).toString(), (BigDecimal) r.get(2), BigDecimal::add);
        }
        Map<String, BigDecimal> expectedMonthTotals = new LinkedHashMap<>();
        SampleExpected.salesOrders().get("by_month").forEach(m -> {
            String month = m.get("month").asString();
            if (month.compareTo("2026-01-01") >= 0 && month.compareTo("2026-03-01") <= 0) {
                expectedMonthTotals.put(month, SampleExpected.decimal(m.get("amount")));
            }
        });
        assertThat(pgMonthTotals.keySet()).containsExactly("2026-01-01", "2026-02-01", "2026-03-01");
        for (String month : expectedMonthTotals.keySet()) {
            assertThat(pgMonthTotals.get(month)).as("month %s total vs by_month", month)
                    .isEqualByComparingTo(expectedMonthTotals.get(month));
        }
    }

    // ---- 5. valid/pie-region.json vs sales_orders.by_region (PRD US-46, #182) -------------------

    @Test
    void pieRegionMatchesAcrossDatabasesAndExpectedJson() {
        QueryResult pg = runPreview(pgDataset, "pie-region.json");
        QueryResult mysql = runData(mysqlDataset, "pie-region.json");

        assertThat(pg.limit()).isEqualTo(50);
        assertThat(pg.truncated()).isFalse();
        assertThat(pg.columns()).containsExactly(
                new ResultColumn("d0", ColumnKind.DIMENSION, pgDataset.fieldIdByColumn().get("region"), "region",
                        DataType.STRING, null, null),
                new ResultColumn("m0", ColumnKind.MEASURE, pgDataset.fieldIdByColumn().get("quantity"), "quantity",
                        DataType.INTEGER, Aggregation.SUM, null));

        // Default sort for PIE is measure DESC (openapi.yaml ChartSpec).
        List<List<Object>> expected = new ArrayList<>();
        SampleExpected.salesOrders().get("by_region").forEach(g -> expected.add(
                row(g.get("region").asString(), g.get("quantity").asLong())));
        expected.sort(Comparator.comparing((List<Object> r) -> (Long) r.get(1)).reversed());

        List<CrossDbAssert.Mode> modes = List.of(EXACT, EXACT);
        CrossDbAssert.assertSameRowsInOrder("pie-region: PG vs MySQL", pg.rows(), mysql.rows(), modes);
        CrossDbAssert.assertSameRowsInOrder("pie-region: PG vs expected.json (by_region)", expected, pg.rows(), modes);
        CrossDbAssert.assertSameRowsInOrder("pie-region: MySQL vs expected.json (by_region)", expected, mysql.rows(), modes);
    }

    // ---- US-94: generate SQL without executing it ------------------------------------------------

    @Test
    void generatedSqlHasTheFingerprintOfTheExecutedQueryAndNeedsNoReachableDatasource(CapturedOutput output) {
        for (DatasetFixture target : List.of(pgDataset, mysqlDataset)) {
            ChartQuery request = ChartQuery.preview(loadMappedSpec("line-month-series.json", target));
            QueryContext ctx = new QueryContext(adminId, Role.EDITOR, QueryEntry.CHART_PREVIEW);

            GeneratedSql generated = queries.generateSql(request, ctx);
            assertThat(output.getAll()).contains("query.sql_viewed").doesNotContain(generated.sql());
            queries.run(request, ctx);
            assertThat(output.getAll().lines().filter(l -> l.contains("query.executed")
                    && l.contains("datasetId=" + target.datasetId())
                    && l.contains("sqlSha256=" + generated.sqlSha256()))).hasSize(1);

            // A datasource nobody can connect to: running fails, generating gives the same statement.
            String type = generated.datasourceType().name();
            long dead = jdbc.sql("""
                    INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext,
                                            timezone, privilege_level, privilege_checked_at, owner_id, created_at,
                                            updated_at)
                    VALUES (?, ?, '127.0.0.1', 1, 'none', 'none', ?, 'UTC', 'READ_ONLY', now(), ?, now(), now())
                    RETURNING id""")
                    .params("t370-dead-" + type, type, cipher.encrypt("none"), adminId).query(Long.class).single();
            long original = jdbc.sql("SELECT datasource_id FROM dataset WHERE id = ?").param(target.datasetId())
                    .query(Long.class).single();
            try {
                jdbc.sql("UPDATE dataset SET datasource_id = ? WHERE id = ?").params(dead, target.datasetId()).update();
                assertThat(queries.generateSql(request, ctx)).isEqualTo(generated);
                assertThatThrownBy(() -> queries.run(request, ctx)).isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.DATASOURCE_UNAVAILABLE));
            } finally {
                jdbc.sql("UPDATE dataset SET datasource_id = ? WHERE id = ?").params(original, target.datasetId())
                        .update();
                jdbc.sql("DELETE FROM datasource WHERE id = ?").param(dead).update();
            }
        }
    }

    // ---- US-21 security: unknown or injected field never enters SQL -----------------------------

    @Test
    void nonexistentAndInjectedFieldIdsReturn422WithoutExecutingSql(CapturedOutput output) {
        JsonNode injected = JSON.readTree("""
                {"specVersion": 1, "datasetId": %d, "chartType": "BAR",
                 "dimensions": [{"fieldId": "1;DROP"}],
                 "measures": [{"fieldId": %d, "aggregation": "SUM"}]}
                """.formatted(pgDataset.datasetId(), pgDataset.fieldIdByColumn().get("amount")));

        assertThatThrownBy(() -> queries.run(ChartQuery.preview(injected),
                new QueryContext(adminId, Role.EDITOR, QueryEntry.CHART_PREVIEW)))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.CHART_SPEC_INVALID);
                    assertThat(e.details()).isEqualTo(
                            new SpecError("dimensions[0].fieldId", ChartSpecErrorReason.INVALID_STRUCTURE));
                });

        JsonNode unknownField = JSON.readTree("""
                {"specVersion": 1, "datasetId": %d, "chartType": "BAR",
                 "dimensions": [{"fieldId": 999999}],
                 "measures": [{"fieldId": %d, "aggregation": "SUM"}]}
                """.formatted(pgDataset.datasetId(), pgDataset.fieldIdByColumn().get("amount")));

        assertThatThrownBy(() -> queries.run(ChartQuery.preview(unknownField),
                new QueryContext(adminId, Role.EDITOR, QueryEntry.CHART_PREVIEW)))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.CHART_SPEC_INVALID);
                    assertThat(e.details()).isEqualTo(
                            new SpecError("dimensions[0].fieldId", ChartSpecErrorReason.FIELD_NOT_FOUND));
                });

        assertThat(output.getAll()).doesNotContain("1;DROP", "999999", "query.executed", "query.failed");
    }
}
