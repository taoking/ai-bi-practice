package org.aibi.dashboard;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.LongStream;

import org.aibi.common.reference.ReferenceRegistry;
import org.aibi.common.reference.ReferencedType;
import org.aibi.common.reference.References;
import org.aibi.common.reference.ResourceRef;
import org.aibi.common.reference.ResourceType;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.ResourceVisibility;
import org.aibi.common.security.Role;
import org.aibi.support.ApiClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;

import tools.jackson.databind.JsonNode;

/**
 * {@code /api/dashboards/{id}/visibility} over real HTTP (按人可见范围设计 §2.4, §3.3, §4.2, §4.5): what may be saved, what it
 * needs, what it leaves; and how a dashboard its reader does not see looks in the references that block a delete (§6.4).
 */
class DashboardVisibilitySettingsIT extends DashboardVisibilityFixtures {

    @Autowired
    ReferenceRegistry references;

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
        long dashboard = insertDashboard(name, ownerId, "ALL_USERS", List.of(), List.of());

        assertThat(visibility(owner, dashboard)).isEqualTo(JSON.readTree(
                "{\"visibility\": \"ALL_USERS\", \"users\": [], \"version\": 0}"));

        Instant start = Instant.now().minusMillis(5);
        JsonNode saved = json(owner.send(saveVisibility(dashboard, "SPECIFIC_USERS", List.of(c, a), 0)), 200);
        assertThat(saved).isEqualTo(visibility(owner, dashboard)).isEqualTo(visibility(admin, dashboard));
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
        assertThat(row(dashboard)).containsEntry("version", 1L).containsEntry("name", name);

        // Whoever stays keeps the entry, whoever comes is entered by the operator of this save.
        List<Map<String, Object>> before = members(dashboard);
        JsonNode next = json(admin.send(saveVisibility(dashboard, "SPECIFIC_USERS", List.of(b, a), 1)), 200);
        assertThat(ids(next)).containsExactly(a, b);
        assertThat(next.at("/users/0")).isEqualTo(first);
        assertThat(next.at("/users/1/grantedById").asLong()).isEqualTo(adminId);
        assertThat(next).isEqualTo(visibility(admin, dashboard));
        assertThat(members(dashboard)).hasSize(2).contains(before.stream()
                .filter(member -> member.get("user_id").equals(a)).findFirst().orElseThrow());

        // Open to everybody: the list stays as it was sent, for later.
        JsonNode opened = json(owner.send(saveVisibility(dashboard, "ALL_USERS", List.of(a, b), 2)), 200);
        assertThat(opened.get("users")).isEqualTo(next.get("users"));
        assertThat(detail(owner, dashboard).has("visibleUserCount")).isFalse();
        json(owner.send(saveVisibility(dashboard, "SPECIFIC_USERS", List.of(a, b), 3)), 200);
        assertThat(detail(owner, dashboard).get("visibleUserCount").asInt()).isEqualTo(2);
        JsonNode emptied = json(owner.send(saveVisibility(dashboard, "SPECIFIC_USERS", List.of(), 4)), 200);
        assertThat(emptied).isEqualTo(JSON.readTree(
                "{\"visibility\": \"SPECIFIC_USERS\", \"users\": [], \"version\": 5}"));
        assertThat(members(dashboard)).isEmpty();
    }

    /** The answer and the audit row are made from the request, so what counts here is what is read afterwards. */
    @ParameterizedTest
    @EnumSource(ResourceVisibility.class)
    void aListThatDoesNotCountIsWrittenAllTheSame(ResourceVisibility before) throws Exception {
        long kept = insertUser(Role.VIEWER);
        long removed = insertUser(Role.VIEWER);
        long added = insertUser(Role.VIEWER);
        long dashboard = insertDashboard(uniqueName(), adminId, before.name(), List.of(), List.of());
        list(dashboard, kept, removed);
        Map<String, Object> entry = members(dashboard).getFirst();

        JsonNode saved = json(admin.send(saveVisibility(dashboard, "ALL_USERS", List.of(added, kept), 0)), 200);

        List<Map<String, Object>> members = members(dashboard);
        assertThat(members).extracting(member -> member.get("user_id")).containsExactly(kept, added);
        assertThat(members.getFirst()).isEqualTo(entry);
        assertThat(members.getLast()).containsEntry("granted_by_id", adminId)
                .containsEntry("granted_by_name", username(adminId));
        JsonNode read = visibility(admin, dashboard);
        assertThat(ids(read)).containsExactlyInAnyOrder(kept, added);
        assertThat(read).isEqualTo(saved);
    }

    @Test
    void onlyEnabledUsersWhoAreNoAdminsCanBeAdded() throws Exception {
        long ownerId = insertUser(Role.EDITOR);
        ApiClient owner = login(ownerId);
        long promoted = insertUser(Role.VIEWER);
        long disabled = insertUser(Role.EDITOR);
        long dashboard = insertDashboard(uniqueName(), ownerId, "SPECIFIC_USERS", List.of(), List.of());
        list(dashboard, promoted, disabled);
        setRole(promoted, Role.ADMIN);
        long otherDisabled = insertUser(Role.VIEWER);
        jdbc.sql("UPDATE app_user SET enabled = false WHERE id IN (?, ?)").params(disabled, otherDisabled).update();
        Map<String, Object> before = row(dashboard);
        List<Map<String, Object>> members = members(dashboard);
        int audited = auditCount();

        // All of them at once, in the order sent; whoever is listed already may stay.
        assertFieldErrors(owner.send(saveVisibility(dashboard, "ALL_USERS",
                List.of(adminId, promoted, MISSING, disabled, otherDisabled), 0)),
                "userIds[0] INVALID_VALUE", "userIds[2] NOT_FOUND", "userIds[4] INVALID_VALUE");
        // Repetitions first, and after the version.
        assertFieldErrors(owner.send(saveVisibility(dashboard, "ALL_USERS", List.of(adminId, promoted, adminId, promoted),
                0)), "userIds[2] DUPLICATE", "userIds[3] DUPLICATE");
        HttpResponse<String> stale = owner.send(saveVisibility(dashboard, "ALL_USERS", List.of(promoted, promoted), 1));
        assertError(stale, 409, "VERSION_CONFLICT");
        assertThat(JSON.readTree(stale.body()).at("/details/currentVersion").asLong()).isZero();
        assertThat(row(dashboard)).isEqualTo(before);
        assertThat(members(dashboard)).isEqualTo(members);
        assertThat(auditCount()).isEqualTo(audited);

        JsonNode saved = json(owner.send(saveVisibility(dashboard, "SPECIFIC_USERS", List.of(disabled, promoted, ownerId),
                0)), 200);
        assertThat(ids(saved)).containsExactlyInAnyOrder(promoted, disabled, ownerId);
        saved.get("users").forEach(user -> {
            assertThat(user.get("enabled").asBoolean()).isEqualTo(user.get("userId").asLong() != disabled);
            assertThat(user.get("role").asString()).isEqualTo(
                    user.get("userId").asLong() == promoted ? "ADMIN" : "EDITOR");
        });
        // Off the list they cannot come back.
        json(owner.send(saveVisibility(dashboard, "SPECIFIC_USERS", List.of(), 1)), 200);
        assertFieldErrors(owner.send(saveVisibility(dashboard, "SPECIFIC_USERS", List.of(disabled, promoted), 2)),
                "userIds[0] INVALID_VALUE", "userIds[1] INVALID_VALUE");
    }

    @Test
    void anIncompleteRequestIsRefusedBeforeAnythingIsLookedUp() throws Exception {
        long dashboard = insertDashboard(uniqueName(), adminId, "SPECIFIC_USERS", List.of(), List.of());
        List<Long> tooMany = LongStream.rangeClosed(1, 501).boxed().toList();
        Map<String, Object> complete = Map.of("visibility", "ALL_USERS", "userIds", List.of(), "version", 0);

        for (String key : complete.keySet()) {
            Map<String, Object> incomplete = new HashMap<>(complete);
            incomplete.remove(key);
            assertInvalid(dashboard, incomplete, key);
            incomplete.put(key, null);
            assertInvalid(dashboard, incomplete, key);
        }
        assertInvalid(dashboard, with(complete, "userIds", tooMany), "userIds");
        assertInvalid(dashboard, with(complete, "userIds", Collections.singletonList(null)), "userIds[0]");
        assertInvalid(dashboard, with(complete, "userIds", List.of(0)), "userIds[0]");
        assertInvalid(dashboard, with(complete, "version", -1), "version");
        // UNPUBLISHED is for reports.
        for (Map<String, Object> malformed : List.of(with(complete, "visibility", "UNPUBLISHED"),
                with(complete, "userIds", "1"))) {
            assertThat(admin.send(request("/api/dashboards/" + dashboard + "/visibility").PUT(body(malformed)))
                    .statusCode()).isEqualTo(400);
        }
        assertThat(row(dashboard)).containsEntry("version", 0L).containsEntry("visibility", "SPECIFIC_USERS");
        // 500 are not too many, only unknown.
        assertThat(json(admin.send(saveVisibility(dashboard, "ALL_USERS",
                LongStream.range(MISSING, MISSING + 500).boxed().toList(), 0)), 400).get("fieldErrors")).hasSize(500);
    }

    private void assertInvalid(long dashboard, Map<String, Object> body, String field) throws Exception {
        JsonNode error = json(admin.send(request("/api/dashboards/" + dashboard + "/visibility").PUT(body(body))), 400);
        assertThat(error.get("code").asString()).isEqualTo("VALIDATION_FAILED");
        assertThat(error.get("fieldErrors")).hasSize(1);
        assertThat(error.at("/fieldErrors/0/field").asString()).isEqualTo(field);
    }

    private static Map<String, Object> with(Map<String, Object> body, String key, Object value) {
        Map<String, Object> changed = new HashMap<>(body);
        changed.put(key, value);
        return changed;
    }

    // ---- what opening needs (设计 §2.4) --------------------------------------------------------------------

    @Test
    void openingNeedsTheDatasourcesOfFiltersAndCrossFiltersOnly(CapturedOutput output) throws Exception {
        long ownerId = insertUser(Role.EDITOR);
        ApiClient owner = login(ownerId);
        long byRegion = insertChart(orders, "region");
        long byCategory = insertChart(products, "category");
        long suspended = insertChart(orders, "region");
        long moved = insertChart(orders, "region");
        Map<String, Object> region = select("f", orders, "region", List.of());
        List<?> fields = List.of(dimension(orders, "region"));
        long assembled = restricted(ownerId, List.of(item(byRegion), item(byCategory)), List.of());
        long filtered = restricted(ownerId, List.of(item(byCategory)), List.of(region));
        long linked = restricted(ownerId, List.of(source(byRegion, fields), item(byCategory)), List.of());
        long stale = restricted(ownerId, List.of(source(suspended, fields)), List.of());
        long elsewhere = restricted(ownerId, List.of(source(moved, fields)), List.of());
        long both = restricted(ownerId, List.of(source(byCategory, List.of(dimension(products, "category")))),
                List.of(region));
        // Suspended because the chart has other dimensions now, or another dataset: what counts is the one it has.
        long byCity = insertChart(orders, "city");
        jdbc.sql("UPDATE chart SET spec = (SELECT spec FROM chart WHERE id = ?) WHERE id = ?").params(byCity, suspended)
                .update();
        jdbc.sql("UPDATE chart SET dataset_id = ?, spec = (SELECT spec FROM chart WHERE id = ?) WHERE id = ?")
                .params(products.id(), byCategory, moved).update();
        for (long dashboard : new long[]{stale, elsewhere}) {
            assertThat(detail(owner, dashboard).at("/layout/0/crossFilter/stale").asBoolean()).isTrue();
        }
        close(orders);
        close(products);

        assertOpens(owner, assembled, true);
        for (long dashboard : new long[]{filtered, linked, stale, elsewhere, both}) {
            assertOpens(owner, dashboard, false);
        }
        assertThat(output.getAll()).contains("datasource.access_denied datasourceId=" + orders.datasource() + " entry=-\"");

        grant(products, ownerId);
        assertOpens(owner, both, false);
        assertOpens(owner, elsewhere, true);
        grant(orders, ownerId);
        for (long dashboard : new long[]{filtered, linked, stale, both}) {
            assertOpens(owner, dashboard, true);
        }
    }

    private long restricted(long owner, List<?> layout, List<?> filters) throws Exception {
        return insertDashboard(uniqueName(), owner, "SPECIFIC_USERS", layout, filters);
    }

    /** To everybody; leaves it restricted. */
    private void assertOpens(ApiClient owner, long dashboard, boolean expected) throws Exception {
        Map<String, Object> before = row(dashboard);
        HttpResponse<String> response = owner.send(saveVisibility(dashboard, "ALL_USERS", List.of(), 0));
        if (expected) {
            json(response, 200);
        } else {
            assertError(response, 403, "DATASOURCE_NOT_GRANTED");
            assertThat(row(dashboard)).isEqualTo(before);
        }
    }

    /** Only whoever sees the dashboard for the first time counts, not how many there are. */
    @Test
    void onlyOpeningItToMoreUsersNeedsAGrant() throws Exception {
        long ownerId = insertUser(Role.EDITOR);
        ApiClient owner = login(ownerId);
        long a = insertUser(Role.VIEWER);
        long b = insertUser(Role.VIEWER);
        long c = insertUser(Role.VIEWER);
        long dashboard = restricted(ownerId, List.of(), List.of(select("f", orders, "region", List.of())));
        list(dashboard, a, b);
        close(orders);

        for (List<Long> more : List.of(List.of(a, b, c), List.of(a, c), List.of(c))) {
            assertError(owner.send(saveVisibility(dashboard, "SPECIFIC_USERS", more, 0)), 403, "DATASOURCE_NOT_GRANTED");
        }
        assertError(owner.send(saveVisibility(dashboard, "ALL_USERS", List.of(a, b), 0)), 403, "DATASOURCE_NOT_GRANTED");
        json(owner.send(saveVisibility(dashboard, "SPECIFIC_USERS", List.of(b, a), 0)), 200);
        json(owner.send(saveVisibility(dashboard, "SPECIFIC_USERS", List.of(a), 1)), 200);
        json(admin.send(saveVisibility(dashboard, "ALL_USERS", List.of(c), 2)), 200);
        // From everybody to anybody is less.
        json(owner.send(saveVisibility(dashboard, "ALL_USERS", List.of(a, b), 3)), 200);
        json(owner.send(saveVisibility(dashboard, "SPECIFIC_USERS", List.of(a, b, c), 4)), 200);
        json(owner.send(saveVisibility(dashboard, "SPECIFIC_USERS", List.of(), 5)), 200);
        assertError(owner.send(saveVisibility(dashboard, "SPECIFIC_USERS", List.of(a), 6)), 403, "DATASOURCE_NOT_GRANTED");
    }

    // ---- the audit log (设计 §4.5) -------------------------------------------------------------------------

    @Test
    void everySaveIsAuditedWithWhatChanged(CapturedOutput output) throws Exception {
        long ownerId = insertUser(Role.EDITOR);
        ApiClient owner = login(ownerId);
        String name = uniqueName();
        long dashboard = insertDashboard(name, ownerId, "ALL_USERS", List.of(), List.of());
        List<Long> many = new ArrayList<>();
        for (int i = 0; i < 52; i++) {
            many.add(insertUser(Role.VIEWER));
        }

        HttpResponse<String> response = owner.send(saveVisibility(dashboard, "SPECIFIC_USERS", many.reversed(), 0));
        json(response, 200);
        Map<String, Object> row = lastAudit(dashboard);
        assertThat(row).containsEntry("actor_id", ownerId).containsEntry("actor_username", username(ownerId))
                .containsEntry("target_type", "DASHBOARD").containsEntry("target_name", name)
                .containsEntry("request_id", response.headers().firstValue("X-Request-Id").orElseThrow());
        assertDetails(dashboard, "ALL_USERS", "SPECIFIC_USERS", many.subList(0, 50), 52, List.of(), 0);

        json(owner.send(saveVisibility(dashboard, "SPECIFIC_USERS", many.subList(51, 52), 1)), 200);
        assertDetails(dashboard, "SPECIFIC_USERS", "SPECIFIC_USERS", List.of(), 0, many.subList(0, 50), 51);
        // Nothing changed: a save all the same.
        json(owner.send(saveVisibility(dashboard, "SPECIFIC_USERS", many.subList(51, 52), 2)), 200);
        assertDetails(dashboard, "SPECIFIC_USERS", "SPECIFIC_USERS", List.of(), 0, List.of(), 0);
        assertThat(row(dashboard)).containsEntry("version", 3L);
        json(owner.send(saveVisibility(dashboard, "ALL_USERS", many.subList(0, 1), 3)), 200);
        assertDetails(dashboard, "SPECIFIC_USERS", "ALL_USERS", many.subList(0, 1), 1, many.subList(51, 52), 1);
        assertThat(output.getAll()).containsOnlyOnce("\"dashboard visibility changed id=" + dashboard
                + " visibility=ALL_USERS added=1 removed=1\"");
    }

    @Test
    void aSaveThatCannotBeAuditedDoesNotHappen(CapturedOutput output) throws Exception {
        long listed = insertUser(Role.VIEWER);
        long dashboard = insertDashboard(uniqueName(), adminId, "SPECIFIC_USERS", List.of(), List.of());
        list(dashboard, listed);
        Map<String, Object> before = row(dashboard);
        List<Map<String, Object>> members = members(dashboard);
        // NOT VALID: rows of earlier tests stay.
        jdbc.sql("ALTER TABLE audit_log ADD CONSTRAINT ck_test_reject CHECK (action NOT LIKE 'DASHBOARD%') NOT VALID")
                .update();

        assertError(admin.send(saveVisibility(dashboard, "ALL_USERS", List.of(insertUser(Role.VIEWER)), 0)), 500,
                "INTERNAL_ERROR");

        assertThat(row(dashboard)).isEqualTo(before);
        assertThat(members(dashboard)).isEqualTo(members);
        assertThat(output.getAll()).doesNotContain("dashboard visibility changed id=" + dashboard);
    }

    private Map<String, Object> lastAudit(long dashboard) {
        return jdbc.sql("""
                SELECT * FROM audit_log WHERE action = 'DASHBOARD_VISIBILITY_CHANGED' AND target_id = ?
                 ORDER BY id DESC LIMIT 1""").param(dashboard).query().singleRow();
    }

    private void assertDetails(long dashboard, String from, String to, List<Long> added, int addedCount,
            List<Long> removed, int removedCount) {
        assertThat(JSON.readTree(lastAudit(dashboard).get("details").toString())).isEqualTo(JSON.readTree(
                JSON.writeValueAsString(Map.of("visibilityFrom", from, "visibilityTo", to, "addedUsers", users(added),
                        "removedUsers", users(removed), "addedCount", addedCount, "removedCount", removedCount))));
    }

    private List<Map<String, Object>> users(List<Long> ids) {
        return ids.stream().map(id -> Map.<String, Object>of("id", id, "username", username(id))).toList();
    }

    // ---- references that block a delete (设计 §6.4) --------------------------------------------------------

    /** For a chart, a dataset and a field alike: only the name goes. */
    @Test
    void referencesHideTheNamesOfDashboardsTheirReaderMayNotSee() throws Exception {
        long deleterId = insertUser(Role.EDITOR);
        long ownerId = insertUser(Role.EDITOR);
        ApiClient deleter = login(deleterId);
        long chart = insertChart(uniqueName(), orders, "region", deleterId, "ALL_USERS");
        jdbc.sql("UPDATE dataset SET owner_id = ? WHERE id = ?").params(deleterId, orders.id()).update();
        List<?> layout = List.of(item(chart));
        List<?> filters = List.of(select("f", orders, "region", List.of()));
        long open = insertDashboard("公开", ownerId, "ALL_USERS", layout, filters);
        long hidden = insertDashboard("薪资", ownerId, "SPECIFIC_USERS", layout, filters);
        long listed = insertDashboard("指定", ownerId, "SPECIFIC_USERS", layout, filters);
        long own = insertDashboard("自己", deleterId, "SPECIFIC_USERS", layout, filters);
        list(listed, deleterId);
        // Somebody else's place on the list does not help.
        list(hidden, insertUser(Role.EDITOR));
        List<ResourceRef> masked = List.of(ref(open, "公开", ownerId, true),
                ref(hidden, "（无权查看的仪表盘）", ownerId, false), ref(listed, "指定", ownerId, true),
                ref(own, "自己", deleterId, true));
        List<ResourceRef> complete = List.of(masked.get(0), ref(hidden, "薪资", ownerId, true), masked.get(2),
                masked.get(3));

        HttpResponse<String> refused = deleter.send(request("/api/charts/" + chart).DELETE());
        assertError(refused, 409, "RESOURCE_IN_USE");
        assertThat(refused.body()).doesNotContain("薪资");
        assertThat(JSON.readTree(refused.body()).get("details")).isEqualTo(JSON.readTree(JSON.writeValueAsString(
                Map.of("references", masked, "total", 4))));
        assertThat(JSON.readTree(admin.send(request("/api/charts/" + chart).DELETE()).body()).at("/details/references"))
                .isEqualTo(JSON.readTree(JSON.writeValueAsString(complete)));
        HttpResponse<String> dataset = deleter.send(request("/api/datasets/" + orders.id()).DELETE());
        assertThat(json(dataset, 409).get("code").asString()).isEqualTo("RESOURCE_IN_USE");
        assertThat(dataset.body()).doesNotContain("薪资").contains("（无权查看的仪表盘）");

        // Only ADMINs change SQL datasets over HTTP, so the fields are asked for directly.
        CurrentUser reader = new CurrentUser(deleterId, Role.EDITOR);
        Map<ReferencedType, Long> referenced = Map.of(ReferencedType.CHART, chart, ReferencedType.DATASET, orders.id(),
                ReferencedType.DATASET_FIELD, orders.field("region"));
        referenced.forEach((type, id) -> {
            assertThat(dashboards(references.find(type, id, reader))).as("%s", type).isEqualTo(masked);
            assertThat(dashboards(references.find(type, id, new CurrentUser(adminId, Role.ADMIN)))).as("%s", type)
                    .isEqualTo(complete);
        });
        list(hidden, deleterId);
        referenced.forEach((type, id) -> assertThat(dashboards(references.find(type, id, reader))).as("%s", type)
                .isEqualTo(complete));
    }

    /** Hidden ones take their share of the 50 and are not sorted to the end. */
    @Test
    void hiddenDashboardsCountLikeOthers() throws Exception {
        long deleterId = insertUser(Role.EDITOR);
        long chart = insertChart(uniqueName(), orders, "region", deleterId, "ALL_USERS");
        List<ResourceRef> expected = new ArrayList<>();
        for (int i = 0; i < 52; i++) {
            boolean visible = i % 2 == 1;
            String name = uniqueName();
            long dashboard = insertDashboard(name, adminId, visible ? "ALL_USERS" : "SPECIFIC_USERS",
                    List.of(item(chart)), List.of());
            expected.add(ref(dashboard, visible ? name : "（无权查看的仪表盘）", adminId, visible));
        }

        References found = references.find(ReferencedType.CHART, chart, new CurrentUser(deleterId, Role.EDITOR));

        assertThat(found.total()).isEqualTo(52);
        assertThat(found.references()).isEqualTo(expected.subList(0, 50));
    }

    // ---- helpers -----------------------------------------------------------------------------------------

    private JsonNode visibility(ApiClient client, long dashboard) throws Exception {
        return json(client.send(request("/api/dashboards/" + dashboard + "/visibility").GET()), 200);
    }

    private static List<Long> ids(JsonNode settings) {
        return settings.get("users").valueStream().map(user -> user.get("userId").asLong()).toList();
    }

    private static ResourceRef ref(long id, String name, long owner, boolean accessible) {
        return new ResourceRef(ResourceType.DASHBOARD, id, name, owner, "Somebody", accessible);
    }

    private static List<ResourceRef> dashboards(References found) {
        return found.references().stream().filter(ref -> ref.type() == ResourceType.DASHBOARD).toList();
    }
}
