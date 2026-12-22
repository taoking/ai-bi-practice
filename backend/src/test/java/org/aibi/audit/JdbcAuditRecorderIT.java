package org.aibi.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoField;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import javax.sql.DataSource;

import org.aibi.TestcontainersConfig;
import org.aibi.common.audit.AuditAction;
import org.aibi.common.audit.AuditEvent;
import org.aibi.common.audit.AuditOrigin;
import org.aibi.common.audit.AuditRecorder;
import org.aibi.common.audit.AuditTargetType;
import org.aibi.common.security.AdminOnly;
import org.aibi.common.security.Role;
import org.aibi.support.ApiClient;
import org.aibi.support.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import com.zaxxer.hikari.HikariDataSource;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Writing {@code audit_log} on postgres:18.7: transactions, columns, and the origin of a real request (架构 §2.13). */
// The timeout is how long a test with an exhausted pool takes; Hikari picks up a change at run time only after 30 s.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.datasource.hikari.connection-timeout=2000")
@ExtendWith(OutputCaptureExtension.class)
@Import({TestcontainersConfig.class, JdbcAuditRecorderIT.ProbeConfig.class})
class JdbcAuditRecorderIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AuditOrigin EDITOR = AuditOrigin.user(42, "alice", Role.EDITOR, "203.0.113.9", "req-1");
    private static final String TOO_LONG = "x".repeat(65);
    /** Well above the 3 s limit of a best-effort write; without that limit the request ends here, not never. */
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(20);

    @LocalServerPort
    int port;

    @Autowired
    AuditRecorder recorder;

    @Autowired
    TransactionTemplate transactions;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    MutableClock clock;

    @Autowired
    DataSource dataSource;

    @BeforeEach
    void reset() {
        jdbc.sql("TRUNCATE audit_log").update();
        jdbc.sql("UPDATE app_user SET display_name = 'before' WHERE username = 'admin'").update();
    }

    // ---- columns (数据模型 §3.13) ------------------------------------------------------------------

    @Test
    void everyColumnIsWritten() {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("changedFields", List.of("host", "password"));
        details.put("changes", Map.of("host", Map.of("from", "db1", "to", "db\"2")));
        details.put("rowCount", 3);
        details.put("cause", null);

        inTransaction(() -> recorder.record(AuditEvent
                .of(AuditAction.DATASOURCE_UPDATED, AuditTargetType.DATASOURCE, 5, "销售库", details).withOrigin(EDITOR)));

        Map<String, Object> row = onlyRow();
        assertThat(row).containsEntry("action", "DATASOURCE_UPDATED")
                .containsEntry("actor_type", "USER").containsEntry("actor_id", 42L)
                .containsEntry("actor_username", "alice").containsEntry("actor_role", "EDITOR")
                .containsEntry("target_type", "DATASOURCE").containsEntry("target_id", 5L)
                .containsEntry("target_name", "销售库")
                .containsEntry("client_ip", "203.0.113.9").containsEntry("request_id", "req-1");
        assertThat(details()).isEqualTo(JSON.readTree("""
                {"changedFields": ["host", "password"], "changes": {"host": {"from": "db1", "to": "db\\"2"}},
                 "rowCount": 3, "cause": null}"""));
        assertThat(jdbc.sql("SELECT occurred_at FROM audit_log").query(OffsetDateTime.class).single().toInstant())
                .isEqualTo(clock.instant().truncatedTo(ChronoUnit.MICROS)).isNotEqualTo(clock.instant());
    }

    @Test
    void systemRowWithoutTargetAndDetails() {
        inTransaction(() -> recorder.record(AuditEvent.withoutTarget(AuditAction.AUDIT_PURGED, Map.of())));

        assertThat(onlyRow()).containsEntry("actor_type", "SYSTEM")
                .containsEntry("actor_id", null).containsEntry("actor_username", null).containsEntry("actor_role", null)
                .containsEntry("target_type", null).containsEntry("target_id", null).containsEntry("target_name", null)
                .containsEntry("client_ip", null).containsEntry("request_id", null);
        assertThat(details()).isEqualTo(JSON.readTree("{}"));
    }

    /** The database's own checks, for rows that do not come from {@link AuditEvent}. */
    @ParameterizedTest
    @CsvSource(nullValues = "null", value = {
        "login, SYSTEM, null, null, null, null, ck_audit_log_action",
        "LOGOUT, ROBOT, null, null, null, null, ck_audit_log_actor_type",
        "LOGOUT, USER, null, null, null, null, ck_audit_log_actor",
        "LOGOUT, SYSTEM, 1, null, null, null, ck_audit_log_actor",
        "USER_DELETED, SYSTEM, null, USER, 1, null, ck_audit_log_target",
        "USER_DELETED, SYSTEM, null, null, null, bob, ck_audit_log_target"})
    void invalidRowsAreRejected(String action, String actorType, Long actorId, String targetType, Long targetId,
            String targetName, String constraint) {
        assertThatThrownBy(() -> jdbc.sql("""
                INSERT INTO audit_log (occurred_at, action, actor_type, actor_id, target_type, target_id, target_name,
                                       details)
                VALUES (now(), ?, ?, ?, ?, ?, ?, '{}')""")
                .params(Arrays.asList(action, actorType, actorId, targetType, targetId, targetName)).update())
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("\"" + constraint + "\"");
    }

    // ---- record: the caller's transaction ----------------------------------------------------------

    @Test
    void recordWithoutATransactionFails() {
        assertThatThrownBy(() -> recorder.record(logout())).isInstanceOf(IllegalTransactionStateException.class);

        assertThat(rowCount()).isZero();
    }

    @Test
    void recordIsRolledBackWithTheOperation() {
        transactions.executeWithoutResult(status -> {
            recorder.record(logout());
            status.setRollbackOnly();
        });

        assertThat(rowCount()).isZero();
    }

    @Test
    void failedRecordRollsTheOperationBack() {
        assertThatThrownBy(() -> inTransaction(() -> {
            renameAdmin();
            recorder.record(unwritable());
        })).isInstanceOf(DataIntegrityViolationException.class);

        assertThat(adminName()).isEqualTo("before");
        assertThat(rowCount()).isZero();
    }

    /** A caller that catches the exception cannot commit the operation without its audit row either. */
    @Test
    void failedRecordCannotBeIgnored() {
        assertThatThrownBy(() -> inTransaction(() -> {
            renameAdmin();
            assertThatThrownBy(() -> recorder.record(unwritable())).isInstanceOf(DataIntegrityViolationException.class);
        })).isInstanceOf(UnexpectedRollbackException.class);

        assertThat(adminName()).isEqualTo("before");
    }

    // ---- recordBestEffort: a transaction of its own ------------------------------------------------

    @Test
    void bestEffortNeedsNoTransaction() {
        recorder.recordBestEffort(logout());

        assertThat(onlyRow()).containsEntry("action", "LOGOUT").containsEntry("actor_id", 42L);
    }

    @Test
    void bestEffortSurvivesTheCallersRollback() {
        transactions.executeWithoutResult(status -> {
            renameAdmin();
            recorder.recordBestEffort(logout());
            status.setRollbackOnly();
        });

        assertThat(adminName()).isEqualTo("before");
        assertThat(rowCount()).isEqualTo(1);
    }

    @Test
    void failedBestEffortIsLoggedAndDoesNotAffectTheCaller(CapturedOutput output) {
        assertThatCode(() -> inTransaction(() -> {
            renameAdmin();
            recorder.recordBestEffort(unwritable());
        })).doesNotThrowAnyException();

        assertThat(adminName()).isEqualTo("after");
        assertThat(rowCount()).isZero();
        String line = output.getAll().lines().filter(l -> l.contains("audit.write_failed")).findFirst().orElseThrow();
        assertThat(JSON.readTree(line).at("/log/level").asString()).isEqualTo("ERROR");
        assertThat(JSON.readTree(line).get("message").asString()).isEqualTo("audit.write_failed action=DATASET_DELETED"
                + " actorId=42 targetId=9 error=DataIntegrityViolationException");
        // SQLState 22001: value too long. Neither details, target name nor the database's own text.
        assertThat(line).contains("SQLState 22001").doesNotContain("detail-value", TOO_LONG, "too long");
    }

    /** The caller's transaction holds a connection and there is no other one: the row is lost, the operation is not. */
    @Test
    void bestEffortWithoutAFreeConnectionDoesNotAffectTheCaller(CapturedOutput output) throws Exception {
        HikariDataSource pool = dataSource.unwrap(HikariDataSource.class);
        List<Connection> others = new ArrayList<>();
        try {
            assertThatCode(() -> inTransaction(() -> {
                renameAdmin();
                while (others.size() < pool.getMaximumPoolSize() - 1) {
                    others.add(connect(pool));
                }
                recorder.recordBestEffort(logout());
            })).doesNotThrowAnyException();
        } finally {
            for (Connection connection : others) {
                connection.close();
            }
        }

        assertThat(adminName()).isEqualTo("after");
        assertThat(rowCount()).isZero();
        assertThat(output.getAll()).contains("audit.write_failed action=LOGOUT actorId=42 targetId=-"
                + " error=CannotCreateTransactionException");
    }

    /** The insert succeeds and only the commit of the row's own transaction fails. */
    @Test
    void failedCommitOfBestEffortDoesNotAffectTheCaller(CapturedOutput output) {
        jdbc.sql("""
                CREATE FUNCTION test_reject_at_commit() RETURNS trigger LANGUAGE plpgsql AS
                $$ BEGIN RAISE EXCEPTION 'rejected at commit' USING ERRCODE = 'check_violation'; END $$""").update();
        try {
            jdbc.sql("""
                    CREATE CONSTRAINT TRIGGER test_reject_at_commit AFTER INSERT ON audit_log
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION test_reject_at_commit()""").update();

            assertThatCode(() -> inTransaction(() -> {
                renameAdmin();
                recorder.recordBestEffort(logout());
                // The caller's transaction is back in place and usable.
                assertThat(adminName()).isEqualTo("after");
            })).doesNotThrowAnyException();
        } finally {
            jdbc.sql("DROP FUNCTION test_reject_at_commit() CASCADE").update();
        }

        assertThat(adminName()).isEqualTo("after");
        assertThat(rowCount()).isZero();
        assertThat(output.getAll()).contains("audit.write_failed action=LOGOUT actorId=42 targetId=- error=")
                .contains("SQLState 23514").doesNotContain("rejected at commit");
    }

    // ---- a locked table: the write waits instead of failing (#419) ----------------------------------

    @Test
    void loginAndLogoutDoNotWaitForALockedTable(CapturedOutput output) throws Exception {
        ApiClient client = new ApiClient(port).withCsrf();
        try (Connection locker = dataSource.getConnection()) {
            lockAuditLog(locker);
            try {
                assertThat(login(client).statusCode()).isEqualTo(200);
                assertThat(client.send(client.request("/api/auth/me").timeout(REQUEST_TIMEOUT).GET()).statusCode())
                        .isEqualTo(200);
                client.withCsrf();
                assertThat(client.send(client.request("/api/auth/logout").timeout(REQUEST_TIMEOUT)
                        .POST(HttpRequest.BodyPublishers.noBody())).statusCode()).isEqualTo(204);
            } finally {
                locker.rollback();
            }
        }

        assertThat(rowCount()).isZero();
        long adminId = adminId();
        // QueryTimeoutException: the INSERT itself was cancelled, not just the transaction marked as expired.
        assertThat(output.getAll().lines().filter(line -> line.contains("audit.write_failed"))
                .map(line -> JSON.readTree(line).get("message").asString())).containsExactly(
                        "audit.write_failed action=LOGIN_SUCCEEDED actorId=" + adminId
                                + " targetId=- error=QueryTimeoutException",
                        "audit.write_failed action=LOGOUT actorId=" + adminId
                                + " targetId=- error=QueryTimeoutException");
    }

    /** {@code record} has no limit of its own: it waits for the lock and is committed with the operation. */
    @Test
    void recordWaitsForALockedTable(CapturedOutput output) throws Exception {
        ApiClient client = new ApiClient(port).withCsrf();
        assertThat(login(client).statusCode()).isEqualTo(200);
        client.withCsrf();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (Connection locker = dataSource.getConnection()) {
            Future<HttpResponse<String>> response;
            lockAuditLog(locker);
            try {
                response = executor.submit(() -> client.send(client.request("/api/audit-probe").timeout(REQUEST_TIMEOUT)
                        .POST(HttpRequest.BodyPublishers.noBody())));
                // Longer than the limit of a best-effort write.
                assertThatThrownBy(() -> response.get(5, TimeUnit.SECONDS)).isInstanceOf(TimeoutException.class);
            } finally {
                locker.rollback();
            }
            assertThat(response.get(REQUEST_TIMEOUT.toSeconds(), TimeUnit.SECONDS).statusCode()).isEqualTo(200);
        } finally {
            executor.shutdownNow();
        }

        assertThat(jdbc.sql("SELECT action FROM audit_log ORDER BY id").query(String.class).list())
                .containsExactly("LOGIN_SUCCEEDED", "CHART_CREATED", "CHART_DELETED");
        assertThat(output.getAll()).doesNotContain("audit.write_failed");
    }

    // ---- captureOrigin in a real request -----------------------------------------------------------

    @Test
    void originOfARealRequest() throws Exception {
        ApiClient client = new ApiClient(port).withCsrf();
        assertThat(login(client).statusCode()).isEqualTo(200);
        client.withCsrf();

        // Localhost is a trusted proxy, so this is the client IP the login rate limit would use as well.
        HttpResponse<String> response = client.send(client.request("/api/audit-probe")
                .header("X-Forwarded-For", "203.0.113.77").header("X-Request-Id", "audit-req-1")
                .POST(HttpRequest.BodyPublishers.noBody()));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(jdbc.sql("SELECT * FROM audit_log WHERE action = 'CHART_CREATED'").query().singleRow())
                .containsEntry("actor_type", "USER").containsEntry("actor_id", adminId())
                .containsEntry("actor_username", "admin").containsEntry("actor_role", "ADMIN")
                .containsEntry("client_ip", "203.0.113.77").containsEntry("request_id", "audit-req-1");
        // Captured on another thread during the same request.
        assertThat(jdbc.sql("SELECT * FROM audit_log WHERE action = 'CHART_DELETED'").query().singleRow())
                .containsEntry("actor_type", "SYSTEM").containsEntry("actor_id", null)
                .containsEntry("client_ip", null).containsEntry("request_id", null);
    }

    // ---- helpers -----------------------------------------------------------------------------------

    private static AuditEvent logout() {
        return AuditEvent.withoutTarget(AuditAction.LOGOUT, Map.of()).withOrigin(EDITOR);
    }

    /** Passes the checks of {@link AuditEvent}, but the name does not fit the column. */
    private static AuditEvent unwritable() {
        return AuditEvent.of(AuditAction.DATASET_DELETED, AuditTargetType.DATASET, 9, TOO_LONG,
                Map.of("kind", "detail-value")).withOrigin(EDITOR);
    }

    private void inTransaction(Runnable work) {
        transactions.executeWithoutResult(status -> work.run());
    }

    private static Connection connect(DataSource source) {
        try {
            return source.getConnection();
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The lock a manual CREATE INDEX takes: inserts wait, reads do not. Held until {@code locker} rolls back. */
    private static void lockAuditLog(Connection locker) throws SQLException {
        locker.setAutoCommit(false);
        try (Statement statement = locker.createStatement()) {
            statement.setQueryTimeout(10);
            statement.execute("LOCK TABLE audit_log IN SHARE MODE");
        }
    }

    private static HttpResponse<String> login(ApiClient client) throws Exception {
        String body = "{\"username\":\"" + TestcontainersConfig.ADMIN_USERNAME + "\",\"password\":\""
                + TestcontainersConfig.ADMIN_PASSWORD + "\"}";
        return client.send(client.request("/api/auth/login").timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)));
    }

    private long adminId() {
        return jdbc.sql("SELECT id FROM app_user WHERE username = 'admin'").query(Long.class).single();
    }

    private void renameAdmin() {
        jdbc.sql("UPDATE app_user SET display_name = 'after' WHERE username = 'admin'").update();
    }

    private String adminName() {
        return jdbc.sql("SELECT display_name FROM app_user WHERE username = 'admin'").query(String.class).single();
    }

    private int rowCount() {
        return jdbc.sql("SELECT count(*) FROM audit_log").query(Integer.class).single();
    }

    private Map<String, Object> onlyRow() {
        return jdbc.sql("SELECT * FROM audit_log").query().singleRow();
    }

    private JsonNode details() {
        return JSON.readTree(jdbc.sql("SELECT details::text FROM audit_log").query(String.class).single());
    }

    @TestConfiguration(proxyBeanMethods = false)
    @Import(ProbeController.class)
    static class ProbeConfig {

        /** Not a whole number of microseconds, to see the truncation. */
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock(Instant.now().with(ChronoField.NANO_OF_SECOND, 123_456_789));
        }
    }

    /** Stands in for a business operation; none writes audit rows yet (#363 to #369). */
    @RestController
    static class ProbeController {

        @Autowired
        AuditRecorder recorder;

        @AdminOnly
        @Transactional
        @PostMapping("/api/audit-probe")
        public void probe() {
            recorder.record(AuditEvent.of(AuditAction.CHART_CREATED, AuditTargetType.CHART, 1, "chart", Map.of()));
            AuditOrigin background = CompletableFuture.supplyAsync(recorder::captureOrigin).join();
            recorder.record(AuditEvent.of(AuditAction.CHART_DELETED, AuditTargetType.CHART, 1, "chart", Map.of())
                    .withOrigin(background));
        }
    }
}
