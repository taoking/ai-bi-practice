package org.aibi.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import org.aibi.TestcontainersConfig;
import org.aibi.support.ApiClient;
import org.aibi.support.TestSessions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** {@code GET /api/audit-logs} over real HTTP against postgres:18.7 (PRD US-93, §2.3, §2.5, §2.6). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfig.class, TestSessions.Config.class})
class AuditLogIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String PATH = "/api/audit-logs";
    private static final String T1 = "2026-12-20T00:00:00Z";
    private static final String T2 = "2026-12-21T08:30:00.123456Z";
    private static final String T3 = "2026-12-22T00:00:00Z";

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @BeforeEach
    void reset() {
        jdbc.sql("TRUNCATE audit_log RESTART IDENTITY").update();
    }

    // ---- 401 / 403 and their order with 400 (PRD §2.3, §2.5) ---------------------------------------

    @Test
    void needsASession() throws Exception {
        assertError(new ApiClient(port).send(get("")), 401, "UNAUTHENTICATED");
        assertError(new ApiClient(port).send(get("?action=NOPE")), 401, "UNAUTHENTICATED");
    }

    @ParameterizedTest
    @ValueSource(longs = {TestSessions.EDITOR, TestSessions.VIEWER})
    void isAdminOnly(long user) throws Exception {
        ApiClient client = new ApiClient(port).loginAs(user);

        assertError(client.send(get("")), 403, "FORBIDDEN");
        // A wrong combination is checked after the role, a wrong single parameter before it.
        assertError(client.send(get("?targetId=1")), 403, "FORBIDDEN");
        assertError(client.send(get("?from=" + T2 + "&to=" + T1)), 403, "FORBIDDEN");
        assertError(client.send(get("?action=NOPE")), 400, "BAD_REQUEST");
        assertError(client.send(get("?targetId=0")), 400, "VALIDATION_FAILED");
        assertError(client.send(get("?sort=action,asc")), 400, "VALIDATION_FAILED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"POST", "PUT", "PATCH", "DELETE"})
    void thereIsNoWriteOperation(String method) throws Exception {
        HttpResponse<String> response = admin().send(new ApiClient(port).request(PATH)
                .method(method, HttpRequest.BodyPublishers.noBody()));

        assertError(response, 405, "METHOD_NOT_ALLOWED");
    }

    // ---- response ----------------------------------------------------------------------------------

    @Test
    void aRowWithEveryValue() throws Exception {
        insert(T2, "DATASOURCE_UPDATED", "USER", 42L, "alice", "EDITOR", "DATASOURCE", 5L, "销售库", "203.0.113.9",
                "req-1", """
                {"changedFields": ["host", "password"], "changes": {"host": {"from": "a", "to": "b"}}, "n": 3,
                 "truncated": false, "cause": null}""");

        assertThat(ok("")).isEqualTo(JSON.readTree("""
                {"items": [{"id": 1, "occurredAt": "2026-12-21T08:30:00.123456Z", "action": "DATASOURCE_UPDATED",
                  "actor": {"type": "USER", "id": 42, "username": "alice", "role": "EDITOR"},
                  "target": {"type": "DATASOURCE", "id": 5, "name": "销售库"},
                  "clientIp": "203.0.113.9", "requestId": "req-1",
                  "details": {"changedFields": ["host", "password"], "changes": {"host": {"from": "a", "to": "b"}},
                    "n": 3, "truncated": false, "cause": null}}],
                 "page": 1, "size": 20, "total": 1}"""));
    }

    @Test
    void aSystemRowHasExplicitNullsAndEmptyDetails() throws Exception {
        insert(T1, "AUDIT_PURGED", "SYSTEM", null, null, null, null, null, null, null, null, "{}");

        assertThat(ok("").get("items").get(0)).isEqualTo(JSON.readTree("""
                {"id": 1, "occurredAt": "2026-12-20T00:00:00Z", "action": "AUDIT_PURGED",
                 "actor": {"type": "SYSTEM", "id": null, "username": null, "role": null},
                 "target": null, "clientIp": null, "requestId": null, "details": {}}"""));
    }

    /** Written by a newer version that was rolled back (架构 §2.13.4). */
    @Test
    void unknownActionAndTargetTypeAreReturnedAsTheyAre() throws Exception {
        insert(T1, "REPORT_SHARED", "USER", 1L, null, "ADMIN", "REPORT", 7L, "r", null, null, "{\"newKey\": [1]}");

        JsonNode row = ok("").get("items").get(0);

        assertThat(row.get("action").asString()).isEqualTo("REPORT_SHARED");
        assertThat(row.at("/target/type").asString()).isEqualTo("REPORT");
        assertThat(row.get("details")).isEqualTo(JSON.readTree("{\"newKey\": [1]}"));
    }

    @Test
    void readingIsNotAudited() throws Exception {
        ok("");

        assertThat(jdbc.sql("SELECT count(*) FROM audit_log").query(Integer.class).single()).isZero();
    }

    // ---- sort and pages ----------------------------------------------------------------------------

    @Test
    void newestFirstByDefaultAndTiesById() throws Exception {
        login("old", T1);
        login("tie-1", T2);
        login("tie-2", T2);
        login("new", T3);

        assertThat(usernames("")).containsExactly("new", "tie-1", "tie-2", "old");
        assertThat(usernames("?sort=occurredAt,desc")).containsExactly("new", "tie-1", "tie-2", "old");
        assertThat(usernames("?sort=occurredAt,asc")).containsExactly("old", "tie-1", "tie-2", "new");
    }

    @Test
    void pages() throws Exception {
        login("a", T1);
        login("b", T2);
        login("c", T3);

        JsonNode second = ok("?page=2&size=2");
        assertThat(second.get("items")).hasSize(1);
        assertThat(second.at("/items/0/actor/username").asString()).isEqualTo("a");
        assertThat(second.get("page").asInt()).isEqualTo(2);
        assertThat(second.get("size").asInt()).isEqualTo(2);
        assertThat(second.get("total").asInt()).isEqualTo(3);

        JsonNode beyond = ok("?page=9&size=2");
        assertThat(beyond.get("items")).isEmpty();
        assertThat(beyond.get("total").asInt()).isEqualTo(3);
    }

    // ---- filters -----------------------------------------------------------------------------------

    @Test
    void filtersByActionAndTarget() throws Exception {
        target("CHART_CREATED", "CHART", 1);
        target("CHART_DELETED", "CHART", 1);
        target("CHART_CREATED", "CHART", 2);
        target("DATASET_CREATED", "DATASET", 1);
        login("alice", T1);

        assertThat(ids("?action=CHART_CREATED")).containsExactly(1, 3);
        assertThat(ids("?action=LOGIN_SUCCEEDED")).containsExactly(5);
        assertThat(ids("?targetType=CHART")).containsExactly(1, 2, 3);
        assertThat(ids("?targetType=CHART&targetId=1")).containsExactly(1, 2);
        assertThat(ids("?targetType=DATASET&targetId=1")).containsExactly(4);
        assertThat(ids("?targetType=CHART&targetId=1&action=CHART_DELETED")).containsExactly(2);
        assertThat(ids("?targetType=USER")).isEmpty();
        assertThat(ok("?targetType=CHART&size=1").get("total").asInt()).isEqualTo(3);
    }

    @Test
    void timeRangeIncludesTheStartButNotTheEnd() throws Exception {
        login("a", T1);
        login("b", T2);
        login("c", T3);

        assertThat(usernames("?from=" + T2)).containsExactly("c", "b");
        assertThat(usernames("?to=" + T2)).containsExactly("a");
        assertThat(usernames("?from=" + T1 + "&to=" + T3)).containsExactly("b", "a");
        assertThat(usernames("?from=2026-12-21T08:30:00.123457Z")).containsExactly("c");
        assertThat(usernames("?to=2026-12-21T08:30:00.123457Z")).containsExactly("b", "a");
        assertThat(usernames("?from=0001-01-01T00:00:00Z&to=9999-12-31T23:59:59Z")).hasSize(3);
    }

    @Test
    void searchesUsernameOrTargetName() throws Exception {
        insert(T1, "CHART_CREATED", "USER", 1L, "Alice", "EDITOR", "CHART", 1L, "Sales", null, null, "{}");
        insert(T1, "CHART_CREATED", "USER", 2L, "bob", "EDITOR", "CHART", 2L, "of alice", null, null, "{}");
        insert(T1, "CHART_CREATED", "USER", 2L, "bob", "EDITOR", "CHART", 3L, "100%_a\\b", null, null, "{}");
        insert(T1, "AUDIT_PURGED", "SYSTEM", null, null, null, null, null, null, null, null, "{}");

        assertThat(ids("?q=" + encode(" ALICE "))).containsExactly(1, 2);
        assertThat(ids("?q=sale")).containsExactly(1);
        assertThat(ids("?q=" + encode("%"))).containsExactly(3);
        assertThat(ids("?q=" + encode("_"))).containsExactly(3);
        assertThat(ids("?q=" + encode("\\"))).containsExactly(3);
        assertThat(ids("?q=nobody")).isEmpty();
        // OR of the two columns stays inside the AND of the filters.
        assertThat(ids("?q=alice&targetType=CHART&targetId=2")).containsExactly(2);
        assertThat(ids("?q=" + "x".repeat(64))).isEmpty();
    }

    @Test
    void emptyParametersDoNotRestrict() throws Exception {
        login("a", T1);

        assertThat(usernames("?page=&size=&sort=&q=&action=&targetType=&targetId=&from=&to=")).containsExactly("a");
    }

    // ---- 400 ---------------------------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"action=NOPE", "action=login_succeeded", "targetType=REPORT", "targetId=abc&targetType=USER",
        "from=2026-12-22", "from=2026-12-22T00:00:00", "from=2026-12-22T00:00Z", "from=2026-13-01T00:00:00Z",
        "from=2026-02-30T00:00:00Z", "from=2026-12-22T00:00:00-08:00", "from=1766361600000",
        "from=Tue,%2022%20Dec%202026%2000:00:00%20GMT", "from=%2B999999999-01-01T00:00:00Z", "from=%20", "to=yesterday"})
    void unreadableParameters(String query) throws Exception {
        assertError(admin().send(get("?" + query)), 400, "BAD_REQUEST");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "targetId=1 | targetType | REQUIRED",
        "targetId=1&targetType= | targetType | REQUIRED",
        "targetId=0&targetType=USER | targetId | RANGE",
        "targetId=-1 | targetId | RANGE",
        "from=2026-12-22T00:00:00Z&to=2026-12-22T00:00:00Z | to | INVALID_VALUE",
        "from=2026-12-22T00:00:01Z&to=2026-12-22T00:00:00Z | to | INVALID_VALUE",
        "sort=action,asc | sort | INVALID_VALUE",
        "sort=updatedAt,desc | sort | INVALID_VALUE",
        "sort=occurredAt | sort | PATTERN",
        "page=0 | page | RANGE",
        "size=101 | size | RANGE"})
    void invalidParameters(String query, String field, String code) throws Exception {
        JsonNode body = assertError(admin().send(get("?" + query)), 400, "VALIDATION_FAILED");

        assertThat(body.get("fieldErrors")).hasSize(1);
        assertThat(body.at("/fieldErrors/0/field").asString()).isEqualTo(field);
        assertThat(body.at("/fieldErrors/0/code").asString()).isEqualTo(code);
    }

    @Test
    void searchTextLongerThan64Characters() throws Exception {
        assertError(admin().send(get("?q=" + "x".repeat(65))), 400, "VALIDATION_FAILED");
    }

    @Test
    void bothCombinationsAreReportedTogether() throws Exception {
        JsonNode body = assertError(admin().send(get("?targetId=1&from=" + T2 + "&to=" + T1)), 400,
                "VALIDATION_FAILED");

        assertThat(body.get("fieldErrors").values().stream().map(e -> e.get("field").asString()))
                .containsExactly("targetType", "to");
    }

    // ---- helpers -----------------------------------------------------------------------------------

    private ApiClient admin() throws Exception {
        return new ApiClient(port).loginAs(TestSessions.ADMIN);
    }

    private HttpRequest.Builder get(String query) {
        return new ApiClient(port).request(PATH + query).GET();
    }

    private JsonNode ok(String query) throws Exception {
        HttpResponse<String> response = admin().send(get(query));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private List<String> usernames(String query) throws Exception {
        return ok(query).get("items").values().stream().map(r -> r.at("/actor/username").asString()).toList();
    }

    private List<Integer> ids(String query) throws Exception {
        return ok(query).get("items").values().stream().map(r -> r.get("id").asInt()).toList();
    }

    private static JsonNode assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        JsonNode body = JSON.readTree(response.body());
        assertThat(body.get("code").asString()).isEqualTo(code);
        return body;
    }

    private static String encode(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8);
    }

    private void login(String username, String occurredAt) {
        insert(occurredAt, "LOGIN_SUCCEEDED", "USER", 1L, username, "ADMIN", null, null, null, null, null, "{}");
    }

    private void target(String action, String type, long id) {
        insert(T1, action, "USER", 1L, "admin", "ADMIN", type, id, "name", null, null, "{}");
    }

    /** Straight into the table: some rows are ones this version's {@code AuditEvent} cannot express. */
    private void insert(String occurredAt, Object... values) {
        String placeholders = Arrays.stream(values).limit(values.length - 1).map(v -> "?")
                .collect(Collectors.joining(", "));
        List<Object> params = new ArrayList<>(List.of(Instant.parse(occurredAt).atOffset(ZoneOffset.UTC)));
        params.addAll(Arrays.asList(values));
        jdbc.sql("""
                INSERT INTO audit_log (occurred_at, action, actor_type, actor_id, actor_username, actor_role,
                                       target_type, target_id, target_name, client_ip, request_id, details)
                VALUES (?, %s, ?::jsonb)""".formatted(placeholders)).params(params).update();
    }
}
