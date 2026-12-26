package org.aibi.auth;

import static org.aibi.auth.SecurityChainIT.assertError;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.TestcontainersConfig;
import org.aibi.support.ApiClient;
import org.aibi.support.MutableClock;
import org.apache.catalina.Context;
import org.apache.catalina.Session;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Login, logout, current user, session revocation and the login rate limit over real HTTP against
 * postgres:18.7 (PRD US-01..US-04, US-05 session rules, US-08 rule 1; ADR-004; 架构 §2.5.2).
 *
 * <p>Requests come from localhost, which is a trusted proxy by default, so each test picks its own client
 * IP through {@code X-Forwarded-For} like Nginx would send it. That keeps the rate limit state of one test
 * away from the others, and shows that the configured trusted proxies reach Tomcat's RemoteIpValve.
 *
 * <p>Rate limit settings are made small through the environment variables of 架构 §4.1: 3 failures per
 * (username, IP), 6 per IP, 10-minute window.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "BI_LOGIN_MAX_FAILURES_PER_USER_IP=3",
    "BI_LOGIN_MAX_FAILURES_PER_IP=6",
    "BI_LOGIN_WINDOW_MINUTES=10"})
@Import({TestcontainersConfig.class, AuthFlowIT.ClockConfig.class})
class AuthFlowIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String PASSWORD = "Pass-word-1";

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    PasswordEncoder passwords;

    @Autowired
    MutableClock clock;

    @Autowired
    ServletWebServerApplicationContext context;

    // ---- US-01 initial admin, US-08 password hash --------------------------------------------

    @Test
    void initialAdminWasCreatedFromTheVariablesWithABcryptHash() {
        Map<String, Object> admin = jdbc.sql("SELECT * FROM app_user WHERE username = ?")
                .param(TestcontainersConfig.ADMIN_USERNAME).query().singleRow();

        assertThat(admin).containsEntry("role", "ADMIN").containsEntry("enabled", true)
                .containsEntry("display_name", TestcontainersConfig.ADMIN_USERNAME)
                .containsEntry("session_epoch", 0L).containsEntry("version", 0L);
        String hash = (String) admin.get("password_hash");
        assertThat(hash).startsWith("{bcrypt}$2").doesNotContain(TestcontainersConfig.ADMIN_PASSWORD);
        assertThat(passwords.matches(TestcontainersConfig.ADMIN_PASSWORD, hash)).isTrue();
    }

    @Test
    void initialAdminCanSignIn() throws Exception {
        ApiClient client = new ApiClient(port);

        HttpResponse<String> response = login(client, newIp(), TestcontainersConfig.ADMIN_USERNAME,
                TestcontainersConfig.ADMIN_PASSWORD);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(JSON.readTree(response.body()).get("role").asString()).isEqualTo("ADMIN");
    }

    // ---- US-02 login ---------------------------------------------------------------------------

    @Test
    void loginReturnsTheCurrentUserAndMeReturnsItAgain() throws Exception {
        long id = createUser("Alice." + SEQUENCE.incrementAndGet(), "Alice Wang", "EDITOR", true);
        String username = usernameOf(id);
        ApiClient client = new ApiClient(port);

        HttpResponse<String> response = login(client, newIp(), username, PASSWORD);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        JsonNode body = JSON.readTree(response.body());
        assertThat(fieldNames(body)).containsExactlyInAnyOrder("id", "username", "displayName", "role",
                "serverTimeZone");
        assertThat(body.get("id").asLong()).isEqualTo(id);
        assertThat(body.get("username").asString()).isEqualTo(username);
        assertThat(body.get("displayName").asString()).isEqualTo("Alice Wang");
        assertThat(body.get("role").asString()).isEqualTo("EDITOR");
        assertThat(body.get("serverTimeZone").asString()).isEqualTo(TestcontainersConfig.TIME_ZONE);

        HttpResponse<String> me = client.send(client.request("/api/auth/me").GET());
        assertThat(me.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(me.body())).isEqualTo(body);
    }

    @Test
    void sessionCookieIsHttpOnlyLaxRootPathAndNotSecureByDefault() throws Exception {
        long id = createUser("cookie" + SEQUENCE.incrementAndGet(), "Cookie", "VIEWER", true);

        HttpResponse<String> response = login(new ApiClient(port), newIp(), usernameOf(id), PASSWORD);

        assertThat(setCookie(response, "BI_SESSION")).containsIgnoringCase("HttpOnly")
                .containsIgnoringCase("SameSite=Lax").contains("Path=/").doesNotContainIgnoringCase("Secure");
        // The CSRF cookie of the login response (cleared, see loginRotatesTheCsrfToken) is not Secure either.
        assertThat(setCookie(response, ApiClient.CSRF_COOKIE)).doesNotContainIgnoringCase("Secure");
    }

    @Test
    void usernameIgnoresCaseButPasswordDoesNot() throws Exception {
        long id = createUser("MixedCase" + SEQUENCE.incrementAndGet(), "Mixed", "VIEWER", true);
        String username = usernameOf(id);
        String ip = newIp();

        HttpResponse<String> upper = login(new ApiClient(port), ip, username.toUpperCase(), PASSWORD);
        HttpResponse<String> lower = login(new ApiClient(port), ip, username.toLowerCase(), PASSWORD);
        HttpResponse<String> wrongCasePassword = login(new ApiClient(port), ip, username, PASSWORD.toUpperCase());

        assertThat(upper.statusCode()).isEqualTo(200);
        // The stored spelling, whatever was typed.
        assertThat(JSON.readTree(upper.body()).get("username").asString()).isEqualTo(username);
        assertThat(lower.statusCode()).isEqualTo(200);
        assertError(wrongCasePassword, 401, "BAD_CREDENTIALS");
    }

    @Test
    void wrongPasswordAndUnknownUsernameGiveTheSameAnswer() throws Exception {
        long id = createUser("known" + SEQUENCE.incrementAndGet(), "Known", "VIEWER", true);
        String ip = newIp();

        HttpResponse<String> wrongPassword = login(new ApiClient(port), ip, usernameOf(id), "Wrong-pass-1");
        HttpResponse<String> unknownUser = login(new ApiClient(port), ip, "nobody" + SEQUENCE.incrementAndGet(), PASSWORD);

        for (HttpResponse<String> response : List.of(wrongPassword, unknownUser)) {
            assertError(response, 401, "BAD_CREDENTIALS");
            assertThat(JSON.readTree(response.body()).get("message").asString()).isEqualTo("用户名或密码错误");
            assertThat(response.headers().allValues("Set-Cookie")).noneMatch(c -> c.startsWith("BI_SESSION="));
        }
    }

    @Test
    void disabledAccountWithTheRightPasswordIs403AndNotCounted() throws Exception {
        long id = createUser("disabled" + SEQUENCE.incrementAndGet(), "Disabled", "EDITOR", false);
        String ip = newIp();

        for (int i = 0; i < 4; i++) {
            HttpResponse<String> response = login(new ApiClient(port), ip, usernameOf(id), PASSWORD);
            assertError(response, 403, "ACCOUNT_DISABLED");
            assertThat(JSON.readTree(response.body()).get("message").asString()).isEqualTo("账号已禁用，请联系管理员");
            assertThat(response.headers().allValues("Set-Cookie")).noneMatch(c -> c.startsWith("BI_SESSION="));
        }
        // Four "right password" attempts were not counted, or this would be 429 after the third.
        assertError(login(new ApiClient(port), ip, usernameOf(id), "Wrong-pass-1"), 401, "BAD_CREDENTIALS");
    }

    @Test
    void loginChangesTheSessionId() throws Exception {
        long id = createUser("fixation" + SEQUENCE.incrementAndGet(), "Fixation", "EDITOR", true);
        ApiClient client = new ApiClient(port);
        String ip = newIp();
        assertThat(login(client, ip, usernameOf(id), PASSWORD).statusCode()).isEqualTo(200);
        String before = client.cookie("BI_SESSION").orElseThrow();

        // Signing in again on the same session (also how a planted session would be reused).
        HttpResponse<String> again = login(client, ip, usernameOf(id), PASSWORD);

        assertThat(again.statusCode()).isEqualTo(200);
        String after = client.cookie("BI_SESSION").orElseThrow();
        assertThat(after).isNotEqualTo(before);
        assertError(getWithSession("/api/auth/me", before), 401, "UNAUTHENTICATED");
        assertThat(getWithSession("/api/auth/me", after).statusCode()).isEqualTo(200);
    }

    /** ADR-004 rules 2 and 9: the login clears the CSRF cookie; the old token no longer works. */
    @Test
    void loginRotatesTheCsrfToken() throws Exception {
        long id = createUser("csrf" + SEQUENCE.incrementAndGet(), "Csrf", "VIEWER", true);
        ApiClient client = new ApiClient(port).withCsrf();
        String before = client.cookie(ApiClient.CSRF_COOKIE).orElseThrow();

        HttpResponse<String> response = login(client, newIp(), usernameOf(id), PASSWORD);

        assertThat(response.statusCode()).isEqualTo(200);
        assertCleared(setCookie(response, ApiClient.CSRF_COOKIE));
        assertThat(client.cookie(ApiClient.CSRF_COOKIE)).isEmpty();
        assertError(client.send(client.request("/api/auth/logout").POST(HttpRequest.BodyPublishers.noBody())
                .header(ApiClient.CSRF_HEADER, before)), 403, "CSRF_INVALID");

        client.withCsrf();
        assertThat(client.cookie(ApiClient.CSRF_COOKIE)).isPresent().get().isNotEqualTo(before);
        assertThat(client.send(client.request("/api/auth/logout").POST(HttpRequest.BodyPublishers.noBody()))
                .statusCode()).isEqualTo(204);
    }

    @Test
    void loginNeedsACsrfToken() throws Exception {
        ApiClient client = new ApiClient(port);

        HttpResponse<String> response = client.sendRaw(loginRequest(client, newIp(),
                TestcontainersConfig.ADMIN_USERNAME, TestcontainersConfig.ADMIN_PASSWORD));

        assertError(response, 403, "CSRF_INVALID");
    }

    @Test
    void invalidLoginBodiesAre400Or415() throws Exception {
        ApiClient client = new ApiClient(port).withCsrf();

        HttpResponse<String> missingPassword = client.send(post(client, "{\"username\":\"admin\"}"));
        assertError(missingPassword, 400, "VALIDATION_FAILED");
        assertThat(JSON.readTree(missingPassword.body()).get("fieldErrors").get(0).get("field").asString())
                .isEqualTo("password");
        assertError(client.send(post(client, "{\"username\":\"\",\"password\":\"x\"}")), 400, "VALIDATION_FAILED");
        assertError(client.send(post(client, body("a".repeat(33), "x"))), 400, "VALIDATION_FAILED");
        assertError(client.send(post(client, body("admin", "a".repeat(65)))), 400, "VALIDATION_FAILED");
        assertError(client.send(post(client, "{not json")), 400, "BAD_REQUEST");
        assertError(client.send(client.request("/api/auth/login").header("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofString(body("admin", "x")))), 415, "UNSUPPORTED_MEDIA_TYPE");
    }

    // ---- US-03 logout, current user, idle timeout ----------------------------------------------

    @Test
    void logoutInvalidatesTheSessionAndClearsBothCookies() throws Exception {
        long id = createUser("logout" + SEQUENCE.incrementAndGet(), "Logout", "VIEWER", true);
        ApiClient client = new ApiClient(port);
        login(client, newIp(), usernameOf(id), PASSWORD);
        client.withCsrf();
        String session = client.cookie("BI_SESSION").orElseThrow();

        HttpResponse<String> response = client.send(client.request("/api/auth/logout").POST(HttpRequest.BodyPublishers.noBody()));

        assertThat(response.statusCode()).isEqualTo(204);
        assertThat(assertCleared(setCookie(response, "BI_SESSION"))).contains("Path=/");
        assertCleared(setCookie(response, ApiClient.CSRF_COOKIE));
        assertError(getWithSession("/api/auth/me", session), 401, "UNAUTHENTICATED");
        assertError(client.send(client.request("/api/auth/me").GET()), 401, "UNAUTHENTICATED");
    }

    @Test
    void logoutWithoutSessionIs401() throws Exception {
        ApiClient client = new ApiClient(port).withCsrf();

        assertError(client.send(client.request("/api/auth/logout").POST(HttpRequest.BodyPublishers.noBody())),
                401, "UNAUTHENTICATED");
    }

    @Test
    void logoutWithoutCsrfTokenIs403() throws Exception {
        long id = createUser("logoutcsrf" + SEQUENCE.incrementAndGet(), "Logout", "VIEWER", true);
        ApiClient client = new ApiClient(port);
        login(client, newIp(), usernameOf(id), PASSWORD);

        assertError(client.sendRaw(client.request("/api/auth/logout").POST(HttpRequest.BodyPublishers.noBody())),
                403, "CSRF_INVALID");
        assertThat(client.send(client.request("/api/auth/me").GET()).statusCode()).isEqualTo(200);
    }

    @Test
    void meWithoutSessionIs401() throws Exception {
        ApiClient client = new ApiClient(port);

        assertError(client.send(client.request("/api/auth/me").GET()), 401, "UNAUTHENTICATED");
    }

    /** US-03: idle timeout BI_SESSION_IDLE_MINUTES, 30 minutes by default; an idle session answers 401. */
    @Test
    void idleSessionExpires() throws Exception {
        long id = createUser("idle" + SEQUENCE.incrementAndGet(), "Idle", "VIEWER", true);
        ApiClient client = new ApiClient(port);
        login(client, newIp(), usernameOf(id), PASSWORD);
        Session session = tomcatSession(client.cookie("BI_SESSION").orElseThrow());
        assertThat(session.getMaxInactiveInterval()).isEqualTo(30 * 60);

        session.setMaxInactiveInterval(1);
        Thread.sleep(1500);

        assertError(client.send(client.request("/api/auth/me").GET()), 401, "UNAUTHENTICATED");
    }

    // ---- session revocation (ADR-004 rule 7, PRD US-05; 数据模型 §3.1 statements) ---------------

    @Test
    void disableRevokesTheSessionOnTheNextRequest() throws Exception {
        long id = createUser("dis" + SEQUENCE.incrementAndGet(), "Dis", "EDITOR", true);
        ApiClient client = new ApiClient(port);
        String ip = newIp();
        login(client, ip, usernameOf(id), PASSWORD);

        disable(id);

        assertError(client.send(client.request("/api/auth/me").GET()), 401, "UNAUTHENTICATED");
        assertError(login(new ApiClient(port), ip, usernameOf(id), PASSWORD), 403, "ACCOUNT_DISABLED");
    }

    /** The #22 case: disabled and enabled again without a request in between, the old session stays revoked. */
    @Test
    void disableThenEnableKeepsTheOldSessionRevoked() throws Exception {
        long id = createUser("revive" + SEQUENCE.incrementAndGet(), "Revive", "EDITOR", true);
        ApiClient client = new ApiClient(port);
        String ip = newIp();
        login(client, ip, usernameOf(id), PASSWORD);
        assertThat(client.send(client.request("/api/auth/me").GET()).statusCode()).isEqualTo(200);

        disable(id);
        enable(id);

        assertError(client.send(client.request("/api/auth/me").GET()), 401, "UNAUTHENTICATED");
        ApiClient again = new ApiClient(port);
        assertThat(login(again, ip, usernameOf(id), PASSWORD).statusCode()).isEqualTo(200);
        assertThat(again.send(again.request("/api/auth/me").GET()).statusCode()).isEqualTo(200);
    }

    @Test
    void passwordResetRevokesTheSession() throws Exception {
        long id = createUser("reset" + SEQUENCE.incrementAndGet(), "Reset", "EDITOR", true);
        ApiClient client = new ApiClient(port);
        String ip = newIp();
        login(client, ip, usernameOf(id), PASSWORD);

        jdbc.sql("UPDATE app_user SET password_hash = ?, password_changed_at = now(), "
                + "session_epoch = session_epoch + 1, version = version + 1, updated_at = now() WHERE id = ?")
                .params(passwords.encode("New-pass-2"), id).update();

        assertError(client.send(client.request("/api/auth/me").GET()), 401, "UNAUTHENTICATED");
        assertError(login(new ApiClient(port), ip, usernameOf(id), PASSWORD), 401, "BAD_CREDENTIALS");
        assertThat(login(new ApiClient(port), ip, usernameOf(id), "New-pass-2").statusCode()).isEqualTo(200);
    }

    @Test
    void deletedUserSessionIsRevoked() throws Exception {
        long id = createUser("gone" + SEQUENCE.incrementAndGet(), "Gone", "EDITOR", true);
        ApiClient client = new ApiClient(port);
        login(client, newIp(), usernameOf(id), PASSWORD);

        jdbc.sql("DELETE FROM app_user WHERE id = ?").param(id).update();

        assertError(client.send(client.request("/api/auth/me").GET()), 401, "UNAUTHENTICATED");
    }

    /** Role, display name, and enabling an enabled user do not touch session_epoch: the session stays. */
    @Test
    void roleAndDisplayNameChangesKeepTheSessionAndShowOnTheNextRequest() throws Exception {
        long id = createUser("change" + SEQUENCE.incrementAndGet(), "Before", "EDITOR", true);
        ApiClient client = new ApiClient(port);
        login(client, newIp(), usernameOf(id), PASSWORD);

        jdbc.sql("UPDATE app_user SET role = 'VIEWER', display_name = 'After', version = version + 1 WHERE id = ?")
                .param(id).update();
        enable(id);

        HttpResponse<String> me = client.send(client.request("/api/auth/me").GET());
        assertThat(me.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(me.body()).get("role").asString()).isEqualTo("VIEWER");
        assertThat(JSON.readTree(me.body()).get("displayName").asString()).isEqualTo("After");
    }

    // ---- US-04 rate limit --------------------------------------------------------------------

    @Test
    void userIpPairIsLockedAfterTheThresholdEvenWithTheRightPassword() throws Exception {
        long id = createUser("locked" + SEQUENCE.incrementAndGet(), "Locked", "VIEWER", true);
        String username = usernameOf(id);
        String ip = newIp();
        for (int i = 0; i < 3; i++) {
            assertError(login(new ApiClient(port), ip, username, "Wrong-pass-1"), 401, "BAD_CREDENTIALS");
        }

        HttpResponse<String> locked = login(new ApiClient(port), ip, username, PASSWORD);

        assertError(locked, 429, "LOGIN_RATE_LIMITED");
        assertThat(locked.headers().firstValue("Retry-After")).hasValue("600");
        assertThat(JSON.readTree(locked.body()).get("details").get("retryAfterSeconds").asLong()).isEqualTo(600);
        assertThat(locked.headers().allValues("Set-Cookie")).noneMatch(c -> c.startsWith("BI_SESSION="));
        // Other IPs are not affected: nobody can lock a user out for everyone.
        assertThat(login(new ApiClient(port), newIp(), username, PASSWORD).statusCode()).isEqualTo(200);

        clock.advance(Duration.ofSeconds(150));
        assertThat(login(new ApiClient(port), ip, username, PASSWORD).headers().firstValue("Retry-After")).hasValue("450");

        clock.advance(Duration.ofSeconds(450));
        // Lock over, counting starts from zero: a wrong password is a plain 401 again.
        assertError(login(new ApiClient(port), ip, username, "Wrong-pass-1"), 401, "BAD_CREDENTIALS");
        assertThat(login(new ApiClient(port), ip, username, PASSWORD).statusCode()).isEqualTo(200);
    }

    @Test
    void wrongPasswordOver72BytesCountsForKnownAndUnknownUsers() throws Exception {
        String username = "longpass" + SEQUENCE.incrementAndGet();
        createUser(username, "Long password", "VIEWER", true);
        String wrong = "😀".repeat(64); // 64 code points, 256 UTF-8 bytes.

        for (String name : List.of(username, "ghost" + SEQUENCE.incrementAndGet())) {
            String ip = newIp();
            for (int i = 0; i < 3; i++) {
                assertError(login(new ApiClient(port), ip, name, wrong), 401, "BAD_CREDENTIALS");
            }
            HttpResponse<String> locked = login(new ApiClient(port), ip, name, PASSWORD);
            assertError(locked, 429, "LOGIN_RATE_LIMITED");
            assertThat(locked.headers().firstValue("Retry-After")).hasValue("600");
        }
    }

    @Test
    void unknownUsernamesAreCountedLikeKnownOnes() throws Exception {
        String unknown = "ghost" + SEQUENCE.incrementAndGet();
        String ip = newIp();
        for (int i = 0; i < 3; i++) {
            assertError(login(new ApiClient(port), ip, unknown, PASSWORD), 401, "BAD_CREDENTIALS");
        }

        HttpResponse<String> locked = login(new ApiClient(port), ip, unknown, PASSWORD);

        assertError(locked, 429, "LOGIN_RATE_LIMITED");
        assertThat(locked.headers().firstValue("Retry-After")).hasValue("600");
    }

    @Test
    void ipIsLockedAcrossUsernames() throws Exception {
        String ip = newIp();
        for (int i = 0; i < 6; i++) {
            assertError(login(new ApiClient(port), ip, "spray" + SEQUENCE.incrementAndGet(), PASSWORD), 401, "BAD_CREDENTIALS");
        }

        assertError(login(new ApiClient(port), ip, TestcontainersConfig.ADMIN_USERNAME,
                TestcontainersConfig.ADMIN_PASSWORD), 429, "LOGIN_RATE_LIMITED");
        assertThat(login(new ApiClient(port), newIp(), TestcontainersConfig.ADMIN_USERNAME,
                TestcontainersConfig.ADMIN_PASSWORD).statusCode()).isEqualTo(200);
    }

    @Test
    void successClearsTheUserIpCount() throws Exception {
        long id = createUser("clear" + SEQUENCE.incrementAndGet(), "Clear", "VIEWER", true);
        String username = usernameOf(id);
        String ip = newIp();
        login(new ApiClient(port), ip, username, "Wrong-pass-1");
        login(new ApiClient(port), ip, username, "Wrong-pass-1");
        assertThat(login(new ApiClient(port), ip, username, PASSWORD).statusCode()).isEqualTo(200);

        login(new ApiClient(port), ip, username, "Wrong-pass-1");
        login(new ApiClient(port), ip, username, "Wrong-pass-1");

        // 2 failures since the success: not locked (the IP has 4 of 6).
        assertThat(login(new ApiClient(port), ip, username, PASSWORD).statusCode()).isEqualTo(200);
    }

    @Test
    void usernameCaseDoesNotEscapeTheCount() throws Exception {
        long id = createUser("Casey" + SEQUENCE.incrementAndGet(), "Casey", "VIEWER", true);
        String username = usernameOf(id);
        String ip = newIp();
        login(new ApiClient(port), ip, username.toUpperCase(), "Wrong-pass-1");
        login(new ApiClient(port), ip, username.toLowerCase(), "Wrong-pass-1");
        login(new ApiClient(port), ip, username, "Wrong-pass-1");

        assertError(login(new ApiClient(port), ip, username, PASSWORD), 429, "LOGIN_RATE_LIMITED");
    }

    /**
     * ADR-004 rule 13: RemoteIpValve takes the rightmost address that is not a trusted proxy. A value the
     * client put in front (Nginx overwrites it anyway) cannot move the count to another IP.
     */
    @Test
    void forgedLeadingForwardedForValueDoesNotEscapeTheCount() throws Exception {
        String ip = newIp();
        for (int i = 0; i < 6; i++) {
            login(new ApiClient(port), ip, "spray" + SEQUENCE.incrementAndGet(), PASSWORD);
        }

        HttpResponse<String> forged = login(new ApiClient(port), "203.0.113.9, " + ip,
                TestcontainersConfig.ADMIN_USERNAME, TestcontainersConfig.ADMIN_PASSWORD);

        assertError(forged, 429, "LOGIN_RATE_LIMITED");
    }

    /**
     * PR #63 review: PostgreSQL's lower('ADMİN') is 'admin', but the rate limit keys it differently. Such
     * spellings are unknown usernames, so they cannot be used to try the admin password outside its count.
     */
    @Test
    void nonAsciiLookalikeOfAnExistingUsernameIsUnknown() throws Exception {
        HttpResponse<String> response = login(new ApiClient(port), newIp(), "ADMİN", TestcontainersConfig.ADMIN_PASSWORD);

        assertError(response, 401, "BAD_CREDENTIALS");
    }

    /** PR #63 review: parallel wrong passwords from one (username, IP) are counted up to the threshold, no more. */
    @Test
    void parallelWrongPasswordsReachTheThresholdAndNoMore() throws Exception {
        long id = createUser("burst" + SEQUENCE.incrementAndGet(), "Burst", "VIEWER", true);
        String username = usernameOf(id);
        String ip = newIp();
        int requests = 10;
        List<ApiClient> clients = new ArrayList<>();
        for (int i = 0; i < requests; i++) {
            clients.add(new ApiClient(port).withCsrf());
        }
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(requests);
        try {
            List<Future<Integer>> results = new ArrayList<>();
            for (ApiClient client : clients) {
                results.add(pool.submit(() -> {
                    start.await();
                    return login(client, ip, username, "Wrong-pass-1").statusCode();
                }));
            }
            start.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> result : results) {
                statuses.add(result.get(30, TimeUnit.SECONDS));
            }

            assertThat(statuses).filteredOn(s -> s == 401).hasSize(3);
            assertThat(statuses).filteredOn(s -> s == 429).hasSize(requests - 3);
            // Locked now: even the right password is refused.
            assertError(login(new ApiClient(port), ip, username, PASSWORD), 429, "LOGIN_RATE_LIMITED");
        } finally {
            pool.shutdownNow();
        }
    }

    // ---- helpers ------------------------------------------------------------------------------

    /** A fresh client IP from TEST-NET-2, one per test, sent as Nginx would. */
    private static String newIp() {
        int n = SEQUENCE.incrementAndGet();
        return "198.51." + (n / 250) + "." + (n % 250 + 1);
    }

    private HttpResponse<String> login(ApiClient client, String forwardedFor, String username, String password)
            throws Exception {
        if (client.cookie(ApiClient.CSRF_COOKIE).isEmpty()) {
            client.withCsrf();
        }
        return client.send(loginRequest(client, forwardedFor, username, password));
    }

    private static HttpRequest.Builder loginRequest(ApiClient client, String forwardedFor, String username, String password) {
        return post(client, body(username, password)).header("X-Forwarded-For", forwardedFor);
    }

    private static HttpRequest.Builder post(ApiClient client, String json) {
        return client.request("/api/auth/login").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json));
    }

    private static String body(String username, String password) {
        return JSON.writeValueAsString(Map.of("username", username, "password", password));
    }

    /** A request carrying only the given session cookie, as a stolen or kept-back cookie would. */
    private HttpResponse<String> getWithSession(String path, String sessionId) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                java.net.URI.create("http://localhost:" + port + path)).header("Cookie", "BI_SESSION=" + sessionId).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private long createUser(String username, String displayName, String role, boolean enabled) {
        return jdbc.sql("""
                INSERT INTO app_user (username, display_name, role, enabled, password_hash, password_changed_at,
                                      created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, now(), now(), now()) RETURNING id""")
                .params(username, displayName, role, enabled, passwords.encode(PASSWORD))
                .query(Long.class).single();
    }

    private String usernameOf(long id) {
        return jdbc.sql("SELECT username FROM app_user WHERE id = ?").param(id).query(String.class).single();
    }

    /** 数据模型 §3.1: disable raises session_epoch. */
    private void disable(long id) {
        jdbc.sql("UPDATE app_user SET enabled = false, session_epoch = session_epoch + 1, version = version + 1, "
                + "updated_at = now() WHERE id = ?").param(id).update();
    }

    /** 数据模型 §3.1: enable leaves session_epoch alone. */
    private void enable(long id) {
        jdbc.sql("UPDATE app_user SET enabled = true, version = version + 1, updated_at = now() WHERE id = ?")
                .param(id).update();
    }

    private Session tomcatSession(String id) throws Exception {
        Context tomcatContext = (Context) ((TomcatWebServer) context.getWebServer()).getTomcat().getHost().findChildren()[0];
        Session session = tomcatContext.getManager().findSession(id);
        assertThat(session).as("Tomcat session " + id).isNotNull();
        return session;
    }

    private static List<String> fieldNames(JsonNode node) {
        return node.propertyNames().stream().toList();
    }

    static String setCookie(HttpResponse<String> response, String name) {
        return response.headers().allValues("Set-Cookie").stream().filter(c -> c.startsWith(name + "="))
                .findFirst().orElseThrow(() -> new AssertionError("no Set-Cookie for " + name + ": "
                        + response.headers().allValues("Set-Cookie")));
    }

    /** A Set-Cookie that deletes the cookie: empty value, expiry in the past (Tomcat writes Expires=1970). */
    static String assertCleared(String setCookie) {
        assertThat(setCookie).matches("[^=]+=;.*")
                .satisfiesAnyOf(c -> assertThat(c).contains("Max-Age=0"), c -> assertThat(c).contains("Expires=Thu, 01 Jan 1970"));
        return setCookie;
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockConfig {

        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock(Instant.parse("2026-12-01T08:00:00Z"));
        }
    }
}
