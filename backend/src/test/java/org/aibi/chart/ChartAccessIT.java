package org.aibi.chart;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.TestcontainersConfig;
import org.aibi.chart.api.ChartDirectory;
import org.aibi.common.security.Role;
import org.aibi.datasource.metadata.MetadataSyncExecutor;
import org.aibi.support.ApiClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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
 * What an EDITOR without a grant for the datasource may do with charts, over real HTTP (PRD US-95, CR-007 §4, 架构
 * §2.14): not save them, but still see all of them and delete their own. Also the ADMIN-only {@code datasourceId} filter
 * and what {@link ChartDirectory} answers for it. Datasources and datasets are written past the services, nothing here
 * connects to a datasource. Previews, chart data and "view SQL" are decided by the query module and tested there.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension.class)
@Import(TestcontainersConfig.class)
class ChartAccessIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    /**
     * Of every name written here. Other tests on the same database search by "contains" ({@code q}), so it must not
     * contain what they search for, nor be part of their names.
     */
    private static final String PREFIX = "t488-";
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
    ChartDirectory directory;

    /** Same field name as in {@code DatasetAccessIT}, so that both share one application context. */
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

    // ---- create and update ------------------------------------------------------------------------------

    /**
     * The {@code REQUIRED} endpoints that write charts, and what whoever may use the datasource gets: also answers that
     * come after the grant in the order of checks (openapi), which must not show without one.
     */
    enum Outlet {
        CREATE(201, null),
        CREATE_UNKNOWN_FIELD(422, "CHART_SPEC_INVALID"),
        UPDATE(200, null),
        RENAME(200, null),
        UPDATE_STALE(409, "VERSION_CONFLICT"),
        UPDATE_UNREADABLE_SPEC(422, "CHART_SPEC_INVALID"),
        UPDATE_UNKNOWN_FIELD(422, "CHART_SPEC_INVALID");

        final int status;
        final String code;

        Outlet(int status, String code) {
            this.status = status;
            this.code = code;
        }

        boolean creates() {
            return name().startsWith("CREATE");
        }

        HttpRequest.Builder request(ChartAccessIT test, long dataset, long chart) {
            return switch (this) {
                case CREATE -> test.create(test.spec(dataset, "MAX"));
                case CREATE_UNKNOWN_FIELD -> test.create(spec(dataset, MISSING, "MAX"));
                case UPDATE -> test.update(chart, "changed", test.spec(dataset, "MAX"), 0);
                case RENAME -> test.update(chart, "changed", test.spec(dataset, "SUM"), 0);
                case UPDATE_STALE -> test.update(chart, "changed", test.spec(dataset, "MAX"), 7);
                case UPDATE_UNREADABLE_SPEC -> test.update(chart, "changed", Map.of("specVersion", 99), 0);
                case UPDATE_UNKNOWN_FIELD -> test.update(chart, "changed", spec(dataset, MISSING, "MAX"), 0);
            };
        }
    }

    /** Their own chart. Every change counts from the next request of the same session on. */
    @ParameterizedTest
    @EnumSource(Outlet.class)
    void editorNeedsAGrantEvenForTheirOwn(Outlet outlet, CapturedOutput output) throws Exception {
        long datasource = insertDatasource("GRANTED");
        long editorId = insertUser(Role.EDITOR);
        long dataset = insertDataset("TABLE", datasource);
        long chart = insertChart(uniqueName(), dataset, editorId);
        // A grant for another datasource and somebody else's grant for this one do not help.
        insertGrant(insertDatasource("GRANTED"), editorId);
        insertGrant(datasource, insertUser(Role.EDITOR));
        ApiClient editor = loginAs(editorId);

        assertNotGranted(editor, outlet.request(this, dataset, chart));
        assertThat(output.getAll()).containsOnlyOnce("datasource.access_denied datasourceId=" + datasource + " entry=-");

        insertGrant(datasource, editorId);
        assertAnswer(outlet, editor.send(outlet.request(this, dataset, chart)));

        jdbc.sql("DELETE FROM datasource_grant WHERE datasource_id = ? AND user_id = ?").params(datasource, editorId)
                .update();
        chart = insertChart(uniqueName(), dataset, editorId);
        assertNotGranted(editor, outlet.request(this, dataset, chart));

        jdbc.sql("UPDATE datasource SET access_mode = 'ALL_EDITORS' WHERE id = ?").param(datasource).update();
        assertAnswer(outlet, editor.send(outlet.request(this, dataset, chart)));
    }

    @ParameterizedTest
    @EnumSource(Outlet.class)
    void adminNeedsNoGrant(Outlet outlet) throws Exception {
        long dataset = insertDataset("TABLE", insertDatasource("GRANTED"));
        long chart = insertChart(uniqueName(), dataset, insertUser(Role.EDITOR));

        assertAnswer(outlet, admin.send(outlet.request(this, dataset, chart)));
    }

    /** Refused by role as before: neither a grant nor owning the chart changes that. */
    @ParameterizedTest
    @EnumSource(Outlet.class)
    void viewerStaysForbidden(Outlet outlet) throws Exception {
        long viewerId = insertUser(Role.VIEWER);
        ApiClient viewer = loginAs(viewerId);
        for (String accessMode : List.of("GRANTED", "ALL_EDITORS")) {
            long datasource = insertDatasource(accessMode);
            long dataset = insertDataset("TABLE", datasource);
            long chart = insertChart(uniqueName(), dataset, viewerId);
            assertRefused(viewer, outlet.request(this, dataset, chart), "FORBIDDEN");
            insertGrant(datasource, viewerId);
            assertRefused(viewer, outlet.request(this, dataset, chart), "FORBIDDEN");
        }
    }

    /** A grant does not replace the owner rule, which is checked first; creating on others' datasets needs only the grant. */
    @ParameterizedTest
    @EnumSource(Outlet.class)
    void aGrantIsNoRightToChangeSomebodyElsesChart(Outlet outlet) throws Exception {
        long datasource = insertDatasource("GRANTED");
        long dataset = insertDataset("TABLE", datasource);
        long chart = insertChart(uniqueName(), dataset, insertUser(Role.EDITOR));
        long editorId = insertUser(Role.EDITOR);
        ApiClient editor = loginAs(editorId);

        if (outlet.creates()) {
            assertNotGranted(editor, outlet.request(this, dataset, chart));
            insertGrant(datasource, editorId);
            assertAnswer(outlet, editor.send(outlet.request(this, dataset, chart)));
        } else {
            assertRefused(editor, outlet.request(this, dataset, chart), "FORBIDDEN");
            insertGrant(datasource, editorId);
            assertRefused(editor, outlet.request(this, dataset, chart), "FORBIDDEN");
        }
    }

    /** Both datasets count when a chart is moved to another one, whichever of the two is refused. */
    @ParameterizedTest
    @CsvSource({"TABLE, SQL", "SQL, TABLE"})
    void movingAChartNeedsBothDatasets(String oldKind, String newKind, CapturedOutput output) throws Exception {
        long oldSource = insertDatasource("GRANTED");
        long newSource = insertDatasource("GRANTED");
        long oldDataset = insertDataset(oldKind, oldSource);
        long newDataset = insertDataset(newKind, newSource);
        long editorId = insertUser(Role.EDITOR);
        long chart = insertChart(uniqueName(), oldDataset, editorId);
        ApiClient editor = loginAs(editorId);
        HttpRequest.Builder move = update(chart, "moved", spec(newDataset, "SUM"), 0);
        HttpRequest.Builder staleMove = update(chart, "moved", spec(newDataset, "SUM"), 7);
        String denied = "datasource.access_denied datasourceId=";

        assertNotGranted(editor, move);

        // Only the new one: also the stale version is not told.
        insertGrant(newSource, editorId);
        assertNotGranted(editor, move);
        assertNotGranted(editor, staleMove);
        assertThat(output.getAll()).contains(denied + oldSource + " ").doesNotContain(denied + newSource + " ");

        // Only the old one: the version comes before the dataset in the spec, its fields after it.
        jdbc.sql("DELETE FROM datasource_grant WHERE user_id = ?").param(editorId).update();
        insertGrant(oldSource, editorId);
        assertNotGranted(editor, move);
        assertNotGranted(editor, update(chart, "moved", spec(newDataset, MISSING, "SUM"), 0));
        assertThat(output.getAll()).contains(denied + newSource + " ");
        assertRefused(editor, staleMove, 409, "VERSION_CONFLICT");

        insertGrant(newSource, editorId);
        JsonNode moved = json(editor.send(move), 200);
        assertThat(moved.get("datasetId").asLong()).isEqualTo(newDataset);
        assertThat(moved.get("version").asLong()).isEqualTo(1);
    }

    /** What is wrong before any datasource is known reads the same with and without grants. */
    @Test
    void unknownChartsAndDatasetsAreToldWithoutAnyGrant() throws Exception {
        long editorId = insertUser(Role.EDITOR);
        long dataset = insertDataset("TABLE", insertDatasource("GRANTED"));
        long openChart = insertChart(uniqueName(), insertDataset("TABLE", insertDatasource("ALL_EDITORS")), editorId);
        ApiClient editor = loginAs(editorId);

        assertRefused(editor, create(Map.of("specVersion", 99)), 422, "CHART_SPEC_INVALID");
        assertRefused(editor, create(spec(MISSING, MISSING, "SUM")), 422, "CHART_SPEC_INVALID");
        assertRefused(editor, update(openChart, "x", spec(MISSING, MISSING, "SUM"), 0), 422, "CHART_SPEC_INVALID");
        assertRefused(editor, update(MISSING, "x", spec(dataset, "SUM"), 0), 404, "NOT_FOUND");
    }

    // ---- not affected: list, detail, delete -------------------------------------------------------------

    @Test
    void listAndDetailShowEveryoneTheSameWithoutAGrant() throws Exception {
        String prefix = uniqueName();
        long editorId = insertUser(Role.EDITOR);
        long dataset = insertDataset("TABLE", insertDatasource("GRANTED"));
        long own = insertChart(prefix + "-a", dataset, editorId);
        long other = insertChart(prefix + "-b", dataset, adminId);
        JsonNode list = list(admin, prefix, "");
        assertPage(list, 2, own, other);

        for (ApiClient client : List.of(loginAs(editorId), loginAs(insertUser(Role.VIEWER)))) {
            assertThat(list(client, prefix, "")).isEqualTo(list);
            assertPage(list(client, prefix, "&datasetId=" + dataset), 2, own, other);
            for (long chart : List.of(own, other)) {
                JsonNode detail = json(client.send(request("/api/charts/" + chart).GET()), 200);
                assertThat(detail).isEqualTo(json(admin.send(request("/api/charts/" + chart).GET()), 200));
                assertThat(detail.at("/spec/datasetId").asLong()).isEqualTo(dataset);
            }
        }
    }

    /** openapi {@code VisibleUserCount}. Whoever else is on the list reads the visibility without the number. */
    @Test
    void onlyWhoeverMayChangeAChartIsToldHowManyUsersSeeIt() throws Exception {
        String prefix = uniqueName();
        long ownerId = insertUser(Role.EDITOR);
        long viewerId = insertUser(Role.VIEWER);
        long editorId = insertUser(Role.EDITOR);
        long disabledId = insertUser(Role.VIEWER);
        long promotedId = insertUser(Role.EDITOR);
        List<Long> listed = List.of(disabledId, editorId, promotedId, viewerId);
        long dataset = insertDataset("TABLE", insertDatasource("ALL_EDITORS"));
        ApiClient owner = loginAs(ownerId);
        List<ApiClient> others = List.of(loginAs(editorId), loginAs(viewerId));

        JsonNode created = json(owner.send(request("/api/charts").POST(body(Map.of("name", prefix, "spec",
                spec(dataset, "SUM"), "visibility", "SPECIFIC_USERS")))), 201);
        assertVisibility(created, "ALL_USERS", null);
        long chart = created.get("id").asLong();

        saveVisibility(owner, chart, "SPECIFIC_USERS", List.of(), 0);
        for (Integer count : List.of(0, 4)) {
            if (count > 0) {
                saveVisibility(owner, chart, "SPECIFIC_USERS", listed, 1);
                // Both stay on the list and count.
                jdbc.sql("UPDATE app_user SET enabled = false WHERE id = ?").param(disabledId).update();
                jdbc.sql("UPDATE app_user SET role = 'ADMIN' WHERE id = ?").param(promotedId).update();
            }
            for (ApiClient manager : List.of(owner, admin)) {
                assertVisibility(detail(manager, chart), "SPECIFIC_USERS", count);
                assertVisibility(list(manager, prefix, "").at("/items/0"), "SPECIFIC_USERS", count);
            }
            for (ApiClient other : others) {
                if (count == 0) {
                    assertError(other.send(request("/api/charts/" + chart).GET()), 403, "RESOURCE_NOT_VISIBLE");
                    assertPage(list(other, prefix, ""), 0);
                } else {
                    assertVisibility(detail(other, chart), "SPECIFIC_USERS", null);
                    assertVisibility(list(other, prefix, "").at("/items/0"), "SPECIFIC_USERS", null);
                }
            }
        }

        // Saving neither takes the visibility from the request nor touches the list.
        JsonNode saved = json(owner.send(request("/api/charts/" + chart).PUT(body(Map.of("name", prefix, "spec",
                spec(dataset, "MAX"), "version", 2, "visibility", "ALL_USERS")))), 200);
        assertVisibility(saved, "SPECIFIC_USERS", 4);
        assertThat(detail(owner, chart)).isEqualTo(saved);

        // The list stays, but does not count.
        saveVisibility(owner, chart, "ALL_USERS", listed, 3);
        assertVisibility(detail(owner, chart), "ALL_USERS", null);
        assertVisibility(list(owner, prefix, "").at("/items/0"), "ALL_USERS", null);

        saveVisibility(owner, chart, "SPECIFIC_USERS", listed, 4);
        jdbc.sql("UPDATE app_user SET role = 'VIEWER' WHERE id = ?").param(ownerId).update();
        assertError(owner.send(request("/api/charts/" + chart).GET()), 403, "RESOURCE_NOT_VISIBLE");
        assertPage(list(owner, prefix, ""), 0);
        saveVisibility(admin, chart, "SPECIFIC_USERS", List.of(ownerId), 5);
        assertVisibility(detail(owner, chart), "SPECIFIC_USERS", null);
        assertVisibility(list(owner, prefix, "").at("/items/0"), "SPECIFIC_USERS", null);
    }

    @Test
    void editorsDeleteTheirOwnChartsWithoutAGrantButNoOthers(CapturedOutput output) throws Exception {
        long datasource = insertDatasource("GRANTED");
        long dataset = insertDataset("TABLE", datasource);
        long editorId = insertUser(Role.EDITOR);
        long own = insertChart(uniqueName(), dataset, editorId);
        long other = insertChart(uniqueName(), dataset, adminId);
        ApiClient editor = loginAs(editorId);

        assertThat(editor.send(request("/api/charts/" + own).DELETE()).statusCode()).isEqualTo(204);
        assertThat(jdbc.sql("SELECT count(*) FROM chart WHERE id = ?").param(own).query(Long.class).single()).isZero();
        assertThat(jdbc.sql("SELECT actor_id FROM audit_log WHERE action = 'CHART_DELETED' AND target_id = ?").param(own)
                .query(Long.class).list()).containsExactly(editorId);

        assertRefused(editor, request("/api/charts/" + other).DELETE(), "FORBIDDEN");
        assertThat(output.getAll()).doesNotContain("datasource.access_denied datasourceId=" + datasource + " ");
    }

    // ---- the datasourceId filter -------------------------------------------------------------------------

    @Test
    void adminFiltersTheListAndTotalByDatasource() throws Exception {
        String prefix = uniqueName();
        long datasource = insertDatasource("GRANTED");
        long table = insertDataset("TABLE", datasource);
        long sql = insertDataset("SQL", datasource);
        long elsewhere = insertDataset("TABLE", insertDatasource("ALL_EDITORS"));
        long a = insertChart(prefix + "-a", table, adminId);
        long b = insertChart(prefix + "-b", elsewhere, adminId);
        long c = insertChart(prefix + "-c", sql, insertUser(Role.EDITOR));
        long d = insertChart(prefix + "-d", table, adminId);
        String filter = "&datasourceId=" + datasource;

        assertPage(list(admin, prefix, ""), 4, a, b, c, d);
        assertPage(list(admin, prefix, filter), 3, a, c, d);
        assertPage(list(admin, prefix, filter + "&size=2"), 3, a, c);
        assertPage(list(admin, prefix, filter + "&size=2&page=2"), 3, d);
        // A page after the last one still has the total of the filtered ones.
        assertPage(list(admin, prefix, filter + "&size=2&page=3"), 3);
        // Together with the others: all of them apply.
        assertPage(list(admin, prefix + "-a", filter), 1, a);
        assertPage(list(admin, prefix, filter + "&datasetId=" + sql), 1, c);
        assertPage(list(admin, prefix, filter + "&datasetId=" + elsewhere), 0);
        assertPage(list(admin, prefix, filter + "&chartType=KPI"), 3, a, c, d);
        assertPage(list(admin, prefix, filter + "&chartType=BAR"), 0);
        // The filter alone.
        assertPage(json(admin.send(request("/api/charts?sort=name,asc" + filter).GET()), 200), 3, a, c, d);

        // Nothing on it is an empty list, not an unfiltered one.
        long withoutCharts = insertDatasource("GRANTED");
        insertDataset("TABLE", withoutCharts);
        for (long empty : List.of(withoutCharts, insertDatasource("GRANTED"), MISSING)) {
            assertPage(list(admin, prefix, "&datasourceId=" + empty), 0);
            assertPage(json(admin.send(request("/api/charts?datasourceId=" + empty).GET()), 200), 0);
        }
    }

    /** Whatever they may use, and whether or not it exists; an invalid value is told first (openapi). */
    @ParameterizedTest
    @EnumSource(value = Role.class, names = {"EDITOR", "VIEWER"})
    void onlyAnAdminMayFilterByDatasource(Role role) throws Exception {
        long userId = insertUser(role);
        long granted = insertDatasource("GRANTED");
        insertGrant(granted, userId);
        ApiClient client = loginAs(userId);

        for (long datasource : List.of(granted, insertDatasource("GRANTED"), insertDatasource("ALL_EDITORS"), MISSING)) {
            assertError(client.send(request("/api/charts?datasourceId=" + datasource).GET()), 403, "FORBIDDEN");
        }
        for (ApiClient any : List.of(client, admin)) {
            assertError(any.send(request("/api/charts?datasourceId=0").GET()), 400, "VALIDATION_FAILED");
            assertError(any.send(request("/api/charts?datasourceId=-1").GET()), 400, "VALIDATION_FAILED");
            assertError(any.send(request("/api/charts?datasourceId=abc").GET()), 400, "BAD_REQUEST");
        }
        assertError(new ApiClient(port).send(request("/api/charts?datasourceId=" + granted).GET()), 401,
                "UNAUTHENTICATED");
        json(client.send(request("/api/charts").GET()), 200);
    }

    // ---- ChartDirectory, for dashboard ---------------------------------------------------------------------

    @Test
    void directoryFindsTheChartsOnDatasets() {
        long datasource = insertDatasource("GRANTED");
        long first = insertDataset("TABLE", datasource);
        long second = insertDataset("SQL", datasource);
        long unused = insertDataset("TABLE", datasource);
        long a = insertChart(uniqueName(), first, adminId);
        long b = insertChart(uniqueName(), first, adminId);
        long c = insertChart(uniqueName(), second, adminId);

        assertThat(directory.findIdsByDatasets(List.of(first))).containsExactlyInAnyOrder(a, b);
        assertThat(directory.findIdsByDatasets(Set.of(first, second, unused, MISSING))).containsExactlyInAnyOrder(a, b, c);
        assertThat(directory.findIdsByDatasets(List.of(unused, MISSING))).isEmpty();
        assertThat(directory.findIdsByDatasets(List.of())).isEmpty();
    }

    // ---- helpers -----------------------------------------------------------------------------------------------

    /** Everything a refused request must not change. */
    private record State(List<Map<String, Object>> charts, Set<Map<String, Object>> fieldUsage, int auditRows) {
    }

    private State state() {
        return new State(
                jdbc.sql("SELECT * FROM chart ORDER BY id").query().listOfRows(),
                new HashSet<>(jdbc.sql("SELECT * FROM chart_field_usage").query().listOfRows()),
                jdbc.sql("SELECT count(*) FROM audit_log WHERE action NOT LIKE 'LOG%'").query(Integer.class).single());
    }

    /** 403 with the fixed message and nothing about the datasource, the dataset or the chart; nothing changed. */
    private void assertNotGranted(ApiClient client, HttpRequest.Builder request) throws Exception {
        HttpResponse<String> response = assertRefused(client, request, "DATASOURCE_NOT_GRANTED");
        JsonNode body = JSON.readTree(response.body());
        assertThat(body.get("message").asString()).isEqualTo(NOT_GRANTED_MESSAGE);
        assertThat(body.has("details")).isFalse();
        assertThat(response.body()).doesNotContain(PREFIX);
    }

    private HttpResponse<String> assertRefused(ApiClient client, HttpRequest.Builder request, String code)
            throws Exception {
        return assertRefused(client, request, 403, code);
    }

    private HttpResponse<String> assertRefused(ApiClient client, HttpRequest.Builder request, int status, String code)
            throws Exception {
        State before = state();
        HttpResponse<String> response = client.send(request);
        assertError(response, status, code);
        assertThat(state()).isEqualTo(before);
        return response;
    }

    private static void assertAnswer(Outlet outlet, HttpResponse<String> response) {
        if (outlet.code == null) {
            json(response, outlet.status);
        } else {
            assertError(response, outlet.status, outlet.code);
        }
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

    private long insertDatasource(String accessMode) {
        return jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext,
                                        privilege_level, privilege_checked_at, access_mode, owner_id, created_at,
                                        updated_at)
                VALUES (?, 'POSTGRESQL', 'db', 5432, 'shop', 'reader', 'v1:x', 'READ_ONLY', now(), ?, ?, now(), now())
                RETURNING id""").params(uniqueName(), accessMode, adminId).query(Long.class).single();
    }

    private void insertGrant(long datasource, long user) {
        jdbc.sql("INSERT INTO datasource_grant VALUES (?, ?, ?, 'admin', now())").params(datasource, user, adminId)
                .update();
    }

    /** Owned by the ADMIN, with one field to aggregate. */
    private long insertDataset(String kind, long datasource) {
        boolean table = kind.equals("TABLE");
        long id = jdbc.sql("""
                INSERT INTO dataset (name, kind, datasource_id, source_schema, source_table, sql_text, owner_id,
                                     created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, now(), now()) RETURNING id""")
                .params(uniqueName(), kind, datasource, table ? "sample" : null, table ? "orders" : null,
                        table ? null : "SELECT 1 AS n", adminId).query(Long.class).single();
        jdbc.sql("""
                INSERT INTO dataset_field (dataset_id, column_name, ordinal, db_type, data_type, tz_aware, display_name,
                                           role, default_aggregation, hidden)
                VALUES (?, 'n', 1, 'bigint', 'INTEGER', false, 'n', 'MEASURE', 'SUM', false)""").param(id).update();
        return id;
    }

    /** A KPI of the dataset's field, version 0, as saving it would write it. */
    private long insertChart(String name, long dataset, long ownerId) {
        long id = jdbc.sql("""
                INSERT INTO chart (name, chart_type, dataset_id, spec_version, spec, owner_id, created_at, updated_at)
                VALUES (?, 'KPI', ?, 1, ?::jsonb, ?, now(), now()) RETURNING id""")
                .params(name, dataset, JSON.writeValueAsString(spec(dataset, "SUM")), ownerId)
                .query(Long.class).single();
        jdbc.sql("INSERT INTO chart_field_usage (chart_id, field_id) VALUES (?, ?)").params(id, field(dataset)).update();
        return id;
    }

    private void saveVisibility(ApiClient client, long chart, String visibility, List<Long> userIds, long version)
            throws Exception {
        json(client.send(request("/api/charts/" + chart + "/visibility").PUT(body(Map.of("visibility", visibility,
                "userIds", userIds, "version", version)))), 200);
    }

    /** @param count {@code null}: not in the JSON at all */
    private static void assertVisibility(JsonNode chart, String visibility, Integer count) {
        assertThat(chart.get("visibility").asString()).isEqualTo(visibility);
        assertThat(chart.has("visibleUserCount")).isEqualTo(count != null);
        if (count != null) {
            assertThat(chart.get("visibleUserCount").asInt()).isEqualTo(count);
        }
    }

    private JsonNode detail(ApiClient client, long chart) throws Exception {
        return json(client.send(request("/api/charts/" + chart).GET()), 200);
    }

    private long field(long dataset) {
        return jdbc.sql("SELECT id FROM dataset_field WHERE dataset_id = ?").param(dataset).query(Long.class).single();
    }

    private Map<String, Object> spec(long dataset, String aggregation) {
        return spec(dataset, field(dataset), aggregation);
    }

    private static Map<String, Object> spec(long dataset, long field, String aggregation) {
        return Map.of("specVersion", 1, "chartType", "KPI", "datasetId", dataset, "measures",
                List.of(Map.of("fieldId", field, "aggregation", aggregation)));
    }

    private HttpRequest.Builder create(Map<String, Object> spec) {
        return request("/api/charts").POST(body(Map.of("name", uniqueName(), "spec", spec)));
    }

    private HttpRequest.Builder update(long chart, String name, Map<String, Object> spec, long version) {
        return request("/api/charts/" + chart).PUT(body(Map.of("name", name, "spec", spec, "version", version)));
    }

    private ApiClient loginAs(long userId) throws Exception {
        return login(jdbc.sql("SELECT username FROM app_user WHERE id = ?").param(userId).query(String.class).single(),
                PASSWORD);
    }

    /** Each login comes from its own client IP (rate limit). */
    private ApiClient login(String username, String password) throws Exception {
        ApiClient client = new ApiClient(port).withCsrf();
        int n = SEQUENCE.incrementAndGet();
        json(client.send(request("/api/auth/login").header("X-Forwarded-For", "198.27." + n / 250 + "." + (n % 250 + 1))
                .POST(body(Map.of("username", username, "password", password)))), 200);
        return client.withCsrf();
    }

    private HttpRequest.Builder request(String path) {
        return new ApiClient(port).request(path).header("Content-Type", "application/json");
    }

    private static HttpRequest.BodyPublisher body(Map<String, ?> body) {
        return HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body));
    }

    private JsonNode list(ApiClient client, String q, String parameters) throws Exception {
        return json(client.send(request("/api/charts?sort=name,asc&q=" + q + parameters).GET()), 200);
    }

    private static void assertPage(JsonNode page, long total, Long... ids) {
        List<Long> items = new ArrayList<>();
        page.get("items").forEach(item -> items.add(item.get("id").asLong()));
        assertThat(items).containsExactly(ids);
        assertThat(page.get("total").asLong()).isEqualTo(total);
    }

    private static JsonNode json(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        return JSON.readTree(response.body());
    }

    private static void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(json(response, status).get("code").asString()).isEqualTo(code);
    }
}
