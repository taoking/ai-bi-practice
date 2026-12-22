package org.aibi.dataset;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.TestcontainersConfig;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.datasource.metadata.MetadataSyncService;
import org.aibi.support.ApiClient;
import org.aibi.support.SamplePg;
import org.junit.jupiter.api.AfterEach;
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
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.json.JsonMapper;

/**
 * Audit rows of dataset writes over real HTTP (PRD US-93, CR-005 §3.2～§3.5; openapi {@code AuditLog.details}): one
 * row per successful write, none for a refused one, no change without its row, and never any SQL text.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension.class)
@Import(TestcontainersConfig.class)
class DatasetAuditIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String PASSWORD = "Pass-word-1";
    private static final String CLIENT_IP = "203.0.113.65";
    private static final long MISSING = 999_999_999L;
    /** Free text and SQL literals, which must never reach the audit log (CR-005 §3.3, §3.4). */
    private static final String DESCRIPTION = "secret-description-a";
    private static final String NEW_DESCRIPTION = "secret-description-b";
    private static final String FIELD_TEXT = "secret-field-text";
    private static final String SQL_LITERAL = "secret_365_机密a";
    private static final String NEW_SQL_LITERAL = "secret_365_机密b";
    private static final String SQL = "SELECT region_code, region_name FROM \"sample\".\"regions\" WHERE region_name <> '"
            + SQL_LITERAL + "'";
    /** Keeps {@code region_code}, drops {@code region_name}, adds two columns. Saved without the semicolon. */
    private static final String NEW_SQL = "SELECT region_code, manager, opened_on FROM \"sample\".\"regions\""
            + " WHERE region_name <> '" + NEW_SQL_LITERAL + "';";

    private static Long datasourceId;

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

    @Autowired
    TransactionTemplate transactions;

    private long editorId;
    private ApiClient editor;
    private long adminId;
    private ApiClient admin;

    @BeforeEach
    void setUp() throws Exception {
        editorId = createUser("EDITOR");
        editor = login(editorId);
        adminId = createUser("ADMIN");
        admin = login(adminId);
        if (datasourceId == null) {
            datasourceId = jdbc.sql("""
                    INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext,
                                            timezone, privilege_level, privilege_checked_at, owner_id, created_at,
                                            updated_at)
                    VALUES ('dataset-audit', 'POSTGRESQL', ?, ?, ?, ?, ?, 'UTC', 'READ_ONLY', now(), ?, now(), now())
                    RETURNING id""")
                    .params(SamplePg.host(), SamplePg.port(), SamplePg.DATABASE, SamplePg.READER,
                            cipher.encrypt(SamplePg.READER_PASSWORD), adminId)
                    .query(Long.class).single();
            sync.sync(datasourceId);
        }
    }

    @AfterEach
    void dropRejection() {
        jdbc.sql("ALTER TABLE audit_log DROP CONSTRAINT IF EXISTS ck_test_reject").update();
    }

    /**
     * Every dataset write of openapi. Writes on a SQL dataset are sent by the ADMIN, the others by the EDITOR; both own
     * their dataset. In {@code details} and {@code log}, {@code $x} stands for a value known only at run time.
     */
    enum Write {
        CREATE_TABLE(false, "DATASET_CREATED", "Made",
                "{\"kind\": \"TABLE\", \"datasourceId\": $datasource, \"schema\": \"sample\", \"table\": \"regions\"}",
                "dataset created id=$id datasourceId=$datasource fields=4") {
            @Override
            HttpRequest.Builder request(DatasetAuditIT test, long target) {
                return test.post("/api/datasets", tableBody("Made", "regions"));
            }
        },
        CREATE_SQL(true, "DATASET_CREATED", "Made",
                "{\"kind\": \"SQL\", \"datasourceId\": $datasource, \"sqlLength\": $length, "
                        + "\"datasetSqlSha256\": \"$sha\"}",
                "sql dataset created id=$id datasourceId=$datasource fields=3") {
            @Override
            HttpRequest.Builder request(DatasetAuditIT test, long target) {
                return test.post("/api/datasets/sql", sqlBody("Made", NEW_SQL));
            }
        },
        UPDATE_NAME(false, "DATASET_UPDATED", "Renamed", changed("\"name\"", 0),
                "dataset updated id=$id fieldsChanged=false") {
            @Override
            HttpRequest.Builder request(DatasetAuditIT test, long target) {
                return test.update(target, "Renamed", DESCRIPTION, null);
            }
        },
        UPDATE_DESCRIPTION(false, "DATASET_UPDATED", "Before", changed("\"description\"", 0),
                "dataset updated id=$id fieldsChanged=false") {
            @Override
            HttpRequest.Builder request(DatasetAuditIT test, long target) {
                return test.update(target, "Before", NEW_DESCRIPTION, null);
            }
        },
        CLEAR_DESCRIPTION(false, "DATASET_UPDATED", "Before", changed("\"description\"", 0),
                "dataset updated id=$id fieldsChanged=false") {
            @Override
            HttpRequest.Builder request(DatasetAuditIT test, long target) {
                return test.update(target, "Before", null, null);
            }
        },
        /** Counts the fields that changed, not the settings changed (three here) nor the fields sent (four). */
        UPDATE_FIELDS(false, "DATASET_UPDATED", "Before", changed("\"fields\"", 2),
                "dataset updated id=$id fieldsChanged=true") {
            @Override
            HttpRequest.Builder request(DatasetAuditIT test, long target) {
                return test.update(target, "Before", DESCRIPTION, test.changedFields(target));
            }
        },
        UPDATE_EVERYTHING(false, "DATASET_UPDATED", "Renamed", changed("\"name\", \"description\", \"fields\"", 2),
                "dataset updated id=$id fieldsChanged=true") {
            @Override
            HttpRequest.Builder request(DatasetAuditIT test, long target) {
                return test.update(target, "Renamed", NEW_DESCRIPTION, test.changedFields(target));
            }
        },
        UPDATE_NOTHING(false, "DATASET_UPDATED", "Before", changed("", 0),
                "dataset updated id=$id fieldsChanged=false") {
            @Override
            HttpRequest.Builder request(DatasetAuditIT test, long target) {
                return test.update(target, "Before", DESCRIPTION, null);
            }
        },
        /** Compared as stored: names trimmed, whatever the order of the fields. */
        UPDATE_NOTHING_WRITTEN_DIFFERENTLY(false, "DATASET_UPDATED", "Before", changed("", 0),
                "dataset updated id=$id fieldsChanged=true") {
            @Override
            HttpRequest.Builder request(DatasetAuditIT test, long target) {
                List<Map<String, Object>> fields = new ArrayList<>(test.fields(target).reversed());
                fields.forEach(f -> f.put("displayName", "  " + f.get("displayName") + " "));
                return test.update(target, "  Before ", DESCRIPTION, fields);
            }
        },
        UPDATE_NAME_OF_SQL_DATASET(true, "DATASET_UPDATED", "Renamed", changed("\"name\"", 0),
                "dataset updated id=$id fieldsChanged=false") {
            @Override
            HttpRequest.Builder request(DatasetAuditIT test, long target) {
                return test.update(target, "Renamed", DESCRIPTION, null);
            }
        },
        UPDATE_SQL(true, "DATASET_SQL_UPDATED", "Before", SQL_CHANGE + "\"fieldsAdded\": 2, \"fieldsRemoved\": 1}",
                "sql dataset updated id=$id retained=1 added=2 removed=1") {
            @Override
            HttpRequest.Builder request(DatasetAuditIT test, long target) {
                return test.updateSql(target, NEW_SQL, 0);
            }
        },
        UPDATE_SQL_TO_THE_SAME(true, "DATASET_SQL_UPDATED", "Before",
                SQL_CHANGE + "\"fieldsAdded\": 0, \"fieldsRemoved\": 0}",
                "sql dataset updated id=$id retained=2 added=0 removed=0") {
            @Override
            HttpRequest.Builder request(DatasetAuditIT test, long target) {
                return test.updateSql(target, SQL, 0);
            }
        },
        DELETE_TABLE(false, "DATASET_DELETED", "Before", "{\"kind\": \"TABLE\", \"datasourceId\": $datasource}",
                "dataset deleted id=$id") {
            @Override
            HttpRequest.Builder request(DatasetAuditIT test, long target) {
                return test.delete(target);
            }
        },
        DELETE_SQL(true, "DATASET_DELETED", "Before", "{\"kind\": \"SQL\", \"datasourceId\": $datasource}",
                "dataset deleted id=$id") {
            @Override
            HttpRequest.Builder request(DatasetAuditIT test, long target) {
                return test.delete(target);
            }
        };

        final boolean onSqlDataset;
        final String action;
        final String targetName;
        final String details;
        final String log;

        Write(boolean onSqlDataset, String action, String targetName, String details, String log) {
            this.onSqlDataset = onSqlDataset;
            this.action = action;
            this.targetName = targetName;
            this.details = details;
            this.log = log;
        }

        abstract HttpRequest.Builder request(DatasetAuditIT test, long target);

        private static String changed(String fields, int count) {
            return "{\"changedFields\": [" + fields + "], \"changedFieldCount\": " + count + "}";
        }
    }

    private static final String SQL_CHANGE = "{\"sqlLengthFrom\": $oldLength, \"sqlLengthTo\": $length, "
            + "\"datasetSqlSha256From\": \"$oldSha\", \"datasetSqlSha256To\": \"$sha\", ";

    /** Of the SQL as stored; the hash is computed by the database, independently of the application. */
    private record StoredSql(String text, String sha) {
    }

    @ParameterizedTest
    @EnumSource(Write.class)
    void successfulWriteLeavesExactlyOneRow(Write write, CapturedOutput output) throws Exception {
        long existing = createTarget(write);
        StoredSql before = storedSql(existing);
        HttpRequest.Builder request = write.request(this, existing).header("X-Forwarded-For", CLIENT_IP);
        int rowsBefore = auditCount();
        int logStart = output.getAll().length();

        HttpResponse<String> response = client(write).send(request);

        assertThat(response.statusCode()).as(response.body()).isBetween(200, 204);
        assertThat(auditCount()).isEqualTo(rowsBefore + 1);
        long target = write.action.equals("DATASET_CREATED") ? id(response) : existing;
        Map<String, Object> row = jdbc.sql("SELECT * FROM audit_log WHERE request_id = ?").param(requestId(response))
                .query().singleRow();
        long actorId = write.onSqlDataset ? adminId : editorId;
        assertThat(row).containsEntry("action", write.action)
                .containsEntry("actor_type", "USER").containsEntry("actor_id", actorId)
                .containsEntry("actor_username", username(actorId))
                .containsEntry("actor_role", write.onSqlDataset ? "ADMIN" : "EDITOR")
                .containsEntry("target_type", "DATASET").containsEntry("target_id", target)
                .containsEntry("target_name", write.targetName)
                .containsEntry("client_ip", CLIENT_IP);
        String details = write.details.replace("$datasource", datasourceId.toString());
        if (details.contains("$oldSha")) {
            details = details.replace("$oldLength", String.valueOf(before.text().length()))
                    .replace("$oldSha", before.sha());
        }
        if (details.contains("$sha")) {
            StoredSql after = storedSql(target);
            assertThat(after.text()).doesNotEndWith(";");
            details = details.replace("$length", String.valueOf(after.text().length())).replace("$sha", after.sha());
        }
        assertThat(JSON.readTree(row.get("details").toString())).isEqualTo(JSON.readTree(details));

        // The whole row, not only details.
        String wholeRow = jdbc.sql("SELECT row_to_json(a)::text FROM audit_log a WHERE request_id = ?")
                .param(requestId(response)).query(String.class).single();
        assertThat(wholeRow).doesNotContain(SQL_LITERAL, NEW_SQL_LITERAL, DESCRIPTION, NEW_DESCRIPTION, FIELD_TEXT)
                .doesNotContainIgnoringCase("select", "where", "region_code");

        // The application log events are as before the audit log.
        String logLine = write.log.replace("$id", String.valueOf(target))
                .replace("$datasource", datasourceId.toString());
        assertThat(output.getAll().substring(logStart)).containsOnlyOnce("\"" + logLine + "\"");
    }

    /** CR-005 §3.5: the audit row cannot be written, so the operation does not happen either. */
    @ParameterizedTest
    @EnumSource(Write.class)
    void failedAuditInsertRollsTheWriteBack(Write write, CapturedOutput output) throws Exception {
        long target = createTarget(write);
        HttpRequest.Builder request = write.request(this, target);
        List<Map<String, Object>> datasetsBefore = allDatasets();
        List<Map<String, Object>> fieldsBefore = allFields();
        int rowsBefore = auditCount();
        int logStart = output.getAll().length();
        // NOT VALID: rows of earlier tests stay.
        jdbc.sql("ALTER TABLE audit_log ADD CONSTRAINT ck_test_reject CHECK (action NOT LIKE 'DATASET%') NOT VALID")
                .update();

        HttpResponse<String> response = client(write).send(request);

        assertError(response, 500, "INTERNAL_ERROR");
        assertThat(allDatasets()).isEqualTo(datasetsBefore);
        assertThat(allFields()).isEqualTo(fieldsBefore);
        assertThat(auditCount()).isEqualTo(rowsBefore);
        assertThat(response.body()).doesNotContain("audit", "ck_test_reject");
        // The success event is not logged for something that was rolled back, nor is any content of the request.
        assertThat(output.getAll().substring(logStart))
                .doesNotContain(write.log.substring(0, write.log.indexOf("$id")))
                .doesNotContain(SQL_LITERAL, NEW_SQL_LITERAL, DESCRIPTION, NEW_DESCRIPTION, FIELD_TEXT);
    }

    @Test
    void refusedWritesLeaveNoRow() throws Exception {
        long table = createTableDataset();
        long sql = createSqlDataset();
        long usedField = jdbc.sql("SELECT id FROM dataset_field WHERE dataset_id = ? AND column_name = 'region_name'")
                .param(sql).query(Long.class).single();
        insertFieldUsage(insertChart(sql), usedField);
        List<Map<String, Object>> incomplete = fields(table).subList(0, 1);
        ApiClient otherEditor = login(createUser("EDITOR"));
        ApiClient viewer = login(createUser("VIEWER"));
        ApiClient anonymous = new ApiClient(port).withCsrf();
        List<Map<String, Object>> datasetsBefore = allDatasets();
        List<Map<String, Object>> fieldsBefore = allFields();
        int rowsBefore = auditCount();

        assertError(editor.send(post("/api/datasets", tableBody(" ", "regions"))), 400, "VALIDATION_FAILED");
        assertError(editor.send(post("/api/datasets", tableBody("X", "no_such_table"))), 404, "NOT_FOUND");
        assertError(viewer.send(post("/api/datasets", tableBody("X", "regions"))), 403, "FORBIDDEN");
        assertError(anonymous.send(post("/api/datasets", tableBody("X", "regions"))), 401, "UNAUTHENTICATED");

        assertError(admin.send(post("/api/datasets/sql", sqlBody("X", "SELECT 1 AS a, 2 AS a"))), 400,
                "VALIDATION_FAILED");
        assertError(admin.send(post("/api/datasets/sql", sqlBody("X", "SELECT FROM WHERE"))), 422, "SQL_PARSE_ERROR");
        assertError(editor.send(post("/api/datasets/sql", sqlBody("X", SQL))), 403, "FORBIDDEN");

        assertError(editor.send(update(table, "X", null, incomplete)), 400, "VALIDATION_FAILED");
        assertError(editor.send(update(table, "X", null, null, 5)), 409, "VERSION_CONFLICT");
        assertError(editor.send(update(MISSING, "X", null, null)), 404, "NOT_FOUND");
        assertError(otherEditor.send(update(table, "X", null, null)), 403, "FORBIDDEN");
        assertError(viewer.send(update(table, "X", null, null)), 403, "FORBIDDEN");

        assertError(admin.send(updateSql(table, SQL, 0)), 400, "VALIDATION_FAILED");
        assertError(admin.send(updateSql(sql, SQL, 5)), 409, "VERSION_CONFLICT");
        assertError(admin.send(updateSql(MISSING, SQL, 0)), 404, "NOT_FOUND");
        assertError(admin.send(updateSql(sql, "SELECT FROM WHERE", 0)), 422, "SQL_PARSE_ERROR");
        assertError(admin.send(updateSql(sql, NEW_SQL, 0)), 422, "DATASET_FIELD_IN_USE");
        assertError(editor.send(updateSql(sql, SQL, 0)), 403, "FORBIDDEN");

        assertError(admin.send(delete(sql)), 409, "RESOURCE_IN_USE");
        assertError(editor.send(delete(MISSING)), 404, "NOT_FOUND");
        assertError(otherEditor.send(delete(table)), 403, "FORBIDDEN");
        assertError(viewer.send(delete(table)), 403, "FORBIDDEN");

        assertThat(allDatasets()).isEqualTo(datasetsBefore);
        assertThat(allFields()).isEqualTo(fieldsBefore);
        assertThat(auditCount()).isEqualTo(rowsBefore);
    }

    /** Two deletes wait behind an uncommitted rename: one deletes and records the new name, the other finds nothing. */
    @Test
    void concurrentDeletesLeaveOneRowWithTheLastName() throws Exception {
        long target = createTableDataset();
        int rowsBefore = auditCount();
        try (ExecutorService requests = Executors.newFixedThreadPool(2)) {
            List<Future<HttpResponse<String>>> deletes = transactions.execute(status -> {
                jdbc.sql("UPDATE dataset SET name = 'Renamed', version = version + 1 WHERE id = ?").param(target).update();
                List<Future<HttpResponse<String>>> started = List.of(
                        requests.submit(() -> editor.send(delete(target))),
                        requests.submit(() -> editor.send(delete(target))));
                awaitLockWaiters(2);
                return started;
            });

            assertThat(List.of(status(deletes.get(0)), status(deletes.get(1)))).containsExactlyInAnyOrder(204, 404);
        }

        assertThat(auditCount()).isEqualTo(rowsBefore + 1);
        assertThat(jdbc.sql("SELECT target_name FROM audit_log WHERE action = 'DATASET_DELETED' AND target_id = ?")
                .param(target).query(String.class).list()).containsExactly("Renamed");
    }

    /** Both updates have read the dataset before the delete ahead of them commits; only the delete is recorded. */
    @Test
    void updatesOvertakenByADeleteLeaveNoRow() throws Exception {
        long target = createSqlDataset();
        int rowsBefore = auditCount();
        try (ExecutorService requests = Executors.newFixedThreadPool(3)) {
            List<Future<HttpResponse<String>>> started = transactions.execute(status -> {
                jdbc.sql("SELECT id FROM dataset WHERE id = ? FOR UPDATE").param(target).query(Long.class).single();
                List<Future<HttpResponse<String>>> sent = new ArrayList<>();
                // One after the other: PostgreSQL grants the row lock in the order of the requests.
                sent.add(requests.submit(() -> admin.send(delete(target))));
                awaitLockWaiters(1);
                sent.add(requests.submit(() -> admin.send(update(target, "Renamed", null, null))));
                awaitLockWaiters(2);
                sent.add(requests.submit(() -> admin.send(updateSql(target, NEW_SQL, 0))));
                awaitLockWaiters(3);
                return sent;
            });

            assertThat(status(started.get(0))).isEqualTo(204);
            assertThat(status(started.get(1))).isEqualTo(404);
            assertThat(status(started.get(2))).isEqualTo(404);
        }

        assertThat(auditCount()).isEqualTo(rowsBefore + 1);
        assertThat(jdbc.sql("SELECT action FROM audit_log WHERE target_type = 'DATASET' AND target_id = ? ORDER BY id")
                .param(target).query(String.class).list()).containsExactly("DATASET_CREATED", "DATASET_DELETED");
    }

    /**
     * A chart being saved locks the dataset, then its fields (foreign keys). The delete waits at the dataset without
     * holding any field, so there is no deadlock, and it then sees the chart.
     */
    @Test
    void deleteWaitsForAChartBeingSavedAndIsRefusedWithoutARow() throws Exception {
        long target = createTableDataset();
        long field = jdbc.sql("SELECT min(id) FROM dataset_field WHERE dataset_id = ?").param(target)
                .query(Long.class).single();
        int rowsBefore = auditCount();
        try (ExecutorService requests = Executors.newSingleThreadExecutor()) {
            Future<HttpResponse<String>> delete = transactions.execute(status -> {
                long chart = insertChart(target);
                Future<HttpResponse<String>> started = requests.submit(() -> editor.send(delete(target)));
                awaitLockWaiters(1);
                insertFieldUsage(chart, field);
                return started;
            });

            assertError(delete.get(30, TimeUnit.SECONDS), 409, "RESOURCE_IN_USE");
        }

        assertThat(jdbc.sql("SELECT count(*) FROM dataset WHERE id = ?").param(target).query(Integer.class).single())
                .isEqualTo(1);
        assertThat(auditCount()).isEqualTo(rowsBefore);
    }

    // ---- helpers -----------------------------------------------------------------------------------

    private void awaitLockWaiters(int expected) {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(20));
        while (jdbc.sql("""
                SELECT count(*) FROM pg_stat_activity
                 WHERE datname = current_database() AND wait_event_type = 'Lock'""")
                .query(Integer.class).single() < expected) {
            assertThat(Instant.now()).as("requests waiting for the row lock").isBefore(deadline);
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }

    private static int status(Future<HttpResponse<String>> response) throws Exception {
        return response.get(30, TimeUnit.SECONDS).statusCode();
    }

    private static void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(JSON.readTree(response.body()).get("code").asString()).isEqualTo(code);
    }

    private static String requestId(HttpResponse<String> response) {
        return response.headers().firstValue("X-Request-Id").orElseThrow();
    }

    private static long id(HttpResponse<String> response) {
        return JSON.readTree(response.body()).get("id").asLong();
    }

    private ApiClient client(Write write) {
        return write.onSqlDataset ? admin : editor;
    }

    private HttpRequest.Builder post(String path, Map<String, Object> body) {
        return editor.request(path).header("Content-Type", "application/json").POST(json(body));
    }

    private HttpRequest.Builder put(String path, Map<String, Object> body) {
        return editor.request(path).header("Content-Type", "application/json").PUT(json(body));
    }

    private HttpRequest.Builder delete(long id) {
        return editor.request("/api/datasets/" + id).DELETE();
    }

    private HttpRequest.Builder updateSql(long id, String sql, long version) {
        return put("/api/datasets/" + id + "/sql", Map.of("sql", sql, "version", version));
    }

    private HttpRequest.Builder update(long id, String name, String description, List<Map<String, Object>> fields) {
        return update(id, name, description, fields, 0);
    }

    /** @param fields {@code null} leaves them out of the request */
    private HttpRequest.Builder update(long id, String name, String description, List<Map<String, Object>> fields,
            long version) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("description", description);
        if (fields != null) {
            body.put("fields", fields);
        }
        body.put("version", version);
        return put("/api/datasets/" + id, body);
    }

    private static HttpRequest.BodyPublisher json(Object value) {
        return HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(value));
    }

    private static Map<String, Object> tableBody(String name, String table) {
        return Map.of("name", name, "description", DESCRIPTION, "datasourceId", datasourceId, "schema", "sample",
                "table", table);
    }

    private static Map<String, Object> sqlBody(String name, String sql) {
        return Map.of("name", name, "description", DESCRIPTION, "datasourceId", datasourceId, "sql", sql);
    }

    private long createTarget(Write write) throws Exception {
        return write.onSqlDataset ? createSqlDataset() : createTableDataset();
    }

    /** "Before" on {@code sample.regions}, version 0, owned by the EDITOR. */
    private long createTableDataset() throws Exception {
        return created(editor.send(post("/api/datasets", tableBody("Before", "regions"))));
    }

    /** "Before" with {@link #SQL}, version 0, owned by the ADMIN. */
    private long createSqlDataset() throws Exception {
        return created(admin.send(post("/api/datasets/sql", sqlBody("Before", SQL))));
    }

    private static long created(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return id(response);
    }

    /** The fields as a request that changes nothing would send them. */
    private List<Map<String, Object>> fields(long datasetId) {
        return jdbc.sql("""
                SELECT id, display_name AS "displayName", role, default_aggregation AS "defaultAggregation", hidden,
                       description
                  FROM dataset_field WHERE dataset_id = ? ORDER BY ordinal""")
                .param(datasetId).query().listOfRows();
    }

    /** All fields, two of them with other settings. */
    private List<Map<String, Object>> changedFields(long datasetId) {
        List<Map<String, Object>> fields = fields(datasetId);
        fields.get(0).put("displayName", FIELD_TEXT);
        fields.get(0).put("description", FIELD_TEXT);
        fields.get(2).put("hidden", true);
        return fields;
    }

    private StoredSql storedSql(long datasetId) {
        return jdbc.sql("""
                SELECT sql_text, left(encode(sha256(convert_to(sql_text, 'UTF8')), 'hex'), 16) AS sha
                  FROM dataset WHERE id = ?""").param(datasetId)
                .query((rs, n) -> new StoredSql(rs.getString("sql_text"), rs.getString("sha"))).single();
    }

    private long insertChart(long datasetId) {
        return jdbc.sql("""
                INSERT INTO chart (name, chart_type, dataset_id, spec_version, spec, owner_id, created_at, updated_at)
                VALUES ('Uses it', 'TABLE', ?, 1, '{}', ?, now(), now()) RETURNING id""")
                .params(datasetId, editorId).query(Long.class).single();
    }

    private void insertFieldUsage(long chartId, long fieldId) {
        jdbc.sql("INSERT INTO chart_field_usage (chart_id, field_id) VALUES (?, ?)").params(chartId, fieldId).update();
    }

    private long createUser(String role) {
        String username = "dsaudit" + SEQUENCE.incrementAndGet();
        return jdbc.sql("""
                INSERT INTO app_user (username, display_name, role, enabled, password_hash, password_changed_at,
                                      created_at, updated_at)
                VALUES (?, ?, ?, true, ?, now(), now(), now()) RETURNING id""")
                .params(username, username, role, passwords.encode(PASSWORD)).query(Long.class).single();
    }

    private String username(long id) {
        return jdbc.sql("SELECT username FROM app_user WHERE id = ?").param(id).query(String.class).single();
    }

    private ApiClient login(long userId) throws Exception {
        ApiClient client = new ApiClient(port).withCsrf();
        HttpResponse<String> response = client.send(client.request("/api/auth/login")
                .header("Content-Type", "application/json")
                .POST(json(Map.of("username", username(userId), "password", PASSWORD))));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return client.withCsrf();
    }

    private List<Map<String, Object>> allDatasets() {
        return jdbc.sql("SELECT id, row_to_json(d)::text AS dataset FROM dataset d ORDER BY id").query().listOfRows();
    }

    private List<Map<String, Object>> allFields() {
        return jdbc.sql("SELECT * FROM dataset_field ORDER BY id").query().listOfRows();
    }

    private int auditCount() {
        return jdbc.sql("SELECT count(*) FROM audit_log").query(Integer.class).single();
    }
}
