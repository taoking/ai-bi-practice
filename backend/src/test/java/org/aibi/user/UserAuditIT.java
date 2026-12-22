package org.aibi.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.TestcontainersConfig;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.aibi.support.ApiClient;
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

import tools.jackson.databind.json.JsonMapper;

/**
 * Audit rows of user management over real HTTP (PRD US-93, CR-005 §3.2, §3.3, §3.5; openapi {@code AuditLog.details}):
 * one row per successful write, none for a refused one, and no change without its row.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension.class)
@Import(TestcontainersConfig.class)
class UserAuditIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String PASSWORD = "Audit-secret-1";
    private static final String NEW_PASSWORD = "Audit-secret-2";
    private static final String CLIENT_IP = "203.0.113.63";

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    PasswordEncoder passwords;

    @Autowired
    UserService service;

    private ApiClient admin;
    private long adminId;

    @BeforeEach
    void signIn() throws Exception {
        admin = new ApiClient(port).withCsrf();
        HttpResponse<String> login = admin.send(json("/api/auth/login", Map.of("username",
                TestcontainersConfig.ADMIN_USERNAME, "password", TestcontainersConfig.ADMIN_PASSWORD)));
        assertThat(login.statusCode()).as(login.body()).isEqualTo(200);
        admin.withCsrf();
        adminId = jdbc.sql("SELECT id FROM app_user WHERE username = ?").param(TestcontainersConfig.ADMIN_USERNAME)
                .query(Long.class).single();
    }

    @AfterEach
    void acceptAuditRows() {
        jdbc.sql("ALTER TABLE audit_log DROP CONSTRAINT IF EXISTS ck_test_reject").update();
    }

    /** Every user write of openapi, with the row and the application log line it must leave. */
    enum Write {
        CREATE("USER_CREATED", "{\"role\": \"EDITOR\"}", "user created id=%d role=EDITOR") {
            @Override
            HttpRequest.Builder request(UserAuditIT test, long target) {
                return test.json("/api/users", Map.of("username", "made" + SEQUENCE.incrementAndGet(),
                        "displayName", "Made", "role", "EDITOR", "password", PASSWORD));
            }
        },
        UPDATE_NAME("USER_UPDATED", "{\"changedFields\": [\"displayName\"]}", null) {
            @Override
            HttpRequest.Builder request(UserAuditIT test, long target) {
                return test.update(target, "Renamed", "VIEWER", 0);
            }
        },
        /** The name is compared as it is stored, without surrounding blanks. */
        UPDATE_NOTHING("USER_UPDATED", "{\"changedFields\": []}", null) {
            @Override
            HttpRequest.Builder request(UserAuditIT test, long target) {
                return test.update(target, "  Before  ", "VIEWER", 0);
            }
        },
        UPDATE_ROLE("USER_ROLE_CHANGED",
                "{\"changedFields\": [\"role\"], \"roleFrom\": \"VIEWER\", \"roleTo\": \"ADMIN\"}",
                "user role changed id=%d from=VIEWER to=ADMIN") {
            @Override
            HttpRequest.Builder request(UserAuditIT test, long target) {
                return test.update(target, "Before", "ADMIN", 0);
            }
        },
        UPDATE_NAME_AND_ROLE("USER_ROLE_CHANGED",
                "{\"changedFields\": [\"displayName\", \"role\"], \"roleFrom\": \"VIEWER\", \"roleTo\": \"EDITOR\"}",
                "user role changed id=%d from=VIEWER to=EDITOR") {
            @Override
            HttpRequest.Builder request(UserAuditIT test, long target) {
                return test.update(target, "Renamed", "EDITOR", 0);
            }
        },
        RESET_PASSWORD("USER_PASSWORD_RESET", "{}", "password reset id=%d") {
            @Override
            HttpRequest.Builder request(UserAuditIT test, long target) {
                return test.json("/api/users/" + target + "/reset-password", Map.of("newPassword", NEW_PASSWORD));
            }
        },
        ENABLE("USER_ENABLED", "{}", "user enabled id=%d") {
            @Override
            HttpRequest.Builder request(UserAuditIT test, long target) {
                return test.action(target, "enable");
            }
        },
        DISABLE("USER_DISABLED", "{}", "user disabled id=%d") {
            @Override
            HttpRequest.Builder request(UserAuditIT test, long target) {
                return test.action(target, "disable");
            }
        },
        DELETE("USER_DELETED", "{}", "user deleted id=%d") {
            @Override
            HttpRequest.Builder request(UserAuditIT test, long target) {
                return test.admin.request("/api/users/" + target).DELETE();
            }
        };

        final String action;
        final String details;
        final String logLine;

        Write(String action, String details, String logLine) {
            this.action = action;
            this.details = details;
            this.logLine = logLine;
        }

        abstract HttpRequest.Builder request(UserAuditIT test, long target);
    }

    @ParameterizedTest
    @EnumSource(Write.class)
    void successfulWriteLeavesExactlyOneRow(Write write, CapturedOutput output) throws Exception {
        long existing = createUser(Role.VIEWER);
        String hashBefore = hash(existing);
        int rowsBefore = auditCount();

        HttpResponse<String> response = admin.send(write.request(this, existing).header("X-Forwarded-For", CLIENT_IP));

        assertThat(response.statusCode()).as(response.body()).isBetween(200, 204);
        assertThat(auditCount()).isEqualTo(rowsBefore + 1);
        long target = write == Write.CREATE ? JSON.readTree(response.body()).get("id").asLong() : existing;
        String username = write == Write.CREATE ? JSON.readTree(response.body()).get("username").asString()
                : "audited" + existing;
        Map<String, Object> row = jdbc.sql("SELECT * FROM audit_log WHERE request_id = ?").param(requestId(response))
                .query().singleRow();
        assertThat(row).containsEntry("action", write.action)
                .containsEntry("actor_type", "USER").containsEntry("actor_id", adminId)
                .containsEntry("actor_username", TestcontainersConfig.ADMIN_USERNAME).containsEntry("actor_role", "ADMIN")
                .containsEntry("target_type", "USER").containsEntry("target_id", target)
                .containsEntry("target_name", username)
                .containsEntry("client_ip", CLIENT_IP);
        assertThat(JSON.readTree(row.get("details").toString())).isEqualTo(JSON.readTree(write.details));

        // The whole row, not only details: no password, no hash (CR-005 §3.3). Nor in the application log.
        String wholeRow = jdbc.sql("SELECT row_to_json(a)::text FROM audit_log a WHERE request_id = ?")
                .param(requestId(response)).query(String.class).single();
        assertThat(wholeRow).doesNotContain(PASSWORD, NEW_PASSWORD, hashBefore, "bcrypt");
        assertThat(output.getAll()).doesNotContain(PASSWORD, NEW_PASSWORD, hashBefore, "{bcrypt}");
        if (write != Write.DELETE) {
            assertThat(wholeRow).doesNotContain(hash(target));
            assertThat(output.getAll()).doesNotContain(hash(target));
        }
        if (write.logLine != null) {
            assertThat(output.getAll()).containsOnlyOnce("\"" + write.logLine.formatted(target) + "\"");
        }
    }

    /** CR-005 §3.5: the audit row cannot be written, so the operation does not happen either. */
    @ParameterizedTest
    @EnumSource(Write.class)
    void failedAuditInsertRollsTheWriteBack(Write write, CapturedOutput output) throws Exception {
        createUser(Role.VIEWER);
        long target = createUser(Role.VIEWER);
        List<Map<String, Object>> usersBefore = allUsers();
        int rowsBefore = auditCount();
        // NOT VALID: rows of earlier tests stay.
        jdbc.sql("ALTER TABLE audit_log ADD CONSTRAINT ck_test_reject CHECK (action NOT LIKE 'USER%') NOT VALID").update();

        HttpResponse<String> response = admin.send(write.request(this, target));

        assertError(response, 500, "INTERNAL_ERROR");
        assertThat(allUsers()).isEqualTo(usersBefore);
        assertThat(auditCount()).isEqualTo(rowsBefore);
        assertThat(response.body()).doesNotContain("audit", "ck_test_reject");
        assertThat(output.getAll()).doesNotContain(PASSWORD, NEW_PASSWORD, "{bcrypt}");
        if (write.logLine != null) {
            // The success event is not logged for something that was rolled back.
            assertThat(output.getAll()).doesNotContain(write.logLine.substring(0, write.logLine.indexOf('=')));
        }
    }

    @Test
    void refusedWritesLeaveNoRow() throws Exception {
        long target = createUser(Role.VIEWER);
        long owner = createUser(Role.EDITOR);
        jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                VALUES (?, 'POSTGRESQL', 'db', 5432, 'd', 'u', 'x', 'UTC', 'READ_ONLY', now(), ?, now(), now())""")
                .params("user-audit-" + owner, owner).update();
        try {
            List<Map<String, Object>> usersBefore = allUsers();
            int rowsBefore = auditCount();
            long missing = 999_999_999L;

            assertError(admin.send(json("/api/users", Map.of("username", ("audited" + target).toUpperCase(),
                    "displayName", "X", "role", "VIEWER", "password", PASSWORD))), 409, "DUPLICATE_NAME");
            assertError(admin.send(update(target, "X", "EDITOR", 5)), 409, "VERSION_CONFLICT");
            assertError(admin.send(update(target, " ", "EDITOR", 0)), 400, "VALIDATION_FAILED");
            assertError(admin.send(update(adminId, "X", "EDITOR", version(adminId))), 400, "VALIDATION_FAILED");
            assertError(admin.send(action(adminId, "disable")), 400, "VALIDATION_FAILED");
            assertError(admin.send(admin.request("/api/users/" + adminId).DELETE()), 400, "VALIDATION_FAILED");
            assertError(admin.send(admin.request("/api/users/" + owner).DELETE()), 409, "RESOURCE_IN_USE");
            assertError(admin.send(update(missing, "X", "EDITOR", 0)), 404, "NOT_FOUND");
            assertError(admin.send(admin.request("/api/users/" + missing).DELETE()), 404, "NOT_FOUND");
            assertError(admin.send(action(missing, "enable")), 404, "NOT_FOUND");
            assertError(admin.send(action(missing, "disable")), 404, "NOT_FOUND");
            assertError(admin.send(json("/api/users/" + missing + "/reset-password", Map.of("newPassword", NEW_PASSWORD))),
                    404, "NOT_FOUND");

            assertThat(allUsers()).isEqualTo(usersBefore);
            assertThat(auditCount()).isEqualTo(rowsBefore);
        } finally {
            // The database is shared with other tests, which must not find a datasource without a usable password.
            jdbc.sql("DELETE FROM datasource WHERE owner_id = ?").param(owner).update();
        }
    }

    /** Only reachable over HTTP when two administrators act at once, so the service is called directly. */
    @Test
    void lastAdminRefusalLeavesNoRow() {
        // Owns nothing, unlike the initial admin, which may own resources of other tests in the shared database.
        long only = createUser(Role.ADMIN);
        CurrentUser outsider = new CurrentUser(-1, Role.ADMIN);
        List<Long> others = jdbc.sql("SELECT id FROM app_user WHERE role = 'ADMIN' AND enabled AND id <> ?")
                .param(only).query(Long.class).list();
        others.forEach(id -> setEnabled(id, false));
        try {
            int rowsBefore = auditCount();

            assertLastAdmin(() -> service.disable(only, outsider));
            assertLastAdmin(() -> service.delete(only, outsider));
            assertLastAdmin(() -> service.update(only, new UserRequests.Update("X", Role.EDITOR, 0L), outsider));

            assertThat(auditCount()).isEqualTo(rowsBefore);
        } finally {
            others.forEach(id -> setEnabled(id, true));
            setEnabled(only, false);
        }
    }

    // ---- helpers -----------------------------------------------------------------------------------

    private static void assertLastAdmin(Runnable call) {
        assertThat(catchThrowableOfType(ApiException.class, call::run).code()).isEqualTo(ErrorCode.LAST_ADMIN);
    }

    private static void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(JSON.readTree(response.body()).get("code").asString()).isEqualTo(code);
    }

    private static String requestId(HttpResponse<String> response) {
        return response.headers().firstValue("X-Request-Id").orElseThrow();
    }

    private HttpRequest.Builder json(String path, Map<String, ?> body) {
        return admin.request(path).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }

    private HttpRequest.Builder update(long id, String displayName, String role, long version) {
        return admin.request("/api/users/" + id).header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(
                        Map.of("displayName", displayName, "role", role, "version", version))));
    }

    private HttpRequest.Builder action(long id, String action) {
        return admin.request("/api/users/" + id + "/" + action).POST(HttpRequest.BodyPublishers.noBody());
    }

    /** An enabled user {@code audited<id>} with display name "Before" and version 0; written past the service. */
    private long createUser(Role role) {
        long id = jdbc.sql("""
                INSERT INTO app_user (username, display_name, role, enabled, password_hash, password_changed_at,
                                      created_at, updated_at)
                VALUES (?, 'Before', ?, true, ?, now(), now(), now()) RETURNING id""")
                .params("tmp-audit" + SEQUENCE.incrementAndGet(), role.name(), passwords.encode(PASSWORD))
                .query(Long.class).single();
        jdbc.sql("UPDATE app_user SET username = ? WHERE id = ?").params("audited" + id, id).update();
        return id;
    }

    private void setEnabled(long id, boolean enabled) {
        jdbc.sql("UPDATE app_user SET enabled = ? WHERE id = ?").params(enabled, id).update();
    }

    private long version(long id) {
        return jdbc.sql("SELECT version FROM app_user WHERE id = ?").param(id).query(Long.class).single();
    }

    private String hash(long id) {
        return jdbc.sql("SELECT password_hash FROM app_user WHERE id = ?").param(id).query(String.class).single();
    }

    private List<Map<String, Object>> allUsers() {
        return jdbc.sql("SELECT * FROM app_user ORDER BY id").query().listOfRows();
    }

    private int auditCount() {
        return jdbc.sql("SELECT count(*) FROM audit_log").query(Integer.class).single();
    }
}
