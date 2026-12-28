package org.aibi.user;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.TestcontainersConfig;
import org.aibi.common.security.Role;
import org.aibi.support.ApiClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code GET /api/users/options} (openapi {@code listSelectableUsers}, PRD US-98, 按人可见范围设计 §4.1) over real HTTP.
 * Every user of a test has {@link #token} in the username, so a search for it sees only them.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfig.class)
class SelectableUsersIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String PASSWORD = "Pass-word-1";
    private static final String PATH = "/api/users/options";

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    PasswordEncoder passwords;

    private String token;
    private String hash;

    @BeforeEach
    void newToken() {
        token = "sel" + SEQUENCE.incrementAndGet() + "x";
        hash = passwords.encode(PASSWORD);
    }

    @AfterEach
    void deleteUsers() {
        jdbc.sql("DELETE FROM app_user WHERE username ILIKE ?").param("%" + token + "%").update();
    }

    // ---- roles --------------------------------------------------------------------------------

    @Test
    void needsASession() throws Exception {
        assertError(new ApiClient(port).send(get("")), 401, "UNAUTHENTICATED");
    }

    @Test
    void viewersAreRefused() throws Exception {
        HttpResponse<String> response = loginAs(Role.VIEWER).send(get("?q=" + token));

        assertError(response, 403, "FORBIDDEN");
        assertThat(response.body()).doesNotContain(token);
    }

    /** The management endpoints next to it stay closed to EDITORs. */
    @Test
    void editorsStillCannotManageUsers() throws Exception {
        ApiClient editor = loginAs(Role.EDITOR);

        assertThat(editor.send(get("")).statusCode()).isEqualTo(200);
        assertError(editor.send(request("/api/users")), 403, "FORBIDDEN");
        assertError(editor.send(request("/api/users/1")), 403, "FORBIDDEN");
    }

    // ---- who and what is returned ---------------------------------------------------------------

    /** ADMINs get the same list: administrators see everything anyway and cannot be added. */
    @ParameterizedTest
    @EnumSource(value = Role.class, names = {"ADMIN", "EDITOR"})
    void listsEnabledNonAdminsWithMinimalFields(Role caller) throws Exception {
        ApiClient client = loginAs(caller);
        long editor = createUser(token + "-editor", "Ed", Role.EDITOR, true);
        long viewer = createUser(token + "-viewer", "Vi", Role.VIEWER, true);
        createUser(token + "-admin", "Ad", Role.ADMIN, true);
        createUser(token + "-off-editor", "Off", Role.EDITOR, false);
        createUser(token + "-off-viewer", "Off", Role.VIEWER, false);
        createUser(token + "-off-admin", "Off", Role.ADMIN, false);

        JsonNode page = page(client, "?q=" + token + "-");

        assertThat(page.propertyNames()).containsExactlyInAnyOrder("items", "page", "size", "total");
        assertThat(page.get("total").asLong()).isEqualTo(2);
        assertThat(ids(page)).containsExactly(editor, viewer);
        assertThat(page.get("items")).allSatisfy(item -> assertThat(item.propertyNames())
                .containsExactlyInAnyOrder("id", "username", "displayName", "role"));
        JsonNode first = page.get("items").get(0);
        assertThat(first.get("username").asString()).isEqualTo(token + "-editor");
        assertThat(first.get("displayName").asString()).isEqualTo("Ed");
        assertThat(first.get("role").asString()).isEqualTo("EDITOR");
    }

    /** Parameters of the management list and unknown ones do not open the fixed filter or order. */
    @Test
    void filterAndOrderCannotBeChanged() throws Exception {
        ApiClient editor = loginAs(Role.EDITOR);
        long b = createUser(token + "-B", "1", Role.VIEWER, true);
        long c = createUser(token + "-c", "2", Role.VIEWER, true);
        long a = createUser(token + "-a", "3", Role.VIEWER, true);
        createUser(token + "-d", "4", Role.ADMIN, true);
        createUser(token + "-e", "5", Role.VIEWER, false);

        for (String extra : List.of("", "&sort=username,desc", "&sort=displayName,asc", "&sort=nonsense",
                "&role=ADMIN&enabled=false&excludeAdmin=false&enabledOnly=false")) {
            assertThat(ids(page(editor, "?q=" + token + "-" + extra))).as(extra).containsExactly(a, b, c);
        }
    }

    // ---- search ---------------------------------------------------------------------------------

    @Test
    void searchMatchesUsernameOrDisplayNameIgnoringCaseAndBlanksAround() throws Exception {
        ApiClient editor = loginAs(Role.EDITOR);
        long byName = createUser(token + "-Alpha", "One", Role.VIEWER, true);
        long byDisplayName = createUser(token + "-two", "张三 " + token + "-ALPHA", Role.VIEWER, true);
        createUser(token + "-three", "Three", Role.VIEWER, true);

        assertThat(ids(page(editor, "?q=" + encode("  " + token + "-aLPHa \t"))))
                .containsExactly(byName, byDisplayName);
        assertThat(ids(page(editor, "?q=" + encode("张三 " + token)))).containsExactly(byDisplayName);
    }

    @ParameterizedTest
    @ValueSource(strings = {"%", "_", "\\"})
    void searchTreatsWildcardsLiterally(String wildcard) throws Exception {
        ApiClient editor = loginAs(Role.EDITOR);
        long literal = createUser(token + "-1", token + "a" + wildcard + "b", Role.VIEWER, true);
        createUser(token + "-2", token + "aXb", Role.VIEWER, true);

        assertThat(ids(page(editor, "?q=" + encode(token + "a" + wildcard + "b")))).containsExactly(literal);
    }

    @ParameterizedTest
    @ValueSource(strings = {"?q=", "?q=%20%20"})
    void blankSearchIsNoSearch(String query) throws Exception {
        ApiClient editor = loginAs(Role.EDITOR);
        createUser(token + "-1", "One", Role.VIEWER, true);

        assertThat(page(editor, query)).isEqualTo(page(editor, ""));
        assertThat(page(editor, query).get("total").asLong()).isEqualTo(selectableCount());
    }

    @Test
    void searchTextHasAtMost64CharactersAfterStripping() throws Exception {
        ApiClient editor = loginAs(Role.EDITOR);
        String longest = "😀".repeat(64);
        long user = createUser(token + "-1", longest, Role.VIEWER, true);

        assertThat(ids(page(editor, "?q=" + encode("  " + longest + "  ")))).containsExactly(user);
        assertValidationFailed(editor.send(get("?q=" + "a".repeat(65))), "q", "SIZE");
    }

    @Test
    void nulInTheSearchTextIs400() throws Exception {
        assertValidationFailed(loginAs(Role.EDITOR).send(get("?q=a%00b")), "q", "INVALID_VALUE");
    }

    // ---- pages ----------------------------------------------------------------------------------

    @Test
    void pagesStartAt1With50UsersByDefault() throws Exception {
        ApiClient editor = loginAs(Role.EDITOR);
        List<Long> created = new ArrayList<>();
        for (int i = 0; i < 51; i++) {
            created.add(createUser(token + "-%02d".formatted(i), "User", Role.VIEWER, true));
        }

        JsonNode first = page(editor, "?q=" + token + "-");
        JsonNode second = page(editor, "?page=2&q=" + token + "-");
        JsonNode past = page(editor, "?page=3&q=" + token + "-");

        assertThat(first.get("page").asInt()).isEqualTo(1);
        assertThat(first.get("size").asInt()).isEqualTo(50);
        assertThat(first.get("total").asLong()).isEqualTo(51);
        assertThat(ids(first)).isEqualTo(created.subList(0, 50));
        assertThat(ids(second)).containsExactly(created.get(50));
        assertThat(ids(past)).isEmpty();
        assertThat(past.get("total").asLong()).isEqualTo(51);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 100})
    void sizeLimitsAreInclusive(int size) throws Exception {
        ApiClient editor = loginAs(Role.EDITOR);

        assertThat(page(editor, "?size=" + size).get("size").asInt()).isEqualTo(size);
    }

    @ParameterizedTest
    @CsvSource({
        "page, 0, RANGE",
        "page, -1, RANGE",
        "page, x, INVALID_VALUE",
        "size, 0, RANGE",
        "size, 101, RANGE",
        "size, 1.5, INVALID_VALUE",
    })
    void invalidPagesAre400(String parameter, String value, String code) throws Exception {
        assertValidationFailed(loginAs(Role.EDITOR).send(get("?" + parameter + "=" + value)), parameter, code);
    }

    // ---- helpers --------------------------------------------------------------------------------

    private ApiClient loginAs(Role role) throws Exception {
        // Without a hyphen: tests search for token + "-" to leave the caller out.
        String username = "caller" + token;
        createUser(username, "Caller", role, true);
        ApiClient client = new ApiClient(port).withCsrf();
        HttpResponse<String> response = client.send(request("/api/auth/login")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(
                        Map.of("username", username, "password", PASSWORD)))));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return client;
    }

    private long createUser(String username, String displayName, Role role, boolean enabled) {
        return jdbc.sql("""
                INSERT INTO app_user (username, display_name, role, enabled, password_hash, password_changed_at,
                                      created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, now(), now(), now()) RETURNING id""")
                .params(username, displayName, role.name(), enabled, hash).query(Long.class).single();
    }

    private long selectableCount() {
        return jdbc.sql("SELECT count(*) FROM app_user WHERE enabled AND role IN ('EDITOR', 'VIEWER')")
                .query(Long.class).single();
    }

    private HttpRequest.Builder get(String query) {
        return request(PATH + query);
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET();
    }

    private JsonNode page(ApiClient client, String query) throws Exception {
        HttpResponse<String> response = client.send(get(query));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private static String encode(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8);
    }

    private static List<Long> ids(JsonNode page) {
        List<Long> ids = new ArrayList<>();
        page.get("items").forEach(item -> ids.add(item.get("id").asLong()));
        return ids;
    }

    private static void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(JSON.readTree(response.body()).get("code").asString()).isEqualTo(code);
    }

    private static void assertValidationFailed(HttpResponse<String> response, String field, String code) {
        assertError(response, 400, "VALIDATION_FAILED");
        JsonNode errors = JSON.readTree(response.body()).get("fieldErrors");
        assertThat(errors).hasSize(1);
        assertThat(errors.get(0).get("field").asString()).isEqualTo(field);
        assertThat(errors.get(0).get("code").asString()).isEqualTo(code);
    }
}
