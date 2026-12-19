package org.aibi.dataset;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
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
import org.springframework.security.crypto.password.PasswordEncoder;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * openapi {@code previewSourceTable} (PRD US-17, US-25, §2.3) on the sample PG and MySQL of US-18, after a real
 * metadata sync (#139): the first 100 rows of every synced column, unsorted, {@code UNKNOWN} values as null, a table
 * dropped since the sync → 502 asking to sync again, and the role checks of a role-restricted read endpoint.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfig.class)
@ExtendWith(OutputCaptureExtension.class)
class TablePreviewIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String USER_PASSWORD = "Pass-word-1";
    /** A table whose first column is UNKNOWN (#19); created per database and dropped afterwards. */
    private static final String UNKNOWN_FIRST = "t140_unknown_first";
    /** Synced, then dropped from the database. */
    private static final String DROPPED = "t140_dropped";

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
    PasswordEncoder passwords;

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
                    "CREATE TABLE sample." + UNKNOWN_FIRST + " (payload jsonb, id integer)",
                    "INSERT INTO sample." + UNKNOWN_FIRST + " VALUES ('{\"a\": 1}', 1), ('[2]', 2)",
                    "GRANT SELECT ON sample." + UNKNOWN_FIRST + " TO bi_reader",
                    "CREATE TABLE sample." + DROPPED + " (id integer)",
                    "GRANT SELECT ON sample." + DROPPED + " TO bi_reader");
            SampleMysql.asSuperuser(
                    "CREATE TABLE sample." + UNKNOWN_FIRST + " (payload json, id int)",
                    "INSERT INTO sample." + UNKNOWN_FIRST + " VALUES ('{\"a\": 1}', 1), ('[2]', 2)",
                    "CREATE TABLE sample." + DROPPED + " (id int)");
            pg = save("POSTGRESQL", SamplePg.host(), SamplePg.port(), SamplePg.DATABASE, SamplePg.READER,
                    SamplePg.READER_PASSWORD);
            mysql = save("MYSQL", SampleMysql.host(), SampleMysql.port(), SampleMysql.DATABASE, SampleMysql.READER,
                    SampleMysql.READER_PASSWORD);
            sync.sync(pg);
            sync.sync(mysql);
            SamplePg.asSuperuser("DROP TABLE sample." + DROPPED);
            SampleMysql.asSuperuser("DROP TABLE sample." + DROPPED);
        }
    }

    @AfterAll
    static void dropTables() throws SQLException {
        SamplePg.asSuperuser("DROP TABLE IF EXISTS sample." + UNKNOWN_FIRST, "DROP TABLE IF EXISTS sample." + DROPPED);
        SampleMysql.asSuperuser("DROP TABLE IF EXISTS sample." + UNKNOWN_FIRST, "DROP TABLE IF EXISTS sample." + DROPPED);
    }

    static long id(Db db) {
        return db == Db.PG ? pg : mysql;
    }

    // ---- result (US-17, US-25) ---------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(Db.class)
    void previewHasEverySyncedColumnWithItsNameAndType(Db db) throws Exception {
        JsonNode result = ok(admin.send(get(previewPath(id(db), "sample", "regions"))));

        JsonNode columns = ok(admin.send(get(columnsPath(id(db), "sample", "regions"))));
        List<String> names = texts(columns, "name");
        assertThat(texts(result.get("columns"), "label")).containsExactlyElementsOf(names);
        assertThat(texts(result.get("columns"), "dataType")).containsExactlyElementsOf(texts(columns, "dataType"));
        for (int i = 0; i < names.size(); i++) {
            JsonNode column = result.get("columns").get(i);
            assertThat(column.get("key").asString()).isEqualTo("c" + i);
            assertThat(column.get("kind").asString()).isEqualTo("COLUMN");
            assertThat(column.get("fieldId").isNull()).isTrue();
        }
        // sample.regions has 5 rows (US-18).
        assertThat(result.get("rowCount").asInt()).isEqualTo(5);
        assertThat(result.get("rows")).hasSize(5);
        assertThat(result.get("truncated").asBoolean()).isFalse();
        assertThat(result.get("limit").asInt()).isEqualTo(100);
    }

    @ParameterizedTest
    @EnumSource(Db.class)
    void aLargeTableShowsTheFirstHundredRowsAsTruncated(Db db) throws Exception {
        JsonNode result = ok(admin.send(get(previewPath(id(db), "sample", "sales_orders"))));

        assertThat(result.get("rowCount").asInt()).isEqualTo(100);
        assertThat(result.get("rows")).hasSize(100);
        assertThat(result.get("truncated").asBoolean()).isTrue();
        assertThat(result.get("limit").asInt()).isEqualTo(100);
    }

    /** #19: an UNKNOWN first column does not break the preview, which does not sort; its values are null. */
    @ParameterizedTest
    @EnumSource(Db.class)
    void unknownColumnsAreNullAndThePreviewIsNotSorted(Db db, CapturedOutput output) throws Exception {
        HttpResponse<String> response = admin.send(get(previewPath(id(db), "sample", UNKNOWN_FIRST)));
        JsonNode result = ok(response);
        String requestId = response.headers().firstValue("X-Request-Id").orElseThrow();

        assertThat(texts(result.get("columns"), "dataType")).containsExactly("UNKNOWN", "INTEGER");
        assertThat(result.get("rowCount").asInt()).isEqualTo(2);
        List<Long> ids = new ArrayList<>();
        result.get("rows").forEach(row -> {
            assertThat(row.get(0).isNull()).as(row.toString()).isTrue();
            ids.add(row.get(1).asLong());
        });
        assertThat(ids).containsExactlyInAnyOrder(1L, 2L);
        // CR-004: match by requestId and structured fields (dual-compatible before and after sql= is removed in #321;
        // unsorted preview IR is verified by QueryServiceTest).
        List<String> executedLines = output.getAll().lines()
                .filter(l -> l.contains("query.executed") && l.contains(requestId))
                .toList();
        assertThat(executedLines).hasSize(1);
        assertThat(executedLines.getFirst())
                .contains("entry=TABLE_PREVIEW")
                .contains("datasourceId=" + id(db))
                .contains("rowCount=2")
                .contains("truncated=false");
    }

    // ---- errors ------------------------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(Db.class)
    void aTableDroppedSinceTheSyncIsQueryFailedAskingToSyncAgain(Db db) throws Exception {
        HttpResponse<String> response = admin.send(get(previewPath(id(db), "sample", DROPPED)));

        assertError(response, 502, "QUERY_FAILED");
        JsonNode body = JSON.readTree(response.body());
        assertThat(body.get("message").asString()).contains("重新同步元数据");
        assertThat(body.at("/details/dbCode").asString()).isEqualTo(db == Db.PG ? "42P01" : "1146");
    }

    @Test
    void tablesNotInTheMetadataOrAMissingDatasourceAreNotFound() throws Exception {
        assertNotFound(admin.send(get(previewPath(pg + 100_000, "sample", "regions"))), "DATASOURCE");
        assertNotFound(admin.send(get(previewPath(pg, "sample", "no_such_table"))), "TABLE");
        // Exact match only: the request selects a synced table, it is never put into SQL itself.
        assertNotFound(admin.send(get(previewPath(pg, "sample", "Regions"))), "TABLE");
        assertNotFound(admin.send(get(previewPath(pg, "public", "regions"))), "TABLE");
        assertNotFound(admin.send(get(previewPath(pg, "sample", "regions\"; DROP TABLE sample.regions; --"))), "TABLE");
        assertNotFound(admin.send(get(previewPath(pg, "sample", "regions\u0000"))), "TABLE");
        // Never synced.
        long never = save("POSTGRESQL", SamplePg.host(), SamplePg.port(), SamplePg.DATABASE, SamplePg.READER,
                SamplePg.READER_PASSWORD);
        assertNotFound(admin.send(get(previewPath(never, "sample", "regions"))), "TABLE");
    }

    @Test
    void missingNamesAndMalformedIdAreBadRequest() throws Exception {
        assertError(admin.send(get("/api/datasources/" + pg + "/table-preview?schema=sample")), 400, "BAD_REQUEST");
        assertError(admin.send(get("/api/datasources/" + pg + "/table-preview?table=regions")), 400, "BAD_REQUEST");
        assertError(admin.send(get("/api/datasources/abc/table-preview?schema=sample&table=regions")), 400,
                "BAD_REQUEST");
    }

    @Test
    void nameLengthsAreValidatedBeforeTheRoleCheck() throws Exception {
        ApiClient viewer = loginAs(createUser("VIEWER"));
        String max = "a".repeat(254) + "😀";
        for (ApiClient client : List.of(admin, viewer)) {
            for (String invalid : List.of("", max + "x")) {
                assertError(client.send(get(previewPath(pg, invalid, "regions"))), 400, "VALIDATION_FAILED");
                assertError(client.send(get(previewPath(pg, "sample", invalid))), 400, "VALIDATION_FAILED");
            }
        }
        assertError(viewer.send(get(previewPath(pg, max, max))), 403, "FORBIDDEN");
    }

    // ---- roles (PRD §1, §2.3: a role-restricted read endpoint) --------------------------------------

    @Test
    void previewNeedsASession() throws Exception {
        assertError(new ApiClient(port).send(get(previewPath(pg, "sample", "regions"))), 401, "UNAUTHENTICATED");
    }

    @Test
    void previewIsNotForViewers() throws Exception {
        assertError(loginAs(createUser("VIEWER")).send(get(previewPath(pg, "sample", "regions"))), 403, "FORBIDDEN");
    }

    @Test
    void editorsSeeTheSamePreviewAsAdmins() throws Exception {
        JsonNode editor = ok(loginAs(createUser("EDITOR")).send(get(previewPath(pg, "sample", "regions"))));

        assertThat(editor.get("columns")).isEqualTo(ok(admin.send(get(previewPath(pg, "sample", "regions")))).get("columns"));
        assertThat(editor.get("rowCount").asInt()).isEqualTo(5);
    }

    // ---- helpers -----------------------------------------------------------------------------------

    long save(String type, String host, int port, String database, String username, String password) {
        return jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'UTC', 'READ_ONLY', now(),
                        (SELECT id FROM app_user WHERE username = ?), now(), now())
                RETURNING id""")
                .params("t140-" + SEQUENCE.incrementAndGet(), type, host, port, database, username,
                        cipher.encrypt(password), TestcontainersConfig.ADMIN_USERNAME)
                .query(Long.class).single();
    }

    private long createUser(String role) {
        String username = "previewuser" + SEQUENCE.incrementAndGet();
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
                .header("X-Forwarded-For", "198.22." + (n / 250 % 250) + "." + (n % 250 + 1)));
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

    static String previewPath(long id, String schema, String table) {
        return "/api/datasources/" + id + "/table-preview?schema=" + encode(schema) + "&table=" + encode(table);
    }

    static String columnsPath(long id, String schema, String table) {
        return "/api/datasources/" + id + "/columns?schema=" + encode(schema) + "&table=" + encode(table);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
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

    private static void assertNotFound(HttpResponse<String> response, String resourceType) {
        assertError(response, 404, "NOT_FOUND");
        assertThat(JSON.readTree(response.body()).at("/details/resourceType").asString()).isEqualTo(resourceType);
    }

    static void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        JsonNode json = JSON.readTree(response.body());
        assertThat(json.get("code").asString()).as(response.body()).isEqualTo(code);
        assertThat(json.get("message").asString()).isNotBlank();
        assertThat(json.get("requestId").asString()).isEqualTo(response.headers().firstValue("X-Request-Id").orElseThrow());
    }
}
