package org.aibi.datasource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.aibi.TestcontainersConfig;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.datasource.metadata.MetadataSyncExecutor;
import org.aibi.datasource.pool.DatasourcePoolRegistry;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Audit rows of datasource management over real HTTP (PRD US-93, CR-005 §3.2, §3.3, §3.5; openapi
 * {@code AuditLog.details}): one row per successful write plus one for an acknowledged write risk, none for a refused
 * write, and no change without its rows. The background sync after a create is held back ({@link MetadataSyncExecutor}
 * is a mock); its own audit rows belong to {@code datasource.metadata}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension.class)
@Import(TestcontainersConfig.class)
class DatasourceAuditIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String CLIENT_IP = "203.0.113.64";
    private static final String WRONG_PASSWORD = "Wrong-Pass-364";

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    CredentialCipher cipher;

    @Autowired
    DatasourcePoolRegistry pools;

    @Autowired
    TransactionTemplate transactions;

    @Autowired
    PostgreSQLContainer metadb;

    @MockitoBean
    MetadataSyncExecutor syncExecutor;

    private ApiClient admin;
    private long adminId;

    @BeforeEach
    void signIn() throws Exception {
        when(syncExecutor.submit(any())).thenReturn(true);
        admin = login();
        adminId = jdbc.sql("SELECT id FROM app_user WHERE username = ?").param(TestcontainersConfig.ADMIN_USERNAME)
                .query(Long.class).single();
    }

    @AfterEach
    void acceptAuditRows() {
        jdbc.sql("ALTER TABLE audit_log DROP CONSTRAINT IF EXISTS ck_test_reject").update();
    }

    /**
     * Every datasource write of openapi. {@code details} is what the first row must hold; {@code acknowledges} says
     * that a second one, {@code DATASOURCE_WRITE_RISK_ACKNOWLEDGED}, must follow.
     */
    enum Write {
        CREATE("DATASOURCE_CREATED", false, "datasource created id=%d level=READ_ONLY") {
            @Override
            HttpRequest.Builder request(DatasourceAuditIT test, long target) {
                return test.create(readerBody(uniqueName()));
            }

            @Override
            Map<String, Object> details() {
                return createdDetails(SamplePg.READER, "READ_ONLY");
            }
        },
        CREATE_WITH_WRITE_RISK("DATASOURCE_CREATED", true, "datasource created id=%d level=WRITABLE") {
            @Override
            HttpRequest.Builder request(DatasourceAuditIT test, long target) {
                return test.create(writerBody(uniqueName(), true));
            }

            @Override
            Map<String, Object> details() {
                return createdDetails(SamplePg.WRITER, "WRITABLE");
            }
        },
        UPDATE_NAME_DESCRIPTION_TIMEZONE("DATASOURCE_UPDATED", false, null) {
            @Override
            HttpRequest.Builder request(DatasourceAuditIT test, long target) {
                return test.update(target, Map.of("name", uniqueName(), "description", "Secret-free text",
                        "timezone", "Asia/Tokyo"));
            }

            @Override
            Map<String, Object> details() {
                return Map.of("changedFields", List.of("name", "description", "timezone"),
                        "changes", Map.of("timezone", Map.of("from", "UTC", "to", "Asia/Tokyo")));
            }
        },
        /** An empty password means "keep it" and the name is compared as it is stored, without surrounding blanks. */
        UPDATE_NOTHING("DATASOURCE_UPDATED", false, null) {
            @Override
            HttpRequest.Builder request(DatasourceAuditIT test, long target) {
                return test.update(target, Map.of("name", "  " + test.name(target) + "  ", "password", "",
                        "acknowledgeWriteRisk", true));
            }

            @Override
            Map<String, Object> details() {
                return Map.of("changedFields", List.of());
            }
        },
        UPDATE_PASSWORD("DATASOURCE_UPDATED", false, "datasource connection changed id=%d level=READ_ONLY") {
            @Override
            HttpRequest.Builder request(DatasourceAuditIT test, long target) {
                // Acknowledging is not needed for a read-only account, so it leaves no row either.
                return test.update(target, Map.of("password", SamplePg.READER_PASSWORD, "acknowledgeWriteRisk", true));
            }

            @Override
            Map<String, Object> details() {
                return Map.of("changedFields", List.of("password"));
            }
        },
        UPDATE_ACCOUNT_WITH_WRITE_RISK("DATASOURCE_UPDATED", true,
                "datasource connection changed id=%d level=WRITABLE") {
            @Override
            HttpRequest.Builder request(DatasourceAuditIT test, long target) {
                return test.update(target, Map.of("username", SamplePg.WRITER, "password", SamplePg.WRITER_PASSWORD,
                        "acknowledgeWriteRisk", true));
            }

            @Override
            Map<String, Object> details() {
                return Map.of("changedFields", List.of("username", "password"),
                        "changes", Map.of("username", Map.of("from", SamplePg.READER, "to", SamplePg.WRITER)));
            }
        },
        DELETE("DATASOURCE_DELETED", false, "datasource deleted id=%d") {
            @Override
            HttpRequest.Builder request(DatasourceAuditIT test, long target) {
                return test.delete(target);
            }

            @Override
            Map<String, Object> details() {
                return Map.of("type", "POSTGRESQL");
            }
        };

        final String action;
        final boolean acknowledges;
        final String logLine;

        Write(String action, boolean acknowledges, String logLine) {
            this.action = action;
            this.acknowledges = acknowledges;
            this.logLine = logLine;
        }

        abstract HttpRequest.Builder request(DatasourceAuditIT test, long target);

        abstract Map<String, Object> details();

        boolean creates() {
            return this == CREATE || this == CREATE_WITH_WRITE_RISK;
        }

        static Map<String, Object> createdDetails(String username, String level) {
            return Map.of("type", "POSTGRESQL", "host", SamplePg.host(), "port", SamplePg.port(),
                    "database", SamplePg.DATABASE, "username", username, "privilegeLevel", level);
        }
    }

    @ParameterizedTest
    @EnumSource(Write.class)
    void successfulWriteLeavesItsRows(Write write, CapturedOutput output) throws Exception {
        long existing = insertReader();
        String ciphertextBefore = ciphertext(existing);
        String nameBefore = name(existing);
        int rowsBefore = auditCount();

        HttpResponse<String> response = admin.send(write.request(this, existing).header("X-Forwarded-For", CLIENT_IP));

        assertThat(response.statusCode()).as(response.body()).isBetween(200, 204);
        long target = write.creates() ? JSON.readTree(response.body()).get("id").asLong() : existing;
        String name = write == Write.DELETE ? nameBefore : name(target);
        List<Map<String, Object>> rows = jdbc.sql("SELECT * FROM audit_log WHERE request_id = ? ORDER BY id")
                .param(requestId(response)).query().listOfRows();
        assertThat(rows).extracting(row -> row.get("action")).isEqualTo(write.acknowledges
                ? List.of(write.action, "DATASOURCE_WRITE_RISK_ACKNOWLEDGED") : List.of(write.action));
        assertThat(auditCount()).isEqualTo(rowsBefore + rows.size());
        assertThat(rows).allSatisfy(row -> assertThat(row)
                .containsEntry("actor_type", "USER").containsEntry("actor_id", adminId)
                .containsEntry("actor_username", TestcontainersConfig.ADMIN_USERNAME).containsEntry("actor_role", "ADMIN")
                .containsEntry("target_type", "DATASOURCE").containsEntry("target_id", target)
                .containsEntry("target_name", name)
                .containsEntry("client_ip", CLIENT_IP));
        assertThat(details(rows.getFirst())).isEqualTo(json(write.details()));
        if (write.acknowledges) {
            int findings = jdbc.sql("SELECT jsonb_array_length(privilege_findings) FROM datasource WHERE id = ?")
                    .param(target).query(Integer.class).single();
            assertThat(findings).isPositive();
            assertThat(details(rows.getLast()))
                    .isEqualTo(json(Map.of("privilegeLevel", "WRITABLE", "findingCount", findings)));
        }

        // The whole rows, not only details: no password, no ciphertext (CR-005 §3.3). Nor in the application log.
        String wholeRows = jdbc.sql("SELECT json_agg(a)::text FROM audit_log a WHERE request_id = ?")
                .param(requestId(response)).query(String.class).single();
        assertNoSecrets(wholeRows, ciphertextBefore);
        assertNoSecrets(output.getAll(), ciphertextBefore);
        if (write != Write.DELETE) {
            assertNoSecrets(wholeRows, ciphertext(target));
            assertNoSecrets(output.getAll(), ciphertext(target));
        }
        if (write.logLine != null) {
            assertThat(output.getAll()).containsOnlyOnce("\"" + write.logLine.formatted(target) + "\"");
        }
        String acknowledged = "datasource.write_risk_acknowledged datasourceId=" + target + " acknowledgedBy=" + adminId
                + " level=WRITABLE";
        if (write.acknowledges) {
            assertThat(output.getAll()).containsOnlyOnce("\"" + acknowledged + "\"");
        } else {
            assertThat(output.getAll()).doesNotContain("datasource.write_risk_acknowledged");
        }
    }

    /** CR-005 §3.5: the audit row cannot be written, so the operation does not happen either. */
    @ParameterizedTest
    @EnumSource(Write.class)
    void failedAuditInsertRollsTheWriteBack(Write write, CapturedOutput output) throws Exception {
        assertRolledBack(write, "DATASOURCE%", output);
    }

    /** The second row fails: the datasource and the first row, inserted already, go as well. */
    @ParameterizedTest
    @EnumSource(value = Write.class, names = {"CREATE_WITH_WRITE_RISK", "UPDATE_ACCOUNT_WITH_WRITE_RISK"})
    void failedAcknowledgementRowRollsTheWriteBack(Write write, CapturedOutput output) throws Exception {
        assertRolledBack(write, "DATASOURCE_WRITE_RISK%", output);
    }

    private void assertRolledBack(Write write, String rejectedActions, CapturedOutput output) throws Exception {
        long target = insertReader();
        List<Map<String, Object>> datasourcesBefore = allDatasources();
        int rowsBefore = auditCount();
        // NOT VALID: rows of earlier tests stay.
        jdbc.sql("ALTER TABLE audit_log ADD CONSTRAINT ck_test_reject CHECK (action NOT LIKE '" + rejectedActions
                + "') NOT VALID").update();

        try (Connection pooled = pools.borrow(target)) {
            HttpResponse<String> response = admin.send(write.request(this, target));

            assertError(response, 500, "INTERNAL_ERROR");
            assertThat(response.body()).doesNotContain("audit", "ck_test_reject");
            assertThat(pooled.isValid(2)).as("the settings did not change, so the pool stays").isTrue();
        }
        assertThat(allDatasources()).isEqualTo(datasourcesBefore);
        assertThat(auditCount()).isEqualTo(rowsBefore);
        verify(syncExecutor, never()).submit(any());
        assertNoSecrets(output.getAll(), ciphertext(target));
        // The success events are not logged for something that was rolled back.
        assertThat(output.getAll()).doesNotContain("datasource created id=", "datasource connection changed id=",
                "datasource deleted id=", "datasource.write_risk_acknowledged");
    }

    /** US-10, 架构 §2.13.2: the first sync is handed over after the commit, so its thread finds the datasource. */
    @Test
    void firstSyncIsSubmittedAfterTheCommit() throws Exception {
        String name = uniqueName();
        AtomicReference<List<Integer>> seen = new AtomicReference<>();
        when(syncExecutor.submit(any())).thenAnswer(invocation -> {
            // Another thread has another connection: it only sees what is committed.
            seen.set(CompletableFuture.supplyAsync(() -> List.of(
                    jdbc.sql("SELECT count(*) FROM datasource WHERE name = ?").param(name).query(Integer.class).single(),
                    jdbc.sql("SELECT count(*) FROM audit_log WHERE target_type = 'DATASOURCE' AND target_name = ?")
                            .param(name).query(Integer.class).single())).get(10, TimeUnit.SECONDS));
            return true;
        });

        HttpResponse<String> response = admin.send(create(readerBody(name)));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        verify(syncExecutor).submit(any());
        assertThat(seen.get()).containsExactly(1, 1);
    }

    /** Only name, description and time zone changed: the earlier acknowledgement stays, but is not a new one. */
    @Test
    void renamingAnAcknowledgedDatasourceIsNoNewAcknowledgement() throws Exception {
        HttpResponse<String> created = admin.send(create(writerBody(uniqueName(), true)));
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        long id = JSON.readTree(created.body()).get("id").asLong();

        HttpResponse<String> renamed = admin.send(update(id, Map.of("name", uniqueName(), "acknowledgeWriteRisk", true)));

        assertThat(renamed.statusCode()).as(renamed.body()).isEqualTo(200);
        assertThat(JSON.readTree(renamed.body()).at("/writeRiskAcknowledgement/userId").asLong()).isEqualTo(adminId);
        assertThat(actions(renamed)).containsExactly("DATASOURCE_UPDATED");
    }

    /**
     * Two deletes wait for a rename that holds the row: one deletes and records the new name, the other finds nothing
     * and leaves no row.
     */
    @Test
    void concurrentDeletesLeaveOneRowWithTheLastName() throws Exception {
        long id = insertReader();
        String lastName = uniqueName();
        ApiClient second = login();
        int rowsBefore = auditCount();

        List<CompletableFuture<HttpResponse<String>>> deletes = transactions.execute(status -> {
            jdbc.sql("UPDATE datasource SET name = ? WHERE id = ?").params(lastName, id).update();
            List<CompletableFuture<HttpResponse<String>>> started = List.of(admin, second).stream()
                    .map(client -> CompletableFuture.supplyAsync(() -> send(client, delete(id)))).toList();
            awaitBlockedSessions(2);
            return started;
        });
        List<HttpResponse<String>> responses = deletes.stream().map(f -> f.orTimeout(30, TimeUnit.SECONDS).join()).toList();

        assertThat(responses).extracting(HttpResponse::statusCode).containsExactlyInAnyOrder(204, 404);
        assertThat(auditCount()).isEqualTo(rowsBefore + 1);
        assertThat(jdbc.sql("SELECT target_name FROM audit_log WHERE action = 'DATASOURCE_DELETED' AND target_id = ?")
                .param(id).query(String.class).list()).containsExactly(lastName);
    }

    /**
     * The write-back of a sync ({@code SourceTableQueries.replace}) locks the sync row and then, through the foreign
     * key of {@code source_table}, the datasource. A delete arriving in between takes them in the same order and waits.
     */
    @Test
    void deleteDuringTheWriteBackOfASyncWaitsInsteadOfDeadlocking() {
        long id = insertReader();
        jdbc.sql("""
                INSERT INTO datasource_sync (datasource_id, run_id, status, started_at, truncated)
                VALUES (?, 1, 'RUNNING', now(), false)""").param(id).update();
        int rowsBefore = auditCount();

        CompletableFuture<HttpResponse<String>> delete = transactions.execute(status -> {
            jdbc.sql("SELECT 1 FROM datasource_sync WHERE datasource_id = ? FOR UPDATE").param(id).query(Integer.class).single();
            CompletableFuture<HttpResponse<String>> started = CompletableFuture.supplyAsync(() -> send(admin, delete(id)));
            awaitBlockedSessions(1);
            jdbc.sql("""
                    INSERT INTO source_table (datasource_id, schema_name, table_name, table_type)
                    VALUES (?, 'sample', 'regions', 'TABLE')""").param(id).update();
            return started;
        });

        HttpResponse<String> response = delete.orTimeout(30, TimeUnit.SECONDS).join();
        assertThat(response.statusCode()).as(response.body()).isEqualTo(204);
        assertThat(auditCount()).isEqualTo(rowsBefore + 1);
        assertThat(jdbc.sql("SELECT count(*) FROM source_table WHERE datasource_id = ?").param(id).query(Integer.class)
                .single()).isZero();
    }

    @Test
    void refusedWritesLeaveNoRow() throws Exception {
        long target = insertReader();
        long other = insertReader();
        long referenced = insertReader();
        long dataset = jdbc.sql("""
                INSERT INTO dataset (name, kind, datasource_id, source_schema, source_table, owner_id, created_at, updated_at)
                VALUES (?, 'TABLE', ?, 'sample', 'regions', ?, now(), now()) RETURNING id""")
                .params("ds-audit-" + referenced, referenced, adminId).query(Long.class).single();
        List<Map<String, Object>> datasourcesBefore = allDatasources();
        int rowsBefore = auditCount();
        long missing = 999_999_999L;
        Map<String, Object> wrongPassword = readerBody(uniqueName());
        wrongPassword.put("password", WRONG_PASSWORD);
        Map<String, Object> superuser = readerBody(uniqueName());
        superuser.putAll(Map.of("username", SamplePg.SUPERUSER, "password", SamplePg.SUPERUSER_PASSWORD,
                "acknowledgeWriteRisk", true));
        Map<String, Object> forbidden = readerBody(uniqueName());
        forbidden.putAll(Map.of("host", metadb.getHost(), "port",
                metadb.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT), "database", metadb.getDatabaseName()));
        Map<String, Object> unknown = readerBody(uniqueName());
        unknown.put("version", 0);

        assertError(admin.send(create(readerBody(" "))), 400, "VALIDATION_FAILED");
        assertError(admin.send(create(readerBody(name(target).toUpperCase()))), 409, "DUPLICATE_NAME");
        assertError(admin.send(create(forbidden)), 422, "DATASOURCE_TARGET_FORBIDDEN");
        assertError(admin.send(create(wrongPassword)), 422, "DATASOURCE_CONNECTION_FAILED");
        assertError(admin.send(create(superuser)), 422, "DATASOURCE_SUPERUSER_FORBIDDEN");
        assertError(admin.send(create(writerBody(uniqueName(), false))), 422, "DATASOURCE_WRITE_RISK_UNACKNOWLEDGED");
        assertError(admin.send(put(missing, unknown)), 404, "NOT_FOUND");
        assertError(admin.send(update(target, Map.of("type", "MYSQL"))), 400, "VALIDATION_FAILED");
        assertError(admin.send(update(target, Map.of("version", 5))), 409, "VERSION_CONFLICT");
        assertError(admin.send(update(target, Map.of("username", SamplePg.WRITER))), 400, "VALIDATION_FAILED");
        assertError(admin.send(update(target, Map.of("name", name(other)))), 409, "DUPLICATE_NAME");
        assertError(admin.send(update(target, Map.of("password", WRONG_PASSWORD))), 422, "DATASOURCE_CONNECTION_FAILED");
        assertError(admin.send(update(target, Map.of("username", SamplePg.WRITER, "password", SamplePg.WRITER_PASSWORD))),
                422, "DATASOURCE_WRITE_RISK_UNACKNOWLEDGED");
        assertError(admin.send(delete(missing)), 404, "NOT_FOUND");
        assertError(admin.send(delete(referenced)), 409, "RESOURCE_IN_USE");

        assertThat(allDatasources()).isEqualTo(datasourcesBefore);
        assertThat(auditCount()).isEqualTo(rowsBefore);
        verify(syncExecutor, never()).submit(any());
        jdbc.sql("DELETE FROM dataset WHERE id = ?").param(dataset).update();
    }

    // ---- helpers -----------------------------------------------------------------------------------

    private ApiClient login() throws Exception {
        ApiClient client = new ApiClient(port).withCsrf();
        HttpResponse<String> login = client.send(client.request("/api/auth/login").header("Content-Type", "application/json")
                .POST(body(Map.of("username", TestcontainersConfig.ADMIN_USERNAME, "password",
                        TestcontainersConfig.ADMIN_PASSWORD))));
        assertThat(login.statusCode()).as(login.body()).isEqualTo(200);
        return client.withCsrf();
    }

    private static HttpResponse<String> send(ApiClient client, HttpRequest.Builder request) {
        try {
            return client.send(request);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Waits until that many sessions of the metadata database wait for a lock. */
    private void awaitBlockedSessions(int count) {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (System.nanoTime() < deadline) {
            // Statistics are cached per transaction, so this runs on a connection of its own.
            int blocked = CompletableFuture.supplyAsync(() -> jdbc.sql("""
                    SELECT count(*) FROM pg_stat_activity
                     WHERE datname = current_database() AND wait_event_type = 'Lock'""").query(Integer.class).single()).join();
            if (blocked >= count) {
                return;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError("the deletes did not reach the row lock");
    }

    private static void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(JSON.readTree(response.body()).get("code").asString()).isEqualTo(code);
    }

    private static void assertNoSecrets(String text, String ciphertext) {
        assertThat(ciphertext).startsWith("v1:");
        assertThat(text).doesNotContain(SamplePg.READER_PASSWORD, SamplePg.WRITER_PASSWORD, ciphertext, "v1:");
    }

    private static String requestId(HttpResponse<String> response) {
        return response.headers().firstValue("X-Request-Id").orElseThrow();
    }

    private List<String> actions(HttpResponse<String> response) {
        return jdbc.sql("SELECT action FROM audit_log WHERE request_id = ? ORDER BY id").param(requestId(response))
                .query(String.class).list();
    }

    private static JsonNode details(Map<String, Object> row) {
        return JSON.readTree(row.get("details").toString());
    }

    /** Through text, so numbers have the same node types as in {@link #details}. */
    private static JsonNode json(Map<String, Object> value) {
        return JSON.readTree(JSON.writeValueAsString(value));
    }

    private static String uniqueName() {
        return "audited-" + SEQUENCE.incrementAndGet();
    }

    private static Map<String, Object> readerBody(String name) {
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

    private static Map<String, Object> writerBody(String name, boolean acknowledge) {
        Map<String, Object> body = readerBody(name);
        body.put("username", SamplePg.WRITER);
        body.put("password", SamplePg.WRITER_PASSWORD);
        body.put("acknowledgeWriteRisk", acknowledge);
        return body;
    }

    private static HttpRequest.BodyPublisher body(Map<String, ?> body) {
        return HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body));
    }

    private HttpRequest.Builder create(Map<String, Object> body) {
        return admin.request("/api/datasources").header("Content-Type", "application/json").POST(body(body));
    }

    private HttpRequest.Builder put(long id, Map<String, Object> body) {
        return admin.request("/api/datasources/" + id).header("Content-Type", "application/json").PUT(body(body));
    }

    /** The stored settings as a PUT body (without a password), with {@code changes} applied. */
    private HttpRequest.Builder update(long id, Map<String, Object> changes) {
        Map<String, Object> row = jdbc.sql("SELECT * FROM datasource WHERE id = ?").param(id).query().singleRow();
        Map<String, Object> body = new LinkedHashMap<>();
        for (String field : List.of("name", "type", "host", "port", "username", "timezone", "description", "version")) {
            body.put(field, row.get(field));
        }
        body.put("database", row.get("database_name"));
        body.putAll(changes);
        return put(id, body);
    }

    private HttpRequest.Builder delete(long id) {
        return admin.request("/api/datasources/" + id).DELETE();
    }

    /** A usable read-only datasource with version 0; written past the service, so it leaves no audit row and no log. */
    private long insertReader() {
        return jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        description, privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                VALUES (?, 'POSTGRESQL', ?, ?, ?, ?, ?, 'UTC', 'before', 'READ_ONLY', now(), ?, now(), now())
                RETURNING id""")
                .params(uniqueName(), SamplePg.host(), SamplePg.port(), SamplePg.DATABASE, SamplePg.READER,
                        cipher.encrypt(SamplePg.READER_PASSWORD), adminId)
                .query(Long.class).single();
    }

    private String name(long id) {
        return jdbc.sql("SELECT name FROM datasource WHERE id = ?").param(id).query(String.class).single();
    }

    private String ciphertext(long id) {
        return jdbc.sql("SELECT password_ciphertext FROM datasource WHERE id = ?").param(id).query(String.class).single();
    }

    private List<Map<String, Object>> allDatasources() {
        return jdbc.sql("SELECT * FROM datasource ORDER BY id").query().listOfRows();
    }

    private int auditCount() {
        return jdbc.sql("SELECT count(*) FROM audit_log").query(Integer.class).single();
    }
}
