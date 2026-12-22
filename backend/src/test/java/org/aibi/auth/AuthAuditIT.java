package org.aibi.auth;

import static org.aibi.auth.SecurityChainIT.assertError;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.TestcontainersConfig;
import org.aibi.support.ApiClient;
import org.aibi.support.MutableClock;
import org.junit.jupiter.api.AfterEach;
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
import org.springframework.security.crypto.password.PasswordEncoder;

import tools.jackson.databind.json.JsonMapper;

/**
 * Audit rows of login and logout over real HTTP (PRD US-93, CR-005 §3.2, §3.3, §3.5; openapi {@code AuditLog.details}).
 * Rate limit: 3 failures per (username, IP), 100 per IP, 10-minute window.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "BI_LOGIN_MAX_FAILURES_PER_USER_IP=3",
    "BI_LOGIN_MAX_FAILURES_PER_IP=100",
    "BI_LOGIN_WINDOW_MINUTES=10"})
@ExtendWith(OutputCaptureExtension.class)
@Import({TestcontainersConfig.class, AuthFlowIT.ClockConfig.class})
class AuthAuditIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String PASSWORD = "Audit-secret-1";
    private static final String WRONG_PASSWORD = "Audit-wrong-1";

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    PasswordEncoder passwords;

    @Autowired
    MutableClock clock;

    private String ip;

    @BeforeEach
    void emptyLog() {
        jdbc.sql("TRUNCATE audit_log").update();
        ip = "203.0.113." + SEQUENCE.incrementAndGet();
    }

    @AfterEach
    void acceptAuditRows() {
        jdbc.sql("ALTER TABLE audit_log DROP CONSTRAINT IF EXISTS ck_test_reject").update();
    }

    // ---- the three actions -------------------------------------------------------------------------

    @Test
    void loginAndLogoutLeaveOneRowEachWithTheUserAsActor(CapturedOutput output) throws Exception {
        long id = createUser("Audited", true);
        ApiClient client = new ApiClient(port).withCsrf();
        String firstToken = client.cookie(ApiClient.CSRF_COOKIE).orElseThrow();

        HttpResponse<String> login = login(client, usernameOf(id).toUpperCase(), PASSWORD);

        assertThat(login.statusCode()).as(login.body()).isEqualTo(200);
        assertRow(onlyRow(), "LOGIN_SUCCEEDED", id, null, "{}", login);
        String session = client.cookie("BI_SESSION").orElseThrow();
        client.withCsrf();
        String secondToken = client.cookie(ApiClient.CSRF_COOKIE).orElseThrow();

        HttpResponse<String> logout = logout(client);

        assertThat(logout.statusCode()).isEqualTo(204);
        assertThat(rows()).hasSize(2);
        assertRow(rows().getLast(), "LOGOUT", id, null, "{}", logout);
        assertThat(wholeTable()).doesNotContain(PASSWORD, "bcrypt", session, firstToken, secondToken);
        assertThat(output.getAll()).containsOnlyOnce("auth.login_succeeded userId=" + id + " ip=" + ip)
                .containsOnlyOnce("auth.logout userId=" + id).doesNotContain("audit.write_failed");
    }

    @Test
    void wrongPasswordNamesTheUserAsTargetNotAsActor() throws Exception {
        long id = createUser("Known", true);

        HttpResponse<String> response = login(new ApiClient(port), usernameOf(id).toLowerCase(), WRONG_PASSWORD);

        assertError(response, 401, "BAD_CREDENTIALS");
        assertRow(onlyRow(), "LOGIN_FAILED", null, id, "{\"reason\": \"BAD_CREDENTIALS\", \"userKnown\": true}", response);
        assertThat(wholeTable()).doesNotContain(WRONG_PASSWORD, "bcrypt");
    }

    /** People type their password into the username field, so an unknown name is kept nowhere. */
    @Test
    void unknownUsernameIsNotKept(CapturedOutput output) throws Exception {
        HttpResponse<String> valid = login(new ApiClient(port), "My-secret-9", WRONG_PASSWORD);
        assertError(valid, 401, "BAD_CREDENTIALS");
        assertRow(onlyRow(), "LOGIN_FAILED", null, null, "{\"reason\": \"BAD_CREDENTIALS\", \"userKnown\": false}", valid);

        // Not even the form of a username.
        HttpResponse<String> invalid = login(new ApiClient(port), "My secret 9!", WRONG_PASSWORD);
        assertError(invalid, 401, "BAD_CREDENTIALS");
        assertRow(rows().getLast(), "LOGIN_FAILED", null, null, "{\"reason\": \"BAD_CREDENTIALS\", \"userKnown\": false}",
                invalid);

        assertThat(wholeTable()).doesNotContainIgnoringCase("My-secret-9").doesNotContainIgnoringCase("My secret 9")
                .doesNotContain(WRONG_PASSWORD);
        assertThat(output.getAll()).doesNotContainIgnoringCase("My-secret-9").doesNotContainIgnoringCase("My secret 9");
    }

    /** A browser that is still signed in as somebody else. */
    @Test
    void loginOnAnExistingSessionIsNotAttributedToThePreviousUser() throws Exception {
        long previous = createUser("Previous", true);
        long next = createUser("Next", true);
        ApiClient client = new ApiClient(port);
        login(client, usernameOf(previous), PASSWORD);

        HttpResponse<String> failed = login(client, usernameOf(next), WRONG_PASSWORD);
        HttpResponse<String> succeeded = login(client, usernameOf(next), PASSWORD);

        assertThat(rows()).hasSize(3);
        assertRow(rows().get(1), "LOGIN_FAILED", null, next, "{\"reason\": \"BAD_CREDENTIALS\", \"userKnown\": true}", failed);
        assertRow(rows().get(2), "LOGIN_SUCCEEDED", next, null, "{}", succeeded);
    }

    // ---- what is not written -----------------------------------------------------------------------

    @Test
    void rateLimitedLoginsLeaveNoRow() throws Exception {
        long id = createUser("Limited", true);
        for (int i = 0; i < 3; i++) {
            assertError(login(new ApiClient(port), usernameOf(id), WRONG_PASSWORD), 401, "BAD_CREDENTIALS");
        }
        assertThat(rows()).hasSize(3);

        for (int i = 0; i < 3; i++) {
            assertError(login(new ApiClient(port), usernameOf(id), PASSWORD), 429, "LOGIN_RATE_LIMITED");
        }

        assertThat(rows()).hasSize(3);
    }

    @Test
    void disabledAccountLeavesOneRowPerIpAndWindow() throws Exception {
        long id = createUser("Disabled", false);

        HttpResponse<String> first = login(new ApiClient(port), usernameOf(id), PASSWORD);
        assertError(first, 403, "ACCOUNT_DISABLED");
        for (int i = 0; i < 4; i++) {
            // Another spelling is the same user.
            assertError(login(new ApiClient(port), usernameOf(id).toUpperCase(), PASSWORD), 403, "ACCOUNT_DISABLED");
        }

        assertRow(onlyRow(), "LOGIN_FAILED", null, id, "{\"reason\": \"ACCOUNT_DISABLED\", \"userKnown\": true}", first);

        clock.advance(Duration.ofMinutes(10));
        assertError(login(new ApiClient(port), usernameOf(id), PASSWORD), 403, "ACCOUNT_DISABLED");
        assertThat(rows()).hasSize(2);

        ip = "203.0.113." + SEQUENCE.incrementAndGet();
        assertError(login(new ApiClient(port), usernameOf(id), PASSWORD), 403, "ACCOUNT_DISABLED");
        assertThat(rows()).hasSize(3);
    }

    @Test
    void requestsRefusedBeforeTheLoginOrLogoutLeaveNoRow() throws Exception {
        ApiClient client = new ApiClient(port);
        // No CSRF token, invalid body, not signed in.
        assertError(client.sendRaw(loginRequest(client, "admin", PASSWORD)), 403, "CSRF_INVALID");
        assertError(login(client, "", PASSWORD), 400, "VALIDATION_FAILED");
        assertError(logout(client), 401, "UNAUTHENTICATED");

        assertThat(rows()).isEmpty();
    }

    // ---- the row cannot be written -----------------------------------------------------------------

    @Test
    void loginAndLogoutWorkWhileTheAuditLogDoesNot(CapturedOutput output) throws Exception {
        long id = createUser("Unaudited", true);
        long disabled = createUser("Unaudited-off", false);
        jdbc.sql("ALTER TABLE audit_log ADD CONSTRAINT ck_test_reject CHECK (action NOT LIKE 'LOG%')").update();

        ApiClient client = new ApiClient(port);
        assertThat(login(client, usernameOf(id), PASSWORD).statusCode()).isEqualTo(200);
        assertThat(client.send(client.request("/api/auth/me").GET()).statusCode()).isEqualTo(200);
        client.withCsrf();
        String session = client.cookie("BI_SESSION").orElseThrow();
        assertThat(logout(client).statusCode()).isEqualTo(204);
        assertError(new ApiClient(port).sendRaw(client.request("/api/auth/me").header("Cookie", "BI_SESSION=" + session)
                .GET()), 401, "UNAUTHENTICATED");

        HttpResponse<String> wrong = login(new ApiClient(port), usernameOf(id), WRONG_PASSWORD);
        HttpResponse<String> unknown = login(new ApiClient(port), "Nobody-here", WRONG_PASSWORD);
        for (HttpResponse<String> response : List.of(wrong, unknown)) {
            assertError(response, 401, "BAD_CREDENTIALS");
            assertThat(JSON.readTree(response.body()).get("message").asString()).isEqualTo("用户名或密码错误");
        }
        assertError(login(new ApiClient(port), usernameOf(disabled), PASSWORD), 403, "ACCOUNT_DISABLED");

        assertThat(rows()).isEmpty();
        List<String> failures = output.getAll().lines().filter(line -> line.contains("audit.write_failed")).toList();
        assertThat(failures).hasSize(5).allSatisfy(line ->
                assertThat(JSON.readTree(line).at("/log/level").asString()).isEqualTo("ERROR"));
        assertThat(failures).extracting(line -> JSON.readTree(line).get("message").asString()).containsExactly(
                failure("LOGIN_SUCCEEDED", id, null), failure("LOGOUT", id, null), failure("LOGIN_FAILED", null, id),
                failure("LOGIN_FAILED", null, null), failure("LOGIN_FAILED", null, disabled));
        assertThat(output.getAll()).doesNotContain(PASSWORD, WRONG_PASSWORD, "Nobody-here", "userKnown");
    }

    // ---- helpers -----------------------------------------------------------------------------------

    private static String failure(String action, Long actorId, Long targetId) {
        return "audit.write_failed action=" + action + " actorId=" + (actorId == null ? "-" : actorId) + " targetId="
                + (targetId == null ? "-" : targetId) + " error=DataIntegrityViolationException";
    }

    /** Every column but {@code id} and {@code occurred_at}; an actor makes the row {@code USER}, none {@code ANONYMOUS}. */
    private void assertRow(Map<String, Object> row, String action, Long actorId, Long targetId, String details,
            HttpResponse<String> response) {
        assertThat(row).containsEntry("action", action)
                .containsEntry("actor_type", actorId == null ? "ANONYMOUS" : "USER").containsEntry("actor_id", actorId)
                .containsEntry("actor_username", actorId == null ? null : usernameOf(actorId))
                .containsEntry("actor_role", actorId == null ? null : "EDITOR")
                .containsEntry("target_type", targetId == null ? null : "USER").containsEntry("target_id", targetId)
                .containsEntry("target_name", targetId == null ? null : usernameOf(targetId))
                .containsEntry("client_ip", ip)
                .containsEntry("request_id", response.headers().firstValue("X-Request-Id").orElseThrow());
        assertThat(JSON.readTree(row.get("details").toString())).isEqualTo(JSON.readTree(details));
    }

    private List<Map<String, Object>> rows() {
        return jdbc.sql("SELECT * FROM audit_log ORDER BY id").query().listOfRows();
    }

    private Map<String, Object> onlyRow() {
        assertThat(rows()).hasSize(1);
        return rows().getFirst();
    }

    private String wholeTable() {
        return String.join("\n", jdbc.sql("SELECT row_to_json(a)::text FROM audit_log a").query(String.class).list());
    }

    private HttpResponse<String> login(ApiClient client, String username, String password) throws Exception {
        if (client.cookie(ApiClient.CSRF_COOKIE).isEmpty()) {
            client.withCsrf();
        }
        return client.send(loginRequest(client, username, password));
    }

    private HttpRequest.Builder loginRequest(ApiClient client, String username, String password) {
        return client.request("/api/auth/login").header("Content-Type", "application/json").header("X-Forwarded-For", ip)
                .POST(HttpRequest.BodyPublishers.ofString(
                        JSON.writeValueAsString(Map.of("username", username, "password", password))));
    }

    private HttpResponse<String> logout(ApiClient client) throws Exception {
        return client.send(client.request("/api/auth/logout").header("X-Forwarded-For", ip)
                .POST(HttpRequest.BodyPublishers.noBody()));
    }

    /** An EDITOR with a mixed-case name; written past the service, so without an audit row. */
    private long createUser(String name, boolean enabled) {
        return jdbc.sql("""
                INSERT INTO app_user (username, display_name, role, enabled, password_hash, password_changed_at,
                                      created_at, updated_at)
                VALUES (?, 'Audit', 'EDITOR', ?, ?, now(), now(), now()) RETURNING id""")
                .params(name + SEQUENCE.incrementAndGet(), enabled, passwords.encode(PASSWORD))
                .query(Long.class).single();
    }

    private String usernameOf(long id) {
        return jdbc.sql("SELECT username FROM app_user WHERE id = ?").param(id).query(String.class).single();
    }
}
