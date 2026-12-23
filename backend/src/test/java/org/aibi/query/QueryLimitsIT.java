package org.aibi.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.TestcontainersConfig;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.security.Role;
import org.aibi.common.type.DataType;
import org.aibi.datasource.metadata.MetadataSyncService;
import org.aibi.datasource.pool.DatasourcePoolRegistry;
import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.Condition;
import org.aibi.query.ir.Projection;
import org.aibi.query.ir.QueryIr;
import org.aibi.query.ir.SortKey;
import org.aibi.query.ir.Source;
import org.aibi.query.request.ChartQuery;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.result.QueryResult;
import org.aibi.query.spec.ChartSpecErrorReason;
import org.aibi.query.spec.SpecError;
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
 * Row limits and timeouts as configured (PRD US-25, US-26, US-14): the {@code BI_*} variables reach the pipeline
 * through application.yml; previewing the slow view through {@code GET /api/datasources/{id}/table-preview} gives 504
 * after the configured 2 seconds with the statement canceled on the server; a full pool gives 503. PG and MySQL each
 * (US-15).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "BI_QUERY_TIMEOUT_SECONDS=2", "BI_QUERY_MAX_ROWS=500", "BI_POOL_MAX_SIZE=1",
        "BI_POOL_CONNECTION_TIMEOUT_MS=500"})
@Import(TestcontainersConfig.class)
class QueryLimitsIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    enum Db {
        PG, MYSQL
    }

    static Long pg;
    static Long mysql;

    @LocalServerPort
    int port;

    @Autowired
    QueryService queries;

    @Autowired
    QueryProperties properties;

    @Autowired
    DatasourcePoolRegistry pools;

    @Autowired
    MetadataSyncService sync;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    CredentialCipher cipher;

    ApiClient admin;

    @BeforeEach
    void setUp() throws Exception {
        admin = login();
        if (pg == null) {
            pg = save("t140-pg", "POSTGRESQL", SamplePg.host(), SamplePg.port(), SamplePg.DATABASE, SamplePg.READER,
                    SamplePg.READER_PASSWORD);
            mysql = save("t140-mysql", "MYSQL", SampleMysql.host(), SampleMysql.port(), SampleMysql.DATABASE,
                    SampleMysql.READER, SampleMysql.READER_PASSWORD);
            // The table preview takes its tables from the synced metadata (#139).
            sync.sync(pg);
            sync.sync(mysql);
        }
    }

    long save(String name, String type, String host, int port, String database, String username, String password) {
        return jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'UTC', 'READ_ONLY', now(),
                        (SELECT id FROM app_user WHERE username = ?), now(), now())
                RETURNING id""")
                .params(name, type, host, port, database, username, cipher.encrypt(password),
                        TestcontainersConfig.ADMIN_USERNAME)
                .query(Long.class).single();
    }

    static long id(Db db) {
        return db == Db.PG ? pg : mysql;
    }

    // ---- configuration (架构 §4.1) -----------------------------------------------------------------

    @Test
    void theVariablesReachTheQuerySettings() {
        assertThat(properties.timeout()).isEqualTo(Duration.ofSeconds(2));
        assertThat(properties.maxRows()).isEqualTo(500);
    }

    // ---- row limits (US-25) ------------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(Db.class)
    void aLimitAboveTheConfiguredMaximumDoesNotReachTheDatabase(Db db) {
        QueryIr tooMany = new QueryIr(id(db), new Source.Table("sample", "sales_orders"),
                new Projection.Detail(List.of(ColumnRef.of("order_id", DataType.INTEGER))), Condition.none(), List.of(),
                501);
        QueryIr atMost = new QueryIr(id(db), tooMany.source(), tooMany.projection(), Condition.none(), List.of(), 500);
        QueryContext ctx = new QueryContext(1, Role.EDITOR, QueryEntry.CHART_DATA);

        assertThatThrownBy(() -> queries.run(tooMany, ctx)).isInstanceOf(IllegalStateException.class);
        QueryResult result = queries.run(atMost, ctx);
        assertThat(result.rowCount()).isEqualTo(500);
        assertThat(result.truncated()).isTrue();
        assertThat(result.limit()).isEqualTo(500);
    }

    /** A value the driver cannot read in the row after the limit does not matter; within the limit it does. */
    @Test
    void theRowAfterTheLimitIsOnlyCounted() throws SQLException {
        String table = "t461_zero_date";
        SampleMysql.asSuperuser("DROP TABLE IF EXISTS sample." + table,
                "CREATE TABLE sample." + table + " (id int, day date)", "SET sql_mode = ''",
                "INSERT INTO sample." + table + " VALUES (1, '2026-01-01'), (2, '2026-01-02'), (3, '0000-00-00')");
        try {
            QueryContext ctx = new QueryContext(1, Role.EDITOR, QueryEntry.CHART_DATA);
            QueryIr two = zeroDates(table, 2);

            QueryResult result = queries.run(two, ctx);

            assertThat(result.rows()).containsExactly(List.of(1L, LocalDate.of(2026, 1, 1)), List.of(2L, LocalDate.of(2026, 1, 2)));
            assertThat(result.truncated()).isTrue();
            assertThatThrownBy(() -> queries.run(zeroDates(table, 3), ctx)).isInstanceOf(ApiException.class);
        } finally {
            SampleMysql.asSuperuser("DROP TABLE sample." + table);
        }
    }

    static QueryIr zeroDates(String table, int limit) {
        return new QueryIr(mysql, new Source.Table("sample", table), new Projection.Detail(List.of(
                ColumnRef.of("id", DataType.INTEGER), ColumnRef.of("day", DataType.DATE))), Condition.none(),
                List.of(SortKey.asc(0)), limit);
    }

    // ---- timeout (US-26) ---------------------------------------------------------------------------

    /**
     * PRD US-26: with {@code BI_QUERY_TIMEOUT_SECONDS=2}, previewing the slow view returns 504 after about 2
     * seconds, and the statement no longer runs on the server. The statement must be seen running first, so the
     * last assertion cannot pass because the probe misses it.
     */
    @ParameterizedTest
    @EnumSource(Db.class)
    void previewingTheSlowViewTimesOutAfterTheConfiguredSecondsAndIsCanceledOnTheServer(Db db) throws Exception {
        // Warm the pool, so connecting does not count towards the 2 seconds.
        assertThat(admin.send(get(previewPath(id(db), "regions"))).statusCode()).isEqualTo(200);

        long started = System.nanoTime();
        CompletableFuture<HttpResponse<String>> outcome = CompletableFuture.supplyAsync(() -> {
            try {
                return admin.send(get(previewPath(id(db), "slow_view")));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        assertThat(waitUntilRunning(db, Duration.ofSeconds(2))).as("slow view seen running").isTrue();
        HttpResponse<String> response = outcome.get(10, TimeUnit.SECONDS);
        Duration took = Duration.ofNanos(System.nanoTime() - started);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(504);
        JsonNode body = JSON.readTree(response.body());
        assertThat(body.get("code").asString()).isEqualTo("QUERY_TIMEOUT");
        assertThat(body.get("message").asString()).isEqualTo("查询超时（2 秒），请缩小范围");
        assertThat(body.at("/details/timeoutSeconds").asInt()).isEqualTo(2);
        // About 2 seconds: not the 5 of the view, nor the client-side backstop of 2 + 2.
        assertThat(took).isBetween(Duration.ofMillis(1900), Duration.ofMillis(3500));
        assertThat(running(db)).isZero();
    }

    /** PRD US-26 & US-32: building a dataset on the slow view and previewing it also times out and cancels on server. */
    @ParameterizedTest
    @EnumSource(Db.class)
    void previewingASlowViewDatasetTimesOutAndCancelsOnTheServer(Db db) throws Exception {
        assertThat(admin.send(get(previewPath(id(db), "regions"))).statusCode()).isEqualTo(200);
        HttpResponse<String> created = admin.send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/api/datasets"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of(
                        "name", "slow-" + db + "-" + SEQUENCE.incrementAndGet(),
                        "datasourceId", id(db), "schema", "sample", "table", "slow_view")))));
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        long datasetId = JSON.readTree(created.body()).get("id").asLong();

        long started = System.nanoTime();
        CompletableFuture<HttpResponse<String>> outcome = CompletableFuture.supplyAsync(() -> {
            try {
                return admin.send(get("/api/datasets/" + datasetId + "/preview"));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        assertThat(waitUntilRunning(db, Duration.ofSeconds(2))).as("slow view dataset seen running").isTrue();
        HttpResponse<String> response = outcome.get(10, TimeUnit.SECONDS);
        Duration took = Duration.ofNanos(System.nanoTime() - started);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(504);
        JsonNode body = JSON.readTree(response.body());
        assertThat(body.get("code").asString()).isEqualTo("QUERY_TIMEOUT");
        assertThat(body.get("message").asString()).isEqualTo("查询超时（2 秒），请缩小范围");
        assertThat(body.at("/details/timeoutSeconds").asInt()).isEqualTo(2);
        assertThat(took).isBetween(Duration.ofMillis(1900), Duration.ofMillis(3500));
        assertThat(running(db)).isZero();
    }

    // ---- pool wait (US-14, US-26) ------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(Db.class)
    void noFreeConnectionWithinTheWaitIsQueryBusy(Db db) throws Exception {
        try (Connection held = pools.borrow(id(db))) {
            long started = System.nanoTime();
            HttpResponse<String> response = admin.send(get(previewPath(id(db), "regions")));

            assertThat(response.statusCode()).as(response.body()).isEqualTo(503);
            JsonNode body = JSON.readTree(response.body());
            assertThat(body.get("code").asString()).isEqualTo("QUERY_BUSY");
            assertThat(body.get("message").asString()).isEqualTo("数据源繁忙，请稍后再试");
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThanOrEqualTo(Duration.ofMillis(450));
            assertThat(held.isClosed()).isFalse();
        }
        // The connection is back: the next preview runs.
        assertThat(admin.send(get(previewPath(id(db), "regions"))).statusCode()).isEqualTo(200);
    }

    // ---- saved chart limit vs lowered BI_QUERY_MAX_ROWS (issue #142 comment) -----------------------

    @Test
    void savedChartDataAboveConfiguredMaxRowsReturns422ChartSpecInvalidNot500() throws Exception {
        HttpResponse<String> created = admin.send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/api/datasets"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of(
                        "name", "t142-limit-check-" + SEQUENCE.incrementAndGet(),
                        "datasourceId", pg, "schema", "sample", "table", "sales_orders")))));
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        JsonNode ds = JSON.readTree(created.body());
        long datasetId = ds.get("id").asLong();
        long regionId = -1;
        long amountId = -1;
        for (JsonNode f : ds.get("fields")) {
            if (f.get("columnName").asString().equals("region")) {
                regionId = f.get("id").asLong();
            } else if (f.get("columnName").asString().equals("amount")) {
                amountId = f.get("id").asLong();
            }
        }
        assertThat(regionId).isPositive();
        assertThat(amountId).isPositive();

        // BI_QUERY_MAX_ROWS=500 in this test context; a saved chart with limit=600 must fail R11 with 422.
        JsonNode savedSpec = JSON.readTree("""
                {"specVersion": 1, "datasetId": %d, "chartType": "BAR",
                 "dimensions": [{"fieldId": %d}],
                 "measures": [{"fieldId": %d, "aggregation": "SUM"}],
                 "limit": 600}
                """.formatted(datasetId, regionId, amountId));

        assertThatThrownBy(() -> queries.run(ChartQuery.data(savedSpec),
                new QueryContext(1, Role.VIEWER, QueryEntry.CHART_DATA)))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.CHART_SPEC_INVALID);
                    assertThat(e.code().status().value()).isEqualTo(422);
                    assertThat(e.details()).isEqualTo(new SpecError("limit", ChartSpecErrorReason.LIMIT_EXCEEDED));
                });
    }

    // ---- helpers -----------------------------------------------------------------------------------

    boolean waitUntilRunning(Db db, Duration within) throws SQLException, InterruptedException {
        long deadline = System.nanoTime() + within.toNanos();
        while (System.nanoTime() < deadline) {
            if (running(db) > 0) {
                return true;
            }
            Thread.sleep(50);
        }
        return false;
    }

    /** Statements on the slow view other than this probe, seen by the superuser. */
    static long running(Db db) throws SQLException {
        String probe = db == Db.PG
                ? "SELECT count(*) FROM pg_stat_activity WHERE state = 'active' AND pid <> pg_backend_pid()"
                        + " AND query LIKE '%slow_view%'"
                : "SELECT count(*) FROM information_schema.PROCESSLIST WHERE COMMAND = 'Query' AND ID <> CONNECTION_ID()"
                        + " AND INFO LIKE '%slow_view%'";
        try (Connection c = db == Db.PG ? SamplePg.raw(SamplePg.SUPERUSER, SamplePg.SUPERUSER_PASSWORD)
                : SampleMysql.raw(SampleMysql.SUPERUSER, SampleMysql.SUPERUSER_PASSWORD);
                Statement s = c.createStatement(); ResultSet rs = s.executeQuery(probe)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    static String previewPath(long id, String table) {
        return "/api/datasources/" + id + "/table-preview?schema=sample&table=" + table;
    }

    private HttpRequest.Builder get(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET();
    }

    /** Signs in as the initial admin, from its own client IP (rate limit). */
    private ApiClient login() throws Exception {
        ApiClient client = new ApiClient(port).withCsrf();
        int n = SEQUENCE.incrementAndGet();
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/api/auth/login"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of(
                        "username", TestcontainersConfig.ADMIN_USERNAME, "password", TestcontainersConfig.ADMIN_PASSWORD))))
                .header("X-Forwarded-For", "198.23." + (n / 250 % 250) + "." + (n % 250 + 1)));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        client.withCsrf();
        return client;
    }
}
