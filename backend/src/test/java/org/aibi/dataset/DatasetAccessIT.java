package org.aibi.dataset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.TestcontainersConfig;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.aibi.dataset.api.DatasetDirectory;
import org.aibi.datasource.metadata.MetadataSyncExecutor;
import org.aibi.support.ApiClient;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What an EDITOR without a grant for the datasource sees of datasets, over real HTTP (PRD US-95, CR-007 §4, 架构 §2.14),
 * and the answers {@link DatasetDirectory} gives other modules. Datasources, tables and most datasets are written past
 * the service, nothing here connects to a datasource. Preview and field values are refused by the query module and
 * tested there.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension.class)
@Import(TestcontainersConfig.class)
class DatasetAccessIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    /**
     * Of every name written here. Other tests on the same database search by "contains" ({@code q}), so it must not
     * contain what they search for, such as {@code access-1}, nor be part of their names.
     */
    private static final String PREFIX = "t487-";
    private static final String PASSWORD = "Pass-word-1";
    private static final long MISSING = 999_999_999L;
    private static final String NOT_GRANTED_MESSAGE = "你没有这个数据源的使用授权，请联系管理员";

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    PasswordEncoder passwords;

    @Autowired
    DatasetDirectory directory;

    /** Same field name as in {@code DatasourceAccessIT}, so that both share one application context. */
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

    // ---- detail, create, update, delete ---------------------------------------------------------------

    /**
     * The {@code REQUIRED} endpoints of this module, and what whoever may use the datasource gets: also answers that come
     * after the grant in the order of checks (PRD §2.5), which must not show without one.
     */
    enum Outlet {
        DETAIL(200, null),
        CREATE(201, null),
        CREATE_UNKNOWN_TABLE(404, "NOT_FOUND"),
        UPDATE(200, null),
        UPDATE_STALE(409, "VERSION_CONFLICT"),
        UPDATE_WITHOUT_ALL_FIELDS(400, "VALIDATION_FAILED"),
        DELETE(204, null),
        DELETE_REFERENCED(409, "RESOURCE_IN_USE");

        final int status;
        final String code;

        Outlet(int status, String code) {
            this.status = status;
            this.code = code;
        }

        boolean checksOwner() {
            return name().startsWith("UPDATE") || name().startsWith("DELETE");
        }

        HttpRequest.Builder request(DatasetAccessIT test, long datasource, long dataset) {
            String path = "/api/datasets/" + dataset;
            return switch (this) {
                case DETAIL -> test.request(path).GET();
                case CREATE -> test.create(datasource, "orders");
                case CREATE_UNKNOWN_TABLE -> test.create(datasource, "nope");
                case UPDATE -> test.request(path).PUT(body(Map.of("name", "changed", "version", 0)));
                case UPDATE_STALE -> test.request(path).PUT(body(Map.of("name", "changed", "version", 7)));
                case UPDATE_WITHOUT_ALL_FIELDS ->
                    test.request(path).PUT(body(Map.of("name", "changed", "version", 0, "fields", List.of())));
                case DELETE, DELETE_REFERENCED -> test.request(path).DELETE();
            };
        }

        void assertAllowed(HttpResponse<String> response) {
            assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
            if (code != null) {
                assertThat(JSON.readTree(response.body()).get("code").asString()).isEqualTo(code);
            }
        }
    }

    /** Their own dataset. Every change counts from the next request of the same session on. */
    @ParameterizedTest
    @EnumSource(Outlet.class)
    void editorNeedsAGrantEvenForTheirOwn(Outlet outlet, CapturedOutput output) throws Exception {
        long datasource = insertDatasource("GRANTED");
        long editorId = insertUser(Role.EDITOR);
        // A grant for another datasource and somebody else's grant for this one do not help.
        insertGrant(insertDatasource("GRANTED"), editorId);
        insertGrant(datasource, insertUser(Role.EDITOR));
        ApiClient editor = loginAs(editorId);

        assertRefused(editor, outlet, datasource, editorId);
        assertThat(output.getAll()).containsOnlyOnce("datasource.access_denied datasourceId=" + datasource + " entry=-");

        insertGrant(datasource, editorId);
        outlet.assertAllowed(send(editor, outlet, datasource, editorId));

        jdbc.sql("DELETE FROM datasource_grant WHERE datasource_id = ? AND user_id = ?").params(datasource, editorId)
                .update();
        assertRefused(editor, outlet, datasource, editorId);

        jdbc.sql("UPDATE datasource SET access_mode = 'ALL_EDITORS' WHERE id = ?").param(datasource).update();
        outlet.assertAllowed(send(editor, outlet, datasource, editorId));
    }

    @ParameterizedTest
    @EnumSource(Outlet.class)
    void adminNeedsNoGrant(Outlet outlet) throws Exception {
        long datasource = insertDatasource("GRANTED");

        outlet.assertAllowed(send(admin, outlet, datasource, insertUser(Role.EDITOR)));
    }

    /** Refused by role as before: neither a grant nor being the creator changes that. */
    @ParameterizedTest
    @EnumSource(Outlet.class)
    void viewerStaysForbidden(Outlet outlet) throws Exception {
        long viewerId = insertUser(Role.VIEWER);
        ApiClient viewer = loginAs(viewerId);
        for (String accessMode : List.of("GRANTED", "ALL_EDITORS")) {
            long datasource = insertDatasource(accessMode);
            assertForbiddenAndUnchanged(viewer, outlet, datasource, viewerId);
            insertGrant(datasource, viewerId);
            assertForbiddenAndUnchanged(viewer, outlet, datasource, viewerId);
        }
        assertError(viewer.send(request("/api/datasets").GET()), 403, "FORBIDDEN");
    }

    /** Somebody else's dataset: a grant does not replace the owner rule, which is checked first. */
    @ParameterizedTest
    @EnumSource(Outlet.class)
    void aGrantIsNoRightToChangeSomebodyElsesDataset(Outlet outlet) throws Exception {
        long datasource = insertDatasource("GRANTED");
        long ownerId = insertUser(Role.EDITOR);
        long editorId = insertUser(Role.EDITOR);
        ApiClient editor = loginAs(editorId);

        if (outlet.checksOwner()) {
            assertForbiddenAndUnchanged(editor, outlet, datasource, ownerId);
            insertGrant(datasource, editorId);
            assertForbiddenAndUnchanged(editor, outlet, datasource, ownerId);
        } else {
            assertRefused(editor, outlet, datasource, ownerId);
            insertGrant(datasource, editorId);
            outlet.assertAllowed(send(editor, outlet, datasource, ownerId));
        }
    }

    /** Existence is checked first, the same for everybody. */
    @ParameterizedTest
    @EnumSource(Outlet.class)
    void unknownIdsAre404ForAnEditorWithoutAnyGrant(Outlet outlet) throws Exception {
        HttpResponse<String> response = loginAs(insertUser(Role.EDITOR)).send(outlet.request(this, MISSING, MISSING));

        assertError(response, 404, "NOT_FOUND");
        assertThat(JSON.readTree(response.body()).at("/details/resourceType").asString())
                .isEqualTo(outlet.name().startsWith("CREATE") ? "DATASOURCE" : "DATASET");
    }

    // ---- the list ---------------------------------------------------------------------------------------

    @Test
    void listAndTotalLeaveOutWhatAnEditorMayNotUse() throws Exception {
        String prefix = uniqueName();
        long editorId = insertUser(Role.EDITOR);
        long open = insertDatasource("ALL_EDITORS");
        long closed = insertDatasource("GRANTED");
        long granted = insertDatasource("GRANTED");
        insertGrant(granted, editorId);
        long a = insertDataset(prefix + "-a", open, adminId);
        long b = insertDataset(prefix + "-b", closed, editorId);
        long c = insertDataset(prefix + "-c", granted, adminId);
        long d = insertSqlDataset(prefix + "-d", closed);
        long e = insertSqlDataset(prefix + "-e", granted);
        ApiClient editor = loginAs(editorId);

        assertPage(list(admin, prefix, ""), 5, a, b, c, d, e);
        assertPage(list(editor, prefix, ""), 3, a, c, e);
        assertPage(list(editor, prefix, "&size=2"), 3, a, c);
        assertPage(list(editor, prefix, "&size=2&page=2"), 3, e);
        // A page after the last one still has the total of the visible ones.
        assertPage(list(editor, prefix, "&size=2&page=3"), 3);
        assertPage(list(editor, prefix + "-b", ""), 0);

        // The filter never shows more, and is no 403.
        assertPage(list(editor, prefix, "&datasourceId=" + granted), 2, c, e);
        assertPage(list(editor, prefix, "&datasourceId=" + closed), 0);
        assertPage(list(admin, prefix, "&datasourceId=" + closed), 2, b, d);

        insertGrant(closed, editorId);
        assertPage(list(editor, prefix, ""), 5, a, b, c, d, e);
        jdbc.sql("DELETE FROM datasource_grant WHERE user_id = ?").param(editorId).update();
        assertPage(list(editor, prefix, ""), 1, a);
    }

    /** Nothing usable at all, without a search: an empty page, not everything. */
    @Test
    void listIsEmptyWithoutAnyUsableDatasource() throws Exception {
        long editorId = insertUser(Role.EDITOR);
        insertDataset(uniqueName(), insertDatasource("GRANTED"), editorId);
        ApiClient editor = loginAs(editorId);
        List<Long> open = jdbc.sql("UPDATE datasource SET access_mode = 'GRANTED' WHERE access_mode = 'ALL_EDITORS' RETURNING id")
                .query(Long.class).list();
        try {
            assertPage(ok(editor.send(request("/api/datasets").GET())), 0);
            assertThat(ok(admin.send(request("/api/datasets").GET())).get("total").asLong()).isPositive();
        } finally {
            if (!open.isEmpty()) {
                jdbc.sql("UPDATE datasource SET access_mode = 'ALL_EDITORS' WHERE id IN (:ids)").param("ids", open).update();
            }
        }
    }

    // ---- DatasetDirectory, for chart and dashboard ----------------------------------------------------------

    @Test
    void directoryAnswersWhoMayUseADataset(CapturedOutput output) {
        long editorId = insertUser(Role.EDITOR);
        long open = insertDatasource("ALL_EDITORS");
        long closed = insertDatasource("GRANTED");
        long granted = insertDatasource("GRANTED");
        insertGrant(granted, editorId);
        long onOpen = insertDataset(uniqueName(), open, adminId);
        long onClosed = insertDataset(uniqueName(), closed, editorId);
        long onGranted = insertDataset(uniqueName(), granted, adminId);
        List<Long> all = List.of(onOpen, onClosed, onGranted, MISSING);
        CurrentUser asAdmin = new CurrentUser(adminId, Role.ADMIN);
        CurrentUser asEditor = new CurrentUser(editorId, Role.EDITOR);
        CurrentUser withoutGrants = new CurrentUser(insertUser(Role.EDITOR), Role.EDITOR);
        CurrentUser asViewer = new CurrentUser(insertUser(Role.VIEWER), Role.VIEWER);

        assertThat(directory.findUsable(asAdmin, all)).containsExactlyInAnyOrder(onOpen, onClosed, onGranted);
        assertThat(directory.findUsable(asEditor, all)).containsExactlyInAnyOrder(onOpen, onGranted);
        assertThat(directory.findUsable(withoutGrants, List.of(onClosed, onGranted))).isEmpty();
        assertThat(directory.findUsable(asViewer, all)).isEmpty();
        assertThat(directory.findUsable(asAdmin, List.of())).isEmpty();
        assertThat(output.getAll()).doesNotContain("datasource.access_denied");

        assertThatCode(() -> directory.requireUsable(asAdmin, onClosed)).doesNotThrowAnyException();
        assertThatCode(() -> directory.requireUsable(asEditor, onOpen)).doesNotThrowAnyException();
        assertThatCode(() -> directory.requireUsable(asEditor, onGranted)).doesNotThrowAnyException();
        assertThat(requireUsableFails(asEditor, onClosed).code()).isEqualTo(ErrorCode.DATASOURCE_NOT_GRANTED);
        assertThat(requireUsableFails(asViewer, onOpen).code()).isEqualTo(ErrorCode.DATASOURCE_NOT_GRANTED);
        for (CurrentUser user : List.of(asAdmin, asEditor)) {
            ApiException missing = requireUsableFails(user, MISSING);
            assertThat(missing.code()).isEqualTo(ErrorCode.NOT_FOUND);
            assertThat(missing.details()).isEqualTo(new NotFoundDetails(NotFoundDetails.ResourceType.DATASET));
        }
    }

    @Test
    void directoryFindsTheDatasetsOnADatasource() {
        long datasource = insertDatasource("GRANTED");
        long table = insertDataset(uniqueName(), datasource, adminId);
        long sql = insertSqlDataset(uniqueName(), datasource);
        insertDataset(uniqueName(), insertDatasource("GRANTED"), adminId);

        assertThat(directory.findIdsByDatasource(datasource)).containsExactlyInAnyOrder(table, sql);
        assertThat(directory.findIdsByDatasource(insertDatasource("GRANTED"))).isEmpty();
        assertThat(directory.findIdsByDatasource(MISSING)).isEmpty();
    }

    private ApiException requireUsableFails(CurrentUser user, long dataset) {
        return catchThrowableOfType(ApiException.class, () -> directory.requireUsable(user, dataset));
    }

    // ---- helpers -----------------------------------------------------------------------------------------------

    /** Everything a refused request must not change. */
    private record State(List<Map<String, Object>> datasets, List<Map<String, Object>> fields, int auditRows) {
    }

    private State state(long datasource) {
        return new State(
                jdbc.sql("SELECT * FROM dataset WHERE datasource_id = ? ORDER BY id").param(datasource).query().listOfRows(),
                jdbc.sql("""
                        SELECT f.* FROM dataset_field f JOIN dataset d ON d.id = f.dataset_id
                         WHERE d.datasource_id = ? ORDER BY f.id""").param(datasource).query().listOfRows(),
                jdbc.sql("SELECT count(*) FROM audit_log WHERE action NOT LIKE 'LOG%'").query(Integer.class).single());
    }

    /** A new dataset for every request, as some of them delete or change it. */
    private long datasetFor(Outlet outlet, long datasource, long ownerId) {
        long dataset = insertDataset(uniqueName(), datasource, ownerId);
        if (outlet == Outlet.DELETE_REFERENCED) {
            jdbc.sql("""
                    INSERT INTO chart (name, chart_type, dataset_id, spec_version, spec, owner_id, created_at, updated_at)
                    VALUES ('Uses it', 'TABLE', ?, 1, '{}', ?, now(), now())""").params(dataset, ownerId).update();
        }
        return dataset;
    }

    private HttpResponse<String> send(ApiClient client, Outlet outlet, long datasource, long ownerId) throws Exception {
        return client.send(outlet.request(this, datasource, datasetFor(outlet, datasource, ownerId)));
    }

    /** 403 with the fixed message and nothing about the datasource or the dataset; nothing changed. */
    private void assertRefused(ApiClient client, Outlet outlet, long datasource, long ownerId) throws Exception {
        long dataset = datasetFor(outlet, datasource, ownerId);
        State before = state(datasource);

        HttpResponse<String> response = client.send(outlet.request(this, datasource, dataset));

        assertError(response, 403, "DATASOURCE_NOT_GRANTED");
        JsonNode body = JSON.readTree(response.body());
        assertThat(body.get("message").asString()).isEqualTo(NOT_GRANTED_MESSAGE);
        assertThat(body.has("details")).isFalse();
        assertThat(response.body()).doesNotContain(PREFIX, "orders");
        assertThat(state(datasource)).isEqualTo(before);
    }

    private void assertForbiddenAndUnchanged(ApiClient client, Outlet outlet, long datasource, long ownerId)
            throws Exception {
        long dataset = datasetFor(outlet, datasource, ownerId);
        State before = state(datasource);

        assertError(client.send(outlet.request(this, datasource, dataset)), 403, "FORBIDDEN");

        assertThat(state(datasource)).isEqualTo(before);
    }

    private static String uniqueName() {
        return PREFIX + SEQUENCE.incrementAndGet();
    }

    private long insertUser(Role role) {
        return jdbc.sql("""
                INSERT INTO app_user (username, display_name, role, enabled, password_hash, password_changed_at,
                                      created_at, updated_at)
                VALUES (?, 'Somebody', ?, true, ?, now(), now(), now()) RETURNING id""")
                .params(uniqueName(), role.name(), passwords.encode(PASSWORD)).query(Long.class).single();
    }

    /** Synced once: one table {@code sample.orders} with one column. */
    private long insertDatasource(String accessMode) {
        long id = jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext,
                                        privilege_level, privilege_checked_at, access_mode, owner_id, created_at,
                                        updated_at)
                VALUES (?, 'POSTGRESQL', 'db', 5432, 'shop', 'reader', 'v1:x', 'READ_ONLY', now(), ?, ?, now(), now())
                RETURNING id""").params(uniqueName(), accessMode, adminId).query(Long.class).single();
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

    private void insertGrant(long datasource, long user) {
        jdbc.sql("INSERT INTO datasource_grant VALUES (?, ?, ?, 'admin', now())").params(datasource, user, adminId)
                .update();
    }

    /** On {@code sample.orders}, version 0, with its one field. */
    private long insertDataset(String name, long datasource, long ownerId) {
        long id = jdbc.sql("""
                INSERT INTO dataset (name, kind, datasource_id, source_schema, source_table, owner_id, created_at,
                                     updated_at)
                VALUES (?, 'TABLE', ?, 'sample', 'orders', ?, now(), now()) RETURNING id""")
                .params(name, datasource, ownerId).query(Long.class).single();
        jdbc.sql("""
                INSERT INTO dataset_field (dataset_id, column_name, ordinal, db_type, data_type, tz_aware, display_name,
                                           role, default_aggregation, hidden)
                VALUES (?, 'id', 1, 'bigint', 'INTEGER', false, 'id', 'MEASURE', 'SUM', false)""").param(id).update();
        return id;
    }

    private long insertSqlDataset(String name, long datasource) {
        return jdbc.sql("""
                INSERT INTO dataset (name, kind, datasource_id, sql_text, owner_id, created_at, updated_at)
                VALUES (?, 'SQL', ?, 'SELECT 1 AS n', ?, now(), now()) RETURNING id""")
                .params(name, datasource, adminId).query(Long.class).single();
    }

    private ApiClient loginAs(long userId) throws Exception {
        return login(jdbc.sql("SELECT username FROM app_user WHERE id = ?").param(userId).query(String.class).single(),
                PASSWORD);
    }

    /** Each login comes from its own client IP (rate limit). */
    private ApiClient login(String username, String password) throws Exception {
        ApiClient client = new ApiClient(port).withCsrf();
        int n = SEQUENCE.incrementAndGet();
        ok(client.send(request("/api/auth/login").header("X-Forwarded-For", "198.19." + n / 250 + "." + (n % 250 + 1))
                .POST(body(Map.of("username", username, "password", password)))));
        return client.withCsrf();
    }

    private HttpRequest.Builder request(String path) {
        return new ApiClient(port).request(path).header("Content-Type", "application/json");
    }

    private HttpRequest.Builder create(long datasource, String table) {
        return request("/api/datasets").POST(body(Map.of("name", uniqueName(), "datasourceId", datasource,
                "schema", "sample", "table", table)));
    }

    private static HttpRequest.BodyPublisher body(Map<String, ?> body) {
        return HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body));
    }

    private JsonNode list(ApiClient client, String q, String parameters) throws Exception {
        return ok(client.send(request("/api/datasets?sort=name,asc&q=" + q + parameters).GET()));
    }

    private static void assertPage(JsonNode page, long total, Long... ids) {
        List<Long> items = new ArrayList<>();
        page.get("items").forEach(item -> items.add(item.get("id").asLong()));
        assertThat(items).containsExactly(ids);
        assertThat(page.get("total").asLong()).isEqualTo(total);
    }

    private static JsonNode ok(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private static void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(JSON.readTree(response.body()).get("code").asString()).isEqualTo(code);
    }
}
