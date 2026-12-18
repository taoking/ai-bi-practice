package org.aibi.datasource.metadata;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.net.ServerSocket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.TestcontainersConfig;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.common.type.DataType;
import org.aibi.datasource.api.DatasourceCatalog;
import org.aibi.datasource.api.DatasourceHandle;
import org.aibi.datasource.api.SourceMetadata;
import org.aibi.support.ApiClient;
import org.aibi.support.MutableClock;
import org.aibi.support.SampleMysql;
import org.aibi.support.SamplePg;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Metadata sync and the table tree (PRD US-16, US-10 last item, §2.3, §2.7; 数据模型 §3.3-§3.5, §4; 架构 §2.7.4;
 * openapi {@code syncDatasourceMetadata}, {@code listSourceTables}, {@code listSourceColumns}) against the sample PG
 * and MySQL of US-18, with postgres:18.7 as the metadata database.
 *
 * <p>{@link SourceMetadataReader} is a spy so tests can hold a sync in the middle (latches) or make it fail;
 * {@link MetadataSyncExecutor} is a spy so the background sync after a create can be observed; the clock is a
 * {@link MutableClock} so a running round can be made stale (数据模型 §3.3 必测场景). Most datasources are inserted
 * directly, as {@code POST /api/datasources} would store them, so no background sync interferes.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfig.class, MetadataSyncIT.ClockConfig.class})
class MetadataSyncIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String USER_PASSWORD = "Pass-word-1";
    private static final Duration WAIT = Duration.ofSeconds(60);

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    PasswordEncoder passwords;

    @Autowired
    CredentialCipher cipher;

    @Autowired
    MutableClock clock;

    @Autowired
    MetadataSyncService service;

    @Autowired
    MetadataSyncProperties properties;

    @Autowired
    DatasourceCatalog catalog;

    @Autowired
    SourceMetadata sourceMetadata;

    @MockitoSpyBean
    SourceMetadataReader reader;

    @MockitoSpyBean
    MetadataSyncExecutor executor;

    ApiClient admin;

    @BeforeEach
    void admin() throws Exception {
        admin = login(TestcontainersConfig.ADMIN_USERNAME, TestcontainersConfig.ADMIN_PASSWORD);
    }

    // ---- migration (数据模型 §3.3-§3.5, §7) --------------------------------------------------------

    @Test
    void v3CreatesTheSyncTablesWithTheirConstraintNames() {
        List<String> tables = jdbc.sql("""
                SELECT table_name FROM information_schema.tables
                 WHERE table_schema = 'public' AND table_name IN ('datasource_sync', 'source_table', 'source_column')
                 ORDER BY table_name""").query(String.class).list();
        List<String> constraints = jdbc.sql("""
                SELECT conname FROM pg_constraint
                 WHERE conrelid IN ('datasource_sync'::regclass, 'source_table'::regclass, 'source_column'::regclass)
                   AND contype <> 'n'
                 ORDER BY conname""").query(String.class).list();
        List<String> indexes = jdbc.sql("SELECT indexname FROM pg_indexes WHERE tablename = 'source_table' ORDER BY 1")
                .query(String.class).list();

        assertThat(tables).containsExactly("datasource_sync", "source_column", "source_table");
        assertThat(constraints).containsExactlyInAnyOrder("pk_datasource_sync", "fk_datasource_sync_datasource_id",
                "ck_datasource_sync_status", "pk_source_table", "fk_source_table_datasource_id",
                "ck_source_table_type", "uq_source_table_name", "pk_source_column", "fk_source_column_table_id",
                "ck_source_column_data_type", "uq_source_column_name");
        assertThat(indexes).contains("ix_source_table_name_lower");
    }

    @Test
    void defaultsAre120SecondsAnd5000Tables() {
        assertThat(properties.timeoutSeconds()).isEqualTo(120);
        assertThat(properties.maxTables()).isEqualTo(5000);
        assertThat(properties.staleSeconds()).isEqualTo(150);
    }

    // ---- sync against the samples: matches the init scripts (US-16 last item) ---------------------

    @Test
    void syncOfSamplePgMatchesTheInitScript() throws Exception {
        long id = savePg();

        JsonNode sync = ok(admin.send(post("/api/datasources/" + id + "/sync")));

        SampleScripts.Schema script = SampleScripts.postgres();
        assertThat(sync.get("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(sync.get("tableCount").asInt()).isEqualTo(script.relationNames().size()).isEqualTo(5);
        assertThat(sync.get("columnCount").asInt()).isEqualTo(SampleScripts.expectedColumnCount());
        assertThat(sync.get("truncated").asBoolean()).isFalse();
        assertThat(sync.has("errorMessage")).isFalse();
        assertThat(sync.get("startedAt").asString()).endsWith("Z");
        assertThat(sync.get("finishedAt").asString()).isEqualTo(sync.get("lastSucceededAt").asString());

        JsonNode tables = ok(admin.send(get("/api/datasources/" + id + "/tables")));
        assertThat(tables.get("total").asInt()).isEqualTo(5);
        assertThat(tables.get("truncated").asBoolean()).isFalse();
        assertThat(texts(tables.get("items"), "schema")).containsOnly("sample");
        assertThat(texts(tables.get("items"), "name")).containsExactlyElementsOf(script.relationNames());
        assertThat(typeOf(tables, "slow_view")).isEqualTo("VIEW");
        assertThat(typeOf(tables, "sales_orders")).isEqualTo("TABLE");

        assertColumnsMatchScript(id, "sample", "sales_orders", script);
        assertColumnsMatchScript(id, "sample", "products", script);
        JsonNode orders = ok(admin.send(get(columnsPath(id, "sample", "sales_orders"))));
        assertThat(column(orders, "paid_at").get("dbType").asString()).isEqualTo("timestamp with time zone");
        assertThat(column(orders, "amount").get("dbType").asString()).isEqualTo("numeric(12,2)");
        assertThat(column(orders, "备注 note").get("dbType").asString()).isEqualTo("character varying(200)");
        assertThat(tzAware(id, "sales_orders", "paid_at")).isTrue();
        assertThat(tzAware(id, "sales_orders", "order_time")).isFalse();
    }

    @Test
    void syncOfSampleMysqlMatchesTheInitScript() throws Exception {
        long id = saveMysql();

        JsonNode sync = ok(admin.send(post("/api/datasources/" + id + "/sync")));

        SampleScripts.Schema script = SampleScripts.mysql();
        assertThat(sync.get("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(sync.get("tableCount").asInt()).isEqualTo(script.relationNames().size()).isEqualTo(5);
        assertThat(sync.get("columnCount").asInt()).isEqualTo(SampleScripts.expectedColumnCount());
        assertThat(sync.get("truncated").asBoolean()).isFalse();

        JsonNode tables = ok(admin.send(get("/api/datasources/" + id + "/tables")));
        // MySQL: the schema is the configured database (数据模型 §3.4).
        assertThat(texts(tables.get("items"), "schema")).containsOnly(SampleMysql.DATABASE);
        assertThat(texts(tables.get("items"), "name")).containsExactlyElementsOf(script.relationNames());
        assertThat(typeOf(tables, "slow_view")).isEqualTo("VIEW");

        assertColumnsMatchScript(id, SampleMysql.DATABASE, "sales_orders", script);
        assertColumnsMatchScript(id, SampleMysql.DATABASE, "products", script);
        JsonNode orders = ok(admin.send(get(columnsPath(id, SampleMysql.DATABASE, "sales_orders"))));
        // BOOLEAN is stored as tinyint(1) and keeps its display width in COLUMN_TYPE (数据模型 §8, #139).
        assertThat(column(orders, "is_paid").get("dbType").asString()).isEqualTo("tinyint(1)");
        assertThat(column(orders, "is_paid").get("dataType").asString()).isEqualTo("BOOLEAN");
        assertThat(tzAware(id, "sales_orders", "paid_at")).isTrue();
    }

    /**
     * 数据模型 §8: on MySQL 8.4.13 {@code COLUMN_TYPE} keeps the width of a signed {@code tinyint(1)} only; unsigned
     * loses it. So the {@code tinyint(1)} rule of §4.2 holds and needs no JDBC fallback.
     */
    @Test
    void mysqlTinyint1KeepsItsDisplayWidth() throws Exception {
        long id = saveMysql();
        SampleMysql.asSuperuser("CREATE TABLE sample.t139_types (a tinyint(1), b tinyint(1) unsigned, c tinyint(4), "
                + "d boolean, e bit(1), f bit(8), g tinyint(1) zerofill, h int(11))");
        try {
            ok(admin.send(post("/api/datasources/" + id + "/sync")));

            JsonNode columns = ok(admin.send(get(columnsPath(id, SampleMysql.DATABASE, "t139_types"))));
            Map<String, String> declared = new LinkedHashMap<>();
            Map<String, String> mapped = new LinkedHashMap<>();
            columns.forEach(c -> {
                declared.put(c.get("name").asString(), c.get("dbType").asString());
                mapped.put(c.get("name").asString(), c.get("dataType").asString());
            });
            assertThat(declared).containsExactly(Map.entry("a", "tinyint(1)"), Map.entry("b", "tinyint unsigned"),
                    Map.entry("c", "tinyint"), Map.entry("d", "tinyint(1)"), Map.entry("e", "bit(1)"),
                    Map.entry("f", "bit(8)"), Map.entry("g", "tinyint(1) unsigned zerofill"), Map.entry("h", "int"));
            assertThat(mapped).containsExactly(Map.entry("a", "BOOLEAN"), Map.entry("b", "INTEGER"),
                    Map.entry("c", "INTEGER"), Map.entry("d", "BOOLEAN"), Map.entry("e", "BOOLEAN"),
                    Map.entry("f", "UNKNOWN"), Map.entry("g", "INTEGER"), Map.entry("h", "INTEGER"));
        } finally {
            SampleMysql.asSuperuser("DROP TABLE IF EXISTS sample.t139_types");
        }
    }

    // ---- PRD §2.7: no version / updatedAt change ------------------------------------------------

    @Test
    void syncChangesNeitherVersionNorUpdatedAt() throws Exception {
        long id = savePg();
        Map<String, Object> before = datasourceRow(id);

        clock.advance(Duration.ofMinutes(5));
        JsonNode sync = ok(admin.send(post("/api/datasources/" + id + "/sync")));

        assertThat(sync.get("status").asString()).isEqualTo("SUCCEEDED");
        Map<String, Object> after = datasourceRow(id);
        assertThat(after.get("version")).isEqualTo(before.get("version"));
        assertThat(after.get("updated_at")).isEqualTo(before.get("updated_at"));
        assertThat(after).isEqualTo(before);
        JsonNode detail = ok(admin.send(get("/api/datasources/" + id)));
        assertThat(detail.get("version").asLong()).isEqualTo((Long) before.get("version"));
        assertThat(detail.at("/sync/status").asString()).isEqualTo("SUCCEEDED");
        assertThat(detail.at("/sync/tableCount").asInt()).isEqualTo(5);
    }

    /**
     * US-10 last item, openapi {@code createDatasource} item 7, PRD §2.7: creating starts one sync in the background;
     * the create response does not wait for it, and renaming with the version from the create response right away
     * succeeds (no 409), while the sync is still running.
     */
    @Test
    void createStartsOneBackgroundSyncThatChangesNoVersion() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            entered.countDown();
            assertThat(release.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
            return invocation.callRealMethod();
        }).when(reader).read(any(), anyInt(), any());
        String name = uniqueName();

        HttpResponse<String> created = admin.send(post("/api/datasources", pgCreateBody(name)));

        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        JsonNode ds = JSON.readTree(created.body());
        long id = ds.get("id").asLong();
        assertThat(ds.get("version").asLong()).isZero();
        assertThat(ds.at("/sync/status").asString()).isEqualTo("NEVER");
        // The sync is now held inside the reader: the response came back without waiting for it.
        assertThat(entered.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
        assertThat(ok(admin.send(get("/api/datasources/" + id))).at("/sync/status").asString()).isEqualTo("RUNNING");

        Map<String, Object> rename = updateBody(id, ds.get("version").asLong(), name + "-改");
        JsonNode renamed = ok(admin.send(put("/api/datasources/" + id, rename)));
        assertThat(renamed.get("version").asLong()).isEqualTo(1);
        Object updatedAt = datasourceRow(id).get("updated_at");

        release.countDown();
        JsonNode done = awaitStatus(id, "SUCCEEDED");
        assertThat(done.at("/sync/tableCount").asInt()).isEqualTo(5);
        assertThat(done.get("version").asLong()).isEqualTo(1);
        assertThat(datasourceRow(id).get("updated_at")).isEqualTo(updatedAt);
        verify(executor, times(1)).submit(any());
        verify(reader, times(1)).read(any(), anyInt(), any());
    }

    /** US-10 / openapi {@code createDatasource}: a failed background sync is recorded in the sync state. */
    @Test
    void failedBackgroundSyncIsRecordedInTheState() throws Exception {
        doThrow(new SQLException("permission denied for schema sample password=hunter2", "42501"))
                .when(reader).read(any(), anyInt(), any());

        HttpResponse<String> created = admin.send(post("/api/datasources", pgCreateBody(uniqueName())));

        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        long id = JSON.readTree(created.body()).get("id").asLong();
        JsonNode ds = awaitStatus(id, "FAILED");
        String message = ds.at("/sync/errorMessage").asString();
        assertThat(message).startsWith("读取元数据失败（SQLSTATE 42501）：permission denied")
                .doesNotContain("hunter2");
        assertThat(ds.at("/sync/finishedAt").asString()).endsWith("Z");
        assertThat(ds.get("version").asLong()).isZero();
    }

    // ---- state and re-entry (US-16 item 3) ------------------------------------------------------

    @Test
    void neverSyncedIsNeverWithAnEmptyTree() throws Exception {
        long id = savePg();

        JsonNode detail = ok(admin.send(get("/api/datasources/" + id)));
        JsonNode tables = ok(admin.send(get("/api/datasources/" + id + "/tables")));

        assertThat(detail.at("/sync/status").asString()).isEqualTo("NEVER");
        assertThat(fieldNames(detail.get("sync"))).containsExactlyInAnyOrder("status", "truncated");
        assertThat(tables.get("items").size()).isZero();
        assertThat(tables.get("total").asInt()).isZero();
        assertThat(tables.get("truncated").asBoolean()).isFalse();
    }

    @Test
    void syncWhileOneIsRunningReturnsTheRunningStateWithoutStartingAnother() throws Exception {
        long id = savePg();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            entered.countDown();
            assertThat(release.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
            return invocation.callRealMethod();
        }).when(reader).read(any(), anyInt(), any());

        try (ExecutorService background = Executors.newSingleThreadExecutor()) {
            Future<HttpResponse<String>> first = background.submit(() -> admin.send(post("/api/datasources/" + id + "/sync")));
            assertThat(entered.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();

            JsonNode second = ok(admin.send(post("/api/datasources/" + id + "/sync")));

            assertThat(second.get("status").asString()).isEqualTo("RUNNING");
            assertThat(second.get("startedAt").asString()).endsWith("Z");
            assertThat(second.has("finishedAt")).isFalse();
            release.countDown();
            JsonNode result = ok(first.get(WAIT.toSeconds(), TimeUnit.SECONDS));
            assertThat(result.get("status").asString()).isEqualTo("SUCCEEDED");
        }
        verify(reader, times(1)).read(any(), anyInt(), any());
        assertThat(runId(id)).isEqualTo(1);
    }

    @Test
    void failureKeepsTheLastTablesAndCounts() throws Exception {
        long id = savePg();
        JsonNode first = ok(admin.send(post("/api/datasources/" + id + "/sync")));
        doThrow(new SQLTimeoutException("canceled")).when(reader).read(any(), anyInt(), any());
        clock.advance(Duration.ofMinutes(1));

        JsonNode failed = ok(admin.send(post("/api/datasources/" + id + "/sync")));

        assertThat(failed.get("status").asString()).isEqualTo("FAILED");
        assertThat(failed.get("errorMessage").asString()).isEqualTo("同步超时（120 秒），请稍后重试");
        assertThat(failed.get("tableCount").asInt()).isEqualTo(5);
        assertThat(failed.get("lastSucceededAt").asString()).isEqualTo(first.get("lastSucceededAt").asString());
        assertThat(failed.get("finishedAt").asString()).isNotEqualTo(first.get("finishedAt").asString());
        assertThat(ok(admin.send(get("/api/datasources/" + id + "/tables"))).get("total").asInt()).isEqualTo(5);
    }

    @Test
    void unreachableDatasourceFailsWithTheReason() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        long id = insertDatasource("POSTGRESQL", "localhost", closedPort, SamplePg.DATABASE, SamplePg.READER,
                cipher.encrypt(SamplePg.READER_PASSWORD));

        JsonNode failed = ok(admin.send(post("/api/datasources/" + id + "/sync")));

        assertThat(failed.get("status").asString()).isEqualTo("FAILED");
        assertThat(failed.get("errorMessage").asString()).isEqualTo("无法连接到数据源：主机不可达或端口被拒绝");
        assertThat(failed.has("tableCount")).isFalse();
    }

    /** openapi {@code syncDatasourceMetadata}: 500 {@code CREDENTIAL_DECRYPT_FAILED}, and the round is not left running. */
    @Test
    void undecryptablePasswordIs500AndRecordedAsFailed() throws Exception {
        long id = insertDatasource("POSTGRESQL", SamplePg.host(), SamplePg.port(), SamplePg.DATABASE, SamplePg.READER,
                CredentialCipher.fromBase64Key("ZmVkY2JhOTg3NjU0MzIxMGZlZGNiYTk4NzY1NDMyMTA=")
                        .encrypt(SamplePg.READER_PASSWORD));

        assertError(admin.send(post("/api/datasources/" + id + "/sync")), 500, "CREDENTIAL_DECRYPT_FAILED");

        JsonNode detail = ok(admin.send(get("/api/datasources/" + id)));
        assertThat(detail.at("/sync/status").asString()).isEqualTo("FAILED");
        assertThat(detail.at("/sync/errorMessage").asString()).contains("加密密钥");
    }

    /** US-16 item 5: deadline passed (the 120 s budget, here already used up) → FAILED with the timeout reason. */
    @Test
    void readerStopsOnceTheBudgetIsUsedUp() {
        long id = savePg();
        DatasourceHandle handle = catalog.find(id).orElseThrow();

        assertThatThrownBy(() -> reader.read(handle, 10, Deadline.after(Duration.ofNanos(1))))
                .isInstanceOf(SQLTimeoutException.class);
        assertThat(SyncFailures.of(new SQLTimeoutException("x"), handle, Duration.ofSeconds(120)))
                .isEqualTo("同步超时（120 秒），请稍后重试");
    }

    // ---- truncation (US-16 item 5) ---------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"POSTGRESQL", "MYSQL"})
    void moreTablesThanTheLimitAreCutOffInSchemaAndNameOrder(String kind) throws Exception {
        long id = "MYSQL".equals(kind) ? saveMysql() : savePg();
        DatasourceHandle handle = catalog.find(id).orElseThrow();

        MetadataSnapshot snapshot = reader.read(handle, 3, Deadline.after(Duration.ofSeconds(60)));

        assertThat(snapshot.truncated()).isTrue();
        assertThat(snapshot.tables()).extracting(MetadataSnapshot.Table::name)
                .containsExactly("feedback", "products", "regions");
        assertThat(snapshot.tables().get(1).columns()).hasSize(8);
        // The column statement cuts off at the same tables (MySQL: it reads no columns past them).
        assertThat(snapshot.tables()).allSatisfy(table -> assertThat(table.columns()).isNotEmpty());
        assertThat(reader.read(handle, 5, Deadline.after(Duration.ofSeconds(60))).truncated()).isFalse();
    }

    @Test
    void truncatedSyncIsMarkedInStateAndTree() throws Exception {
        long id = savePg();
        doAnswer(invocation -> {
            DatasourceHandle handle = invocation.getArgument(0);
            return reader.read(handle, 2, invocation.getArgument(2));
        }).doCallRealMethod().when(reader).read(any(), anyInt(), any());

        JsonNode sync = ok(admin.send(post("/api/datasources/" + id + "/sync")));

        assertThat(sync.get("truncated").asBoolean()).isTrue();
        assertThat(sync.get("tableCount").asInt()).isEqualTo(2);
        JsonNode tables = ok(admin.send(get("/api/datasources/" + id + "/tables")));
        assertThat(tables.get("truncated").asBoolean()).isTrue();
        assertThat(texts(tables.get("items"), "name")).containsExactly("feedback", "products");
    }

    // ---- re-sync adds and removes (US-16 item 6), PG catalog details (数据模型 §4.1) ----------------

    @Test
    void resyncAddsAndRemovesTablesAndColumns() throws Exception {
        long id = savePg();
        SamplePg.asSuperuser(
                "CREATE SCHEMA t139_scratch",
                "CREATE TYPE t139_scratch.mood AS ENUM ('ok', 'sad')",
                "CREATE DOMAIN t139_scratch.positive AS integer CHECK (VALUE > 0)",
                "CREATE DOMAIN t139_scratch.small_positive AS t139_scratch.positive CHECK (VALUE < 100)",
                "CREATE TABLE t139_scratch.\"Probe\" (id int8 NOT NULL, p t139_scratch.positive, "
                        + "sp t139_scratch.small_positive, m t139_scratch.mood, arr int4[], code char(3), "
                        + "doomed text, seen_at timestamptz)",
                "CREATE TABLE t139_scratch.gone (id int)",
                "CREATE MATERIALIZED VIEW t139_scratch.mv AS SELECT 1 AS one",
                "GRANT USAGE ON SCHEMA t139_scratch TO " + SamplePg.READER,
                "GRANT SELECT ON ALL TABLES IN SCHEMA t139_scratch TO " + SamplePg.READER);
        try {
            ok(admin.send(post("/api/datasources/" + id + "/sync")));

            assertThat(tableNames(id, "t139_scratch")).containsExactly("Probe", "gone", "mv");
            assertThat(typeOf(ok(admin.send(get("/api/datasources/" + id + "/tables?schema=t139_scratch"))), "mv"))
                    .isEqualTo("VIEW");
            Map<String, String> types = dataTypes(id, "t139_scratch", "Probe");
            assertThat(types).containsExactly(Map.entry("id", "INTEGER"), Map.entry("p", "INTEGER"),
                    Map.entry("sp", "INTEGER"), Map.entry("m", "UNKNOWN"), Map.entry("arr", "UNKNOWN"),
                    Map.entry("code", "STRING"), Map.entry("doomed", "STRING"), Map.entry("seen_at", "DATETIME"));
            JsonNode probe = ok(admin.send(get(columnsPath(id, "t139_scratch", "Probe"))));
            assertThat(column(probe, "id").get("nullable").asBoolean()).isFalse();
            assertThat(column(probe, "p").get("nullable").asBoolean()).isTrue();
            assertThat(column(probe, "sp").get("dbType").asString()).isEqualTo("t139_scratch.small_positive");
            assertThat(column(probe, "code").get("dbType").asString()).isEqualTo("character(3)");
            assertThat(column(probe, "arr").get("dbType").asString()).isEqualTo("integer[]");

            SamplePg.asSuperuser(
                    "DROP TABLE t139_scratch.gone",
                    "ALTER TABLE t139_scratch.\"Probe\" DROP COLUMN doomed",
                    "ALTER TABLE t139_scratch.\"Probe\" ADD COLUMN fresh date",
                    "CREATE VIEW t139_scratch.new_view AS SELECT id FROM t139_scratch.\"Probe\"",
                    "GRANT SELECT ON t139_scratch.new_view TO " + SamplePg.READER);
            clock.advance(Duration.ofSeconds(1));
            JsonNode again = ok(admin.send(post("/api/datasources/" + id + "/sync")));

            assertThat(again.get("tableCount").asInt()).isEqualTo(5 + 3);
            assertThat(tableNames(id, "t139_scratch")).containsExactly("Probe", "mv", "new_view");
            JsonNode probeAgain = ok(admin.send(get(columnsPath(id, "t139_scratch", "Probe"))));
            assertThat(texts(probeAgain, "name")).containsExactly("id", "p", "sp", "m", "arr", "code", "seen_at", "fresh");
            // attnum keeps the gap of the dropped column
            assertThat(column(probeAgain, "fresh").get("ordinal").asInt()).isEqualTo(9);
            assertError(admin.send(get(columnsPath(id, "t139_scratch", "gone"))), 404, "NOT_FOUND");
        } finally {
            SamplePg.asSuperuser("DROP SCHEMA IF EXISTS t139_scratch CASCADE");
        }
    }

    /**
     * PG lists only what the account can read (SELECT on the relation, USAGE on its schema) and a partitioned table
     * without its partitions. The schemas sort before {@code sample}, so the hidden relations would take places in
     * the first N if either statement missed the filter; with the limit, every table listed still has its columns.
     */
    @Test
    void pgListsOnlyReadableRelationsAndPartitionedParents() throws Exception {
        long id = savePg();
        String account = SamplePg.READER;
        SamplePg.asSuperuser(
                "CREATE SCHEMA a139_hidden",
                "CREATE TABLE a139_hidden.granted (id int)",
                "GRANT SELECT ON a139_hidden.granted TO " + account,
                "CREATE SCHEMA a139_scope",
                "GRANT USAGE ON SCHEMA a139_scope TO " + account,
                "CREATE TABLE a139_scope.events (id int, day date) PARTITION BY RANGE (day)",
                "CREATE TABLE a139_scope.events_2026 PARTITION OF a139_scope.events "
                        + "FOR VALUES FROM ('2026-01-01') TO ('2027-01-01')",
                "CREATE TABLE a139_scope.readable (id int, label text)",
                "CREATE TABLE a139_scope.secret (id int)",
                "CREATE VIEW a139_scope.secret_view AS SELECT 1 AS one",
                "CREATE MATERIALIZED VIEW a139_scope.secret_mv AS SELECT 1 AS one",
                // The partition is readable too: it is left out for being a partition, not for lack of privilege.
                "GRANT SELECT ON a139_scope.events, a139_scope.events_2026, a139_scope.readable TO " + account);
        try {
            DatasourceHandle handle = catalog.find(id).orElseThrow();
            MetadataSnapshot cut = reader.read(handle, 3, Deadline.after(Duration.ofSeconds(60)));
            assertThat(cut.truncated()).isTrue();
            assertThat(cut.tables()).extracting(MetadataSnapshot.Table::schema, MetadataSnapshot.Table::name)
                    .containsExactly(tuple("a139_scope", "events"), tuple("a139_scope", "readable"),
                            tuple("sample", "feedback"));
            assertThat(cut.tables()).allSatisfy(table -> assertThat(table.columns()).isNotEmpty());

            JsonNode sync = ok(admin.send(post("/api/datasources/" + id + "/sync")));

            assertThat(sync.get("tableCount").asInt()).isEqualTo(5 + 2);
            assertThat(tableNames(id, "a139_scope")).containsExactly("events", "readable");
            assertThat(tableNames(id, "a139_hidden")).isEmpty();
            assertThat(tableNames(id, null)).doesNotContain("granted", "events_2026", "secret", "secret_view",
                    "secret_mv");
            assertThat(typeOf(ok(admin.send(get("/api/datasources/" + id + "/tables?schema=a139_scope"))), "events"))
                    .isEqualTo("TABLE");
            assertThat(dataTypes(id, "a139_scope", "events"))
                    .containsExactly(Map.entry("id", "INTEGER"), Map.entry("day", "DATE"));
            assertNotFound(admin.send(get(columnsPath(id, "a139_scope", "secret"))), "TABLE");
            assertNotFound(admin.send(get(columnsPath(id, "a139_scope", "events_2026"))), "TABLE");
            assertNotFound(admin.send(get(columnsPath(id, "a139_hidden", "granted"))), "TABLE");
        } finally {
            SamplePg.asSuperuser("DROP SCHEMA IF EXISTS a139_hidden CASCADE", "DROP SCHEMA IF EXISTS a139_scope CASCADE");
        }
    }

    /**
     * The write-back transaction itself fails (here a duplicate table in the snapshot breaks
     * {@code uq_source_table_name}): rolled back, and the round is recorded as failed at once instead of staying
     * {@code RUNNING} until it goes stale. The tables of the last success stay.
     */
    @Test
    void failedWriteBackIsRecordedAsFailedAndKeepsTheLastTables() throws Exception {
        long id = savePg();
        ok(admin.send(post("/api/datasources/" + id + "/sync")));
        List<String> before = tableNames(id, null);
        MetadataSnapshot.Table twice = new MetadataSnapshot.Table("sample", "twice", TableType.TABLE,
                List.of(new MetadataSnapshot.Column("x", 1, "integer", DataType.INTEGER, false, true)));
        doAnswer(invocation -> new MetadataSnapshot(List.of(twice, twice), false))
                .doCallRealMethod().when(reader).read(any(), anyInt(), any());
        clock.advance(Duration.ofSeconds(1));

        assertError(admin.send(post("/api/datasources/" + id + "/sync")), 500, "INTERNAL_ERROR");

        DatasourceSync state = service.status(id);
        assertThat(state.status()).isEqualTo(SyncStatus.FAILED);
        assertThat(state.errorMessage()).isEqualTo(SyncFailures.INTERNAL);
        assertThat(state.finishedAt()).isEqualTo(clock.instant());
        assertThat(state.tableCount()).isEqualTo(5);
        assertThat(tableNames(id, null)).isEqualTo(before);
    }

    // ---- superseded rounds (数据模型 §3.3 必测场景) -------------------------------------------------

    enum LateOutcome { SUCCESS, FAILURE }

    /** A took round 1 and hangs; it goes stale; B takes round 2 and succeeds; A comes back late. B's result stays. */
    @ParameterizedTest
    @ValueSource(strings = {"SUCCESS", "FAILURE"})
    void lateOldRoundDoesNotOverwriteTheNewOne(LateOutcome outcome) throws Exception {
        long id = savePg();
        CountDownLatch aEntered = new CountDownLatch(1);
        CountDownLatch aRelease = new CountDownLatch(1);
        doAnswer(invocation -> {
            aEntered.countDown();
            assertThat(aRelease.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
            return lateResult(outcome);
        }).doCallRealMethod().when(reader).read(any(), anyInt(), any());

        try (ExecutorService background = Executors.newSingleThreadExecutor()) {
            Future<DatasourceSync> a = background.submit(() -> service.sync(id));
            assertThat(aEntered.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
            clock.advance(Duration.ofSeconds(properties.staleSeconds() + 1));

            // A stale RUNNING row reads as an interrupted sync (数据模型 §3.3).
            JsonNode stale = ok(admin.send(get("/api/datasources/" + id)));
            assertThat(stale.at("/sync/status").asString()).isEqualTo("FAILED");
            assertThat(stale.at("/sync/errorMessage").asString()).isEqualTo("同步中断");

            DatasourceSync b = service.sync(id);
            assertThat(b.status()).isEqualTo(SyncStatus.SUCCEEDED);
            assertThat(runId(id)).isEqualTo(2);

            aRelease.countDown();
            a.get(WAIT.toSeconds(), TimeUnit.SECONDS);
        }
        DatasourceSync state = service.status(id);
        assertThat(state.status()).isEqualTo(SyncStatus.SUCCEEDED);
        assertThat(state.errorMessage()).isNull();
        assertThat(state.tableCount()).isEqualTo(5);
        assertThat(runId(id)).isEqualTo(2);
        assertThat(tableNames(id, null)).doesNotContain("a_only").contains("sales_orders");
    }

    /** B (round 2) is still running when the stale A comes back: the state stays B's RUNNING, the tables unchanged. */
    @ParameterizedTest
    @ValueSource(strings = {"SUCCESS", "FAILURE"})
    void lateOldRoundWhileTheNewOneRunsChangesNothing(LateOutcome outcome) throws Exception {
        long id = savePg();
        ok(admin.send(post("/api/datasources/" + id + "/sync")));
        List<String> tablesBefore = tableNames(id, null);
        CountDownLatch aEntered = new CountDownLatch(1);
        CountDownLatch aRelease = new CountDownLatch(1);
        CountDownLatch bEntered = new CountDownLatch(1);
        CountDownLatch bRelease = new CountDownLatch(1);
        doAnswer(invocation -> {
            aEntered.countDown();
            assertThat(aRelease.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
            return lateResult(outcome);
        }).doAnswer(invocation -> {
            bEntered.countDown();
            assertThat(bRelease.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
            return invocation.callRealMethod();
        }).when(reader).read(any(), anyInt(), any());

        try (ExecutorService background = Executors.newFixedThreadPool(2)) {
            Future<DatasourceSync> a = background.submit(() -> service.sync(id));
            assertThat(aEntered.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
            clock.advance(Duration.ofSeconds(properties.staleSeconds() + 1));
            Future<DatasourceSync> b = background.submit(() -> service.sync(id));
            assertThat(bEntered.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();

            aRelease.countDown();
            a.get(WAIT.toSeconds(), TimeUnit.SECONDS);

            DatasourceSync during = service.status(id);
            assertThat(during.status()).isEqualTo(SyncStatus.RUNNING);
            assertThat(runId(id)).isEqualTo(3);
            assertThat(tableNames(id, null)).isEqualTo(tablesBefore);

            bRelease.countDown();
            assertThat(b.get(WAIT.toSeconds(), TimeUnit.SECONDS).status()).isEqualTo(SyncStatus.SUCCEEDED);
        }
        assertThat(runId(id)).isEqualTo(3);
    }

    // ---- table tree: search, schema filter, errors ------------------------------------------------

    @Test
    void tableSearchIsCaseInsensitiveContainsWithLiteralWildcards() throws Exception {
        long id = savePg();
        ok(admin.send(post("/api/datasources/" + id + "/sync")));

        assertThat(tableNames(id, null, "ORDER")).containsExactly("sales_orders");
        assertThat(tableNames(id, null, "  view ")).containsExactly("slow_view");
        // "_" is a literal underscore, not "any character": only names that contain one.
        assertThat(tableNames(id, null, "_")).containsExactly("sales_orders", "slow_view");
        assertThat(tableNames(id, null, "%")).isEmpty();
        assertThat(tableNames(id, "sample", null)).hasSize(5);
        assertThat(tableNames(id, "SAMPLE", null)).isEmpty();
        assertThat(tableNames(id, "nope", null)).isEmpty();
        JsonNode filtered = ok(admin.send(get("/api/datasources/" + id + "/tables?q=sales")));
        assertThat(filtered.get("total").asInt()).isEqualTo(1);
    }

    @Test
    void parameterErrors() throws Exception {
        long id = savePg();
        ok(admin.send(post("/api/datasources/" + id + "/sync")));

        assertError(admin.send(get("/api/datasources/" + id + "/tables?q=" + "x".repeat(65))), 400, "VALIDATION_FAILED");
        assertThat(ok(admin.send(get("/api/datasources/" + id + "/tables?q=" + "%20".repeat(3) + "x".repeat(64))))
                .get("total").asInt()).isZero();
        assertError(admin.send(get("/api/datasources/" + id + "/tables?schema=" + "s".repeat(256))), 400,
                "VALIDATION_FAILED");
        assertError(admin.send(get("/api/datasources/" + id + "/columns?schema=sample")), 400, "BAD_REQUEST");
        assertError(admin.send(get("/api/datasources/" + id + "/columns?table=regions")), 400, "BAD_REQUEST");
        ApiClient viewer = loginAs(createUser("VIEWER"));
        for (String invalid : List.of("", "t".repeat(256), "a\0b")) {
            assertError(admin.send(get(columnsPath(id, invalid, "regions"))), 400, "VALIDATION_FAILED");
            assertError(viewer.send(get(columnsPath(id, "sample", invalid))), 400, "VALIDATION_FAILED");
        }
        assertError(viewer.send(get(columnsPath(id, "sample", "😀".repeat(255)))), 403, "FORBIDDEN");
        assertError(admin.send(get("/api/datasources/abc/tables")), 400, "BAD_REQUEST");
    }

    @Test
    void existingTableWithNoColumnsReturnsAnEmptyArray() throws Exception {
        long id = savePg();
        insertSourceTable(id, "sample", "empty");
        JsonNode columns = ok(admin.send(get(columnsPath(id, "sample", "empty"))));
        assertThat(columns.isArray()).isTrue();
        assertThat(columns.size()).isZero();
    }

    @Test
    void missingDatasourceOrTableIs404() throws Exception {
        long id = savePg();
        ok(admin.send(post("/api/datasources/" + id + "/sync")));
        long missing = id + 100_000;

        assertNotFound(admin.send(post("/api/datasources/" + missing + "/sync")), "DATASOURCE");
        assertNotFound(admin.send(get("/api/datasources/" + missing + "/tables")), "DATASOURCE");
        assertNotFound(admin.send(get(columnsPath(missing, "sample", "regions"))), "DATASOURCE");
        assertNotFound(admin.send(get(columnsPath(id, "sample", "no_such_table"))), "TABLE");
        // exact match only: case and schema matter
        assertNotFound(admin.send(get(columnsPath(id, "sample", "Regions"))), "TABLE");
        assertNotFound(admin.send(get(columnsPath(id, "public", "regions"))), "TABLE");
    }

    @Test
    void deletingTheDatasourceRemovesItsMetadata() throws Exception {
        long id = savePg();
        ok(admin.send(post("/api/datasources/" + id + "/sync")));

        HttpResponse<String> deleted = admin.send(builder("/api/datasources/" + id).DELETE());

        assertThat(deleted.statusCode()).as(deleted.body()).isEqualTo(204);
        assertThat(jdbc.sql("SELECT count(*) FROM datasource_sync WHERE datasource_id = ?").param(id)
                .query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM source_table WHERE datasource_id = ?").param(id)
                .query(Long.class).single()).isZero();
    }

    @Test
    void listShowsTheSyncStateOfEachDatasource() throws Exception {
        long synced = savePg();
        long never = savePg();
        ok(admin.send(post("/api/datasources/" + synced + "/sync")));

        JsonNode page = ok(admin.send(get("/api/datasources?size=100&sort=createdAt,desc")));

        Map<Long, String> states = new LinkedHashMap<>();
        page.get("items").forEach(item -> states.put(item.get("id").asLong(), item.at("/sync/status").asString()));
        assertThat(states).containsEntry(synced, "SUCCEEDED").containsEntry(never, "NEVER");
    }

    // ---- roles (PRD §1, §2.3) --------------------------------------------------------------------

    /** Write endpoint, cases 1 and 5: no session (valid CSRF token) → 401, nothing changed. */
    @Test
    void syncNeedsASessionAndChangesNothing() throws Exception {
        long id = savePg();
        Snapshot before = snapshot(id);

        assertError(new ApiClient(port).withCsrf().send(post("/api/datasources/" + id + "/sync")), 401,
                "UNAUTHENTICATED");

        assertThat(snapshot(id)).isEqualTo(before);
        verify(reader, times(0)).read(any(), anyInt(), any());
    }

    /** Write endpoint, cases 2 and 5: EDITOR and VIEWER → 403, nothing changed (also an earlier sync's tables). */
    @ParameterizedTest
    @ValueSource(strings = {"EDITOR", "VIEWER"})
    void syncIsAdminOnlyAndChangesNothing(String role) throws Exception {
        long id = savePg();
        ok(admin.send(post("/api/datasources/" + id + "/sync")));
        Snapshot before = snapshot(id);
        ApiClient client = loginAs(createUser(role));
        clock.advance(Duration.ofMinutes(1));

        assertError(client.send(post("/api/datasources/" + id + "/sync")), 403, "FORBIDDEN");

        assertThat(snapshot(id)).isEqualTo(before);
        verify(reader, times(1)).read(any(), anyInt(), any());
    }

    @Test
    void syncWithoutCsrfTokenIs403() throws Exception {
        long id = savePg();
        HttpResponse<String> response = admin.send(post("/api/datasources/" + id + "/sync").header(ApiClient.CSRF_HEADER, "wrong"));

        assertError(response, 403, "CSRF_INVALID");
        assertThat(snapshot(id).sync()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/tables", "/columns?schema=sample&table=regions"})
    void treeNeedsASessionAndIsNotForViewers(String suffix) throws Exception {
        long id = savePg();
        ok(admin.send(post("/api/datasources/" + id + "/sync")));

        assertError(new ApiClient(port).send(get("/api/datasources/" + id + suffix)), 401, "UNAUTHENTICATED");
        assertError(loginAs(createUser("VIEWER")).send(get("/api/datasources/" + id + suffix)), 403, "FORBIDDEN");
        HttpResponse<String> editor = loginAs(createUser("EDITOR")).send(get("/api/datasources/" + id + suffix));
        assertThat(editor.statusCode()).as(editor.body()).isEqualTo(200);
    }

    @Test
    void editorSeesTheSameTreeAsAdmin() throws Exception {
        long id = savePg();
        ok(admin.send(post("/api/datasources/" + id + "/sync")));
        ApiClient editor = loginAs(createUser("EDITOR"));

        assertThat(ok(editor.send(get("/api/datasources/" + id + "/tables"))))
                .isEqualTo(ok(admin.send(get("/api/datasources/" + id + "/tables"))));
        assertThat(ok(editor.send(get(columnsPath(id, "sample", "regions")))))
                .isEqualTo(ok(admin.send(get(columnsPath(id, "sample", "regions")))));
    }

    // ---- helpers ---------------------------------------------------------------------------------

    /** What A returns when it comes back late: a table B never saw, or a failure. */
    private static MetadataSnapshot lateResult(LateOutcome outcome) throws SQLException {
        if (outcome == LateOutcome.FAILURE) {
            throw new SQLException("late failure", "XX000");
        }
        return new MetadataSnapshot(List.of(new MetadataSnapshot.Table("sample", "a_only", TableType.TABLE,
                List.of(new MetadataSnapshot.Column("x", 1, "integer", DataType.INTEGER, false, true)))), false);
    }

    private void assertColumnsMatchScript(long id, String schema, String table, SampleScripts.Schema script)
            throws Exception {
        JsonNode columns = ok(admin.send(get(columnsPath(id, schema, table))));
        List<SampleScripts.ScriptColumn> expected = script.tables().get(table);
        assertThat(texts(columns, "name")).containsExactlyElementsOf(
                expected.stream().map(SampleScripts.ScriptColumn::name).toList());
        assertThat(texts(columns, "dataType")).containsExactlyElementsOf(SampleScripts.systemTypes(table));
        List<Boolean> nullable = new ArrayList<>();
        List<Integer> ordinals = new ArrayList<>();
        columns.forEach(c -> {
            nullable.add(c.get("nullable").asBoolean());
            ordinals.add(c.get("ordinal").asInt());
        });
        assertThat(nullable).containsExactlyElementsOf(expected.stream().map(c -> !c.notNull()).toList());
        assertThat(ordinals).isSorted().first().isEqualTo(1);
    }

    private JsonNode awaitStatus(long id, String status) throws Exception {
        long end = System.nanoTime() + WAIT.toNanos();
        JsonNode detail;
        do {
            detail = ok(admin.send(get("/api/datasources/" + id)));
            if (status.equals(detail.at("/sync/status").asString())) {
                return detail;
            }
            Thread.sleep(100);
        } while (System.nanoTime() < end);
        throw new AssertionError("sync of " + id + " did not reach " + status + ": " + detail);
    }

    private List<String> tableNames(long id, String schema) throws Exception {
        return tableNames(id, schema, null);
    }

    private List<String> tableNames(long id, String schema, String q) throws Exception {
        StringBuilder path = new StringBuilder("/api/datasources/" + id + "/tables?x=1");
        if (schema != null) {
            path.append("&schema=").append(encode(schema));
        }
        if (q != null) {
            path.append("&q=").append(encode(q));
        }
        return texts(ok(admin.send(get(path.toString()))).get("items"), "name");
    }

    private Map<String, String> dataTypes(long id, String schema, String table) throws Exception {
        Map<String, String> types = new LinkedHashMap<>();
        ok(admin.send(get(columnsPath(id, schema, table))))
                .forEach(c -> types.put(c.get("name").asString(), c.get("dataType").asString()));
        return types;
    }

    private boolean tzAware(long datasourceId, String table, String column) {
        return jdbc.sql("""
                SELECT c.tz_aware FROM source_column c JOIN source_table t ON t.id = c.table_id
                 WHERE t.datasource_id = ? AND t.table_name = ? AND c.column_name = ?""")
                .params(datasourceId, table, column).query(Boolean.class).single();
    }

    private long runId(long datasourceId) {
        return jdbc.sql("SELECT run_id FROM datasource_sync WHERE datasource_id = ?").param(datasourceId)
                .query(Long.class).single();
    }

    // ---- SourceMetadata for the query module (#140) ----------------------------------------------------

    /**
     * One {@code LEFT JOIN} statement (PR #161 review): the columns in ordinal order, a table without columns is
     * found with none, and schema and name match exactly within the datasource.
     */
    @Test
    void sourceMetadataReadsATableWithItsColumnsInOneStatement() {
        long id = savePg();
        long other = savePg();
        long orders = insertSourceTable(id, "sample", "Orders");
        insertSourceColumn(orders, "created_at", 3, "DATETIME", true);
        insertSourceColumn(orders, "id", 1, "INTEGER", false);
        insertSourceColumn(orders, "payload", 2, "UNKNOWN", false);
        insertSourceTable(id, "sample", "empty");
        insertSourceTable(other, "sample", "Orders");

        assertThat(sourceMetadata.findTable(id, "sample", "Orders")).contains(new SourceMetadata.Table("sample",
                "Orders", List.of(new SourceMetadata.Column("id", 1, "text", DataType.INTEGER, false),
                        new SourceMetadata.Column("payload", 2, "text", DataType.UNKNOWN, false),
                        new SourceMetadata.Column("created_at", 3, "text", DataType.DATETIME, true))));
        assertThat(sourceMetadata.findTable(id, "sample", "empty"))
                .contains(new SourceMetadata.Table("sample", "empty", List.of()));
        assertThat(sourceMetadata.findTable(other, "sample", "Orders")).get()
                .satisfies(t -> assertThat(t.columns()).isEmpty());
        assertThat(sourceMetadata.findTable(id, "sample", "orders")).isEmpty();
        assertThat(sourceMetadata.findTable(id, "Sample", "Orders")).isEmpty();
        assertThat(sourceMetadata.findTable(id, "sample", "missing")).isEmpty();
    }

    private long insertSourceTable(long datasourceId, String schema, String table) {
        return jdbc.sql("""
                INSERT INTO source_table (datasource_id, schema_name, table_name, table_type)
                VALUES (?, ?, ?, 'TABLE') RETURNING id""")
                .params(datasourceId, schema, table).query(Long.class).single();
    }

    private void insertSourceColumn(long tableId, String name, int ordinal, String dataType, boolean tzAware) {
        jdbc.sql("""
                INSERT INTO source_column (table_id, column_name, ordinal_position, db_type, data_type, tz_aware, nullable)
                VALUES (?, ?, ?, 'text', ?, ?, true)""")
                .params(tableId, name, ordinal, dataType, tzAware).update();
    }

    /** Everything a sync could change for one datasource. */
    private record Snapshot(Map<String, Object> datasource, List<Map<String, Object>> sync,
            List<Map<String, Object>> tables, long columns) {
    }

    private Snapshot snapshot(long id) {
        return new Snapshot(datasourceRow(id),
                jdbc.sql("SELECT * FROM datasource_sync WHERE datasource_id = ?").param(id).query().listOfRows(),
                jdbc.sql("SELECT * FROM source_table WHERE datasource_id = ? ORDER BY id").param(id).query().listOfRows(),
                jdbc.sql("SELECT count(*) FROM source_column c JOIN source_table t ON t.id = c.table_id "
                        + "WHERE t.datasource_id = ?").param(id).query(Long.class).single());
    }

    private Map<String, Object> datasourceRow(long id) {
        return jdbc.sql("SELECT * FROM datasource WHERE id = ?").param(id).query().singleRow();
    }

    private long savePg() {
        return insertDatasource("POSTGRESQL", SamplePg.host(), SamplePg.port(), SamplePg.DATABASE, SamplePg.READER,
                cipher.encrypt(SamplePg.READER_PASSWORD));
    }

    private long saveMysql() {
        return insertDatasource("MYSQL", SampleMysql.host(), SampleMysql.port(), SampleMysql.DATABASE,
                SampleMysql.READER, cipher.encrypt(SampleMysql.READER_PASSWORD));
    }

    /** A saved datasource as {@code POST /api/datasources} would store it, without the background sync. */
    private long insertDatasource(String type, String host, int port, String database, String username,
            String ciphertext) {
        return jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'UTC', 'READ_ONLY', ?, (SELECT id FROM app_user WHERE username = ?), ?, ?)
                RETURNING id""")
                .params(uniqueName(), type, host, port, database, username, ciphertext, timestamp(),
                        TestcontainersConfig.ADMIN_USERNAME, timestamp(), timestamp())
                .query(Long.class).single();
    }

    private OffsetDateTime timestamp() {
        return clock.instant().atOffset(ZoneOffset.UTC);
    }

    private static Map<String, Object> pgCreateBody(String name) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("type", "POSTGRESQL");
        body.put("host", SamplePg.host());
        body.put("port", SamplePg.port());
        body.put("database", SamplePg.DATABASE);
        body.put("username", SamplePg.READER);
        body.put("password", SamplePg.READER_PASSWORD);
        body.put("timezone", "UTC");
        return body;
    }

    private Map<String, Object> updateBody(long id, long version, String name) {
        Map<String, Object> row = datasourceRow(id);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("type", row.get("type"));
        body.put("host", row.get("host"));
        body.put("port", row.get("port"));
        body.put("database", row.get("database_name"));
        body.put("username", row.get("username"));
        body.put("timezone", row.get("timezone"));
        body.put("version", version);
        return body;
    }

    private static String uniqueName() {
        return "同步-" + SEQUENCE.incrementAndGet() + "-" + System.nanoTime() % 100_000;
    }

    private static String columnsPath(long id, String schema, String table) {
        return "/api/datasources/" + id + "/columns?schema=" + encode(schema) + "&table=" + encode(table);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static JsonNode column(JsonNode columns, String name) {
        for (JsonNode column : columns) {
            if (column.get("name").asString().equals(name)) {
                return column;
            }
        }
        throw new AssertionError("no column " + name + " in " + columns);
    }

    private static String typeOf(JsonNode tables, String name) {
        for (JsonNode table : tables.get("items")) {
            if (table.get("name").asString().equals(name)) {
                return table.get("type").asString();
            }
        }
        throw new AssertionError("no table " + name + " in " + tables);
    }

    private static List<String> texts(JsonNode array, String field) {
        List<String> values = new ArrayList<>();
        array.forEach(node -> values.add(node.get(field).asString()));
        return values;
    }

    private static List<String> fieldNames(JsonNode node) {
        return node.propertyNames().stream().toList();
    }

    private static JsonNode ok(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private static void assertNotFound(HttpResponse<String> response, String resourceType) {
        assertError(response, 404, "NOT_FOUND");
        assertThat(JSON.readTree(response.body()).at("/details/resourceType").asString()).isEqualTo(resourceType);
    }

    private static void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        JsonNode json = JSON.readTree(response.body());
        assertThat(json.get("code").asString()).as(response.body()).isEqualTo(code);
        assertThat(json.get("message").asString()).isNotBlank();
        assertThat(json.get("requestId").asString()).isEqualTo(response.headers().firstValue("X-Request-Id").orElseThrow());
    }

    private long createUser(String role) {
        String username = "syncuser" + SEQUENCE.incrementAndGet();
        return jdbc.sql("""
                INSERT INTO app_user (username, display_name, role, enabled, password_hash, password_changed_at,
                                      created_at, updated_at)
                VALUES (?, ?, ?, true, ?, now(), now(), now()) RETURNING id""")
                .params(username, "名字 " + username, role, passwords.encode(USER_PASSWORD))
                .query(Long.class).single();
    }

    private ApiClient loginAs(long userId) throws Exception {
        String username = jdbc.sql("SELECT username FROM app_user WHERE id = ?").param(userId).query(String.class).single();
        return login(username, USER_PASSWORD);
    }

    /** Signs in and fetches the rotated CSRF token; each login comes from its own client IP (rate limit). */
    private ApiClient login(String username, String password) throws Exception {
        ApiClient client = new ApiClient(port).withCsrf();
        int n = SEQUENCE.incrementAndGet();
        HttpResponse<String> response = client.send(builder("/api/auth/login").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(
                        Map.of("username", username, "password", password))))
                .header("X-Forwarded-For", "198.21." + (n / 250 % 250) + "." + (n % 250 + 1)));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        client.withCsrf();
        return client;
    }

    private HttpRequest.Builder builder(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
    }

    private HttpRequest.Builder get(String path) {
        return builder(path).GET();
    }

    private HttpRequest.Builder post(String path) {
        return builder(path).POST(HttpRequest.BodyPublishers.noBody());
    }

    private HttpRequest.Builder post(String path, Map<String, ?> body) {
        return builder(path).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }

    private HttpRequest.Builder put(String path, Map<String, ?> body) {
        return builder(path).header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockConfig {

        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock(Instant.parse("2026-12-04T08:00:00Z"));
        }
    }
}
