package org.aibi.datasource.access;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.aibi.TestcontainersConfig;
import org.aibi.common.security.Role;
import org.aibi.datasource.metadata.MetadataSyncExecutor;
import org.aibi.support.ApiClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Grants to use a datasource over real HTTP (PRD US-95, CR-007 §4, 架构 §2.14): reading and saving them, and what an
 * EDITOR without one sees of the datasource module's own endpoints. Datasources and tables are written past the
 * service, nothing here connects to them. Concurrent saves and deletes are in {@link DatasourceAccessConcurrencyIT}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension.class)
@Import(TestcontainersConfig.class)
class DatasourceAccessIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String PASSWORD = "Pass-word-1";
    private static final long MISSING = 999_999_999L;
    private static final String NOT_GRANTED_MESSAGE = "你没有这个数据源的使用授权，请联系管理员";

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    PasswordEncoder passwords;

    /** Same field name as in {@code DatasourceAuditIT}, so that both share one application context. */
    @MockitoBean
    MetadataSyncExecutor syncExecutor;

    private ApiClient admin;
    private long adminId;

    @BeforeEach
    void signIn() throws Exception {
        admin = login(TestcontainersConfig.ADMIN_USERNAME, TestcontainersConfig.ADMIN_PASSWORD);
        adminId = jdbc.sql("SELECT id FROM app_user WHERE username = ?").param(TestcontainersConfig.ADMIN_USERNAME)
                .query(Long.class).single();
    }

    @AfterEach
    void acceptAuditRows() {
        jdbc.sql("ALTER TABLE audit_log DROP CONSTRAINT IF EXISTS ck_test_reject").update();
    }

    // ---- reading the settings ----------------------------------------------------------------------

    /** Also grants that have no effect now, in both modes. */
    @ParameterizedTest
    @ValueSource(strings = {"GRANTED", "ALL_EDITORS"})
    void settingsListTheGrantsByUsername(String accessMode) throws Exception {
        long datasource = insertDatasource(accessMode);
        String suffix = "-" + SEQUENCE.incrementAndGet();
        long viewer = insertUser("b-viewer" + suffix, Role.VIEWER, true);
        long disabled = insertUser("C-disabled" + suffix, Role.EDITOR, false);
        long editor = insertUser("A-editor" + suffix, Role.EDITOR, true);
        // Given by somebody who is gone: there is no foreign key.
        List.of(viewer, disabled, editor).forEach(user -> insertGrant(datasource, user, MISSING, "former-admin"));

        JsonNode settings = ok(admin.send(get(datasource)));

        assertThat(settings.propertyNames()).containsExactlyInAnyOrder("accessMode", "grants", "version");
        assertThat(settings.get("accessMode").asString()).isEqualTo(accessMode);
        assertThat(settings.get("version").asLong()).isZero();
        assertThat(userIds(settings)).containsExactly(editor, viewer, disabled);
        assertThat(settings.at("/grants/0").propertyNames()).containsExactlyInAnyOrder("userId", "username",
                "displayName", "role", "enabled", "grantedById", "grantedByName", "grantedAt");
        assertThat(settings.at("/grants/0/username").asString()).isEqualTo("A-editor" + suffix);
        assertThat(settings.at("/grants/0/displayName").asString()).isEqualTo("名字 A-editor" + suffix);
        assertThat(settings.at("/grants/0/grantedById").asLong()).isEqualTo(MISSING);
        assertThat(settings.at("/grants/0/grantedByName").asString()).isEqualTo("former-admin");
        assertThat(settings.at("/grants/0/grantedAt").asString()).isEqualTo("2026-01-02T03:04:05.123456Z");
        assertThat(settings.at("/grants/1/role").asString()).isEqualTo("VIEWER");
        assertThat(settings.at("/grants/2/role").asString()).isEqualTo("EDITOR");
        assertThat(settings.at("/grants/2/enabled").asBoolean()).isFalse();
    }

    @Test
    void unknownDatasourceIs404() throws Exception {
        assertNotFound(admin.send(get(MISSING)), "DATASOURCE");
        assertNotFound(admin.send(put(MISSING, "GRANTED", List.of(), 0)), "DATASOURCE");
    }

    /** ADMIN_ONLY, a grant makes no difference. Nothing changes and nothing is audited. */
    @ParameterizedTest
    @EnumSource(value = Role.class, names = {"EDITOR", "VIEWER"})
    void onlyAdminsReadAndSave(Role role) throws Exception {
        long user = insertUser(role);
        long other = insertUser(Role.EDITOR);
        long datasource = insertDatasource("GRANTED");
        insertGrant(datasource, user, adminId, "admin");
        State before = state(datasource);
        ApiClient client = loginAs(user);

        assertError(client.send(get(datasource)), 403, "FORBIDDEN");
        assertError(client.send(put(datasource, "ALL_EDITORS", List.of(user, other), 0)), 403, "FORBIDDEN");
        assertError(client.send(put(datasource, "GRANTED", List.of(), 0)), 403, "FORBIDDEN");

        assertThat(state(datasource)).isEqualTo(before);
    }

    // ---- saving --------------------------------------------------------------------------------------

    @Test
    void saveReplacesTheListAndLeavesKeptGrantsAlone(CapturedOutput output) throws Exception {
        long datasource = insertDatasource("ALL_EDITORS");
        long kept = insertUser(Role.EDITOR);
        long removed = insertUser(Role.EDITOR);
        long added = insertUser(Role.EDITOR);
        long addedDisabled = insertUser(uniqueName(), Role.EDITOR, false);
        insertGrant(datasource, kept, MISSING, "former-admin");
        insertGrant(datasource, removed, MISSING, "former-admin");
        Map<String, Object> keptBefore = grants(datasource).get(0);

        HttpResponse<String> response = admin.send(put(datasource, "GRANTED", List.of(addedDisabled, kept, added), 0));

        JsonNode saved = ok(response);
        assertThat(saved.get("accessMode").asString()).isEqualTo("GRANTED");
        assertThat(saved.get("version").asLong()).isOne();
        assertThat(userIds(saved)).containsExactlyInAnyOrder(kept, added, addedDisabled);
        assertThat(saved).as("the response shows what a later read returns").isEqualTo(ok(admin.send(get(datasource))));

        List<Map<String, Object>> rows = grants(datasource);
        assertThat(rows).extracting(row -> row.get("user_id")).containsExactly(kept, added, addedDisabled);
        assertThat(rows.get(0)).isEqualTo(keptBefore);
        assertThat(rows.subList(1, 3)).allSatisfy(row -> assertThat(row).containsEntry("granted_by_id", adminId)
                .containsEntry("granted_by_name", TestcontainersConfig.ADMIN_USERNAME));
        assertThat(row(datasource)).containsEntry("version", 1L).containsEntry("access_mode", "GRANTED");
        assertThat(jdbc.sql("""
                SELECT d.updated_at > d.created_at
                       AND d.updated_at = ALL (SELECT granted_at FROM datasource_grant WHERE user_id = ?)
                  FROM datasource d WHERE d.id = ?""").params(added, datasource).query(Boolean.class).single()).isTrue();

        assertThat(auditDetails(response)).isEqualTo(json(Map.of("accessModeFrom", "ALL_EDITORS", "accessModeTo",
                "GRANTED", "addedUsers", List.of(user(added), user(addedDisabled)), "removedUsers",
                List.of(user(removed)), "addedCount", 2, "removedCount", 1)));
        assertThat(auditRow(response)).contains(entry("action", "DATASOURCE_ACCESS_CHANGED"),
                entry("target_type", "DATASOURCE"), entry("target_id", datasource),
                entry("target_name", row(datasource).get("name")), entry("actor_id", adminId),
                entry("actor_username", TestcontainersConfig.ADMIN_USERNAME));
        assertThat(output.getAll()).containsOnlyOnce("datasource.access_changed datasourceId=" + datasource
                + " accessMode=GRANTED added=2 removed=1");
    }

    /** Counts as a change of the datasource and is audited like one. */
    @Test
    void saveWithoutAnyChangeIsAuditedToo() throws Exception {
        long datasource = insertDatasource("GRANTED");
        long editor = insertUser(Role.EDITOR);
        insertGrant(datasource, editor, MISSING, "former-admin");
        List<Map<String, Object>> before = grants(datasource);

        HttpResponse<String> response = admin.send(put(datasource, "GRANTED", List.of(editor), 0));

        assertThat(ok(response).get("version").asLong()).isOne();
        assertThat(grants(datasource)).isEqualTo(before);
        assertThat(auditDetails(response)).isEqualTo(json(Map.of("accessModeFrom", "GRANTED", "accessModeTo", "GRANTED",
                "addedUsers", List.of(), "removedUsers", List.of(), "addedCount", 0, "removedCount", 0)));
    }

    @Test
    void anEmptyListRemovesEveryGrant() throws Exception {
        long datasource = insertDatasource("GRANTED");
        insertGrant(datasource, insertUser(Role.EDITOR), adminId, "admin");
        insertGrant(datasource, insertUser(Role.VIEWER), adminId, "admin");

        assertThat(ok(admin.send(put(datasource, "GRANTED", List.of(), 0))).get("grants").size()).isZero();

        assertThat(grants(datasource)).isEmpty();
    }

    /** Whoever has a grant may keep it in any role; only new ones are for EDITORs. */
    @Test
    void grantsOfFormerEditorsCanStay() throws Exception {
        long datasource = insertDatasource("GRANTED");
        long viewer = insertUser(Role.VIEWER);
        long otherAdmin = insertUser(Role.ADMIN);
        insertGrant(datasource, viewer, adminId, "admin");
        insertGrant(datasource, otherAdmin, adminId, "admin");

        assertThat(userIds(ok(admin.send(put(datasource, "ALL_EDITORS", List.of(viewer, otherAdmin), 0)))))
                .containsExactlyInAnyOrder(viewer, otherAdmin);

        // Once removed they are new again.
        ok(admin.send(put(datasource, "GRANTED", List.of(), 1)));
        assertFieldErrors(admin.send(put(datasource, "GRANTED", List.of(viewer), 2)), "userIds[0] INVALID_VALUE");
    }

    @Test
    void refusedSavesNameTheUsersAndChangeNothing() throws Exception {
        long datasource = insertDatasource("GRANTED");
        long kept = insertUser(Role.EDITOR);
        long editor = insertUser(Role.EDITOR);
        long viewer = insertUser(Role.VIEWER);
        long otherAdmin = insertUser(Role.ADMIN);
        insertGrant(datasource, kept, adminId, "admin");
        State before = state(datasource);

        HttpResponse<String> notEditor = admin.send(put(datasource, "ALL_EDITORS",
                List.of(editor, viewer, MISSING, otherAdmin), 0));
        assertFieldErrors(notEditor, "userIds[1] INVALID_VALUE", "userIds[2] NOT_FOUND", "userIds[3] INVALID_VALUE");
        assertThat(JSON.readTree(notEditor.body()).at("/fieldErrors/0/message").asString()).isEqualTo("只能授权给编辑者");
        assertFieldErrors(admin.send(put(datasource, "ALL_EDITORS", List.of(editor, kept, editor, kept), 0)),
                "userIds[2] DUPLICATE", "userIds[3] DUPLICATE");
        // The version comes first.
        HttpResponse<String> stale = admin.send(put(datasource, "ALL_EDITORS", List.of(editor, editor, MISSING), 7));
        assertError(stale, 409, "VERSION_CONFLICT");
        assertThat(JSON.readTree(stale.body()).at("/details/currentVersion").asLong()).isZero();

        assertThat(state(datasource)).isEqualTo(before);
    }

    /** One version for both endpoints. */
    @Test
    void savingTheSettingsOutdatesAnOpenDatasourceForm() throws Exception {
        long datasource = insertDatasource("ALL_EDITORS");
        ok(admin.send(put(datasource, "GRANTED", List.of(), 0)));
        Map<String, Object> form = new LinkedHashMap<>(Map.of("name", uniqueName(), "type", "POSTGRESQL", "host", "db",
                "port", 5432, "database", "shop", "username", "reader", "timezone", "UTC", "version", 0));

        assertError(admin.send(request("/api/datasources/" + datasource).PUT(body(form))), 409, "VERSION_CONFLICT");
        form.put("version", 1);
        assertThat(ok(admin.send(request("/api/datasources/" + datasource).PUT(body(form)))).get("accessMode").asString())
                .isEqualTo("GRANTED");

        assertError(admin.send(put(datasource, "ALL_EDITORS", List.of(), 1)), 409, "VERSION_CONFLICT");
        assertThat(row(datasource)).containsEntry("access_mode", "GRANTED").containsEntry("version", 2L);
    }

    /** The largest list; the audit row names 50 users and counts all. */
    @Test
    void savesUpTo500UsersAndAuditsTheFirst50() throws Exception {
        long datasource = insertDatasource("GRANTED");
        String prefix = uniqueName();
        List<Long> editors = jdbc.sql("""
                INSERT INTO app_user (username, display_name, role, enabled, password_hash, password_changed_at,
                                      created_at, updated_at)
                SELECT ? || '-' || n, 'Many', 'EDITOR', true, 'none', now(), now(), now() FROM generate_series(1, 500) n
                RETURNING id""").param(prefix).query(Long.class).list().stream().sorted().toList();

        HttpResponse<String> added = admin.send(put(datasource, "GRANTED", editors.reversed(), 0));
        assertThat(userIds(ok(added))).hasSize(500);
        assertThat(grants(datasource)).hasSize(500);
        assertListed(auditDetails(added), "added", editors);
        assertThat(auditDetails(added).get("removedCount").asInt()).isZero();

        HttpResponse<String> removed = admin.send(put(datasource, "GRANTED", editors.subList(0, 1), 1));
        assertThat(userIds(ok(removed))).containsExactly(editors.getFirst());
        assertListed(auditDetails(removed), "removed", editors.subList(1, 500));
    }

    private static void assertListed(JsonNode details, String change, List<Long> all) {
        assertThat(details.get(change + "Count").asInt()).isEqualTo(all.size());
        List<Long> listed = new ArrayList<>();
        details.get(change + "Users").forEach(user -> listed.add(user.get("id").asLong()));
        assertThat(listed).isEqualTo(all.subList(0, 50));
    }

    /** CR-005 §3.5: no change without its audit row. */
    @Test
    void failedAuditInsertRollsTheSaveBack(CapturedOutput output) throws Exception {
        long datasource = insertDatasource("ALL_EDITORS");
        insertGrant(datasource, insertUser(Role.EDITOR), adminId, "admin");
        State before = state(datasource);
        jdbc.sql("""
                ALTER TABLE audit_log ADD CONSTRAINT ck_test_reject
                CHECK (action <> 'DATASOURCE_ACCESS_CHANGED') NOT VALID""").update();

        assertError(admin.send(put(datasource, "GRANTED", List.of(insertUser(Role.EDITOR)), 0)), 500, "INTERNAL_ERROR");

        assertThat(state(datasource)).isEqualTo(before);
        assertThat(output.getAll()).doesNotContain("datasource.access_changed");
    }

    // ---- without a grant: detail, tables, columns -----------------------------------------------------

    /** The {@code REQUIRED} endpoints of this module; {@code MISSING_TABLE} is a 404 for whoever may know that. */
    enum Outlet {
        DETAIL(""), TABLES("/tables"), COLUMNS("/columns?schema=sample&table=orders"),
        MISSING_TABLE("/columns?schema=sample&table=nope");

        final String suffix;

        Outlet(String suffix) {
            this.suffix = suffix;
        }

        HttpRequest.Builder request(DatasourceAccessIT test, long datasource) {
            return test.request("/api/datasources/" + datasource + suffix).GET();
        }

        void assertAllowed(HttpResponse<String> response) {
            if (this == MISSING_TABLE) {
                assertNotFound(response, "TABLE");
            } else {
                ok(response);
            }
        }
    }

    /** Every change counts from the next request of the same session on. */
    @ParameterizedTest
    @EnumSource(Outlet.class)
    void editorNeedsAGrant(Outlet outlet, CapturedOutput output) throws Exception {
        long datasource = insertDatasource("GRANTED");
        // A grant for another datasource and somebody else's grant for this one do not help.
        long editorId = insertUser(Role.EDITOR);
        long other = insertUser(Role.EDITOR);
        insertGrant(insertDatasource("GRANTED"), editorId, adminId, "admin");
        insertGrant(datasource, other, adminId, "admin");
        ApiClient editor = loginAs(editorId);
        int auditBefore = auditCount();

        assertNotGranted(editor.send(outlet.request(this, datasource)), datasource);
        assertThat(output.getAll()).containsOnlyOnce("datasource.access_denied datasourceId=" + datasource + " entry=-");
        assertThat(auditCount()).as("refused reads are not audited").isEqualTo(auditBefore);
        outlet.assertAllowed(admin.send(outlet.request(this, datasource)));

        ok(admin.send(put(datasource, "GRANTED", List.of(other, editorId), 0)));
        outlet.assertAllowed(editor.send(outlet.request(this, datasource)));

        ok(admin.send(put(datasource, "GRANTED", List.of(other), 1)));
        assertNotGranted(editor.send(outlet.request(this, datasource)), datasource);

        ok(admin.send(put(datasource, "ALL_EDITORS", List.of(other), 2)));
        outlet.assertAllowed(editor.send(outlet.request(this, datasource)));
    }

    /** Existence is checked first, the same for everybody. */
    @ParameterizedTest
    @EnumSource(Outlet.class)
    void unknownDatasourceIs404ForAnEditorToo(Outlet outlet) throws Exception {
        assertNotFound(loginAs(insertUser(Role.EDITOR)).send(outlet.request(this, MISSING)), "DATASOURCE");
    }

    /** A grant is for EDITORs: it sleeps while the user is a VIEWER. The creator needs one like everybody else. */
    @Test
    void theCurrentRoleDecides() throws Exception {
        long datasource = insertDatasource("GRANTED");
        long userId = insertUser(Role.EDITOR);
        insertGrant(datasource, userId, adminId, "admin");
        jdbc.sql("UPDATE datasource SET owner_id = ? WHERE id = ?").params(userId, datasource).update();
        ApiClient user = loginAs(userId);
        ok(user.send(Outlet.DETAIL.request(this, datasource)));

        setRole(userId, Role.VIEWER);
        assertError(user.send(Outlet.DETAIL.request(this, datasource)), 403, "FORBIDDEN");
        setRole(userId, Role.EDITOR);
        ok(user.send(Outlet.DETAIL.request(this, datasource)));

        ok(admin.send(put(datasource, "GRANTED", List.of(), 0)));
        assertNotGranted(user.send(Outlet.DETAIL.request(this, datasource)), datasource);
        setRole(userId, Role.ADMIN);
        ok(user.send(Outlet.DETAIL.request(this, datasource)));
    }

    // ---- without a grant: the list ----------------------------------------------------------------------

    @Test
    void listAndTotalLeaveOutWhatAnEditorMayNotUse() throws Exception {
        String prefix = uniqueName();
        long open = insertDatasource(prefix + "-a", "ALL_EDITORS");
        long hidden = insertDatasource(prefix + "-b", "GRANTED");
        long granted = insertDatasource(prefix + "-c", "GRANTED");
        long editorId = insertUser(Role.EDITOR);
        insertGrant(granted, editorId, adminId, "admin");
        ApiClient editor = loginAs(editorId);

        assertPage(list(admin, prefix, ""), 3, open, hidden, granted);
        assertPage(list(editor, prefix, ""), 2, open, granted);
        // A page after the last one still has the total of the visible ones.
        assertPage(list(editor, prefix, "&size=1"), 2, open);
        assertPage(list(editor, prefix, "&size=1&page=2"), 2, granted);
        assertPage(list(editor, prefix, "&size=1&page=3"), 2);
        assertPage(list(editor, prefix + "-b", ""), 0);

        ok(admin.send(put(hidden, "GRANTED", List.of(editorId), 0)));
        ok(admin.send(put(granted, "GRANTED", List.of(), 0)));
        assertPage(list(editor, prefix, ""), 2, open, hidden);

        ok(admin.send(put(open, "GRANTED", List.of(), 0)));
        ok(admin.send(put(hidden, "GRANTED", List.of(), 1)));
        assertPage(list(editor, prefix, ""), 0);
        assertPage(list(admin, prefix, ""), 3, open, hidden, granted);
    }

    /** Nothing usable at all, without a search: an empty page, not everything. */
    @Test
    void listIsEmptyWithoutAnyUsableDatasource() throws Exception {
        insertDatasource("GRANTED");
        List<Long> open = jdbc.sql("UPDATE datasource SET access_mode = 'GRANTED' WHERE access_mode = 'ALL_EDITORS' RETURNING id")
                .query(Long.class).list();
        try {
            assertPage(ok(loginAs(insertUser(Role.EDITOR)).send(request("/api/datasources").GET())), 0);
        } finally {
            if (!open.isEmpty()) {
                jdbc.sql("UPDATE datasource SET access_mode = 'ALL_EDITORS' WHERE id IN (:ids)").param("ids", open).update();
            }
        }
    }

    @Test
    void listFiltersByAccessMode() throws Exception {
        String prefix = uniqueName();
        long open = insertDatasource(prefix + "-a", "ALL_EDITORS");
        long hidden = insertDatasource(prefix + "-b", "GRANTED");
        long granted = insertDatasource(prefix + "-c", "GRANTED");
        long editorId = insertUser(Role.EDITOR);
        insertGrant(granted, editorId, adminId, "admin");
        ApiClient editor = loginAs(editorId);

        assertPage(list(admin, prefix, "&accessMode=ALL_EDITORS"), 1, open);
        assertPage(list(admin, prefix, "&accessMode=GRANTED"), 2, hidden, granted);
        // The filter never shows an EDITOR more.
        assertPage(list(editor, prefix, "&accessMode=ALL_EDITORS"), 1, open);
        assertPage(list(editor, prefix, "&accessMode=GRANTED"), 1, granted);
        assertError(admin.send(request("/api/datasources?accessMode=NOPE").GET()), 400, "BAD_REQUEST");
    }

    // ---- without a grant: what stays ADMIN only -------------------------------------------------------------

    /** CR-007 §4: sync, connection test and changes stay {@code ADMIN_ONLY}, also for an EDITOR with a grant. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aGrantIsNoRightToManageTheDatasource(boolean withGrant) throws Exception {
        long datasource = insertDatasource("GRANTED");
        long editorId = insertUser(Role.EDITOR);
        if (withGrant) {
            insertGrant(datasource, editorId, adminId, "admin");
        }
        State before = state(datasource);
        ApiClient editor = loginAs(editorId);
        Map<String, Object> form = new LinkedHashMap<>(Map.of("name", uniqueName(), "type", "POSTGRESQL", "host", "db",
                "port", 5432, "database", "shop", "username", "reader", "timezone", "UTC", "version", 0));
        Map<String, Object> test = new LinkedHashMap<>(form);
        test.keySet().retainAll(List.of("type", "host", "port", "database", "username"));
        test.put("datasourceId", datasource);
        String path = "/api/datasources/" + datasource;

        for (HttpRequest.Builder request : Stream.of(request(path).PUT(body(form)), request(path).DELETE(),
                request(path + "/sync").POST(HttpRequest.BodyPublishers.noBody()),
                request("/api/datasources/connection-test").POST(body(test))).toList()) {
            assertError(editor.send(request), 403, "FORBIDDEN");
        }

        assertThat(state(datasource)).isEqualTo(before);
        assertThat(jdbc.sql("SELECT run_id FROM datasource_sync WHERE datasource_id = ?").param(datasource)
                .query(Long.class).single()).isOne();
    }

    // ---- helpers -----------------------------------------------------------------------------------------------

    /** Everything a refused save must not change. */
    private record State(Map<String, Object> datasource, List<Map<String, Object>> grants, int auditRows) {
    }

    private State state(long datasource) {
        return new State(row(datasource), grants(datasource), auditCount());
    }

    private static String uniqueName() {
        return "access-" + SEQUENCE.incrementAndGet();
    }

    private long insertUser(Role role) {
        return insertUser(uniqueName(), role, true);
    }

    private long insertUser(String username, Role role, boolean enabled) {
        return jdbc.sql("""
                INSERT INTO app_user (username, display_name, role, enabled, password_hash, password_changed_at,
                                      created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, now(), now(), now()) RETURNING id""")
                .params(username, "名字 " + username, role.name(), enabled, passwords.encode(PASSWORD))
                .query(Long.class).single();
    }

    private void setRole(long userId, Role role) {
        jdbc.sql("UPDATE app_user SET role = ? WHERE id = ?").params(role.name(), userId).update();
    }

    private long insertDatasource(String accessMode) {
        return insertDatasource(uniqueName(), accessMode);
    }

    /** Version 0, synced once: one table {@code sample.orders} with one column. */
    private long insertDatasource(String name, String accessMode) {
        long id = jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext,
                                        privilege_level, privilege_checked_at, access_mode, owner_id, created_at,
                                        updated_at)
                VALUES (?, 'POSTGRESQL', 'db', 5432, 'shop', 'reader', 'v1:x', 'READ_ONLY', now(), ?, ?, now(), now())
                RETURNING id""").params(name, accessMode, adminId).query(Long.class).single();
        jdbc.sql("""
                INSERT INTO datasource_sync (datasource_id, run_id, status, started_at, finished_at, last_succeeded_at,
                                             table_count, column_count, truncated)
                VALUES (?, 1, 'SUCCEEDED', now(), now(), now(), 1, 1, false)""").param(id).update();
        long table = jdbc.sql("""
                INSERT INTO source_table (datasource_id, schema_name, table_name, table_type)
                VALUES (?, 'sample', 'orders', 'TABLE') RETURNING id""").param(id).query(Long.class).single();
        jdbc.sql("""
                INSERT INTO source_column (table_id, column_name, ordinal_position, db_type, data_type, tz_aware, nullable)
                VALUES (?, 'id', 1, 'bigint', 'INTEGER', false, false)""").param(table).update();
        return id;
    }

    private void insertGrant(long datasource, long user, long grantedById, String grantedByName) {
        jdbc.sql("INSERT INTO datasource_grant VALUES (?, ?, ?, ?, '2026-01-02T03:04:05.123456Z')")
                .params(datasource, user, grantedById, grantedByName).update();
    }

    private Map<String, Object> row(long datasource) {
        return jdbc.sql("SELECT * FROM datasource WHERE id = ?").param(datasource).query().singleRow();
    }

    private List<Map<String, Object>> grants(long datasource) {
        return jdbc.sql("SELECT * FROM datasource_grant WHERE datasource_id = ? ORDER BY user_id").param(datasource)
                .query().listOfRows();
    }

    private Map<String, Object> user(long id) {
        return Map.of("id", id, "username",
                jdbc.sql("SELECT username FROM app_user WHERE id = ?").param(id).query(String.class).single());
    }

    private int auditCount() {
        return jdbc.sql("SELECT count(*) FROM audit_log WHERE action NOT LIKE 'LOG%'").query(Integer.class).single();
    }

    /** The only audit row of the request. */
    private Map<String, Object> auditRow(HttpResponse<String> response) {
        return jdbc.sql("SELECT * FROM audit_log WHERE request_id = ?")
                .param(response.headers().firstValue("X-Request-Id").orElseThrow()).query().singleRow();
    }

    private JsonNode auditDetails(HttpResponse<String> response) {
        return JSON.readTree(auditRow(response).get("details").toString());
    }

    /** Through text, so numbers have the same node types as in {@link #auditDetails}. */
    private static JsonNode json(Map<String, Object> value) {
        return JSON.readTree(JSON.writeValueAsString(value));
    }

    private ApiClient loginAs(long userId) throws Exception {
        return login(user(userId).get("username").toString(), PASSWORD);
    }

    /** Each login comes from its own client IP (rate limit). */
    private ApiClient login(String username, String password) throws Exception {
        ApiClient client = new ApiClient(port).withCsrf();
        int n = SEQUENCE.incrementAndGet();
        ok(client.send(request("/api/auth/login").header("X-Forwarded-For", "198.18." + n / 250 + "." + (n % 250 + 1))
                .POST(body(Map.of("username", username, "password", password)))));
        return client.withCsrf();
    }

    private HttpRequest.Builder request(String path) {
        return new ApiClient(port).request(path).header("Content-Type", "application/json");
    }

    private static HttpRequest.BodyPublisher body(Map<String, ?> body) {
        return HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body));
    }

    private HttpRequest.Builder get(long datasource) {
        return request("/api/datasources/" + datasource + "/access").GET();
    }

    private HttpRequest.Builder put(long datasource, String accessMode, List<Long> userIds, long version) {
        return request("/api/datasources/" + datasource + "/access")
                .PUT(body(Map.of("accessMode", accessMode, "userIds", userIds, "version", version)));
    }

    private JsonNode list(ApiClient client, String q, String parameters) throws Exception {
        return ok(client.send(request("/api/datasources?sort=name,asc&q=" + q + parameters).GET()));
    }

    private static void assertPage(JsonNode page, long total, Long... ids) {
        List<Long> items = new ArrayList<>();
        page.get("items").forEach(item -> items.add(item.get("id").asLong()));
        assertThat(items).containsExactly(ids);
        assertThat(page.get("total").asLong()).isEqualTo(total);
    }

    private static List<Long> userIds(JsonNode settings) {
        List<Long> ids = new ArrayList<>();
        settings.get("grants").forEach(grant -> ids.add(grant.get("userId").asLong()));
        return ids;
    }

    private static JsonNode ok(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private static void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(JSON.readTree(response.body()).get("code").asString()).isEqualTo(code);
    }

    private static void assertNotFound(HttpResponse<String> response, String resourceType) {
        assertError(response, 404, "NOT_FOUND");
        assertThat(JSON.readTree(response.body()).at("/details/resourceType").asString()).isEqualTo(resourceType);
    }

    /** The fixed message and nothing about the datasource. */
    private void assertNotGranted(HttpResponse<String> response, long datasource) {
        assertError(response, 403, "DATASOURCE_NOT_GRANTED");
        JsonNode body = JSON.readTree(response.body());
        assertThat(body.get("message").asString()).isEqualTo(NOT_GRANTED_MESSAGE);
        assertThat(body.has("details")).isFalse();
        assertThat(response.body()).doesNotContain(row(datasource).get("name").toString(), "orders");
    }

    private static void assertFieldErrors(HttpResponse<String> response, String... expected) {
        assertError(response, 400, "VALIDATION_FAILED");
        List<String> errors = new ArrayList<>();
        JSON.readTree(response.body()).get("fieldErrors")
                .forEach(error -> errors.add(error.get("field").asString() + " " + error.get("code").asString()));
        assertThat(errors).containsExactly(expected);
    }
}
