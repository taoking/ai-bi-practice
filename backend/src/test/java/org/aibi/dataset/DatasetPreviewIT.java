package org.aibi.dataset;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.SQLException;
import java.util.ArrayList;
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
import org.junit.jupiter.api.AfterAll;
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

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * openapi {@code previewDataset} ({@code GET /api/datasets/{id}/preview}, PRD US-32, US-25, §2.3) on both sample PG
 * and MySQL: visible fields only, display names as column headers with {@code fieldId}, 100-row limit and truncation,
 * {@code UNKNOWN} unhidden serialized as null without sorting, all-hidden empty result without DB query (#145 gap #1),
 * and dropped table/column → 502 with resync hint.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfig.class)
@ExtendWith(OutputCaptureExtension.class)
class DatasetPreviewIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String UNKNOWN_TABLE = "t141_preview_unknown";
    private static final String DROPPED_TABLE = "t141_preview_dropped";
    private static final String ALTERED_TABLE = "t141_preview_altered";

    enum Db {
        PG, MYSQL
    }

    static Long pg;
    static Long mysql;

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    CredentialCipher cipher;

    @Autowired
    MetadataSyncService sync;

    ApiClient admin;

    @BeforeEach
    void setUp() throws Exception {
        admin = login(TestcontainersConfig.ADMIN_USERNAME, TestcontainersConfig.ADMIN_PASSWORD);
        if (pg == null) {
            SamplePg.asSuperuser(
                    "CREATE TABLE sample." + UNKNOWN_TABLE + " (payload jsonb, id integer)",
                    "INSERT INTO sample." + UNKNOWN_TABLE + " VALUES ('{\"a\": 1}', 1), ('[2]', 2)",
                    "GRANT SELECT ON sample." + UNKNOWN_TABLE + " TO bi_reader",
                    "CREATE TABLE sample." + DROPPED_TABLE + " (id integer)",
                    "GRANT SELECT ON sample." + DROPPED_TABLE + " TO bi_reader",
                    "CREATE TABLE sample." + ALTERED_TABLE + " (id integer, gone text)",
                    "GRANT SELECT ON sample." + ALTERED_TABLE + " TO bi_reader");
            SampleMysql.asSuperuser(
                    "CREATE TABLE sample." + UNKNOWN_TABLE + " (payload json, id int)",
                    "INSERT INTO sample." + UNKNOWN_TABLE + " VALUES ('{\"a\": 1}', 1), ('[2]', 2)",
                    "CREATE TABLE sample." + DROPPED_TABLE + " (id int)",
                    "CREATE TABLE sample." + ALTERED_TABLE + " (id int, gone varchar(32))");
            pg = saveDatasource("POSTGRESQL", SamplePg.host(), SamplePg.port(), SamplePg.DATABASE, SamplePg.READER,
                    SamplePg.READER_PASSWORD);
            mysql = saveDatasource("MYSQL", SampleMysql.host(), SampleMysql.port(), SampleMysql.DATABASE,
                    SampleMysql.READER, SampleMysql.READER_PASSWORD);
            sync.sync(pg);
            sync.sync(mysql);
        }
    }

    @AfterAll
    static void dropTables() throws SQLException {
        SamplePg.asSuperuser(
                "DROP TABLE IF EXISTS sample." + UNKNOWN_TABLE,
                "DROP TABLE IF EXISTS sample." + DROPPED_TABLE,
                "DROP TABLE IF EXISTS sample." + ALTERED_TABLE);
        SampleMysql.asSuperuser(
                "DROP TABLE IF EXISTS sample." + UNKNOWN_TABLE,
                "DROP TABLE IF EXISTS sample." + DROPPED_TABLE,
                "DROP TABLE IF EXISTS sample." + ALTERED_TABLE);
    }

    static long id(Db db) {
        return db == Db.PG ? pg : mysql;
    }

    @ParameterizedTest
    @EnumSource(Db.class)
    void previewReturnsOnlyVisibleFieldsWithDisplayNamesAndFieldIds(Db db, CapturedOutput output) throws Exception {
        JsonNode ds = createDataset(id(db), "sample", "regions");
        long datasetId = ds.get("id").asLong();

        // Hide the first field and rename the remaining ones
        List<Map<String, Object>> edits = new ArrayList<>();
        List<Long> expectedFieldIds = new ArrayList<>();
        List<String> expectedLabels = new ArrayList<>();
        int index = 0;
        for (JsonNode f : ds.get("fields")) {
            boolean hide = index == 0;
            String label = "列-" + index + "-" + f.get("columnName").asString();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", f.get("id").asLong());
            m.put("displayName", label);
            m.put("role", f.get("role").asString());
            m.put("defaultAggregation", f.get("defaultAggregation").isNull() ? null
                    : f.get("defaultAggregation").asString());
            m.put("hidden", hide);
            m.put("description", null);
            edits.add(m);
            if (!hide) {
                expectedFieldIds.add(f.get("id").asLong());
                expectedLabels.add(label);
            }
            index++;
        }
        ok(admin.send(putJson("/api/datasets/" + datasetId, Map.of(
                "name", ds.get("name").asString(), "fields", edits, "version", 0))));

        HttpResponse<String> response = admin.send(get("/api/datasets/" + datasetId + "/preview"));
        JsonNode preview = ok(response);
        String requestId = response.headers().firstValue("X-Request-Id").orElseThrow();

        assertThat(preview.get("columns")).hasSize(expectedFieldIds.size());
        for (int i = 0; i < expectedFieldIds.size(); i++) {
            JsonNode col = preview.get("columns").get(i);
            assertThat(col.get("key").asString()).isEqualTo("c" + i);
            assertThat(col.get("kind").asString()).isEqualTo("COLUMN");
            assertThat(col.get("fieldId").asLong()).isEqualTo(expectedFieldIds.get(i));
            assertThat(col.get("label").asString()).isEqualTo(expectedLabels.get(i));
        }
        assertThat(preview.get("rowCount").asInt()).isEqualTo(5);
        assertThat(preview.get("rows")).hasSize(5);
        preview.get("rows").forEach(row -> assertThat(row).hasSize(expectedFieldIds.size()));
        assertThat(preview.get("truncated").asBoolean()).isFalse();
        assertThat(preview.get("limit").asInt()).isEqualTo(100);
        // CR-004: match by requestId and structured fields (dual-compatible before and after sql= is removed in #321;
        // unsorted preview IR is verified by QueryServiceTest).
        List<String> executedLines = output.getAll().lines()
                .filter(l -> l.contains("query.executed") && l.contains(requestId))
                .toList();
        assertThat(executedLines).hasSize(1);
        assertThat(executedLines.getFirst())
                .contains("entry=DATASET_PREVIEW")
                .contains("datasourceId=" + id(db))
                .contains("rowCount=5")
                .contains("truncated=false");
    }

    @ParameterizedTest
    @EnumSource(Db.class)
    void largeDatasetPreviewTruncatesAtOneHundredRows(Db db) throws Exception {
        long datasetId = createDataset(id(db), "sample", "sales_orders").get("id").asLong();

        JsonNode preview = ok(admin.send(get("/api/datasets/" + datasetId + "/preview")));

        assertThat(preview.get("rowCount").asInt()).isEqualTo(100);
        assertThat(preview.get("rows")).hasSize(100);
        assertThat(preview.get("truncated").asBoolean()).isTrue();
        assertThat(preview.get("limit").asInt()).isEqualTo(100);
    }

    @ParameterizedTest
    @EnumSource(Db.class)
    void unknownFieldIsHiddenByDefaultAndSerializedAsNullOnceUnhidden(Db db) throws Exception {
        JsonNode ds = createDataset(id(db), "sample", UNKNOWN_TABLE);
        long datasetId = ds.get("id").asLong();

        // Default: payload (UNKNOWN) is hidden -> only id returned
        JsonNode initial = ok(admin.send(get("/api/datasets/" + datasetId + "/preview")));
        assertThat(texts(initial.get("columns"), "dataType")).containsExactly("INTEGER");

        // Unhide payload -> returned as UNKNOWN with null cells, still unsorted
        List<Map<String, Object>> edits = new ArrayList<>();
        for (JsonNode f : ds.get("fields")) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", f.get("id").asLong());
            m.put("displayName", f.get("columnName").asString().equals("payload") ? "原始报文" : "编号");
            m.put("role", f.get("role").asString());
            m.put("defaultAggregation", f.get("defaultAggregation").isNull() ? null
                    : f.get("defaultAggregation").asString());
            m.put("hidden", false);
            m.put("description", null);
            edits.add(m);
        }
        ok(admin.send(putJson("/api/datasets/" + datasetId, Map.of(
                "name", ds.get("name").asString(), "fields", edits, "version", 0))));

        JsonNode unhidden = ok(admin.send(get("/api/datasets/" + datasetId + "/preview")));
        assertThat(texts(unhidden.get("columns"), "dataType")).containsExactly("UNKNOWN", "INTEGER");
        assertThat(texts(unhidden.get("columns"), "label")).containsExactly("原始报文", "编号");
        assertThat(unhidden.get("rowCount").asInt()).isEqualTo(2);
        List<Long> ids = new ArrayList<>();
        unhidden.get("rows").forEach(row -> {
            assertThat(row.get(0).isNull()).isTrue();
            ids.add(row.get(1).asLong());
        });
        assertThat(ids).containsExactlyInAnyOrder(1L, 2L);
    }

    /** #145 contract gap #1: all fields hidden -> 200 with empty columns and rows, no DB query. */
    @Test
    void allFieldsHiddenReturnsEmptyPreviewWithoutRunningQuery(CapturedOutput output) throws Exception {
        JsonNode ds = createDataset(pg, "sample", "regions");
        long datasetId = ds.get("id").asLong();
        List<Map<String, Object>> allHidden = new ArrayList<>();
        for (JsonNode f : ds.get("fields")) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", f.get("id").asLong());
            m.put("displayName", f.get("displayName").asString());
            m.put("role", f.get("role").asString());
            m.put("defaultAggregation", f.get("defaultAggregation").isNull() ? null
                    : f.get("defaultAggregation").asString());
            m.put("hidden", true);
            m.put("description", null);
            allHidden.add(m);
        }
        ok(admin.send(putJson("/api/datasets/" + datasetId, Map.of(
                "name", ds.get("name").asString(), "fields", allHidden, "version", 0))));

        int beforeLogs = (int) output.getAll().lines().filter(l -> l.contains("query.executed")).count();
        JsonNode preview = ok(admin.send(get("/api/datasets/" + datasetId + "/preview")));

        assertThat(preview.get("columns")).isEmpty();
        assertThat(preview.get("rows")).isEmpty();
        assertThat(preview.get("rowCount").asInt()).isZero();
        assertThat(preview.get("truncated").asBoolean()).isFalse();
        assertThat(preview.get("limit").asInt()).isEqualTo(100);
        int afterLogs = (int) output.getAll().lines().filter(l -> l.contains("query.executed")).count();
        assertThat(afterLogs).isEqualTo(beforeLogs);
    }

    @ParameterizedTest
    @EnumSource(Db.class)
    void droppedTableOrColumnReturns502WithResyncHint(Db db) throws Exception {
        long droppedDs = createDataset(id(db), "sample", DROPPED_TABLE).get("id").asLong();
        long alteredDs = createDataset(id(db), "sample", ALTERED_TABLE).get("id").asLong();

        if (db == Db.PG) {
            SamplePg.asSuperuser("DROP TABLE sample." + DROPPED_TABLE,
                    "ALTER TABLE sample." + ALTERED_TABLE + " DROP COLUMN gone");
        } else {
            SampleMysql.asSuperuser("DROP TABLE sample." + DROPPED_TABLE,
                    "ALTER TABLE sample." + ALTERED_TABLE + " DROP COLUMN gone");
        }

        HttpResponse<String> tableGone = admin.send(get("/api/datasets/" + droppedDs + "/preview"));
        assertError(tableGone, 502, "QUERY_FAILED");
        JsonNode tableBody = JSON.readTree(tableGone.body());
        assertThat(tableBody.get("message").asString()).contains("重新同步元数据");
        assertThat(tableBody.at("/details/dbCode").asString()).isEqualTo(db == Db.PG ? "42P01" : "1146");

        HttpResponse<String> columnGone = admin.send(get("/api/datasets/" + alteredDs + "/preview"));
        assertError(columnGone, 502, "QUERY_FAILED");
        JsonNode colBody = JSON.readTree(columnGone.body());
        assertThat(colBody.get("message").asString()).contains("重新同步元数据");
        assertThat(colBody.at("/details/dbCode").asString()).isEqualTo(db == Db.PG ? "42703" : "1054");
    }

    @Test
    void missingDatasetPreviewIs404Dataset() throws Exception {
        HttpResponse<String> response = admin.send(get("/api/datasets/99999999/preview"));
        assertError(response, 404, "NOT_FOUND");
        assertThat(JSON.readTree(response.body()).at("/details/resourceType").asString()).isEqualTo("DATASET");
    }

    // ---- helpers -------------------------------------------------------------------------------

    private JsonNode createDataset(long datasourceId, String schema, String table) throws Exception {
        HttpResponse<String> response = admin.send(builder("/api/datasets")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of(
                        "name", "p-" + SEQUENCE.incrementAndGet(),
                        "datasourceId", datasourceId, "schema", schema, "table", table)))));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return JSON.readTree(response.body());
    }

    private long saveDatasource(String type, String host, int port, String database, String username, String password) {
        return jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'UTC', 'READ_ONLY', now(),
                        (SELECT id FROM app_user WHERE username = ?), now(), now())
                RETURNING id""")
                .params("t141p-" + SEQUENCE.incrementAndGet(), type, host, port, database, username,
                        cipher.encrypt(password), TestcontainersConfig.ADMIN_USERNAME)
                .query(Long.class).single();
    }

    private ApiClient login(String username, String password) throws Exception {
        ApiClient client = new ApiClient(port).withCsrf();
        int n = SEQUENCE.incrementAndGet();
        HttpResponse<String> response = client.send(builder("/api/auth/login").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(
                        Map.of("username", username, "password", password))))
                .header("X-Forwarded-For", "198.25." + (n / 250 % 250) + "." + (n % 250 + 1)));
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

    private HttpRequest.Builder putJson(String path, Object body) throws Exception {
        return builder(path).header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }

    private static List<String> texts(JsonNode array, String field) {
        List<String> values = new ArrayList<>();
        array.forEach(node -> values.add(node.get(field).asString()));
        return values;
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
        assertThat(json.get("requestId").asString()).isEqualTo(response.headers().firstValue("X-Request-Id").orElseThrow());
    }
}
