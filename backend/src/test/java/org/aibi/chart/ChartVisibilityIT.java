package org.aibi.chart;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.TestcontainersConfig;
import org.aibi.chart.api.ChartDirectory;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.aibi.datasource.metadata.MetadataSyncService;
import org.aibi.support.ApiClient;
import org.aibi.support.SamplePg;
import org.aibi.support.VisibilityCase;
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

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Charts for specific users over real HTTP (PRD US-98, 按人可见范围设计 §2.2, §5.1, 架构 §2.18.1): who gets what from every
 * endpoint of a saved chart, and that a refusal neither queries, writes nor tells anything. The visibility is written
 * past the services, it has no endpoint yet. The charts run on the sample database, whose datasource every editor may
 * use unless a test closes it.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension.class)
@Import(TestcontainersConfig.class)
class ChartVisibilityIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    /** Of every name written here, and in no answer that refuses. */
    private static final String PREFIX = "t638-";
    private static final String PASSWORD = "Pass-word-1";
    private static final long MISSING = 999_999_999L;

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    PasswordEncoder passwords;

    @Autowired
    CredentialCipher cipher;

    @Autowired
    MetadataSyncService sync;

    @Autowired
    ChartDirectory directory;

    private ApiClient admin;
    private long adminId;
    private long datasource;
    private long dataset;
    private long field;

    @BeforeEach
    void setUp() throws Exception {
        adminId = insertUser(Role.ADMIN);
        admin = login(adminId);
        datasource = jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, access_mode, owner_id, created_at,
                                        updated_at)
                VALUES (?, 'POSTGRESQL', ?, ?, ?, ?, ?, 'UTC', 'READ_ONLY', now(), 'ALL_EDITORS', ?, now(), now())
                RETURNING id""")
                .params(uniqueName(), SamplePg.host(), SamplePg.port(), SamplePg.DATABASE, SamplePg.READER,
                        cipher.encrypt(SamplePg.READER_PASSWORD), adminId)
                .query(Long.class).single();
        sync.sync(datasource);
        JsonNode created = json(admin.send(request("/api/datasets").POST(body(Map.of("name", uniqueName(),
                "datasourceId", datasource, "schema", "sample", "table", "regions")))), 201);
        dataset = created.get("id").asLong();
        field = created.at("/fields/0/id").asLong();
    }

    // ---- the shared cases ------------------------------------------------------------------------------

    /** Rows and total of the list, the directory and the endpoints of one chart all say what {@code canSee} says. */
    @ParameterizedTest
    @EnumSource(Role.class)
    void listDirectoryAndDetailAgreeWithTheSharedCases(Role role) throws Exception {
        long readerId = insertUser(role);
        ApiClient reader = login(readerId);
        CurrentUser user = new CurrentUser(readerId, role);
        long somebodyElse = insertUser(Role.EDITOR);
        String prefix = uniqueName();
        Map<Long, VisibilityCase> charts = new LinkedHashMap<>();
        for (VisibilityCase c : VisibilityCase.of(role)) {
            long chart = insertChart(prefix, c.owner() ? readerId : adminId, c.visibility().name());
            // Always somebody on the list, who must not count for the reader.
            list(chart, somebodyElse);
            if (c.onList()) {
                list(chart, readerId);
            }
            charts.put(chart, c);
        }
        List<Long> visible = charts.keySet().stream().filter(chart -> charts.get(chart).visible()).toList();

        assertPage(page(reader, prefix, ""), visible.size(), visible);
        // The other conditions apply to all alternatives of this one.
        assertPage(page(reader, prefix, "&chartType=KPI&datasetId=" + dataset), visible.size(), visible);
        assertPage(page(reader, prefix, "&chartType=BAR"), 0, List.of());
        assertPage(page(reader, prefix, "&datasetId=" + MISSING), 0, List.of());
        // The total is that of all pages, and only the visible ones fill them.
        assertPage(page(reader, prefix, "&size=2&page=2"), visible.size(), visible.subList(2, 4));

        List<Long> asked = new ArrayList<>(charts.keySet());
        asked.add(MISSING);
        assertThat(directory.findVisibleIds(user, asked)).containsExactlyInAnyOrderElementsOf(visible);
        assertThat(directory.findVisibleIds(user, List.of())).isEmpty();
        assertThat(directory.canSee(user, MISSING)).isFalse();
        for (long chart : charts.keySet()) {
            boolean expected = charts.get(chart).visible();
            assertThat(directory.canSee(user, chart)).as("%s", charts.get(chart)).isEqualTo(expected);
            HttpResponse<String> detail = reader.send(request("/api/charts/" + chart).GET());
            if (expected) {
                assertThat(json(detail, 200).get("id").asLong()).isEqualTo(chart);
            } else {
                assertNotVisible(detail);
            }
        }
    }

    // ---- every endpoint of one chart ---------------------------------------------------------------------

    /** All with the right to use the datasource, except VIEWERs, who cannot have it. */
    enum Reader {
        ADMINISTRATOR(Role.ADMIN, false, false),
        OWNER(Role.EDITOR, true, false),
        OWNER_NOW_VIEWER(Role.VIEWER, true, false),
        LISTED_EDITOR(Role.EDITOR, false, true),
        OTHER_EDITOR(Role.EDITOR, false, false),
        LISTED_VIEWER(Role.VIEWER, false, true),
        OTHER_VIEWER(Role.VIEWER, false, false);

        final Role role;
        final boolean owner;
        final boolean listed;

        Reader(Role role, boolean owner, boolean listed) {
            this.role = role;
            this.owner = owner;
            this.listed = listed;
        }

        boolean sees() {
            return role == Role.ADMIN || listed || (owner && role == Role.EDITOR);
        }
    }

    /** The endpoints of a saved chart, the status of success and the entry that a refusal logs. */
    enum Endpoint {
        DETAIL(200, false, false, "-"),
        UPDATE(200, true, true, "-"),
        DELETE(204, true, true, "-"),
        DATA(200, false, false, "CHART_DATA"),
        EXPORT(200, false, false, "CHART_EXPORT"),
        SQL(200, true, false, "CHART_DATA");

        final int status;
        final boolean notForViewers;
        final boolean ownerOnly;
        final String entry;

        Endpoint(int status, boolean notForViewers, boolean ownerOnly, String entry) {
            this.status = status;
            this.notForViewers = notForViewers;
            this.ownerOnly = ownerOnly;
            this.entry = entry;
        }

        HttpRequest.Builder request(ChartVisibilityIT test, long chart) {
            String path = "/api/charts/" + chart;
            return switch (this) {
                case DETAIL -> test.request(path).GET();
                case UPDATE -> test.update(chart, 0);
                case DELETE -> test.request(path).DELETE();
                case DATA -> test.request(path + "/data").GET();
                case EXPORT -> test.request(path + "/export").POST(HttpRequest.BodyPublishers.noBody());
                case SQL -> test.request(path + "/sql").GET();
            };
        }

        /** The code of the refusal in the order role, visibility, owner; {@code null} for success. */
        String refusal(Reader reader) {
            if (notForViewers && reader.role == Role.VIEWER) {
                return "FORBIDDEN";
            }
            if (!reader.sees()) {
                return "RESOURCE_NOT_VISIBLE";
            }
            return ownerOnly && !reader.owner && reader.role != Role.ADMIN ? "FORBIDDEN" : null;
        }
    }

    @ParameterizedTest
    @EnumSource(Endpoint.class)
    void everyEndpointAnswersOnlyWhoeverMaySeeTheChart(Endpoint endpoint, CapturedOutput output) throws Exception {
        for (Reader reader : Reader.values()) {
            long readerId = insertUser(reader.role);
            ApiClient client = login(readerId);
            long chart = insertChart(uniqueName(), reader.owner ? readerId : adminId, "SPECIFIC_USERS");
            if (reader.listed) {
                list(chart, readerId);
            }
            Map<String, Object> before = row(chart);
            int audited = auditCount();
            int logStart = output.getAll().length();

            HttpResponse<String> response = client.send(endpoint.request(this, chart));

            String log = output.getAll().substring(logStart);
            String denied = "resource.visibility_denied resourceType=CHART resourceId=" + chart + " entry=";
            String refusal = endpoint.refusal(reader);
            if (refusal == null) {
                assertThat(response.statusCode()).as("%s: %s", reader, response.body()).isEqualTo(endpoint.status);
                assertThat(log).doesNotContain(denied);
                // What the refusals below must not leave.
                assertThat(log.contains(" chartId=" + chart + " ")).as("%s: %s", reader, log)
                        .isEqualTo(!endpoint.entry.equals("-"));
                assertThat(auditCount() - audited).isEqualTo(endpoint == Endpoint.EXPORT || endpoint.ownerOnly ? 1 : 0);
                continue;
            }
            if (refusal.equals("RESOURCE_NOT_VISIBLE")) {
                assertNotVisible(response);
                assertThat(log).containsOnlyOnce(denied + endpoint.entry + "\"").doesNotContain(before.get("name")
                        .toString());
            } else {
                assertThat(json(response, 403).get("code").asString()).as("%s", reader).isEqualTo(refusal);
                assertThat(response.body()).doesNotContain(PREFIX);
                assertThat(log).doesNotContain(denied);
            }
            assertThat(log).as("no query and no SQL").doesNotContain(" chartId=" + chart + " ");
            assertThat(auditCount()).as("no audit row for %s", reader).isEqualTo(audited);
            assertThat(row(chart)).isEqualTo(before);
        }
    }

    /** Role, existence, visibility, owner, grant, version (按人可见范围设计 §5). */
    @Test
    void visibilityIsCheckedAfterExistenceAndBeforeOwnerGrantAndVersion() throws Exception {
        long editorId = insertUser(Role.EDITOR);
        ApiClient editor = login(editorId);
        long chart = insertChart(uniqueName(), adminId, "SPECIFIC_USERS");
        jdbc.sql("UPDATE datasource SET access_mode = 'GRANTED' WHERE id = ?").param(datasource).update();

        for (Endpoint endpoint : Endpoint.values()) {
            assertThat(json(editor.send(endpoint.request(this, MISSING)), 404).get("code").asString())
                    .isEqualTo("NOT_FOUND");
        }
        assertNotVisible(editor.send(update(chart, 7)));
        assertNotVisible(editor.send(Endpoint.SQL.request(this, chart)));

        list(chart, editorId);
        assertError(editor.send(update(chart, 7)), 403, "FORBIDDEN");
        assertError(editor.send(Endpoint.SQL.request(this, chart)), 403, "DATASOURCE_NOT_GRANTED");
        // Seeing the chart is enough for its result.
        json(editor.send(Endpoint.DATA.request(this, chart)), 200);

        jdbc.sql("UPDATE chart SET owner_id = ? WHERE id = ?").params(editorId, chart).update();
        assertError(editor.send(update(chart, 7)), 403, "DATASOURCE_NOT_GRANTED");
        jdbc.sql("UPDATE datasource SET access_mode = 'ALL_EDITORS' WHERE id = ?").param(datasource).update();
        assertError(editor.send(update(chart, 7)), 409, "VERSION_CONFLICT");
    }

    /** In the same session, nothing is cached. */
    @Test
    void everyChangeCountsFromTheNextRequestOn() throws Exception {
        long ownerId = insertUser(Role.EDITOR);
        long readerId = insertUser(Role.VIEWER);
        ApiClient owner = login(ownerId);
        ApiClient reader = login(readerId);
        String prefix = uniqueName();
        long chart = insertChart(prefix, ownerId, "ALL_USERS");
        assertSees(reader, prefix, chart, true);

        jdbc.sql("UPDATE chart SET visibility = 'SPECIFIC_USERS' WHERE id = ?").param(chart).update();
        assertSees(reader, prefix, chart, false);
        list(chart, readerId);
        assertSees(reader, prefix, chart, true);
        jdbc.sql("DELETE FROM chart_visibility_user WHERE chart_id = ?").param(chart).update();
        assertSees(reader, prefix, chart, false);

        assertSees(owner, prefix, chart, true);
        setRole(ownerId, Role.VIEWER);
        assertSees(owner, prefix, chart, false);
        setRole(ownerId, Role.EDITOR);
        assertSees(owner, prefix, chart, true);

        setRole(readerId, Role.ADMIN);
        assertSees(reader, prefix, chart, true);
        setRole(readerId, Role.EDITOR);
        assertSees(reader, prefix, chart, false);
        jdbc.sql("UPDATE chart SET visibility = 'ALL_USERS' WHERE id = ?").param(chart).update();
        assertSees(reader, prefix, chart, true);
    }

    // ---- writes ------------------------------------------------------------------------------------------

    @Test
    void savingTheContentKeepsTheVisibilityAndItsList() throws Exception {
        long ownerId = insertUser(Role.EDITOR);
        long readerId = insertUser(Role.VIEWER);
        ApiClient owner = login(ownerId);
        ApiClient reader = login(readerId);
        ApiClient other = login(insertUser(Role.VIEWER));
        for (String visibility : List.of("SPECIFIC_USERS", "ALL_USERS")) {
            long chart = insertChart(uniqueName(), ownerId, visibility);
            list(chart, readerId);
            List<Map<String, Object>> listed = visibleUsers(chart);

            JsonNode saved = json(owner.send(request("/api/charts/" + chart).PUT(body(Map.of("name", "renamed", "spec",
                    spec(), "version", 0, "visibility", visibility.equals("ALL_USERS") ? "SPECIFIC_USERS" : "ALL_USERS",
                    "userIds", List.of())))), 200);

            assertThat(saved.get("visibility").asString()).isEqualTo(visibility);
            assertThat(row(chart)).containsEntry("name", "renamed").containsEntry("visibility", visibility);
            assertThat(visibleUsers(chart)).isEqualTo(listed);
            assertThat(json(reader.send(request("/api/charts/" + chart).GET()), 200).get("name").asString())
                    .isEqualTo("renamed");
            HttpResponse<String> others = other.send(request("/api/charts/" + chart).GET());
            if (visibility.equals("ALL_USERS")) {
                json(others, 200);
            } else {
                assertNotVisible(others);
            }
        }
    }

    /** Whether it is used is only told to whoever sees the chart and owns it. */
    @Test
    void aRestrictedChartOnADashboardIsStillNotDeleted() throws Exception {
        long ownerId = insertUser(Role.EDITOR);
        ApiClient owner = login(ownerId);
        long chart = insertChart(uniqueName(), ownerId, "SPECIFIC_USERS");
        list(chart, insertUser(Role.VIEWER));
        String name = uniqueName();
        long dashboard = json(admin.send(request("/api/dashboards").POST(body(Map.of("name", name, "layout",
                List.of(Map.of("chartId", chart, "x", 0, "y", 0, "w", 6, "h", 4)), "filters", List.of())))), 201)
                .get("id").asLong();

        assertNotVisible(login(insertUser(Role.EDITOR)).send(Endpoint.DELETE.request(this, chart)));
        JsonNode refused = json(owner.send(Endpoint.DELETE.request(this, chart)), 409);
        assertThat(refused.get("code").asString()).isEqualTo("RESOURCE_IN_USE");
        assertThat(refused.at("/details/total").asLong()).isEqualTo(1);
        assertThat(refused.at("/details/references/0/id").asLong()).isEqualTo(dashboard);
        assertThat(refused.at("/details/references/0/name").asString()).isEqualTo(name);
        assertThat(visibleUsers(chart)).hasSize(1);

        assertThat(admin.send(request("/api/dashboards/" + dashboard).DELETE()).statusCode()).isEqualTo(204);
        assertThat(owner.send(Endpoint.DELETE.request(this, chart)).statusCode()).isEqualTo(204);
        assertThat(visibleUsers(chart)).isEmpty();
    }

    // ---- helpers -----------------------------------------------------------------------------------------

    /** 403 with the fixed message and nothing about the chart. */
    private static void assertNotVisible(HttpResponse<String> response) {
        JsonNode body = json(response, 403);
        assertThat(body.get("code").asString()).isEqualTo("RESOURCE_NOT_VISIBLE");
        assertThat(body.get("message").asString()).isEqualTo("你没有权限查看这张图表");
        assertThat(body.has("details")).isFalse();
        assertThat(response.body()).doesNotContain(PREFIX);
        assertThat(response.headers().firstValue("Content-Disposition")).isEmpty();
    }

    private void assertSees(ApiClient client, String name, long chart, boolean expected) throws Exception {
        HttpResponse<String> data = client.send(Endpoint.DATA.request(this, chart));
        if (expected) {
            json(data, 200);
            assertPage(page(client, name, ""), 1, List.of(chart));
        } else {
            assertNotVisible(data);
            assertPage(page(client, name, ""), 0, List.of());
        }
    }

    private static void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(json(response, status).get("code").asString()).isEqualTo(code);
    }

    private static void assertPage(JsonNode page, long total, List<Long> ids) {
        assertThat(page.get("items").valueStream().map(item -> item.get("id").asLong())).containsExactlyElementsOf(ids);
        assertThat(page.get("total").asLong()).isEqualTo(total);
    }

    private JsonNode page(ApiClient client, String q, String parameters) throws Exception {
        // Same name for all of them: sorted by ID.
        return json(client.send(request("/api/charts?sort=name,asc&q=" + q + parameters).GET()), 200);
    }

    private static JsonNode json(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        return JSON.readTree(response.body());
    }

    private Map<String, Object> row(long chart) {
        return jdbc.sql("SELECT id, name, visibility, version, spec::text, updated_at FROM chart WHERE id = ?")
                .param(chart).query().singleRow();
    }

    private List<Map<String, Object>> visibleUsers(long chart) {
        return jdbc.sql("SELECT * FROM chart_visibility_user WHERE chart_id = ? ORDER BY user_id").param(chart).query()
                .listOfRows();
    }

    private int auditCount() {
        return jdbc.sql("SELECT count(*) FROM audit_log").query(Integer.class).single();
    }

    private static String uniqueName() {
        return PREFIX + SEQUENCE.incrementAndGet() + "-";
    }

    private long insertUser(Role role) {
        return jdbc.sql("""
                INSERT INTO app_user (username, display_name, role, enabled, password_hash, password_changed_at,
                                      created_at, updated_at)
                VALUES (?, 'Somebody', ?, true, ?, now(), now(), now()) RETURNING id""")
                .params(uniqueName(), role.name(), passwords.encode(PASSWORD)).query(Long.class).single();
    }

    private void setRole(long user, Role role) {
        jdbc.sql("UPDATE app_user SET role = ? WHERE id = ?").params(role.name(), user).update();
    }

    /** A KPI of the sample dataset, version 0. */
    private long insertChart(String name, long owner, String visibility) {
        long id = jdbc.sql("""
                INSERT INTO chart (name, chart_type, dataset_id, spec_version, spec, visibility, owner_id, created_at,
                                   updated_at)
                VALUES (?, 'KPI', ?, 1, ?::jsonb, ?, ?, now(), now()) RETURNING id""")
                .params(name, dataset, JSON.writeValueAsString(spec()), visibility, owner).query(Long.class).single();
        jdbc.sql("INSERT INTO chart_field_usage (chart_id, field_id) VALUES (?, ?)").params(id, field).update();
        return id;
    }

    /** Puts the user on the visibility list. */
    private void list(long chart, long user) {
        jdbc.sql("INSERT INTO chart_visibility_user VALUES (?, ?, ?, 'grantor', now())").params(chart, user, adminId)
                .update();
    }

    private Map<String, Object> spec() {
        return Map.of("specVersion", 1, "chartType", "KPI", "datasetId", dataset, "measures",
                List.of(Map.of("fieldId", field, "aggregation", "COUNT")));
    }

    private HttpRequest.Builder update(long chart, long version) {
        return request("/api/charts/" + chart).PUT(body(Map.of("name", "changed", "spec", spec(), "version", version)));
    }

    /** Each login comes from its own client IP (rate limit). */
    private ApiClient login(long user) throws Exception {
        String username = jdbc.sql("SELECT username FROM app_user WHERE id = ?").param(user).query(String.class).single();
        ApiClient client = new ApiClient(port).withCsrf();
        int n = SEQUENCE.incrementAndGet();
        json(client.send(request("/api/auth/login").header("X-Forwarded-For", "198.28." + n / 250 + "." + (n % 250 + 1))
                .POST(body(Map.of("username", username, "password", PASSWORD)))), 200);
        return client.withCsrf();
    }

    private HttpRequest.Builder request(String path) {
        return new ApiClient(port).request(path).header("Content-Type", "application/json");
    }

    private static HttpRequest.BodyPublisher body(Map<String, ?> body) {
        return HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body));
    }
}
