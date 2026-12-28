package org.aibi.dataset;

import static org.aibi.support.PublicSamples.publicChart;
import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.TestcontainersConfig;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.common.error.GlobalExceptionHandler;
import org.aibi.datasource.SampleMariaDb;
import org.aibi.datasource.connect.DriverDataSourceFactory;
import org.aibi.datasource.metadata.MetadataSyncService;
import org.aibi.support.ApiClient;
import org.aibi.support.SampleMysql;
import org.aibi.support.SamplePg;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end integration tests for SQL datasets (PRD US-33, US-34, US-32, US-21, US-19, US-14, §2.3;
 * ADR-006 §5; openapi {@code createSqlDataset}, {@code dryRunSql}, {@code updateDatasetSql}):
 * <ul>
 *   <li>PG, MySQL and MariaDB dry-run, create, field type inference, empty/duplicate column rejection;</li>
 *   <li>PG, MySQL and MariaDB SQL update with field alignment (retained IDs &amp; settings, incompatible role reset,
 *       added columns, removed unused columns, 422 {@code DATASET_FIELD_IN_USE} with chart references,
 *       optimistic locking, table-dataset 400 {@code INVALID_VALUE});</li>
 *   <li>SQL dataset preview &amp; chart preview/data queries + re-validation of stored SQL on every run;</li>
 *   <li>PRD §2.3 role/auth/CSRF matrix on all 3 endpoints + {@code GET /api/datasets/{id}} hiding {@code sql}
 *       from EDITOR while returning it to ADMIN;</li>
 *   <li>US-14 write-capable account ({@code bi_writer}) blocked by read-only transaction via SQL dataset
 *       (PG {@code 25006}, MySQL/MariaDB {@code 1792});</li>
 *   <li>ADR-006 §5 PG same-name function {@code public.lower(varchar)} scenario (b) &amp; (c).</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfig.class)
@ExtendWith(OutputCaptureExtension.class)
class SqlDatasetIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String USER_PASSWORD = "Pass-word-1";

    private static final String PG_WRITE_FN = "t181_write_feedback";
    private static final String PG_WRITE_VIEW = "t181_writing_view";
    private static final String MYSQL_WRITE_FN = "t181_write_feedback";
    private static final String MYSQL_WRITE_VIEW = "t181_writing_view";
    private static final String PROBE_ROLE = "t181_path_probe";
    private static final String PROBE_PASSWORD = "probe-pw-181";

    enum Db {
        PG, MYSQL, MARIADB
    }

    static Long pgReaderDs;
    static Long mysqlReaderDs;
    static Long pgWriterDs;
    static Long mysqlWriterDs;
    static Long mariaReaderDs;
    static Long mariaWriterDs;
    static Long pgProbeDs;
    private static final String MARIA_WRITER = "bi_writer";
    private static final String MARIA_WRITER_PASSWORD = "writer-pw";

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

    private static final String DROP_PG_PROBE_ROLE =
            "DO $$ BEGIN IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = '" + PROBE_ROLE + "') THEN "
                    + "DROP OWNED BY " + PROBE_ROLE + "; DROP ROLE " + PROBE_ROLE + "; END IF; END $$";

    @BeforeAll
    static void setUpSampleObjects() throws SQLException {
        SamplePg.asSuperuser(
                "DROP VIEW IF EXISTS sample." + PG_WRITE_VIEW,
                "DROP FUNCTION IF EXISTS sample." + PG_WRITE_FN + "()",
                "CREATE FUNCTION sample." + PG_WRITE_FN + "() RETURNS integer LANGUAGE plpgsql VOLATILE AS $$ "
                        + "BEGIN INSERT INTO sample.feedback (id, created_at, content) "
                        + "VALUES (181001, now(), 'from-sql-dataset'); RETURN 1; END; $$",
                "GRANT EXECUTE ON FUNCTION sample." + PG_WRITE_FN + "() TO " + SamplePg.WRITER,
                "CREATE VIEW sample." + PG_WRITE_VIEW + " AS SELECT sample." + PG_WRITE_FN + "() AS inserted",
                "GRANT SELECT ON sample." + PG_WRITE_VIEW + " TO " + SamplePg.WRITER,
                "DROP FUNCTION IF EXISTS public.lower(varchar)",
                DROP_PG_PROBE_ROLE,
                "CREATE ROLE " + PROBE_ROLE + " LOGIN PASSWORD '" + PROBE_PASSWORD + "'",
                "GRANT USAGE ON SCHEMA sample TO " + PROBE_ROLE,
                "GRANT SELECT ON ALL TABLES IN SCHEMA sample TO " + PROBE_ROLE,
                "ALTER ROLE " + PROBE_ROLE + " SET search_path = public, pg_catalog",
                "CREATE FUNCTION public.lower(varchar) RETURNS text LANGUAGE sql AS $$ SELECT 'hijacked'::text $$");

        SampleMysql.asSuperuser(writerObjects(SampleMysql.WRITER));
        mariaAsSuperuser(writerObjects(MARIA_WRITER));
    }

    private static void mariaAsSuperuser(String... statements) throws SQLException {
        try (Connection connection = SampleMariaDb.admin(); Statement statement = connection.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
        }
    }

    private static String[] writerObjects(String writer) {
        return new String[] {
                "DROP VIEW IF EXISTS sample." + MYSQL_WRITE_VIEW,
                "DROP FUNCTION IF EXISTS sample." + MYSQL_WRITE_FN,
                "CREATE FUNCTION sample." + MYSQL_WRITE_FN
                        + "() RETURNS INT DETERMINISTIC MODIFIES SQL DATA SQL SECURITY INVOKER "
                        + "BEGIN INSERT INTO sample.feedback (id, created_at, content) "
                        + "VALUES (181001, NOW(), 'from-sql-dataset'); RETURN 1; END",
                "GRANT EXECUTE ON FUNCTION sample." + MYSQL_WRITE_FN + " TO '" + writer + "'@'%'",
                "CREATE SQL SECURITY INVOKER VIEW sample." + MYSQL_WRITE_VIEW
                        + " AS SELECT sample." + MYSQL_WRITE_FN + "() AS inserted",
                "GRANT SELECT ON sample." + MYSQL_WRITE_VIEW + " TO '" + writer + "'@'%'" };
    }

    @BeforeEach
    void setUp() throws Exception {
        admin = login(TestcontainersConfig.ADMIN_USERNAME, TestcontainersConfig.ADMIN_PASSWORD);
        if (pgReaderDs == null) {
            pgReaderDs = saveDatasource("POSTGRESQL", SamplePg.host(), SamplePg.port(), SamplePg.DATABASE,
                    SamplePg.READER, SamplePg.READER_PASSWORD, "READ_ONLY");
            mysqlReaderDs = saveDatasource("MYSQL", SampleMysql.host(), SampleMysql.port(), SampleMysql.DATABASE,
                    SampleMysql.READER, SampleMysql.READER_PASSWORD, "READ_ONLY");
            pgWriterDs = saveDatasource("POSTGRESQL", SamplePg.host(), SamplePg.port(), SamplePg.DATABASE,
                    SamplePg.WRITER, SamplePg.WRITER_PASSWORD, "WRITABLE");
            mysqlWriterDs = saveDatasource("MYSQL", SampleMysql.host(), SampleMysql.port(), SampleMysql.DATABASE,
                    SampleMysql.WRITER, SampleMysql.WRITER_PASSWORD, "WRITABLE");
            var maria = SampleMariaDb.reader();
            mariaReaderDs = saveDatasource("MARIADB", maria.host(), maria.port(), maria.database(),
                    maria.username(), maria.password(), "READ_ONLY");
            mariaWriterDs = saveDatasource("MARIADB", maria.host(), maria.port(), maria.database(),
                    MARIA_WRITER, MARIA_WRITER_PASSWORD, "WRITABLE");
            pgProbeDs = saveDatasource("POSTGRESQL", SamplePg.host(), SamplePg.port(), SamplePg.DATABASE,
                    PROBE_ROLE, PROBE_PASSWORD, "READ_ONLY");
            sync.sync(pgReaderDs);
            sync.sync(mysqlReaderDs);
            sync.sync(mariaReaderDs);
        }
    }

    @AfterAll
    static void tearDown() throws SQLException {
        SamplePg.asSuperuser(
                "DROP VIEW IF EXISTS sample." + PG_WRITE_VIEW,
                "DROP FUNCTION IF EXISTS sample." + PG_WRITE_FN + "()",
                "DELETE FROM sample.feedback WHERE id = 181001",
                "DROP FUNCTION IF EXISTS public.lower(varchar)",
                DROP_PG_PROBE_ROLE);
        String[] cleanup = {
                "DROP VIEW IF EXISTS sample." + MYSQL_WRITE_VIEW,
                "DROP FUNCTION IF EXISTS sample." + MYSQL_WRITE_FN,
                "DELETE FROM sample.feedback WHERE id = 181001" };
        SampleMysql.asSuperuser(cleanup);
        mariaAsSuperuser(cleanup);
    }

    private static long readerDs(Db db) {
        return switch (db) {
            case PG -> pgReaderDs;
            case MYSQL -> mysqlReaderDs;
            case MARIADB -> mariaReaderDs;
        };
    }

    private static String tbl(Db db, String table) {
        return db == Db.PG ? "\"sample\".\"" + table + "\"" : "`sample`.`" + table + "`";
    }

    // ---- PG, MySQL and MariaDB: dry-run (US-33, US-34) ----------------------------------------------------

    @Test
    void parseFailureDoesNotExposeSqlAtDebugLevel(CapturedOutput output) throws Exception {
        Logger handler = (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class);
        Level previous = handler.getLevel();
        HttpResponse<String> response;
        try {
            handler.setLevel(Level.DEBUG);
            response = admin.send(postJson("/api/datasets/sql/dry-run", Map.of(
                    "datasourceId", pgReaderDs, "sql", "SELECT 'parse_secret_322' + FROM public.orders")));
        } finally {
            handler.setLevel(previous);
        }
        assertError(response, 422, "SQL_PARSE_ERROR");
        assertThat(QueryLogAssertions.requestLogs(output, response))
                .filteredOn(line -> GlobalExceptionHandler.class.getName().equals(line.at("/log/logger").asString()))
                .singleElement().satisfies(line -> {
                    assertThat(line.at("/log/level").asString()).isEqualTo("DEBUG");
                    assertThat(line.path("message").asString()).contains("SQL_PARSE_ERROR");
                    assertThat(line.at("/error/stack_trace").asString()).contains("ApiException")
                            .doesNotContain("JSQLParserException", "ParseException");
                });
        assertThat(output.getAll()).doesNotContain("parse_secret_322", "FROM public.orders");
    }

    @ParameterizedTest
    @EnumSource(Db.class)
    void dryRunReturnsUpTo100RowsWithoutSavingAnything(Db db) throws Exception {
        long datasetsBefore = countDatasets();
        String sql = "SELECT order_id, region, amount, order_date, paid_at, is_paid FROM " + tbl(db, "sales_orders") + ";";

        JsonNode result = ok(admin.send(postJson("/api/datasets/sql/dry-run", Map.of(
                "datasourceId", readerDs(db), "sql", sql))));

        assertThat(result.get("columns")).hasSize(6);
        assertThat(texts(result.get("columns"), "key")).containsExactly("c0", "c1", "c2", "c3", "c4", "c5");
        assertThat(texts(result.get("columns"), "label"))
                .containsExactly("order_id", "region", "amount", "order_date", "paid_at", "is_paid");
        assertThat(texts(result.get("columns"), "dataType"))
                .containsExactly("INTEGER", "STRING", "DECIMAL", "DATE", "DATETIME", "BOOLEAN");
        result.get("columns").forEach(col -> {
            assertThat(col.get("kind").asString()).isEqualTo("COLUMN");
            assertThat(col.get("fieldId").isNull()).isTrue();
        });
        assertThat(result.get("rowCount").asInt()).isEqualTo(100);
        assertThat(result.get("truncated").asBoolean()).isTrue();
        assertThat(result.get("limit").asInt()).isEqualTo(100);
        assertThat(countDatasets()).isEqualTo(datasetsBefore);
    }

    @ParameterizedTest
    @EnumSource(Db.class)
    void dryRunRejectsDisallowedSqlParseErrorMissingDatasourceAndReportsQueryFailed(Db db,
            CapturedOutput output) throws Exception {
        // Missing datasource -> 404 DATASOURCE
        HttpResponse<String> missing = admin.send(postJson("/api/datasets/sql/dry-run", Map.of(
                "datasourceId", pgReaderDs + 999_999, "sql", "SELECT 1 AS a")));
        assertError(missing, 404, "NOT_FOUND");
        assertThat(JSON.readTree(missing.body()).at("/details/resourceType").asString()).isEqualTo("DATASOURCE");

        // Disallowed SQL (DML / forbidden function) -> 422 SQL_NOT_ALLOWED
        assertError(admin.send(postJson("/api/datasets/sql/dry-run", Map.of(
                "datasourceId", readerDs(db), "sql", "DELETE FROM " + tbl(db, "regions")))), 422, "SQL_NOT_ALLOWED");
        String badFunc = db == Db.PG ? "SELECT pg_sleep(1) AS s" : "SELECT sleep(1) AS s";
        HttpResponse<String> funcResp = admin.send(postJson("/api/datasets/sql/dry-run", Map.of(
                "datasourceId", readerDs(db), "sql", badFunc)));
        assertError(funcResp, 422, "SQL_NOT_ALLOWED");
        assertThat(JSON.readTree(funcResp.body()).at("/details/reason").asString()).isEqualTo("FUNCTION_NOT_ALLOWED");

        // Parse error -> 422 SQL_PARSE_ERROR
        assertError(admin.send(postJson("/api/datasets/sql/dry-run", Map.of(
                "datasourceId", readerDs(db), "sql", "SELECT FROM WHERE"))), 422, "SQL_PARSE_ERROR");

        // Runtime DB error (unknown column) -> 502 QUERY_FAILED with dbCode (and line/position on PG)
        String badColSql = "SELECT 'runtime_secret_322' AS region,\n  no_such_col_181\nFROM " + tbl(db, "sales_orders");
        HttpResponse<String> failed = admin.send(postJson("/api/datasets/sql/dry-run", Map.of(
                "datasourceId", readerDs(db), "sql", badColSql)));
        assertError(failed, 502, "QUERY_FAILED");
        QueryLogAssertions.assertQuery(output, failed, "SQL_DRY_RUN", readerDs(db), "SQL", null,
                "error=QUERY_FAILED");
        assertThat(output.getAll()).doesNotContain("runtime_secret_322", "no_such_col_181");
        JsonNode details = JSON.readTree(failed.body()).get("details");
        assertThat(details.get("dbCode").asString()).isEqualTo(db == Db.PG ? "42703" : "1054");
        if (db == Db.PG) {
            assertThat(details.get("line").asInt()).isEqualTo(2);
            assertThat(details.get("position").asInt()).isEqualTo(badColSql.indexOf("no_such_col_181") + 1);
        }
    }

    // ---- PG, MySQL and MariaDB: create SQL dataset + type inference + column validation -------------------

    @ParameterizedTest
    @EnumSource(Db.class)
    void createSqlDatasetInfersAllTypesAndHidesSqlFromEditor(Db db) throws Exception {
        String sql = "  SELECT p.product_code, p.unit_price, p.is_active, p.launched_on, p.spec_json, "
                + "o.order_id, o.order_time, o.paid_at "
                + "FROM " + tbl(db, "products") + " p "
                + "JOIN " + tbl(db, "sales_orders") + " o ON p.product_code = o.product_code;  ";

        HttpResponse<String> created = admin.send(postJson("/api/datasets/sql", Map.of(
                "name", "  三库 SQL 数据集 " + db + "  ",
                "description", "跨表联查",
                "datasourceId", readerDs(db),
                "sql", sql)));
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        JsonNode ds = JSON.readTree(created.body());
        long datasetId = ds.get("id").asLong();

        assertThat(ds.get("name").asString()).isEqualTo("三库 SQL 数据集 " + db);
        assertThat(ds.get("kind").asString()).isEqualTo("SQL");
        assertThat(ds.get("source").isNull()).isTrue();
        // Normalized SQL stored without leading/trailing whitespace or trailing semicolon
        assertThat(ds.get("sql").asString()).doesNotStartWith(" ").doesNotEndWith(";");
        assertThat(ds.get("version").asLong()).isZero();

        JsonNode fields = ds.get("fields");
        assertThat(fields).hasSize(8);
        assertField(fields.get(0), "product_code", 1, "STRING", "DIMENSION", null, false);
        assertField(fields.get(1), "unit_price", 2, "DECIMAL", "MEASURE", "SUM", false);
        assertField(fields.get(2), "is_active", 3, "BOOLEAN", "DIMENSION", null, false);
        assertField(fields.get(3), "launched_on", 4, "DATE", "DIMENSION", null, false);
        boolean jsonAsText = db == Db.MARIADB;
        assertField(fields.get(4), "spec_json", 5, jsonAsText ? "STRING" : "UNKNOWN", "DIMENSION", null, !jsonAsText);
        assertField(fields.get(5), "order_id", 6, "INTEGER", "MEASURE", "SUM", false);
        assertField(fields.get(6), "order_time", 7, "DATETIME", "DIMENSION", null, false);
        assertField(fields.get(7), "paid_at", 8, "DATETIME", "DIMENSION", null, false);

        // Verify tz_aware persisted in metadb: order_time = false, paid_at = true
        Map<String, Boolean> tzByCol = new LinkedHashMap<>();
        jdbc.sql("SELECT column_name, tz_aware FROM dataset_field WHERE dataset_id = ?")
                .param(datasetId)
                .query((rs, n) -> Map.entry(rs.getString("column_name"), rs.getBoolean("tz_aware")))
                .list()
                .forEach(e -> tzByCol.put(e.getKey(), e.getValue()));
        assertThat(tzByCol.get("order_time")).isFalse();
        assertThat(tzByCol.get("paid_at")).isTrue();

        // GET /api/datasets/{id}: ADMIN sees sql; EDITOR does NOT see sql (US-33)
        JsonNode asAdmin = ok(admin.send(get("/api/datasets/" + datasetId)));
        assertThat(asAdmin.get("sql").asString()).isEqualTo(ds.get("sql").asString());

        ApiClient editor = loginAs(createUser("EDITOR"));
        JsonNode asEditor = ok(editor.send(get("/api/datasets/" + datasetId)));
        assertThat(asEditor.has("sql")).isFalse();
        assertThat(asEditor.get("kind").asString()).isEqualTo("SQL");
        assertThat(asEditor.get("fields")).hasSize(8);

        // VIEWER cannot GET dataset detail -> 403
        ApiClient viewer = loginAs(createUser("VIEWER"));
        assertError(viewer.send(get("/api/datasets/" + datasetId)), 403, "FORBIDDEN");
    }

    @ParameterizedTest
    @EnumSource(Db.class)
    void createSqlDatasetRejectsDuplicateAndUnnamedColumnsWith400ColumnNameInvalid(Db db) throws Exception {
        // Duplicate column names -> 400 VALIDATION_FAILED (field=sql, code=COLUMN_NAME_INVALID)
        HttpResponse<String> dup = admin.send(postJson("/api/datasets/sql", Map.of(
                "name", "dup-col-" + db,
                "datasourceId", readerDs(db),
                "sql", "SELECT region AS x, channel AS x FROM " + tbl(db, "sales_orders"))));
        assertColumnNameInvalid(dup);

        if (db != Db.PG) {
            assertColumnNameInvalid(admin.send(postJson("/api/datasets/sql", Map.of(
                    "name", "dup-case-" + db,
                    "datasourceId", readerDs(db),
                    "sql", "SELECT region AS X, channel AS x FROM " + tbl(db, "sales_orders")))));
        }

        // Blank column alias -> 400 COLUMN_NAME_INVALID
        String blankAlias = db == Db.PG
                ? "SELECT region AS \"   \" FROM " + tbl(db, "sales_orders")
                : "SELECT region AS `   ` FROM " + tbl(db, "sales_orders");
        assertColumnNameInvalid(admin.send(postJson("/api/datasets/sql", Map.of(
                "name", "blank-col-" + db,
                "datasourceId", readerDs(db),
                "sql", blankAlias))));

        // PG unnamed expression (?column?) -> 400 COLUMN_NAME_INVALID
        if (db == Db.PG) {
            assertColumnNameInvalid(admin.send(postJson("/api/datasets/sql", Map.of(
                    "name", "unnamed-pg",
                    "datasourceId", readerDs(db),
                    "sql", "SELECT 1 + 1 FROM " + tbl(db, "regions")))));
        }
    }

    // ---- PG, MySQL and MariaDB: update SQL + alignment + DATASET_FIELD_IN_USE + optimistic lock -----------

    @ParameterizedTest
    @EnumSource(Db.class)
    void updateSqlAlignsFieldsResetsIncompatibleRolesAndBlocksDisappearingReferencedFields(Db db) throws Exception {
        JsonNode created = createSqlDataset(readerDs(db),
                "SELECT region, quantity, amount, channel FROM " + tbl(db, "sales_orders"));
        long datasetId = created.get("id").asLong();
        Map<String, JsonNode> initialByCol = indexFields(created.get("fields"));
        long regionId = initialByCol.get("region").get("id").asLong();
        long quantityId = initialByCol.get("quantity").get("id").asLong();
        long amountId = initialByCol.get("amount").get("id").asLong();
        long channelId = initialByCol.get("channel").get("id").asLong();

        // Customize display names and hidden/description via PUT /api/datasets/{id}
        List<Map<String, Object>> edits = List.of(
                fieldEdit(regionId, "销售大区", "DIMENSION", null, false, "地区"),
                fieldEdit(quantityId, "订单数量", "MEASURE", "SUM", false, "将变为字符串以测不兼容重置"),
                fieldEdit(amountId, "订单金额", "MEASURE", "SUM", false, "保留兼容度量"),
                fieldEdit(channelId, "销售渠道", "DIMENSION", null, true, "会被删掉"));
        JsonNode edited = ok(admin.send(putJson("/api/datasets/" + datasetId, Map.of(
                "name", created.get("name").asString(), "fields", edits, "version", 0))));
        assertThat(edited.get("version").asLong()).isEqualTo(1L);

        // Create a chart referencing regionId and amountId
        JsonNode chart = createChart(admin, "SQL图表-" + db, Map.of(
                "specVersion", 1,
                "datasetId", datasetId,
                "chartType", "BAR",
                "dimensions", List.of(Map.of("fieldId", regionId)),
                "measures", List.of(Map.of("fieldId", amountId, "aggregation", "SUM"))));
        long chartId = chart.get("id").asLong();

        // 1. Attempting to remove referenced column 'amount' -> 422 DATASET_FIELD_IN_USE, nothing saved
        HttpResponse<String> blocked = admin.send(putJson("/api/datasets/" + datasetId + "/sql", Map.of(
                "sql", "SELECT region, quantity FROM " + tbl(db, "sales_orders"),
                "version", 1)));
        assertError(blocked, 422, "DATASET_FIELD_IN_USE");
        JsonNode blockedDetails = JSON.readTree(blocked.body()).get("details");
        assertThat(blockedDetails.get("fields")).hasSize(1);
        assertThat(blockedDetails.get("fields").get(0).get("fieldId").asLong()).isEqualTo(amountId);
        assertThat(blockedDetails.get("fields").get(0).get("columnName").asString()).isEqualTo("amount");
        assertThat(blockedDetails.get("total").asLong()).isEqualTo(1L);
        assertThat(blockedDetails.get("references")).hasSize(1);
        assertThat(blockedDetails.get("references").get(0).get("type").asString()).isEqualTo("CHART");
        assertThat(blockedDetails.get("references").get(0).get("id").asLong()).isEqualTo(chartId);
        assertThat(blockedDetails.get("references").get(0).get("name").asString()).isEqualTo("SQL图表-" + db);

        // Verify dataset version and SQL did NOT change
        JsonNode unchanged = ok(admin.send(get("/api/datasets/" + datasetId)));
        assertThat(unchanged.get("version").asLong()).isEqualTo(1L);
        assertThat(unchanged.get("fields")).hasSize(4);

        // 2. Stale version -> 409 VERSION_CONFLICT with currentVersion = 1
        HttpResponse<String> conflict = admin.send(putJson("/api/datasets/" + datasetId + "/sql", Map.of(
                "sql", "SELECT region, amount FROM " + tbl(db, "sales_orders"),
                "version", 0)));
        assertError(conflict, 409, "VERSION_CONFLICT");
        assertThat(JSON.readTree(conflict.body()).at("/details/currentVersion").asLong()).isEqualTo(1L);

        // 3. Valid update:
        //    - region kept (same ID, keeps displayName "销售大区")
        //    - amount kept (same ID, keeps displayName "订单金额" & MEASURE SUM)
        //    - quantity changes type INTEGER -> STRING (same ID, keeps displayName "订单数量", resets SUM -> DIMENSION null)
        //    - channel removed (unreferenced -> deleted cleanly)
        //    - category added (new fieldId, US-30 defaults)
        String castStr = db == Db.PG ? "CAST(quantity AS varchar)" : "CAST(quantity AS CHAR)";
        String newSql = "SELECT region, " + castStr + " AS quantity, amount, category FROM " + tbl(db, "sales_orders");
        JsonNode updated = ok(admin.send(putJson("/api/datasets/" + datasetId + "/sql", Map.of(
                "sql", newSql, "version", 1))));

        assertThat(updated.get("version").asLong()).isEqualTo(2L);
        assertThat(updated.get("sql").asString()).isEqualTo(newSql);
        Map<String, JsonNode> afterByCol = indexFields(updated.get("fields"));
        assertThat(afterByCol.keySet()).containsExactly("region", "quantity", "amount", "category");

        // Retained IDs and user settings
        assertThat(afterByCol.get("region").get("id").asLong()).isEqualTo(regionId);
        assertThat(afterByCol.get("region").get("displayName").asString()).isEqualTo("销售大区");
        assertThat(afterByCol.get("amount").get("id").asLong()).isEqualTo(amountId);
        assertThat(afterByCol.get("amount").get("displayName").asString()).isEqualTo("订单金额");
        assertThat(afterByCol.get("amount").get("role").asString()).isEqualTo("MEASURE");
        assertThat(afterByCol.get("amount").get("defaultAggregation").asString()).isEqualTo("SUM");

        // Type changed INTEGER -> STRING: keeps ID & displayName, resets incompatible MEASURE/SUM to DIMENSION/null
        assertThat(afterByCol.get("quantity").get("id").asLong()).isEqualTo(quantityId);
        assertThat(afterByCol.get("quantity").get("displayName").asString()).isEqualTo("订单数量");
        assertThat(afterByCol.get("quantity").get("dataType").asString()).isEqualTo("STRING");
        assertThat(afterByCol.get("quantity").get("role").asString()).isEqualTo("DIMENSION");
        assertThat(afterByCol.get("quantity").get("defaultAggregation").isNull()).isTrue();

        // Newly added column
        assertThat(afterByCol.get("category").get("id").asLong()).isNotIn(regionId, quantityId, amountId, channelId);
        assertThat(afterByCol.get("category").get("dataType").asString()).isEqualTo("STRING");
        assertThat(afterByCol.get("category").get("role").asString()).isEqualTo("DIMENSION");
    }

    @Test
    void updateSqlOnTableDatasetReturns400InvalidValue() throws Exception {
        JsonNode tableDs = createTableDataset(pgReaderDs, "sample", "regions");
        long tableId = tableDs.get("id").asLong();

        HttpResponse<String> resp = admin.send(putJson("/api/datasets/" + tableId + "/sql", Map.of(
                "sql", "SELECT 1 AS a", "version", 0)));
        assertError(resp, 400, "VALIDATION_FAILED");
        JsonNode fieldErrors = JSON.readTree(resp.body()).get("fieldErrors");
        assertThat(fieldErrors).hasSize(1);
        assertThat(fieldErrors.get(0).get("field").asString()).isEqualTo("sql");
        assertThat(fieldErrors.get(0).get("code").asString()).isEqualTo("INVALID_VALUE");
    }

    // ---- PG, MySQL and MariaDB: preview + chart query + re-validation of stored SQL -----------------------

    @ParameterizedTest
    @EnumSource(Db.class)
    void sqlDatasetWorksForPreviewChartPreviewChartDataAndRevalidatesStoredSql(Db db,
            CapturedOutput output) throws Exception {
        long datasourceId = readerDs(db);
        String sql = "SELECT region, channel, amount, order_date FROM " + tbl(db, "sales_orders")
                + " WHERE amount > 0 AND region <> 'create_secret_322'";
        HttpResponse<String> dryRun = admin.send(postJson("/api/datasets/sql/dry-run",
                Map.of("datasourceId", datasourceId, "sql", sql)));
        ok(dryRun);
        QueryLogAssertions.assertQuery(output, dryRun, "SQL_DRY_RUN", datasourceId, "SQL", null,
                "rowCount=100");

        HttpResponse<String> created = admin.send(postJson("/api/datasets/sql", Map.of(
                "name", "sql-" + SEQUENCE.incrementAndGet(), "datasourceId", datasourceId, "sql", sql)));
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        QueryLogAssertions.assertQuery(output, created, "SQL_FIELD_INFERENCE", datasourceId, "SQL", null,
                "rowCount=0");
        long datasetId = JSON.readTree(created.body()).get("id").asLong();

        HttpResponse<String> updated = admin.send(putJson("/api/datasets/" + datasetId + "/sql",
                Map.of("version", 0, "sql", sql.replace("create_secret_322", "update_secret_322"))));
        JsonNode ds = ok(updated);
        QueryLogAssertions.assertQuery(output, updated, "SQL_FIELD_INFERENCE", datasourceId, "SQL", null,
                "rowCount=0");
        Map<String, JsonNode> fields = indexFields(ds.get("fields"));
        long regionId = fields.get("region").get("id").asLong();
        long channelId = fields.get("channel").get("id").asLong();
        long amountId = fields.get("amount").get("id").asLong();
        long orderDateId = fields.get("order_date").get("id").asLong();

        // 1. Dataset preview (US-32)
        HttpResponse<String> previewResponse = admin.send(get("/api/datasets/" + datasetId + "/preview"));
        JsonNode preview = ok(previewResponse);
        QueryLogAssertions.assertQuery(output, previewResponse, "DATASET_PREVIEW", datasourceId, "SQL", datasetId,
                "rowCount=100");
        assertThat(preview.get("columns")).hasSize(4);
        assertThat(preview.get("rowCount").asInt()).isEqualTo(100);
        assertThat(preview.get("truncated").asBoolean()).isTrue();
        assertThat(preview.get("limit").asInt()).isEqualTo(100);

        // 2. Chart preview & saved chart data (aggregation + filter + sort on SQL dataset subquery)
        Map<String, Object> spec = Map.of(
                "specVersion", 1,
                "datasetId", datasetId,
                "chartType", "BAR",
                "dimensions", List.of(Map.of("fieldId", regionId)),
                "measures", List.of(Map.of("fieldId", amountId, "aggregation", "SUM")),
                "filters", List.of(Map.of("fieldId", channelId, "operator", "EQ", "values", List.of("线上"))));
        HttpResponse<String> chartPreviewResponse = admin.send(postJson("/api/charts/preview", Map.of("spec", spec)));
        JsonNode chartPreview = ok(chartPreviewResponse);
        QueryLogAssertions.assertQuery(output, chartPreviewResponse, "CHART_PREVIEW", datasourceId, "SQL", datasetId,
                "rowCount=5");
        assertThat(chartPreview.get("columns")).hasSize(2);
        assertThat(chartPreview.get("rowCount").asInt()).isEqualTo(5);
        BigDecimal previewSum = sumColumn(chartPreview.get("rows"), 1);
        assertThat(previewSum).isGreaterThan(BigDecimal.ZERO);

        JsonNode savedChart = publicChart(admin, createChart(admin, "SQL图表取数-" + db, spec));
        long chartId = savedChart.get("id").asLong();
        ApiClient viewer = loginAs(createUser("VIEWER"));
        HttpResponse<String> chartDataResponse = viewer.send(get("/api/charts/" + chartId + "/data"));
        JsonNode chartData = ok(chartDataResponse);
        QueryLogAssertions.assertQuery(output, chartDataResponse, "CHART_DATA", datasourceId, "SQL", datasetId,
                "rowCount=5");
        assertThat(sumColumn(chartData.get("rows"), 1)).isEqualByComparingTo(previewSum);

        // Time grain dimension on SQL dataset subquery
        Map<String, Object> lineSpec = Map.of(
                "specVersion", 1,
                "datasetId", datasetId,
                "chartType", "LINE",
                "dimensions", List.of(Map.of("fieldId", orderDateId, "timeGrain", "MONTH")),
                "measures", List.of(Map.of("fieldId", amountId, "aggregation", "SUM")));
        JsonNode lineResult = ok(admin.send(postJson("/api/charts/preview", Map.of("spec", lineSpec))));
        assertThat(lineResult.get("rowCount").asInt()).isGreaterThan(1);

        assertThat(output.getAll()).doesNotContain("create_secret_322", "update_secret_322");

        // 3. Re-validation on every query (ADR-006 §4 rule 9): simulate rule tightening by writing disallowed SQL in DB
        String badSql = db == Db.PG ? "SELECT pg_sleep(1) AS region" : "SELECT sleep(1) AS region";
        jdbc.sql("UPDATE dataset SET sql_text = ? WHERE id = ?").params(badSql, datasetId).update();

        assertError(admin.send(get("/api/datasets/" + datasetId + "/preview")), 422, "SQL_NOT_ALLOWED");
        assertError(viewer.send(get("/api/charts/" + chartId + "/data")), 422, "SQL_NOT_ALLOWED");
    }

    // ---- PRD §2.3 & 章程 §6 第 4 条: role, auth & CSRF matrix on all 3 endpoints ----------------

    @ParameterizedTest
    @EnumSource(Db.class)
    void roleAuthAndCsrfMatrixOnAllThreeSqlDatasetEndpoints(Db db) throws Exception {
        JsonNode existing = createSqlDataset(readerDs(db), "SELECT region_name FROM " + tbl(db, "regions"));
        long existingId = existing.get("id").asLong();
        String originalSql = existing.get("sql").asString();
        long originalVersion = existing.get("version").asLong();

        ApiClient editor = loginAs(createUser("EDITOR"));
        ApiClient viewer = loginAs(createUser("VIEWER"));
        ApiClient anonWithCsrf = new ApiClient(port).withCsrf();

        Map<String, Object> createBody = Map.of(
                "name", "越权测试", "datasourceId", readerDs(db), "sql", "SELECT region_name FROM " + tbl(db, "regions"));
        Map<String, Object> dryRunBody = Map.of(
                "datasourceId", readerDs(db), "sql", "SELECT region_name FROM " + tbl(db, "regions"));
        Map<String, Object> updateBody = Map.of(
                "sql", "SELECT region_code FROM " + tbl(db, "regions"), "version", originalVersion);

        long beforeCount = countDatasets();

        // 1. Unauthenticated (with valid CSRF) -> 401 UNAUTHENTICATED
        assertError(anonWithCsrf.send(postJson("/api/datasets/sql", createBody)), 401, "UNAUTHENTICATED");
        assertError(anonWithCsrf.send(postJson("/api/datasets/sql/dry-run", dryRunBody)), 401, "UNAUTHENTICATED");
        assertError(anonWithCsrf.send(putJson("/api/datasets/" + existingId + "/sql", updateBody)), 401, "UNAUTHENTICATED");

        // 2. Missing CSRF header -> 403 CSRF_INVALID (both unauthenticated and signed-in ADMIN)
        assertError(new ApiClient(port).sendRaw(postJson("/api/datasets/sql", createBody)), 403, "CSRF_INVALID");
        assertError(new ApiClient(port).sendRaw(postJson("/api/datasets/sql/dry-run", dryRunBody)), 403, "CSRF_INVALID");
        assertError(new ApiClient(port).sendRaw(putJson("/api/datasets/" + existingId + "/sql", updateBody)), 403, "CSRF_INVALID");
        assertError(admin.sendRaw(postJson("/api/datasets/sql", createBody)), 403, "CSRF_INVALID");
        assertError(admin.sendRaw(postJson("/api/datasets/sql/dry-run", dryRunBody)), 403, "CSRF_INVALID");
        assertError(admin.sendRaw(putJson("/api/datasets/" + existingId + "/sql", updateBody)), 403, "CSRF_INVALID");

        // 3. EDITOR -> 403 FORBIDDEN on all 3 endpoints
        assertError(editor.send(postJson("/api/datasets/sql", createBody)), 403, "FORBIDDEN");
        assertError(editor.send(postJson("/api/datasets/sql/dry-run", dryRunBody)), 403, "FORBIDDEN");
        assertError(editor.send(putJson("/api/datasets/" + existingId + "/sql", updateBody)), 403, "FORBIDDEN");

        // 4. VIEWER -> 403 FORBIDDEN on all 3 endpoints
        assertError(viewer.send(postJson("/api/datasets/sql", createBody)), 403, "FORBIDDEN");
        assertError(viewer.send(postJson("/api/datasets/sql/dry-run", dryRunBody)), 403, "FORBIDDEN");
        assertError(viewer.send(putJson("/api/datasets/" + existingId + "/sql", updateBody)), 403, "FORBIDDEN");

        // 5. Assert DB state is completely unchanged (PRD §2.3 item 5)
        assertThat(countDatasets()).isEqualTo(beforeCount);
        JsonNode after = ok(admin.send(get("/api/datasets/" + existingId)));
        assertThat(after.get("version").asLong()).isEqualTo(originalVersion);
        assertThat(after.get("sql").asString()).isEqualTo(originalSql);
    }

    // ---- US-14: write-capable account via SQL dataset blocked by read-only transaction ---------

    @ParameterizedTest
    @EnumSource(Db.class)
    void writerAccountCannotWriteViaSqlDatasetBecauseReadOnlyTransactionBlocksIt(Db db) throws Exception {
        long writerDs = switch (db) {
            case PG -> pgWriterDs;
            case MYSQL -> mysqlWriterDs;
            case MARIADB -> mariaWriterDs;
        };
        String view = db == Db.PG ? "\"sample\".\"" + PG_WRITE_VIEW + "\"" : "`sample`.`" + MYSQL_WRITE_VIEW + "`";
        long beforeRows = feedbackCount(db);

        // Control: without our read-only transaction guard, bi_writer CAN trigger the write via the view
        try (Connection raw = switch (db) {
            case PG -> SamplePg.raw(SamplePg.WRITER, SamplePg.WRITER_PASSWORD);
            case MYSQL -> SampleMysql.raw(SampleMysql.WRITER, SampleMysql.WRITER_PASSWORD);
            case MARIADB -> new DriverDataSourceFactory().create(SampleMariaDb.spec(MARIA_WRITER, MARIA_WRITER_PASSWORD),
                    Duration.ofSeconds(5), Duration.ofSeconds(10)).getConnection();
        }) {
            raw.setAutoCommit(false);
            try (Statement s = raw.createStatement();
                    ResultSet rs = s.executeQuery("SELECT inserted FROM " + view)) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(1);
            } finally {
                raw.rollback();
            }
        }
        assertThat(feedbackCount(db)).isEqualTo(beforeRows);

        // Via SQL dataset dry-run: SQL passes SqlGuard (plain SELECT on view), read-only transaction rejects INSERT
        String sql = "SELECT inserted FROM " + view;
        HttpResponse<String> dryRun = admin.send(postJson("/api/datasets/sql/dry-run", Map.of(
                "datasourceId", writerDs, "sql", sql)));
        assertError(dryRun, 502, "QUERY_FAILED");
        JsonNode dryBody = JSON.readTree(dryRun.body());
        assertThat(dryBody.get("message").asString()).isEqualTo("只读模式下不允许写操作");
        assertThat(dryBody.at("/details/dbCode").asString()).isEqualTo(db == Db.PG ? "25006" : "1792");
        assertThat(feedbackCount(db)).isEqualTo(beforeRows);
    }

    // ---- ADR-006 §5: PG same-name function public.lower(varchar) scenarios (b) & (c) -----------

    @Test
    void pgSameNameFunctionCallsSystemLowerInSqlDatasetAndRejectsExplicitPublicPrefix() throws Exception {
        // Control: on a raw connection for PROBE_ROLE (default search_path = public, pg_catalog), the trap fires
        try (Connection raw = SamplePg.raw(PROBE_ROLE, PROBE_PASSWORD);
                Statement s = raw.createStatement();
                ResultSet rs = s.executeQuery(
                        "SELECT lower(product_name) FROM sample.products WHERE product_code = 'P002'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isEqualTo("hijacked");
        }

        // Scenario (b): SQL dataset dry-run + create + preview + chart query call pg_catalog.lower, NOT public.lower
        String sql = "SELECT product_code, lower(product_name) AS lower_name FROM \"sample\".\"products\" "
                + "WHERE product_code = 'P002'";
        JsonNode dry = ok(admin.send(postJson("/api/datasets/sql/dry-run", Map.of(
                "datasourceId", pgProbeDs, "sql", sql))));
        assertThat(dry.get("rows")).hasSize(1);
        assertThat(dry.get("rows").get(0).get(1).asString()).isEqualTo("mouse \"swift\"");

        JsonNode ds = createSqlDataset(pgProbeDs, sql);
        long datasetId = ds.get("id").asLong();
        JsonNode preview = ok(admin.send(get("/api/datasets/" + datasetId + "/preview")));
        assertThat(preview.get("rows")).hasSize(1);
        assertThat(preview.get("rows").get(0).get(1).asString()).isEqualTo("mouse \"swift\"");

        // Scenario (c): explicit public.lower(...) is rejected by SqlGuard function whitelist (ADR-006 §4.7)
        HttpResponse<String> qualified = admin.send(postJson("/api/datasets/sql/dry-run", Map.of(
                "datasourceId", pgProbeDs,
                "sql", "SELECT public.lower(product_name) AS lower_name FROM \"sample\".\"products\"")));
        assertError(qualified, 422, "SQL_NOT_ALLOWED");
        assertThat(JSON.readTree(qualified.body()).at("/details/reason").asString()).isEqualTo("FUNCTION_NOT_ALLOWED");

        // Unqualified table name in PG SQL dataset -> 422 SQL_NOT_ALLOWED (TABLE_SCHEMA_REQUIRED)
        HttpResponse<String> noSchema = admin.send(postJson("/api/datasets/sql/dry-run", Map.of(
                "datasourceId", pgProbeDs,
                "sql", "SELECT product_name FROM products")));
        assertError(noSchema, 422, "SQL_NOT_ALLOWED");
        assertThat(JSON.readTree(noSchema.body()).at("/details/reason").asString()).isEqualTo("TABLE_SCHEMA_REQUIRED");
    }

    // ---- helpers -------------------------------------------------------------------------------

    private JsonNode createSqlDataset(long datasourceId, String sql) throws Exception {
        HttpResponse<String> resp = admin.send(postJson("/api/datasets/sql", Map.of(
                "name", "sql-" + SEQUENCE.incrementAndGet(),
                "datasourceId", datasourceId,
                "sql", sql)));
        assertThat(resp.statusCode()).as(resp.body()).isEqualTo(201);
        return JSON.readTree(resp.body());
    }

    private JsonNode createTableDataset(long datasourceId, String schema, String table) throws Exception {
        HttpResponse<String> resp = admin.send(postJson("/api/datasets", Map.of(
                "name", "tbl-" + SEQUENCE.incrementAndGet(),
                "datasourceId", datasourceId, "schema", schema, "table", table)));
        assertThat(resp.statusCode()).as(resp.body()).isEqualTo(201);
        return JSON.readTree(resp.body());
    }

    private JsonNode createChart(ApiClient client, String name, Map<String, Object> spec) throws Exception {
        HttpResponse<String> resp = client.send(postJson("/api/charts", Map.of("name", name, "spec", spec)));
        assertThat(resp.statusCode()).as(resp.body()).isEqualTo(201);
        return JSON.readTree(resp.body());
    }

    private long saveDatasource(String type, String host, int port, String database, String username, String password,
            String privilegeLevel) {
        if ("WRITABLE".equals(privilegeLevel)) {
            return jdbc.sql("""
                    INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext,
                                            timezone, privilege_level, privilege_checked_at, write_risk_ack_by,
                                            write_risk_ack_by_name, write_risk_ack_at, owner_id, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, 'UTC', 'WRITABLE', now(),
                            (SELECT id FROM app_user WHERE username = ?), ?, now(),
                            (SELECT id FROM app_user WHERE username = ?), now(), now())
                    RETURNING id""")
                    .params("t181-" + SEQUENCE.incrementAndGet(), type, host, port, database, username,
                            cipher.encrypt(password), TestcontainersConfig.ADMIN_USERNAME,
                            TestcontainersConfig.ADMIN_USERNAME, TestcontainersConfig.ADMIN_USERNAME)
                    .query(Long.class).single();
        }
        return jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'UTC', 'READ_ONLY', now(),
                        (SELECT id FROM app_user WHERE username = ?), now(), now())
                RETURNING id""")
                .params("t181-" + SEQUENCE.incrementAndGet(), type, host, port, database, username,
                        cipher.encrypt(password), TestcontainersConfig.ADMIN_USERNAME)
                .query(Long.class).single();
    }

    private long createUser(String role) {
        String username = "u181_" + role.toLowerCase() + "_" + SEQUENCE.incrementAndGet();
        return jdbc.sql("""
                INSERT INTO app_user (username, display_name, role, enabled, password_hash, password_changed_at,
                                      created_at, updated_at)
                VALUES (?, ?, ?, true, ?, now(), now(), now())
                RETURNING id""")
                .params(username, username, role, passwords.encode(USER_PASSWORD))
                .query(Long.class).single();
    }

    private ApiClient loginAs(long userId) throws Exception {
        String username = jdbc.sql("SELECT username FROM app_user WHERE id = ?").param(userId).query(String.class).single();
        return login(username, USER_PASSWORD);
    }

    private ApiClient login(String username, String password) throws Exception {
        ApiClient client = new ApiClient(port).withCsrf();
        int n = SEQUENCE.incrementAndGet();
        HttpResponse<String> response = client.send(builder("/api/auth/login")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(
                        Map.of("username", username, "password", password))))
                .header("X-Forwarded-For", "198.31." + (n / 250 % 250) + "." + (n % 250 + 1)));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        client.withCsrf();
        return client;
    }

    private long countDatasets() {
        return jdbc.sql("SELECT count(*) FROM dataset").query(Long.class).single();
    }

    private static long feedbackCount(Db db) throws SQLException {
        try (Connection c = switch (db) {
            case PG -> SamplePg.raw(SamplePg.SUPERUSER, SamplePg.SUPERUSER_PASSWORD);
            case MYSQL -> SampleMysql.raw(SampleMysql.SUPERUSER, SampleMysql.SUPERUSER_PASSWORD);
            case MARIADB -> SampleMariaDb.admin();
        };
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT count(*) FROM sample.feedback")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static Map<String, Object> fieldEdit(long id, String displayName, String role, String agg, boolean hidden,
            String description) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("displayName", displayName);
        m.put("role", role);
        m.put("defaultAggregation", agg);
        m.put("hidden", hidden);
        m.put("description", description);
        return m;
    }

    private static Map<String, JsonNode> indexFields(JsonNode fields) {
        Map<String, JsonNode> map = new LinkedHashMap<>();
        fields.forEach(f -> map.put(f.get("columnName").asString(), f));
        return map;
    }

    private static BigDecimal sumColumn(JsonNode rows, int colIndex) {
        BigDecimal total = BigDecimal.ZERO;
        for (JsonNode row : rows) {
            total = total.add(row.get(colIndex).decimalValue());
        }
        return total;
    }

    private static List<String> texts(JsonNode array, String field) {
        List<String> values = new ArrayList<>();
        array.forEach(node -> values.add(node.get(field).asString()));
        return values;
    }

    private static void assertField(JsonNode field, String columnName, int ordinal, String dataType, String role,
            String defaultAgg, boolean hidden) {
        assertThat(field.get("columnName").asString()).isEqualTo(columnName);
        assertThat(field.get("ordinal").asInt()).isEqualTo(ordinal);
        assertThat(field.get("dataType").asString()).isEqualTo(dataType);
        assertThat(field.get("role").asString()).isEqualTo(role);
        if (defaultAgg == null) {
            assertThat(field.get("defaultAggregation").isNull()).isTrue();
        } else {
            assertThat(field.get("defaultAggregation").asString()).isEqualTo(defaultAgg);
        }
        assertThat(field.get("hidden").asBoolean()).isEqualTo(hidden);
    }

    private static void assertColumnNameInvalid(HttpResponse<String> response) {
        assertError(response, 400, "VALIDATION_FAILED");
        JsonNode fieldErrors = JSON.readTree(response.body()).get("fieldErrors");
        assertThat(fieldErrors).hasSize(1);
        assertThat(fieldErrors.get(0).get("field").asString()).isEqualTo("sql");
        assertThat(fieldErrors.get(0).get("code").asString()).isEqualTo("COLUMN_NAME_INVALID");
    }

    private HttpRequest.Builder builder(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
    }

    private HttpRequest.Builder get(String path) {
        return builder(path).GET();
    }

    private HttpRequest.Builder postJson(String path, Object body) throws Exception {
        return builder(path).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }

    private HttpRequest.Builder putJson(String path, Object body) throws Exception {
        return builder(path).header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }

    private static JsonNode ok(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private static void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        JsonNode json = JSON.readTree(response.body());
        assertThat(json.get("code").asString()).as(response.body()).isEqualTo(code);
        assertThat(json.get("message").asString()).isNotBlank();
        assertThat(json.get("requestId").asString())
                .isEqualTo(response.headers().firstValue("X-Request-Id").orElseThrow());
    }
}
