package org.aibi.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.aibi.TestcontainersConfig;
import org.aopalliance.intercept.MethodInterceptor;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.aibi.support.ApiClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.framework.Advised;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * User management over real HTTP with real logins against postgres:18.7 (PRD US-05, US-06 backend part,
 * §2.3 role tests, §2.6-2.8; openapi {@code /api/users*}; 数据模型 §3.1); {@code /api/users/options} is in {@code SelectableUsersIT}.
 *
 * <p>All other operations are {@code x-roles: [ADMIN]}, {@code x-owner-check: false}: the role tests cover cases 1, 2
 * and 5 of PRD §2.3 for every write operation and 401 / 403 for both reads.
 *
 * <p>{@link CallHooks} wraps the real Spring Data JDBC {@code UserRepository} and {@code UserQueries} so a test can
 * hold requests right before a call (e.g. {@code save}) and release them together; the call itself is the real one.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfig.class, UserManagementIT.CallHooks.class})
class UserManagementIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String PASSWORD = "Pass-word-1";
    private static final String EMOJI = "😀";

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    PasswordEncoder passwords;

    @Autowired
    CallHooks hooks;

    @Autowired
    UserService service;

    @AfterEach
    void disarm() {
        hooks.disarm();
    }

    // ---- read endpoints: 401 / 403 (PRD §2.3) ------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"/api/users", "/api/users/1"})
    void readsNeedASession(String path) throws Exception {
        assertError(anonymous().send(get(path)), 401, "UNAUTHENTICATED");
    }

    @ParameterizedTest
    @MethodSource("readsAndNonAdminRoles")
    void readsAreAdminOnly(String path, String role) throws Exception {
        ApiClient client = loginAs(createUser(role, true));

        assertError(client.send(get(path)), 403, "FORBIDDEN");
    }

    static Stream<Arguments> readsAndNonAdminRoles() {
        return Stream.of("/api/users", "/api/users/1").flatMap(path ->
                Stream.of(Arguments.of(path, "EDITOR"), Arguments.of(path, "VIEWER")));
    }

    // ---- write endpoints: 401 / 403 and nothing changed (PRD §2.3 cases 1, 2, 5) -------------------

    static Stream<Arguments> writesAndNonAdminRoles() {
        return Stream.of(WriteOp.values()).flatMap(op ->
                Stream.of(Arguments.of(op, "EDITOR"), Arguments.of(op, "VIEWER")));
    }

    @ParameterizedTest
    @MethodSource("writesAndNonAdminRoles")
    void writesAreAdminOnlyAndChangeNothing(WriteOp op, String role) throws Exception {
        ApiClient client = loginAs(createUser(role, true));
        long target = createUser("EDITOR", true);
        Map<String, Object> before = row(target);
        int usersBefore = userCount();

        assertError(client.send(op.request(this, target, version(target))), 403, "FORBIDDEN");

        assertThat(row(target)).isEqualTo(before);
        assertThat(userCount()).isEqualTo(usersBefore);
    }

    @ParameterizedTest
    @MethodSource("writes")
    void writesNeedASessionAndChangeNothing(WriteOp op) throws Exception {
        long target = createUser("EDITOR", true);
        Map<String, Object> before = row(target);
        int usersBefore = userCount();
        ApiClient client = anonymous().withCsrf();

        assertError(client.send(op.request(this, target, version(target))), 401, "UNAUTHENTICATED");

        assertThat(row(target)).isEqualTo(before);
        assertThat(userCount()).isEqualTo(usersBefore);
    }

    @ParameterizedTest
    @MethodSource("writes")
    void writesWithoutCsrfTokenAre403CsrfInvalid(WriteOp op) throws Exception {
        long target = createUser("EDITOR", true);
        Map<String, Object> before = row(target);
        ApiClient admin = admin();

        HttpRequest.Builder request = op.request(this, target, version(target)).header(ApiClient.CSRF_HEADER, "wrong");
        assertError(admin.send(request), 403, "CSRF_INVALID");
        assertError(anonymous().sendRaw(op.request(this, target, version(target))), 403, "CSRF_INVALID");

        assertThat(row(target)).isEqualTo(before);
    }

    static Stream<WriteOp> writes() {
        return Stream.of(WriteOp.values());
    }

    /** One valid request per write operation of openapi tag {@code users}. */
    enum WriteOp {
        CREATE {
            @Override
            HttpRequest.Builder request(UserManagementIT test, long target, long version) {
                return test.post("/api/users", createBody("new" + SEQUENCE.incrementAndGet(), "New", "VIEWER", PASSWORD));
            }
        },
        UPDATE {
            @Override
            HttpRequest.Builder request(UserManagementIT test, long target, long version) {
                return test.put("/api/users/" + target, updateBody("Changed", "VIEWER", version));
            }
        },
        DELETE {
            @Override
            HttpRequest.Builder request(UserManagementIT test, long target, long version) {
                return test.builder("/api/users/" + target).DELETE();
            }
        },
        RESET_PASSWORD {
            @Override
            HttpRequest.Builder request(UserManagementIT test, long target, long version) {
                return test.post("/api/users/" + target + "/reset-password", Map.of("newPassword", "Other-pass-2"));
            }
        },
        ENABLE {
            @Override
            HttpRequest.Builder request(UserManagementIT test, long target, long version) {
                return test.builder("/api/users/" + target + "/enable").POST(HttpRequest.BodyPublishers.noBody());
            }
        },
        DISABLE {
            @Override
            HttpRequest.Builder request(UserManagementIT test, long target, long version) {
                return test.builder("/api/users/" + target + "/disable").POST(HttpRequest.BodyPublishers.noBody());
            }
        };

        abstract HttpRequest.Builder request(UserManagementIT test, long target, long version);
    }

    // ---- list (PRD §2.6, US-05 rule 1) -----------------------------------------------------------

    @Test
    void listReturnsAPageWithoutSecrets() throws Exception {
        createUser("VIEWER", true);

        HttpResponse<String> response = admin().send(get("/api/users?size=2"));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        JsonNode body = JSON.readTree(response.body());
        assertThat(fieldNames(body)).containsExactlyInAnyOrder("items", "page", "size", "total");
        assertThat(body.get("page").asInt()).isEqualTo(1);
        assertThat(body.get("size").asInt()).isEqualTo(2);
        assertThat(body.get("total").asLong()).isEqualTo(userCount());
        assertThat(body.get("items")).hasSize(2);
        for (JsonNode item : body.get("items")) {
            assertUserShape(item);
        }
        assertThat(response.body()).doesNotContain("bcrypt", "passwordHash", "sessionEpoch");
    }

    @Test
    void searchMatchesUsernameOrDisplayNameIgnoringCase() throws Exception {
        String token = "srch" + SEQUENCE.incrementAndGet();
        long byName = createUser(token.toUpperCase() + "_a", "Alpha", "VIEWER", true);
        long byDisplay = createUser("other" + SEQUENCE.incrementAndGet(), "Display " + token, "EDITOR", true);
        createUser("unrelated" + SEQUENCE.incrementAndGet(), "Unrelated", "EDITOR", true);

        JsonNode body = JSON.readTree(admin().send(get("/api/users?q=%20" + token + "%20&sort=username,asc")).body());

        assertThat(body.get("total").asLong()).isEqualTo(2);
        assertThat(ids(body)).containsExactlyInAnyOrder(byName, byDisplay);
    }

    @Test
    void searchTreatsWildcardsLiterally() throws Exception {
        String token = "pct" + SEQUENCE.incrementAndGet();
        long literal = createUser(token + "x", "50% " + token, "VIEWER", true);
        createUser(token + "y", "50x " + token, "VIEWER", true);

        JsonNode percent = JSON.readTree(admin().send(get("/api/users?q=50%25%20" + token)).body());
        JsonNode underscore = JSON.readTree(admin().send(get("/api/users?q=_&size=100")).body());

        assertThat(ids(percent)).containsExactly(literal);
        // Only usernames with a real underscore match; plenty of users have none.
        assertThat(underscore.get("total").asLong()).isLessThan(userCount());
    }

    @Test
    void sortsByEveryWhitelistedFieldAndRejectsOthers() throws Exception {
        ApiClient admin = admin();
        for (String field : List.of("username", "displayName", "role", "createdAt", "updatedAt")) {
            assertThat(admin.send(get("/api/users?sort=" + field + ",asc")).statusCode()).as(field).isEqualTo(200);
        }
        HttpResponse<String> response = admin.send(get("/api/users?sort=passwordHash,asc"));

        assertValidationFailed(response, "sort");
    }

    @Test
    void sortByUsernameAscending() throws Exception {
        String token = "ord" + SEQUENCE.incrementAndGet();
        long b = createUser(token + "b", "B", "VIEWER", true);
        long a = createUser(token + "A", "A", "VIEWER", true);
        long c = createUser(token + "c", "C", "VIEWER", true);

        JsonNode body = JSON.readTree(admin().send(get("/api/users?q=" + token + "&sort=username,asc")).body());

        assertThat(ids(body)).containsExactly(a, b, c);
    }

    /** PRD §2.5: parameters are checked before the role, so a VIEWER with a bad sort gets 400. */
    @Test
    void invalidListParametersAre400EvenForNonAdmins() throws Exception {
        ApiClient viewer = loginAs(createUser("VIEWER", true));

        assertValidationFailed(viewer.send(get("/api/users?size=101")), "size");
    }

    @Test
    void pagePastTheEndIsEmptyWithTheTotal() throws Exception {
        JsonNode body = JSON.readTree(admin().send(get("/api/users?page=100000")).body());

        assertThat(body.get("items")).isEmpty();
        assertThat(body.get("total").asLong()).isEqualTo(userCount());
    }

    // ---- get ----------------------------------------------------------------------------------

    @Test
    void getReturnsTheUser() throws Exception {
        long id = createUser("Getme" + SEQUENCE.incrementAndGet(), "Get Me", "EDITOR", true);

        HttpResponse<String> response = admin().send(get("/api/users/" + id));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        JsonNode body = JSON.readTree(response.body());
        assertUserShape(body);
        assertThat(body.get("id").asLong()).isEqualTo(id);
        assertThat(body.get("displayName").asString()).isEqualTo("Get Me");
        assertThat(body.get("role").asString()).isEqualTo("EDITOR");
    }

    @Test
    void unknownUserIs404WithResourceType() throws Exception {
        HttpResponse<String> response = admin().send(get("/api/users/999999999"));

        assertError(response, 404, "NOT_FOUND");
        assertThat(JSON.readTree(response.body()).at("/details/resourceType").asString()).isEqualTo("USER");
    }

    @Test
    void nonNumericIdIs400() throws Exception {
        assertError(admin().send(get("/api/users/abc")), 400, "BAD_REQUEST");
    }

    // ---- create -----------------------------------------------------------------------------

    @Test
    void createStoresAHashAndTheNewUserCanSignIn() throws Exception {
        String username = "Fresh." + SEQUENCE.incrementAndGet();

        HttpResponse<String> response = admin().send(post("/api/users",
                createBody(username, "  Fresh User  ", "EDITOR", PASSWORD)));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        JsonNode body = JSON.readTree(response.body());
        assertUserShape(body);
        assertThat(body.get("username").asString()).isEqualTo(username);
        assertThat(body.get("displayName").asString()).isEqualTo("Fresh User");
        assertThat(body.get("role").asString()).isEqualTo("EDITOR");
        assertThat(body.get("enabled").asBoolean()).isTrue();
        assertThat(body.get("version").asLong()).isZero();
        long id = body.get("id").asLong();
        Map<String, Object> row = row(id);
        assertThat((String) row.get("password_hash")).startsWith("{bcrypt}").doesNotContain(PASSWORD);
        assertThat(row.get("session_epoch")).isEqualTo(0L);

        ApiClient client = new ApiClient(port);
        assertThat(login(client, username.toLowerCase(), PASSWORD).statusCode()).isEqualTo(200);
    }

    /** PRD §2.8: read-only fields in the body are ignored. */
    @Test
    void createIgnoresReadOnlyFields() throws Exception {
        Map<String, Object> body = new LinkedHashMap<>(createBody("ro" + SEQUENCE.incrementAndGet(), "Ro", "VIEWER", PASSWORD));
        body.putAll(Map.of("id", 1, "enabled", false, "version", 42, "createdAt", "2000-01-01T00:00:00Z",
                "passwordHash", "{noop}x", "sessionEpoch", 9));

        HttpResponse<String> response = admin().send(post("/api/users", body));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        JsonNode json = JSON.readTree(response.body());
        assertThat(json.get("id").asLong()).isNotEqualTo(1);
        assertThat(json.get("enabled").asBoolean()).isTrue();
        assertThat(json.get("version").asLong()).isZero();
        assertThat(json.get("createdAt").asString()).doesNotStartWith("2000");
        Map<String, Object> row = row(json.get("id").asLong());
        assertThat((String) row.get("password_hash")).startsWith("{bcrypt}");
        assertThat(row.get("session_epoch")).isEqualTo(0L);
    }

    @Test
    void usernameIsUniqueIgnoringCase() throws Exception {
        String username = "Dup" + SEQUENCE.incrementAndGet();
        createUser(username, "First", "VIEWER", true);
        int before = userCount();

        HttpResponse<String> response = admin().send(post("/api/users",
                createBody(username.toUpperCase(), "Second", "VIEWER", PASSWORD)));

        assertError(response, 409, "DUPLICATE_NAME");
        assertThat(JSON.readTree(response.body()).at("/details/field").asString()).isEqualTo("username");
        assertThat(userCount()).isEqualTo(before);
    }

    /** Two creates of the same name at once: the unique index decides, the loser still gets 409, not 500. */
    @Test
    void concurrentCreatesOfTheSameNameGiveOne201AndOne409() throws Exception {
        String username = "race" + SEQUENCE.incrementAndGet();
        ApiClient first = admin();
        ApiClient second = admin();
        hooks.barrier("save", 2);

        List<HttpResponse<String>> responses = parallel(
                () -> first.send(post("/api/users", createBody(username, "One", "VIEWER", PASSWORD))),
                () -> second.send(post("/api/users", createBody(username.toUpperCase(), "Two", "VIEWER", PASSWORD))));

        assertThat(responses).extracting(HttpResponse::statusCode).containsExactlyInAnyOrder(201, 409);
        HttpResponse<String> loser = responses.stream().filter(r -> r.statusCode() == 409).findFirst().orElseThrow();
        assertError(loser, 409, "DUPLICATE_NAME");
        assertThat(jdbc.sql("SELECT count(*) FROM app_user WHERE lower(username) = lower(?)").param(username)
                .query(Long.class).single()).isEqualTo(1);
    }

    static Stream<Arguments> invalidCreateBodies() {
        return Stream.of(
                Arguments.of("username", createBody("ab", "X", "VIEWER", PASSWORD)),
                Arguments.of("username", createBody("a".repeat(33), "X", "VIEWER", PASSWORD)),
                Arguments.of("username", createBody("bad name", "X", "VIEWER", PASSWORD)),
                Arguments.of("username", createBody("ádmin", "X", "VIEWER", PASSWORD)),
                Arguments.of("displayName", createBody("okname1", "   ", "VIEWER", PASSWORD)),
                Arguments.of("displayName", createBody("okname2", "x".repeat(65), "VIEWER", PASSWORD)),
                Arguments.of("displayName", createBody("okname3", "a\u0000b", "VIEWER", PASSWORD)),
                Arguments.of("role", createBody("okname4", "X", "ROOT", PASSWORD)),
                Arguments.of("password", createBody("okname5", "X", "VIEWER", "short1")),
                Arguments.of("password", createBody("okname6", "X", "VIEWER", "nodigitshere")),
                Arguments.of("password", createBody("okname7", "X", "VIEWER", "12345678")),
                Arguments.of("password", createBody("okname8", "X", "VIEWER", "a1" + EMOJI.repeat(5))),
                Arguments.of("password", createBody("okname9", "X", "VIEWER", "a1" + EMOJI.repeat(2) + "x".repeat(61))),
                Arguments.of("password", createBody("okname10", "X", "VIEWER", "a1" + EMOJI.repeat(17) + "bcd")));
    }

    @ParameterizedTest
    @MethodSource("invalidCreateBodies")
    void invalidCreateBodiesAre400WithTheField(String field, Map<String, Object> body) throws Exception {
        int before = userCount();

        assertValidationFailed(admin().send(post("/api/users", body)), field);

        assertThat(userCount()).isEqualTo(before);
    }

    @Test
    void missingFieldsAreReportedAsRequired() throws Exception {
        HttpResponse<String> response = admin().send(post("/api/users", Map.of()));

        assertError(response, 400, "VALIDATION_FAILED");
        JsonNode errors = JSON.readTree(response.body()).get("fieldErrors");
        List<String> fields = new ArrayList<>();
        errors.forEach(e -> {
            fields.add(e.get("field").asString());
            assertThat(e.get("code").asString()).isEqualTo("REQUIRED");
        });
        assertThat(fields).containsExactlyInAnyOrder("username", "displayName", "role", "password");
    }

    /** PR #61: 64 characters with emoji are 66 UTF-16 units; the rule counts characters, like the frontend. */
    @Test
    void passwordAndDisplayNameCountEmojiAsOneCharacter() throws Exception {
        String username = "emoji" + SEQUENCE.incrementAndGet();
        String password = "a1" + EMOJI.repeat(2) + "x".repeat(60);
        String displayName = EMOJI.repeat(64);

        HttpResponse<String> response = admin().send(post("/api/users", createBody(username, displayName, "VIEWER", password)));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        assertThat(JSON.readTree(response.body()).get("displayName").asString()).isEqualTo(displayName);
        assertThat(login(new ApiClient(port), username, password).statusCode()).isEqualTo(200);
    }

    @Test
    void createNeedsJson() throws Exception {
        HttpResponse<String> response = admin().send(builder("/api/users").header("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofString("x")));

        assertError(response, 415, "UNSUPPORTED_MEDIA_TYPE");
    }

    @Test
    void malformedJsonIs400() throws Exception {
        HttpResponse<String> response = admin().send(builder("/api/users").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"username\":")));

        assertError(response, 400, "BAD_REQUEST");
    }

    // ---- update -----------------------------------------------------------------------------

    @Test
    void updateChangesDisplayNameAndRoleAndRaisesTheVersion() throws Exception {
        String username = "upd" + SEQUENCE.incrementAndGet();
        long id = createUser(username, "Before", "VIEWER", true);
        long version = version(id);
        Map<String, Object> body = new LinkedHashMap<>(updateBody("  After  ", "EDITOR", version));
        // Read-only and immutable fields are ignored (PRD §2.8, US-05 rule 4).
        body.putAll(Map.of("username", "renamed" + id, "id", 1, "enabled", false, "createdAt", "2000-01-01T00:00:00Z"));

        HttpResponse<String> response = admin().send(put("/api/users/" + id, body));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        JsonNode json = JSON.readTree(response.body());
        assertThat(json.get("id").asLong()).isEqualTo(id);
        assertThat(json.get("username").asString()).isEqualTo(username);
        assertThat(json.get("displayName").asString()).isEqualTo("After");
        assertThat(json.get("role").asString()).isEqualTo("EDITOR");
        assertThat(json.get("enabled").asBoolean()).isTrue();
        assertThat(json.get("version").asLong()).isEqualTo(version + 1);
        Map<String, Object> row = row(id);
        assertThat(row).containsEntry("username", username).containsEntry("display_name", "After")
                .containsEntry("role", "EDITOR").containsEntry("version", version + 1).containsEntry("enabled", true);
        // The response equals what a later read returns.
        assertThat(JSON.readTree(admin().send(get("/api/users/" + id)).body())).isEqualTo(json);
    }

    @Test
    void updateWithoutVersionIs400() throws Exception {
        long id = createUser("VIEWER", true);
        Map<String, Object> before = row(id);

        assertValidationFailed(admin().send(put("/api/users/" + id, Map.of("displayName", "X", "role", "VIEWER"))), "version");

        assertThat(row(id)).isEqualTo(before);
    }

    @Test
    void updateWithAStaleVersionIs409WithTheCurrentVersionAndChangesNothing() throws Exception {
        long id = createUser("VIEWER", true);
        long version = version(id);
        assertThat(admin().send(put("/api/users/" + id, updateBody("First", "VIEWER", version))).statusCode()).isEqualTo(200);
        Map<String, Object> before = row(id);

        HttpResponse<String> response = admin().send(put("/api/users/" + id, updateBody("Second", "EDITOR", version)));

        assertError(response, 409, "VERSION_CONFLICT");
        assertThat(JSON.readTree(response.body()).at("/details/currentVersion").asLong()).isEqualTo(version + 1);
        assertThat(row(id)).isEqualTo(before);
    }

    /**
     * PR #59 review: two requests with the same version reach the real Spring Data JDBC {@code save} together;
     * exactly one wins and the other gets 409 with {@code details.currentVersion}.
     */
    @Test
    void concurrentUpdatesWithTheSameVersionExactlyOneWins() throws Exception {
        long id = createUser("VIEWER", true);
        long version = version(id);
        ApiClient first = admin();
        ApiClient second = admin();
        AtomicInteger saved = hooks.barrier("save", 2);

        List<HttpResponse<String>> responses = parallel(
                () -> first.send(put("/api/users/" + id, updateBody("One", "VIEWER", version))),
                () -> second.send(put("/api/users/" + id, updateBody("Two", "EDITOR", version))));

        assertThat(saved).hasValue(2);
        assertThat(responses).extracting(HttpResponse::statusCode).containsExactlyInAnyOrder(200, 409);
        HttpResponse<String> winner = responses.stream().filter(r -> r.statusCode() == 200).findFirst().orElseThrow();
        HttpResponse<String> loser = responses.stream().filter(r -> r.statusCode() == 409).findFirst().orElseThrow();
        assertError(loser, 409, "VERSION_CONFLICT");
        assertThat(JSON.readTree(loser.body()).at("/details/currentVersion").asLong()).isEqualTo(version + 1);
        JsonNode won = JSON.readTree(winner.body());
        assertThat(row(id)).containsEntry("version", version + 1)
                .containsEntry("display_name", won.get("displayName").asString())
                .containsEntry("role", won.get("role").asString());
    }

    @Test
    void updateOfUnknownUserIs404() throws Exception {
        assertError(admin().send(put("/api/users/999999999", updateBody("X", "VIEWER", 0))), 404, "NOT_FOUND");
    }

    @Test
    void adminCannotDemoteItself() throws Exception {
        long me = createUser("ADMIN", true);
        ApiClient client = loginAs(me);
        Map<String, Object> before = row(me);

        HttpResponse<String> response = client.send(put("/api/users/" + me, updateBody("Me", "EDITOR", version(me))));

        assertSelfOperation(response, "role");
        assertThat(row(me)).isEqualTo(before);
        // Changing its own display name while staying ADMIN is fine.
        assertThat(client.send(put("/api/users/" + me, updateBody("Me", "ADMIN", version(me)))).statusCode()).isEqualTo(200);
    }

    /** openapi updateUser order: 409 VERSION_CONFLICT comes before 400 SELF_OPERATION. */
    @Test
    void staleVersionIsReportedBeforeSelfDemotion() throws Exception {
        long me = createUser("ADMIN", true);

        HttpResponse<String> response = loginAs(me).send(put("/api/users/" + me, updateBody("Me", "VIEWER", version(me) + 5)));

        assertError(response, 409, "VERSION_CONFLICT");
    }

    /** US-05: a role change applies from the user's next request; the session stays valid. */
    @Test
    void demotedAdminIsCheckedWithTheNewRoleOnItsNextRequest() throws Exception {
        long b = createUser("ADMIN", true);
        ApiClient adminB = loginAs(b);
        assertThat(adminB.send(get("/api/users")).statusCode()).isEqualTo(200);

        HttpResponse<String> demoted = admin().send(put("/api/users/" + b, updateBody("B", "EDITOR", version(b))));
        assertThat(demoted.statusCode()).as(demoted.body()).isEqualTo(200);

        assertError(adminB.send(get("/api/users")), 403, "FORBIDDEN");
        HttpResponse<String> me = adminB.send(get("/api/auth/me"));
        assertThat(me.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(me.body()).get("role").asString()).isEqualTo("EDITOR");
        assertThat(row(b)).containsEntry("session_epoch", 0L);
    }

    @Test
    void promotedEditorGetsAdminRightsOnItsNextRequest() throws Exception {
        long e = createUser("EDITOR", true);
        ApiClient editor = loginAs(e);
        assertError(editor.send(get("/api/users")), 403, "FORBIDDEN");

        admin().send(put("/api/users/" + e, updateBody("E", "ADMIN", version(e))));

        assertThat(editor.send(get("/api/users")).statusCode()).isEqualTo(200);
    }

    // ---- delete -----------------------------------------------------------------------------

    @Test
    void deleteRemovesTheUserAndEndsItsSessions() throws Exception {
        long id = createUser("EDITOR", true);
        ApiClient victim = loginAs(id);
        ApiClient admin = admin();

        HttpResponse<String> response = admin.send(builder("/api/users/" + id).DELETE());

        assertThat(response.statusCode()).as(response.body()).isEqualTo(204);
        assertThat(response.body()).isEmpty();
        assertError(admin.send(get("/api/users/" + id)), 404, "NOT_FOUND");
        assertError(victim.send(get("/api/auth/me")), 401, "UNAUTHENTICATED");
    }

    @Test
    void deleteOfUnknownUserIs404() throws Exception {
        assertError(admin().send(builder("/api/users/999999999").DELETE()), 404, "NOT_FOUND");
    }

    @Test
    void adminCannotDeleteItself() throws Exception {
        long me = createUser("ADMIN", true);
        Map<String, Object> before = row(me);

        assertSelfOperation(loginAs(me).send(builder("/api/users/" + me).DELETE()), "id");

        assertThat(row(me)).isEqualTo(before);
    }

    // ---- reset password ---------------------------------------------------------------------

    @Test
    void resetPasswordRevokesSessionsAndOnlyTheNewPasswordWorks() throws Exception {
        long id = createUser("EDITOR", true);
        String username = usernameOf(id);
        ApiClient victim = loginAs(id);
        long version = version(id);

        HttpResponse<String> response = admin().send(post("/api/users/" + id + "/reset-password",
                Map.of("newPassword", "Brand-new-9")));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        JsonNode json = JSON.readTree(response.body());
        assertUserShape(json);
        assertThat(json.get("version").asLong()).isEqualTo(version + 1);
        assertThat(row(id)).containsEntry("session_epoch", 1L);
        assertError(victim.send(get("/api/auth/me")), 401, "UNAUTHENTICATED");
        assertError(login(new ApiClient(port), username, PASSWORD), 401, "BAD_CREDENTIALS");
        assertThat(login(new ApiClient(port), username, "Brand-new-9").statusCode()).isEqualTo(200);
    }

    /** openapi resetUserPassword: an admin may reset its own password; its own session ends too. */
    @Test
    void resettingTheOwnPasswordEndsTheOwnSession() throws Exception {
        long me = createUser("ADMIN", true);
        ApiClient client = loginAs(me);

        HttpResponse<String> response = client.send(post("/api/users/" + me + "/reset-password",
                Map.of("newPassword", "Mine-new-pass-1")));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertError(client.send(get("/api/auth/me")), 401, "UNAUTHENTICATED");
    }

    @Test
    void resetPasswordFollowsThePasswordRule() throws Exception {
        long id = createUser("EDITOR", true);
        Map<String, Object> before = row(id);

        assertValidationFailed(admin().send(post("/api/users/" + id + "/reset-password", Map.of("newPassword", "short"))),
                "newPassword");
        assertValidationFailed(admin().send(post("/api/users/" + id + "/reset-password", Map.of())), "newPassword");

        assertThat(row(id)).isEqualTo(before);
    }

    @Test
    void resetPasswordOfUnknownUserIs404() throws Exception {
        assertError(admin().send(post("/api/users/999999999/reset-password", Map.of("newPassword", "Brand-new-9"))),
                404, "NOT_FOUND");
    }

    // ---- enable / disable -------------------------------------------------------------------

    @Test
    void disableEndsTheSessionAndBlocksLoginUntilEnabled() throws Exception {
        long id = createUser("EDITOR", true);
        String username = usernameOf(id);
        ApiClient victim = loginAs(id);
        assertThat(victim.send(get("/api/auth/me")).statusCode()).isEqualTo(200);
        long version = version(id);
        ApiClient admin = admin();

        HttpResponse<String> disabled = admin.send(action(id, "disable"));

        assertThat(disabled.statusCode()).as(disabled.body()).isEqualTo(200);
        assertThat(JSON.readTree(disabled.body()).get("enabled").asBoolean()).isFalse();
        assertThat(JSON.readTree(disabled.body()).get("version").asLong()).isEqualTo(version + 1);
        assertError(victim.send(get("/api/auth/me")), 401, "UNAUTHENTICATED");
        assertError(login(new ApiClient(port), username, PASSWORD), 403, "ACCOUNT_DISABLED");

        HttpResponse<String> enabled = admin.send(action(id, "enable"));

        assertThat(enabled.statusCode()).as(enabled.body()).isEqualTo(200);
        assertThat(JSON.readTree(enabled.body()).get("enabled").asBoolean()).isTrue();
        assertThat(JSON.readTree(enabled.body()).get("version").asLong()).isEqualTo(version + 2);
        assertThat(login(new ApiClient(port), username, PASSWORD).statusCode()).isEqualTo(200);
    }

    /** US-05 rule 7: disabled and enabled again while the session sent nothing; the old session stays dead. */
    @Test
    void disableThenEnableKeepsTheOldSessionRevoked() throws Exception {
        long id = createUser("EDITOR", true);
        ApiClient victim = loginAs(id);
        ApiClient admin = admin();

        assertThat(admin.send(action(id, "disable")).statusCode()).isEqualTo(200);
        assertThat(admin.send(action(id, "enable")).statusCode()).isEqualTo(200);

        assertError(victim.send(get("/api/auth/me")), 401, "UNAUTHENTICATED");
        ApiClient again = loginAs(id);
        assertThat(again.send(get("/api/auth/me")).statusCode()).isEqualTo(200);
    }

    /** Actions need no version and always count up, also when the state does not change. */
    @Test
    void repeatedActionsSucceedAndRaiseTheVersionEachTime() throws Exception {
        long id = createUser("VIEWER", true);
        ApiClient session = loginAs(id);
        long version = version(id);
        ApiClient admin = admin();

        assertThat(JSON.readTree(admin.send(action(id, "enable")).body()).get("version").asLong()).isEqualTo(version + 1);
        // Enabling an enabled user leaves session_epoch alone: the session survives.
        assertThat(session.send(get("/api/auth/me")).statusCode()).isEqualTo(200);

        admin.send(action(id, "disable"));
        HttpResponse<String> again = admin.send(action(id, "disable"));

        assertThat(again.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(again.body()).get("version").asLong()).isEqualTo(version + 3);
        assertThat(row(id)).containsEntry("enabled", false).containsEntry("session_epoch", 2L);
    }

    @Test
    void adminCannotDisableItself() throws Exception {
        long me = createUser("ADMIN", true);
        Map<String, Object> before = row(me);

        assertSelfOperation(loginAs(me).send(action(me, "disable")), "id");

        assertThat(row(me)).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"enable", "disable"})
    void actionsOnUnknownUsersAre404(String action) throws Exception {
        assertError(admin().send(action(999_999_999L, action)), 404, "NOT_FOUND");
    }

    /** US-07: a disabled user's data stays readable; nothing about other users changes. */
    @Test
    void disabledUserStaysVisibleInTheList() throws Exception {
        long id = createUser("noshow" + SEQUENCE.incrementAndGet(), "No Show", "EDITOR", false);

        JsonNode body = JSON.readTree(admin().send(get("/api/users?q=" + usernameOf(id))).body());

        assertThat(ids(body)).containsExactly(id);
        assertThat(body.at("/items/0/enabled").asBoolean()).isFalse();
    }

    // ---- LAST_ADMIN (数据模型 §3.1) ---------------------------------------------------------

    /*
     * Through HTTP the caller is always another enabled ADMIN, so LAST_ADMIN can only happen when two admins act
     * at the same time. These tests call the service with a caller that is not in the table, after disabling
     * every other ADMIN for the duration of the test.
     */

    @Test
    void lastEnabledAdminCannotBeDemotedDisabledOrDeleted() {
        long only = createUser("ADMIN", true);
        long disabledAdmin = createUser("ADMIN", false);
        CurrentUser outsider = new CurrentUser(-1, Role.ADMIN);
        withOnlyEnabledAdmins(List.of(only), () -> {
            Map<String, Object> before = row(only);

            assertLastAdmin(() -> service.update(only, new UserRequests.Update("X", Role.EDITOR, version(only)), outsider));
            assertLastAdmin(() -> service.disable(only, outsider));
            assertLastAdmin(() -> service.delete(only, outsider));

            assertThat(row(only)).isEqualTo(before);
            // A disabled ADMIN does not count, and changing it never leaves the system without one.
            assertThat(service.update(disabledAdmin, new UserRequests.Update("D", Role.VIEWER, version(disabledAdmin)),
                    outsider).role()).isEqualTo(Role.VIEWER);
        });
    }

    /** Two admins demote (or disable) each other at the same time: the advisory lock lets only one through. */
    @Test
    void mutualDemotionLeavesOneAdmin() throws Exception {
        for (int round = 0; round < 5; round++) {
            long a = createUser("ADMIN", true);
            long b = createUser("ADMIN", true);
            CurrentUser actorA = new CurrentUser(a, Role.ADMIN);
            CurrentUser actorB = new CurrentUser(b, Role.ADMIN);
            boolean disable = round % 2 == 1;
            withOnlyEnabledAdmins(List.of(a, b), () -> {
                // Both calls arrive before either takes the lock (update has read its target by then, disable reads
                // after it); without the lock both would count the other as an enabled ADMIN and both would succeed.
                AtomicInteger met = hooks.barrier("lockAdminChanges", 2);
                List<String> outcomes = parallelOutcomes(
                        () -> disable ? service.disable(b, actorA)
                                : service.update(b, new UserRequests.Update("B", Role.EDITOR, version(b)), actorA),
                        () -> disable ? service.disable(a, actorB)
                                : service.update(a, new UserRequests.Update("A", Role.EDITOR, version(a)), actorB));

                assertThat(met).hasValue(2);
                assertThat(outcomes).containsExactlyInAnyOrder("OK", "LAST_ADMIN");
                assertThat(jdbc.sql("SELECT count(*) FROM app_user WHERE role = 'ADMIN' AND enabled AND id IN (?, ?)")
                        .params(a, b).query(Long.class).single()).isEqualTo(1);
            });
        }
    }

    /**
     * PR #74 review: A disables X while X is still a disabled ADMIN. Before the write, another admin enables X and
     * X demotes A. Disable compares no version, so it must read X under the lock: the demotion waits for the
     * disable and then finds no other enabled ADMIN.
     */
    @Test
    void disableRacingWithEnableAndDemotionKeepsAnAdmin() throws Exception {
        raceWithEnableAndDemotion("disable", (target, actor) -> service.disable(target, actor));
    }

    /** Same interleaving for delete ({@code deleteById} compares no version either). */
    @Test
    void deleteRacingWithEnableAndDemotionKeepsAnAdmin() throws Exception {
        raceWithEnableAndDemotion("deleteById", (target, actor) -> service.delete(target, actor));
    }

    private interface TargetCall {
        void call(long target, CurrentUser actor);
    }

    private void raceWithEnableAndDemotion(String writeMethod, TargetCall operation) {
        long a = createUser("ADMIN", true);
        long x = createUser("ADMIN", false);
        CurrentUser actorA = new CurrentUser(a, Role.ADMIN);
        CurrentUser actorX = new CurrentUser(x, Role.ADMIN);
        withOnlyEnabledAdmins(List.of(a), () -> {
            CountDownLatch paused = new CountDownLatch(1);
            CountDownLatch resume = new CountDownLatch(1);
            hooks.pause(writeMethod, paused, resume);
            try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
                // T1: A disables / deletes X, held right before the write.
                Future<String> first = pool.submit(() -> outcome(() -> operation.call(x, actorA)));
                assertThat(paused.await(20, TimeUnit.SECONDS)).isTrue();
                // T2: X is enabled and committed (enable never takes the lock).
                service.enable(x);
                // T3: X demotes A. While T1 holds the lock it has to wait.
                long versionA = version(a);
                Future<String> third = pool.submit(() -> outcome(
                        () -> service.update(a, new UserRequests.Update("A", Role.EDITOR, versionA), actorX)));
                awaitDoneOrWaitingForTheLock(third);
                resume.countDown();

                assertThat(first.get(20, TimeUnit.SECONDS)).isEqualTo("OK");
                assertThat(third.get(20, TimeUnit.SECONDS)).isEqualTo("LAST_ADMIN");
            }
            assertThat(jdbc.sql("SELECT count(*) FROM app_user WHERE role = 'ADMIN' AND enabled AND id IN (?, ?)")
                    .params(a, x).query(Long.class).single()).isEqualTo(1);
            assertThat(row(a)).containsEntry("role", "ADMIN").containsEntry("enabled", true);
        });
    }

    private static String outcome(Runnable call) {
        try {
            call.run();
            return "OK";
        } catch (ApiException e) {
            return e.code().name();
        }
    }

    /** Waits until the call has finished, or some session waits for an advisory lock. */
    private void awaitDoneOrWaitingForTheLock(Future<?> call) throws InterruptedException {
        for (int i = 0; i < 200 && !call.isDone(); i++) {
            long waiting = jdbc.sql("SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted")
                    .query(Long.class).single();
            if (waiting > 0) {
                return;
            }
            Thread.sleep(50);
        }
    }

    // ---- helpers ----------------------------------------------------------------------------

    private static void assertLastAdmin(Runnable call) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo(ErrorCode.LAST_ADMIN));
    }

    /** Disables every enabled ADMIN not in {@code keep} while {@code body} runs, then enables them again. */
    private void withOnlyEnabledAdmins(List<Long> keep, ThrowingRunnable body) {
        List<Long> others = jdbc.sql("SELECT id FROM app_user WHERE role = 'ADMIN' AND enabled").query(Long.class).list()
                .stream().filter(id -> !keep.contains(id)).toList();
        others.forEach(id -> jdbc.sql("UPDATE app_user SET enabled = false WHERE id = ?").param(id).update());
        try {
            body.run();
        } catch (Exception e) {
            throw new AssertionError(e);
        } finally {
            others.forEach(id -> jdbc.sql("UPDATE app_user SET enabled = true WHERE id = ?").param(id).update());
        }
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private interface Call<T> {
        T call() throws Exception;
    }

    @SafeVarargs
    private static <T> List<T> parallel(Call<T>... calls) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(calls.length)) {
            List<Future<T>> futures = new ArrayList<>();
            for (Call<T> call : calls) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return call.call();
                }));
            }
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
            return results;
        }
    }

    /** "OK", or the error code of the {@link ApiException} each call threw. */
    @SafeVarargs
    private static List<String> parallelOutcomes(Call<Object>... calls) throws Exception {
        List<Call<String>> wrapped = new ArrayList<>();
        for (Call<Object> call : calls) {
            wrapped.add(() -> {
                try {
                    call.call();
                    return "OK";
                } catch (ApiException e) {
                    return e.code().name();
                }
            });
        }
        @SuppressWarnings("unchecked")
        Call<String>[] array = wrapped.toArray(new Call[0]);
        return parallel(array);
    }

    private ApiClient anonymous() {
        return new ApiClient(port);
    }

    private ApiClient admin() throws Exception {
        ApiClient client = new ApiClient(port);
        HttpResponse<String> response = login(client, TestcontainersConfig.ADMIN_USERNAME, TestcontainersConfig.ADMIN_PASSWORD);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return client;
    }

    private ApiClient loginAs(long id) throws Exception {
        ApiClient client = new ApiClient(port);
        HttpResponse<String> response = login(client, usernameOf(id), PASSWORD);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return client;
    }

    /** Signs in and fetches the rotated CSRF token; each login comes from its own client IP (rate limit). */
    private HttpResponse<String> login(ApiClient client, String username, String password) throws Exception {
        client.withCsrf();
        int n = SEQUENCE.incrementAndGet();
        HttpResponse<String> response = client.send(post("/api/auth/login", Map.of("username", username, "password", password))
                .header("X-Forwarded-For", "198.18." + (n / 250 % 250) + "." + (n % 250 + 1)));
        client.withCsrf();
        return response;
    }

    HttpRequest.Builder builder(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
    }

    private HttpRequest.Builder get(String path) {
        return builder(path).GET();
    }

    HttpRequest.Builder post(String path, Map<String, ?> body) {
        return builder(path).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }

    HttpRequest.Builder put(String path, Map<String, ?> body) {
        return builder(path).header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }

    private HttpRequest.Builder action(long id, String action) {
        return builder("/api/users/" + id + "/" + action).POST(HttpRequest.BodyPublishers.noBody());
    }

    static Map<String, Object> createBody(String username, String displayName, String role, String password) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("username", username);
        body.put("displayName", displayName);
        body.put("role", role);
        body.put("password", password);
        return body;
    }

    static Map<String, Object> updateBody(String displayName, String role, long version) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("displayName", displayName);
        body.put("role", role);
        body.put("version", version);
        return body;
    }

    private long createUser(String role, boolean enabled) {
        return createUser("user" + SEQUENCE.incrementAndGet(), "User", role, enabled);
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

    private long version(long id) {
        return jdbc.sql("SELECT version FROM app_user WHERE id = ?").param(id).query(Long.class).single();
    }

    private int userCount() {
        return jdbc.sql("SELECT count(*) FROM app_user").query(Integer.class).single();
    }

    private Map<String, Object> row(long id) {
        return jdbc.sql("SELECT * FROM app_user WHERE id = ?").param(id).query().singleRow();
    }

    private static List<Long> ids(JsonNode page) {
        List<Long> ids = new ArrayList<>();
        page.get("items").forEach(item -> ids.add(item.get("id").asLong()));
        return ids;
    }

    private static List<String> fieldNames(JsonNode node) {
        return node.propertyNames().stream().toList();
    }

    private static void assertUserShape(JsonNode user) {
        assertThat(fieldNames(user)).containsExactlyInAnyOrder(
                "id", "username", "displayName", "role", "enabled", "version", "createdAt", "updatedAt");
        assertThat(user.get("createdAt").asString()).endsWith("Z");
        assertThat(user.get("updatedAt").asString()).endsWith("Z");
    }

    static void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
                type -> assertThat(type).startsWith("application/json"));
        JsonNode json = JSON.readTree(response.body());
        assertThat(json.get("code").asString()).isEqualTo(code);
        assertThat(json.get("message").asString()).isNotBlank();
        assertThat(json.get("requestId").asString()).isEqualTo(response.headers().firstValue("X-Request-Id").orElseThrow());
    }

    private static void assertValidationFailed(HttpResponse<String> response, String field) {
        assertError(response, 400, "VALIDATION_FAILED");
        List<String> fields = new ArrayList<>();
        JSON.readTree(response.body()).get("fieldErrors").forEach(e -> fields.add(e.get("field").asString()));
        assertThat(fields).contains(field);
        assertThat(response.body()).doesNotContain(PASSWORD);
    }

    private static void assertSelfOperation(HttpResponse<String> response, String field) {
        assertError(response, 400, "VALIDATION_FAILED");
        JsonNode error = JSON.readTree(response.body()).get("fieldErrors").get(0);
        assertThat(error.get("field").asString()).isEqualTo(field);
        assertThat(error.get("code").asString()).isEqualTo("SELF_OPERATION");
        assertThat(error.get("message").asString()).isEqualTo("不能对自己执行此操作");
    }

    /**
     * Wraps the real {@code UserRepository} (JDK proxy) and {@code UserQueries} (AOP advice) so a test can run code
     * right before a named method, then lets the real method run. Hooks apply to the first calls only, so repeated
     * calls in the same transaction pass through.
     */
    static class CallHooks implements BeanPostProcessor {

        private final Map<String, Hook> hooks = new ConcurrentHashMap<>();

        private interface Hook {
            void before() throws Exception;
        }

        /** The first {@code parties} calls of {@code method} wait for each other, then all proceed at once. */
        AtomicInteger barrier(String method, int parties) {
            CyclicBarrier barrier = new CyclicBarrier(parties);
            AtomicInteger remaining = new AtomicInteger(parties);
            AtomicInteger passed = new AtomicInteger();
            hooks.put(method, () -> {
                if (remaining.getAndDecrement() > 0) {
                    barrier.await(20, TimeUnit.SECONDS);
                    passed.incrementAndGet();
                }
            });
            return passed;
        }

        /** The first call of {@code method} counts down {@code paused} and waits for {@code resume}. */
        void pause(String method, CountDownLatch paused, CountDownLatch resume) {
            AtomicBoolean first = new AtomicBoolean(true);
            hooks.put(method, () -> {
                if (first.compareAndSet(true, false)) {
                    paused.countDown();
                    assertThat(resume.await(20, TimeUnit.SECONDS)).isTrue();
                }
            });
        }

        void disarm() {
            hooks.clear();
        }

        private void before(String method) throws Exception {
            Hook hook = hooks.get(method);
            if (hook != null) {
                hook.before();
            }
        }

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) {
            if (bean instanceof UserRepository repository) {
                return Proxy.newProxyInstance(UserRepository.class.getClassLoader(), new Class<?>[] {UserRepository.class},
                        (proxy, method, args) -> {
                            before(method.getName());
                            try {
                                return method.invoke(repository, args);
                            } catch (InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
            }
            if (bean instanceof UserQueries) {
                MethodInterceptor interceptor = invocation -> {
                    before(invocation.getMethod().getName());
                    return invocation.proceed();
                };
                if (bean instanceof Advised advised && !advised.isFrozen()) {
                    advised.addAdvice(0, interceptor);
                    return bean;
                }
                ProxyFactory factory = new ProxyFactory(bean);
                factory.setProxyTargetClass(true);
                factory.addAdvice(interceptor);
                return factory.getProxy();
            }
            return bean;
        }
    }
}
