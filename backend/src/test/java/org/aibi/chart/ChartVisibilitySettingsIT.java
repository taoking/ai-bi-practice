package org.aibi.chart;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.LongStream;

import org.aibi.common.security.ResourceVisibility;
import org.aibi.common.security.Role;
import org.aibi.support.ApiClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.test.system.CapturedOutput;

import tools.jackson.databind.JsonNode;

/**
 * {@code /api/charts/{id}/visibility} over real HTTP (按人可见范围设计 §2.4, §3.3, §4.2, §4.5): what may be saved, what it
 * needs and what it leaves. Who gets an answer at all is in {@link ChartVisibilityIT}.
 */
class ChartVisibilitySettingsIT extends ChartVisibilityFixtures {

    @AfterEach
    void auditAgain() {
        jdbc.sql("ALTER TABLE audit_log DROP CONSTRAINT IF EXISTS ck_test_reject").update();
    }

    // ---- reading and saving ------------------------------------------------------------------------------

    @Test
    void theListIsAnsweredByUsernameWithWhoAddedEachUser() throws Exception {
        long ownerId = insertUser(Role.EDITOR);
        ApiClient owner = login(ownerId);
        String name = uniqueName();
        long c = insertUser(name + "C", Role.VIEWER);
        long a = insertUser(name + "a", Role.EDITOR);
        long b = insertUser(name + "B", Role.VIEWER);
        long chart = insertChart(name, ownerId, "ALL_USERS");

        assertThat(settings(owner, chart)).isEqualTo(JSON.readTree(
                "{\"visibility\": \"ALL_USERS\", \"users\": [], \"version\": 0}"));

        Instant start = Instant.now().minusMillis(5);
        JsonNode saved = json(owner.send(saveVisibility(chart, "SPECIFIC_USERS", List.of(c, a), 0)), 200);
        assertThat(saved).isEqualTo(settings(owner, chart)).isEqualTo(settings(admin, chart));
        assertThat(saved.get("visibility").asString()).isEqualTo("SPECIFIC_USERS");
        assertThat(saved.get("version").asLong()).isOne();
        assertThat(ids(saved)).containsExactly(a, c);
        JsonNode first = saved.at("/users/0");
        assertThat(first.propertyNames()).containsExactlyInAnyOrder("userId", "username", "displayName", "role", "enabled",
                "grantedById", "grantedByName", "grantedAt");
        assertThat(first.get("username").asString()).isEqualTo(name + "a");
        assertThat(first.get("displayName").asString()).isEqualTo("Somebody");
        assertThat(first.get("role").asString()).isEqualTo("EDITOR");
        assertThat(first.get("enabled").asBoolean()).isTrue();
        assertThat(first.get("grantedById").asLong()).isEqualTo(ownerId);
        assertThat(first.get("grantedByName").asString()).isEqualTo(username(ownerId));
        assertThat(Instant.parse(first.get("grantedAt").asString())).isAfter(start);
        assertThat(row(chart)).containsEntry("version", 1L).containsEntry("name", name);

        // Whoever stays keeps the entry, whoever comes is entered by the operator of this save.
        List<Map<String, Object>> before = members(chart);
        JsonNode next = json(admin.send(saveVisibility(chart, "SPECIFIC_USERS", List.of(b, a), 1)), 200);
        assertThat(ids(next)).containsExactly(a, b);
        assertThat(next.at("/users/0")).isEqualTo(first);
        assertThat(next.at("/users/1/grantedById").asLong()).isEqualTo(adminId);
        assertThat(next).isEqualTo(settings(admin, chart));
        assertThat(members(chart)).hasSize(2).contains(before.stream()
                .filter(member -> member.get("user_id").equals(a)).findFirst().orElseThrow());

        // Open to everybody: the list stays as it was sent, for later.
        JsonNode opened = json(owner.send(saveVisibility(chart, "ALL_USERS", List.of(a, b), 2)), 200);
        assertThat(opened.get("users")).isEqualTo(next.get("users"));
        assertThat(json(owner.send(detail(chart)), 200).has("visibleUserCount")).isFalse();
        json(owner.send(saveVisibility(chart, "SPECIFIC_USERS", List.of(a, b), 3)), 200);
        assertThat(json(owner.send(detail(chart)), 200).get("visibleUserCount").asInt()).isEqualTo(2);
        JsonNode emptied = json(owner.send(saveVisibility(chart, "SPECIFIC_USERS", List.of(), 4)), 200);
        assertThat(emptied).isEqualTo(JSON.readTree(
                "{\"visibility\": \"SPECIFIC_USERS\", \"users\": [], \"version\": 5}"));
        assertThat(members(chart)).isEmpty();
    }

    /** The answer and the audit row are made from the request, so what counts here is what is read afterwards. */
    @ParameterizedTest
    @EnumSource(ResourceVisibility.class)
    void aListThatDoesNotCountIsWrittenAllTheSame(ResourceVisibility before) throws Exception {
        long kept = insertUser(Role.VIEWER);
        long removed = insertUser(Role.VIEWER);
        long added = insertUser(Role.VIEWER);
        long chart = insertChart(uniqueName(), adminId, before.name());
        list(chart, kept, removed);
        Map<String, Object> entry = members(chart).getFirst();

        JsonNode saved = json(admin.send(saveVisibility(chart, "ALL_USERS", List.of(added, kept), 0)), 200);

        List<Map<String, Object>> members = members(chart);
        assertThat(members).extracting(member -> member.get("user_id")).containsExactly(kept, added);
        assertThat(members.getFirst()).isEqualTo(entry);
        assertThat(members.getLast()).containsEntry("granted_by_id", adminId)
                .containsEntry("granted_by_name", username(adminId));
        JsonNode read = settings(admin, chart);
        assertThat(ids(read)).containsExactlyInAnyOrder(kept, added);
        assertThat(read).isEqualTo(saved);
    }

    @Test
    void onlyEnabledUsersWhoAreNoAdminsCanBeAdded() throws Exception {
        long ownerId = insertUser(Role.EDITOR);
        ApiClient owner = login(ownerId);
        long promoted = insertUser(Role.VIEWER);
        long disabled = insertUser(Role.EDITOR);
        long chart = insertChart(uniqueName(), ownerId, "SPECIFIC_USERS");
        list(chart, promoted, disabled);
        setRole(promoted, Role.ADMIN);
        long otherDisabled = insertUser(Role.VIEWER);
        jdbc.sql("UPDATE app_user SET enabled = false WHERE id IN (?, ?)").params(disabled, otherDisabled).update();
        Map<String, Object> before = row(chart);
        List<Map<String, Object>> members = members(chart);
        int audited = auditCount();

        // All of them at once, in the order sent; whoever is listed already may stay.
        assertFieldErrors(owner.send(saveVisibility(chart, "ALL_USERS",
                List.of(adminId, promoted, MISSING, disabled, otherDisabled), 0)),
                "userIds[0] INVALID_VALUE", "userIds[2] NOT_FOUND", "userIds[4] INVALID_VALUE");
        // Repetitions first, and after the version.
        assertFieldErrors(owner.send(saveVisibility(chart, "ALL_USERS", List.of(adminId, promoted, adminId, promoted),
                0)), "userIds[2] DUPLICATE", "userIds[3] DUPLICATE");
        HttpResponse<String> stale = owner.send(saveVisibility(chart, "ALL_USERS", List.of(promoted, promoted), 1));
        assertError(stale, 409, "VERSION_CONFLICT");
        assertThat(JSON.readTree(stale.body()).at("/details/currentVersion").asLong()).isZero();
        assertThat(row(chart)).isEqualTo(before);
        assertThat(members(chart)).isEqualTo(members);
        assertThat(auditCount()).isEqualTo(audited);

        JsonNode saved = json(owner.send(saveVisibility(chart, "SPECIFIC_USERS", List.of(disabled, promoted, ownerId),
                0)), 200);
        assertThat(ids(saved)).containsExactlyInAnyOrder(promoted, disabled, ownerId);
        saved.get("users").forEach(user -> {
            assertThat(user.get("enabled").asBoolean()).isEqualTo(user.get("userId").asLong() != disabled);
            assertThat(user.get("role").asString()).isEqualTo(
                    user.get("userId").asLong() == promoted ? "ADMIN" : "EDITOR");
        });
        // Off the list they cannot come back.
        json(owner.send(saveVisibility(chart, "SPECIFIC_USERS", List.of(), 1)), 200);
        assertFieldErrors(owner.send(saveVisibility(chart, "SPECIFIC_USERS", List.of(disabled, promoted), 2)),
                "userIds[0] INVALID_VALUE", "userIds[1] INVALID_VALUE");
    }

    @Test
    void anIncompleteRequestIsRefusedBeforeAnythingIsLookedUp() throws Exception {
        long chart = insertChart(uniqueName(), adminId, "SPECIFIC_USERS");
        List<Long> tooMany = LongStream.rangeClosed(1, 501).boxed().toList();
        Map<String, Object> complete = Map.of("visibility", "ALL_USERS", "userIds", List.of(), "version", 0);

        for (String key : complete.keySet()) {
            Map<String, Object> incomplete = new HashMap<>(complete);
            incomplete.remove(key);
            assertInvalid(chart, incomplete, key);
            incomplete.put(key, null);
            assertInvalid(chart, incomplete, key);
        }
        assertInvalid(chart, with(complete, "userIds", tooMany), "userIds");
        assertInvalid(chart, with(complete, "userIds", Collections.singletonList(null)), "userIds[0]");
        assertInvalid(chart, with(complete, "userIds", List.of(0)), "userIds[0]");
        assertInvalid(chart, with(complete, "version", -1), "version");
        // UNPUBLISHED is for reports.
        for (Map<String, Object> malformed : List.of(with(complete, "visibility", "UNPUBLISHED"),
                with(complete, "userIds", "1"))) {
            assertThat(admin.send(request("/api/charts/" + chart + "/visibility").PUT(body(malformed)))
                    .statusCode()).isEqualTo(400);
        }
        assertThat(row(chart)).containsEntry("version", 0L).containsEntry("visibility", "SPECIFIC_USERS");
        // 500 are not too many, only unknown.
        assertThat(json(admin.send(saveVisibility(chart, "ALL_USERS",
                LongStream.range(MISSING, MISSING + 500).boxed().toList(), 0)), 400).get("fieldErrors")).hasSize(500);
    }

    private void assertInvalid(long chart, Map<String, Object> body, String field) throws Exception {
        JsonNode error = json(admin.send(request("/api/charts/" + chart + "/visibility").PUT(body(body))), 400);
        assertThat(error.get("code").asString()).isEqualTo("VALIDATION_FAILED");
        assertThat(error.get("fieldErrors")).hasSize(1);
        assertThat(error.at("/fieldErrors/0/field").asString()).isEqualTo(field);
    }

    private static Map<String, Object> with(Map<String, Object> body, String key, Object value) {
        Map<String, Object> changed = new HashMap<>(body);
        changed.put(key, value);
        return changed;
    }

    @Test
    void neitherAnswersWithoutASessionNorSavesWithoutTheCsrfHeader() throws Exception {
        long chart = insertChart(uniqueName(), adminId, "ALL_USERS");
        Map<String, Object> before = row(chart);
        HttpRequest.Builder save = saveVisibility(chart, "SPECIFIC_USERS", List.of(insertUser(Role.VIEWER)), 0);

        assertError(new ApiClient(port).withCsrf().send(visibility(chart)), 401, "UNAUTHENTICATED");
        assertError(new ApiClient(port).withCsrf().send(save), 401, "UNAUTHENTICATED");
        assertError(new ApiClient(port).sendRaw(save), 403, "CSRF_INVALID");
        assertError(admin.sendRaw(save), 403, "CSRF_INVALID");

        assertThat(row(chart)).isEqualTo(before);
        assertThat(members(chart)).isEmpty();
    }

    // ---- what opening needs (设计 §2.4) --------------------------------------------------------------------

    /** Of the dataset the chart has now, not of the one it was made with. */
    @Test
    void openingNeedsTheDatasourceOfTheCurrentDataset(CapturedOutput output) throws Exception {
        long ownerId = insertUser(Role.EDITOR);
        ApiClient owner = login(ownerId);
        Dataset products = createDataset("products");
        long chart = insertChart(uniqueName(), ownerId, "SPECIFIC_USERS");
        json(owner.send(update(chart, products, 0)), 200);
        close(regions);
        close(products);
        grant(regions, ownerId);
        Map<String, Object> before = row(chart);
        int audited = auditCount();

        HttpResponse<String> refused = owner.send(saveVisibility(chart, "ALL_USERS", List.of(), 1));

        assertError(refused, 403, "DATASOURCE_NOT_GRANTED");
        assertThat(JSON.readTree(refused.body()).has("details")).isFalse();
        assertThat(output.getAll()).containsOnlyOnce("datasource.access_denied datasourceId=" + products.datasource()
                + " entry=-\"");
        assertThat(row(chart)).isEqualTo(before);
        assertThat(auditCount()).isEqualTo(audited);

        grant(products, ownerId);
        revoke(regions, ownerId);
        json(owner.send(saveVisibility(chart, "ALL_USERS", List.of(), 1)), 200);
    }

    /** Only whoever sees the chart for the first time counts, not how many there are. */
    @Test
    void afterARevokeOnlyOpeningItToMoreUsersIsRefused() throws Exception {
        long ownerId = insertUser(Role.EDITOR);
        ApiClient owner = login(ownerId);
        long a = insertUser(Role.VIEWER);
        long b = insertUser(Role.VIEWER);
        long c = insertUser(Role.VIEWER);
        long chart = insertChart(uniqueName(), ownerId, "ALL_USERS");
        close(regions);
        grant(regions, ownerId);
        json(owner.send(saveVisibility(chart, "SPECIFIC_USERS", List.of(a, b), 0)), 200);
        revoke(regions, ownerId);
        Map<String, Object> before = row(chart);
        List<Map<String, Object>> members = members(chart);

        for (List<Long> more : List.of(List.of(a, b, c), List.of(a, c), List.of(c))) {
            assertError(owner.send(saveVisibility(chart, "SPECIFIC_USERS", more, 1)), 403, "DATASOURCE_NOT_GRANTED");
        }
        assertError(owner.send(saveVisibility(chart, "ALL_USERS", List.of(a, b), 1)), 403, "DATASOURCE_NOT_GRANTED");
        assertThat(row(chart)).isEqualTo(before);
        assertThat(members(chart)).isEqualTo(members);

        json(owner.send(saveVisibility(chart, "SPECIFIC_USERS", List.of(b, a), 1)), 200);
        json(owner.send(saveVisibility(chart, "SPECIFIC_USERS", List.of(a), 2)), 200);
        json(admin.send(saveVisibility(chart, "ALL_USERS", List.of(c), 3)), 200);
        // From everybody to anybody is less.
        json(owner.send(saveVisibility(chart, "ALL_USERS", List.of(a, b), 4)), 200);
        json(owner.send(saveVisibility(chart, "SPECIFIC_USERS", List.of(a, b, c), 5)), 200);
        json(owner.send(saveVisibility(chart, "SPECIFIC_USERS", List.of(), 6)), 200);
        assertError(owner.send(saveVisibility(chart, "SPECIFIC_USERS", List.of(a), 7)), 403, "DATASOURCE_NOT_GRANTED");
    }

    // ---- the audit log (设计 §4.5) -------------------------------------------------------------------------

    @Test
    void everySaveIsAuditedWithWhatChanged(CapturedOutput output) throws Exception {
        long ownerId = insertUser(Role.EDITOR);
        ApiClient owner = login(ownerId);
        String name = uniqueName();
        long chart = insertChart(name, ownerId, "ALL_USERS");
        List<Long> many = new ArrayList<>();
        for (int i = 0; i < 52; i++) {
            many.add(insertUser(Role.VIEWER));
        }

        HttpResponse<String> response = owner.send(saveVisibility(chart, "SPECIFIC_USERS", many.reversed(), 0));
        json(response, 200);
        Map<String, Object> row = lastAudit(chart);
        assertThat(row).containsEntry("actor_id", ownerId).containsEntry("actor_username", username(ownerId))
                .containsEntry("target_type", "CHART").containsEntry("target_name", name)
                .containsEntry("request_id", response.headers().firstValue("X-Request-Id").orElseThrow());
        assertDetails(chart, "ALL_USERS", "SPECIFIC_USERS", many.subList(0, 50), 52, List.of(), 0);

        json(owner.send(saveVisibility(chart, "SPECIFIC_USERS", many.subList(51, 52), 1)), 200);
        assertDetails(chart, "SPECIFIC_USERS", "SPECIFIC_USERS", List.of(), 0, many.subList(0, 50), 51);
        // Nothing changed: a save all the same.
        json(owner.send(saveVisibility(chart, "SPECIFIC_USERS", many.subList(51, 52), 2)), 200);
        assertDetails(chart, "SPECIFIC_USERS", "SPECIFIC_USERS", List.of(), 0, List.of(), 0);
        assertThat(row(chart)).containsEntry("version", 3L);
        json(owner.send(saveVisibility(chart, "ALL_USERS", many.subList(0, 1), 3)), 200);
        assertDetails(chart, "SPECIFIC_USERS", "ALL_USERS", many.subList(0, 1), 1, many.subList(51, 52), 1);
        assertThat(output.getAll()).containsOnlyOnce("\"chart visibility changed id=" + chart
                + " visibility=ALL_USERS added=1 removed=1\"");
    }

    @Test
    void aSaveThatCannotBeAuditedDoesNotHappen(CapturedOutput output) throws Exception {
        long listed = insertUser(Role.VIEWER);
        long chart = insertChart(uniqueName(), adminId, "SPECIFIC_USERS");
        list(chart, listed);
        Map<String, Object> before = row(chart);
        List<Map<String, Object>> members = members(chart);
        // NOT VALID: rows of earlier tests stay.
        jdbc.sql("ALTER TABLE audit_log ADD CONSTRAINT ck_test_reject CHECK (action NOT LIKE 'CHART%') NOT VALID")
                .update();

        assertError(admin.send(saveVisibility(chart, "ALL_USERS", List.of(insertUser(Role.VIEWER)), 0)), 500,
                "INTERNAL_ERROR");

        assertThat(row(chart)).isEqualTo(before);
        assertThat(members(chart)).isEqualTo(members);
        assertThat(output.getAll()).doesNotContain("chart visibility changed id=" + chart);
    }

    private Map<String, Object> lastAudit(long chart) {
        return jdbc.sql("""
                SELECT * FROM audit_log WHERE action = 'CHART_VISIBILITY_CHANGED' AND target_id = ?
                 ORDER BY id DESC LIMIT 1""").param(chart).query().singleRow();
    }

    private void assertDetails(long chart, String from, String to, List<Long> added, int addedCount,
            List<Long> removed, int removedCount) {
        assertThat(JSON.readTree(lastAudit(chart).get("details").toString())).isEqualTo(JSON.readTree(
                JSON.writeValueAsString(Map.of("visibilityFrom", from, "visibilityTo", to, "addedUsers", users(added),
                        "removedUsers", users(removed), "addedCount", addedCount, "removedCount", removedCount))));
    }

    private List<Map<String, Object>> users(List<Long> ids) {
        return ids.stream().map(id -> Map.<String, Object>of("id", id, "username", username(id))).toList();
    }

    // ---- helpers -----------------------------------------------------------------------------------------

    private JsonNode settings(ApiClient client, long chart) throws Exception {
        return json(client.send(visibility(chart)), 200);
    }

    private static List<Long> ids(JsonNode settings) {
        return settings.get("users").valueStream().map(user -> user.get("userId").asLong()).toList();
    }
}
