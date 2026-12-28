package org.aibi.chart;

import static org.aibi.support.PublicSamples.publicDashboard;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.aibi.chart.api.ChartDirectory;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.aibi.support.ApiClient;
import org.aibi.support.VisibilityCase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;

import tools.jackson.databind.JsonNode;

/**
 * Charts for specific users over real HTTP (PRD US-98, 按人可见范围设计 §2.2, §5.1, 架构 §2.18.1): who gets what from every
 * endpoint of a saved chart, that a refusal neither queries, writes nor tells anything, and that a save of the
 * visibility counts everywhere at once. {@link ChartVisibilitySettingsIT} is about that save itself.
 */
class ChartVisibilityIT extends ChartVisibilityFixtures {

    private static final String FILTER_REFUSED = "当前仪表盘上没有你可查看的相关图表，无法获取该筛选器的候选值";

    @Autowired
    ChartDirectory directory;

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
        assertPage(page(reader, prefix, "&chartType=KPI&datasetId=" + regions.id()), visible.size(), visible);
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

    // ---- a new chart ---------------------------------------------------------------------------------------

    /**
     * Whatever the request says, only its owner and ADMINs see a new chart (按人可见范围设计 §2.3) and can put it on a
     * dashboard. Whoever is let in later can do so as well.
     */
    @Test
    void aNewChartIsForItsOwnerAndAdminsUntilItIsShared() throws Exception {
        long editorId = insertUser(Role.EDITOR);
        long viewerId = insertUser(Role.VIEWER);
        ApiClient owner = login(insertUser(Role.EDITOR));
        ApiClient editor = login(editorId);
        ApiClient viewer = login(viewerId);
        String name = uniqueName();
        int audited = auditCount();

        JsonNode created = json(owner.send(request("/api/charts").POST(body(Map.of("name", name, "spec",
                spec(regions), "visibility", "ALL_USERS", "userIds", List.of(editorId, viewerId))))), 201);

        long chart = created.get("id").asLong();
        assertThat(created.get("visibility").asString()).isEqualTo("SPECIFIC_USERS");
        assertThat(created.get("version").asLong()).isZero();
        assertThat(row(chart)).containsEntry("visibility", "SPECIFIC_USERS");
        assertThat(members(chart)).isEmpty();
        assertThat(auditCount() - audited).as("created, no change of the visibility").isEqualTo(1);
        for (ApiClient client : List.of(owner, admin)) {
            json(client.send(detail(chart)), 200);
            assertSees(client, name, chart, true);
        }
        for (ApiClient client : List.of(editor, viewer)) {
            assertNotVisible(client.send(detail(chart)));
            assertSees(client, name, chart, false);
        }
        json(owner.send(newDashboard(chart)), 201);
        assertFieldErrors(editor.send(newDashboard(chart)), "layout[0].chartId NOT_VISIBLE");

        json(owner.send(saveVisibility(chart, "SPECIFIC_USERS", List.of(editorId), 0)), 200);
        assertSees(editor, name, chart, true);
        json(editor.send(newDashboard(chart)), 201);
        assertSees(viewer, name, chart, false);

        json(owner.send(saveVisibility(chart, "ALL_USERS", List.of(), 1)), 200);
        for (ApiClient client : List.of(editor, viewer)) {
            json(client.send(detail(chart)), 200);
            assertSees(client, name, chart, true);
        }
    }

    private HttpRequest.Builder newDashboard(long chart) {
        return request("/api/dashboards").POST(body(Map.of("name", uniqueName(), "layout",
                List.of(Map.of("chartId", chart, "x", 0, "y", 0, "w", 6, "h", 4)), "filters", List.of())));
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

    /** The endpoints of a saved chart, the status of success, what a refusal logs and how many audit rows it leaves. */
    enum Endpoint {
        DETAIL(200, false, false, "-", 0),
        UPDATE(200, true, true, "-", 1),
        DELETE(204, true, true, "-", 1),
        DATA(200, false, false, "CHART_DATA", 0),
        EXPORT(200, false, false, "CHART_EXPORT", 1),
        SQL(200, true, false, "CHART_DATA", 0),
        VISIBILITY(200, true, true, "-", 0),
        SAVE_VISIBILITY(200, true, true, "-", 1);

        final int status;
        final boolean notForViewers;
        final boolean ownerOnly;
        final String entry;
        final int audited;

        Endpoint(int status, boolean notForViewers, boolean ownerOnly, String entry, int audited) {
            this.status = status;
            this.notForViewers = notForViewers;
            this.ownerOnly = ownerOnly;
            this.entry = entry;
            this.audited = audited;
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
                case VISIBILITY -> test.visibility(chart);
                case SAVE_VISIBILITY -> test.saveVisibility(chart, "SPECIFIC_USERS", List.of(), 0);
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
            List<Map<String, Object>> members = members(chart);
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
                assertThat(auditCount() - audited).isEqualTo(endpoint.audited);
                continue;
            }
            if (refusal.equals("RESOURCE_NOT_VISIBLE")) {
                assertNotVisible(response);
                assertThat(log).containsOnlyOnce(denied + endpoint.entry + "\"").doesNotContain(before.get("name")
                        .toString());
            } else {
                assertError(response, 403, refusal);
                assertThat(log).doesNotContain(denied);
            }
            assertThat(log).as("no query and no SQL").doesNotContain(" chartId=" + chart + " ");
            assertThat(auditCount()).as("no audit row for %s", reader).isEqualTo(audited);
            assertThat(row(chart)).isEqualTo(before);
            assertThat(members(chart)).isEqualTo(members);
        }
    }

    /** Role, existence, visibility, owner, grant, version (按人可见范围设计 §5). */
    @Test
    void visibilityIsCheckedAfterExistenceAndBeforeOwnerGrantAndVersion() throws Exception {
        long editorId = insertUser(Role.EDITOR);
        ApiClient editor = login(editorId);
        ApiClient viewer = login(insertUser(Role.VIEWER));
        long chart = insertChart(uniqueName(), adminId, "SPECIFIC_USERS");
        close(regions);
        HttpRequest.Builder staleOpening = saveVisibility(chart, "ALL_USERS", List.of(MISSING, MISSING), 7);

        for (Endpoint endpoint : Endpoint.values()) {
            assertError(editor.send(endpoint.request(this, MISSING)), 404, "NOT_FOUND");
            if (endpoint.notForViewers) {
                assertError(viewer.send(endpoint.request(this, MISSING)), 403, "FORBIDDEN");
            }
        }
        assertNotVisible(editor.send(update(chart, 7)));
        assertNotVisible(editor.send(staleOpening));
        assertNotVisible(editor.send(Endpoint.SQL.request(this, chart)));

        list(chart, editorId);
        assertError(editor.send(update(chart, 7)), 403, "FORBIDDEN");
        assertError(editor.send(staleOpening), 403, "FORBIDDEN");
        assertError(editor.send(Endpoint.SQL.request(this, chart)), 403, "DATASOURCE_NOT_GRANTED");
        // Seeing the chart is enough for its result.
        json(editor.send(Endpoint.DATA.request(this, chart)), 200);

        jdbc.sql("UPDATE chart SET owner_id = ? WHERE id = ?").params(editorId, chart).update();
        assertError(editor.send(update(chart, 7)), 403, "DATASOURCE_NOT_GRANTED");
        assertError(editor.send(staleOpening), 403, "DATASOURCE_NOT_GRANTED");
        grant(regions, editorId);
        assertError(editor.send(update(chart, 7)), 409, "VERSION_CONFLICT");
        assertError(editor.send(staleOpening), 409, "VERSION_CONFLICT");
        assertFieldErrors(editor.send(saveVisibility(chart, "ALL_USERS", List.of(MISSING, MISSING), 0)),
                "userIds[1] DUPLICATE");
        assertFieldErrors(editor.send(saveVisibility(chart, "ALL_USERS", List.of(MISSING), 0)),
                "userIds[0] NOT_FOUND");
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

        json(owner.send(saveVisibility(chart, "SPECIFIC_USERS", List.of(), 0)), 200);
        assertSees(reader, prefix, chart, false);
        json(owner.send(saveVisibility(chart, "SPECIFIC_USERS", List.of(readerId), 1)), 200);
        assertSees(reader, prefix, chart, true);
        json(owner.send(saveVisibility(chart, "SPECIFIC_USERS", List.of(), 2)), 200);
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
        json(owner.send(saveVisibility(chart, "ALL_USERS", List.of(), 3)), 200);
        assertSees(reader, prefix, chart, true);
    }

    /**
     * Closing a chart closes it on the dashboards that show it as well, and putting somebody on its list opens both for
     * them. Only its SQL also needs a grant.
     */
    @Test
    void aSaveCountsOnTheChartAndOnDashboardsAlike(CapturedOutput output) throws Exception {
        long ownerId = insertUser(Role.EDITOR);
        ApiClient owner = login(ownerId);
        String name = uniqueName();
        long chart = insertChart(name, ownerId, "ALL_USERS");
        long dashboard = publicDashboard(admin, json(admin.send(request("/api/dashboards").POST(body(Map.of(
                "name", "看板", "layout", List.of(Map.of("chartId", chart, "x", 0, "y", 0, "w", 6, "h", 4)), "filters",
                List.of(Map.of("id", "f", "name", "大区", "type", "SELECT", "multiple", true, "datasetId", regions.id(),
                        "fieldId", regions.field("region_name"), "excludedChartIds", List.of(), "defaultValues",
                        List.of())))))), 201)).get("id").asLong();
        Map<Long, ApiClient> readers = new LinkedHashMap<>();
        for (Role role : List.of(Role.EDITOR, Role.VIEWER)) {
            long reader = insertUser(role);
            readers.put(reader, login(reader));
        }
        ApiClient editor = readers.values().iterator().next();
        List<JsonNode> open = new ArrayList<>();
        for (ApiClient reader : readers.values()) {
            open.add(assertOpen(reader, name, chart, dashboard));
        }
        assertSqlOfBoth(editor, chart, dashboard, 200, null);

        json(owner.send(saveVisibility(chart, "SPECIFIC_USERS", List.of(), 0)), 200);
        int logStart = output.getAll().length();
        int audited = auditCount();
        for (ApiClient reader : readers.values()) {
            assertClosed(reader, name, chart, dashboard);
        }
        assertSqlOfBoth(editor, chart, dashboard, 403, "RESOURCE_NOT_VISIBLE");
        assertThat(output.getAll().substring(logStart)).as("no query and no SQL").doesNotContain(
                " chartId=" + chart + " ", "query.executed");
        assertThat(auditCount()).isEqualTo(audited);
        // Whoever may change it still sees it.
        assertOpen(owner, name, chart, dashboard);
        assertOpen(admin, name, chart, dashboard);

        json(owner.send(saveVisibility(chart, "SPECIFIC_USERS", List.copyOf(readers.keySet()), 1)), 200);
        for (ApiClient reader : readers.values()) {
            assertThat(assertOpen(reader, name, chart, dashboard)).isEqualTo(open.removeFirst());
        }
        assertSqlOfBoth(editor, chart, dashboard, 200, null);
        close(regions);
        for (ApiClient reader : readers.values()) {
            assertOpen(reader, name, chart, dashboard);
        }
        assertSqlOfBoth(editor, chart, dashboard, 403, "DATASOURCE_NOT_GRANTED");
        assertSqlOfBoth(readers.values().stream().skip(1).findFirst().orElseThrow(), chart, dashboard, 403, "FORBIDDEN");
        grant(regions, readers.keySet().iterator().next());
        assertSqlOfBoth(editor, chart, dashboard, 200, null);
    }

    /** Everything but the SQL; answers the dashboard. */
    private JsonNode assertOpen(ApiClient reader, String name, long chart, long dashboard) throws Exception {
        assertPage(page(reader, name, ""), 1, List.of(chart));
        assertThat(json(reader.send(detail(chart)), 200).get("name").asString()).isEqualTo(name);
        for (HttpRequest.Builder data : List.of(Endpoint.DATA.request(this, chart), card(dashboard, chart, "data"))) {
            assertThat(json(reader.send(data), 200).get("rows")).isNotEmpty();
        }
        for (HttpRequest.Builder export : List.of(Endpoint.EXPORT.request(this, chart),
                card(dashboard, chart, "export"))) {
            HttpResponse<String> file = reader.send(export);
            assertThat(file.statusCode()).as(file.body()).isEqualTo(200);
            assertThat(file.body()).startsWith("PK");
        }
        assertThat(json(reader.send(filterValues(dashboard)), 200).get("values")).isNotEmpty();
        JsonNode page = json(reader.send(request("/api/dashboards/" + dashboard).GET()), 200);
        assertThat(page.at("/charts/0/accessible").asBoolean()).isTrue();
        assertThat(page.at("/charts/0/name").asString()).isEqualTo(name);
        assertThat(page.get("filters")).hasSize(1);
        return page;
    }

    private void assertClosed(ApiClient reader, String name, long chart, long dashboard) throws Exception {
        assertPage(page(reader, name, ""), 0, List.of());
        for (HttpRequest.Builder request : List.of(detail(chart), Endpoint.DATA.request(this, chart),
                Endpoint.EXPORT.request(this, chart), card(dashboard, chart, "data"), card(dashboard, chart, "export"))) {
            assertNotVisible(reader.send(request));
        }
        assertNotVisible(reader.send(filterValues(dashboard)), FILTER_REFUSED);
        HttpResponse<String> response = reader.send(request("/api/dashboards/" + dashboard).GET());
        JsonNode page = json(response, 200);
        assertThat(page.at("/charts/0/id").asLong()).isEqualTo(chart);
        assertThat(page.at("/charts/0/accessible").asBoolean()).isFalse();
        for (String key : List.of("name", "chartType", "datasetId")) {
            assertThat(page.at("/charts/0/" + key).isNull()).as(key).isTrue();
        }
        assertThat(page.get("filters")).isEmpty();
        assertThat(response.body()).doesNotContain(PREFIX);
    }

    private void assertSqlOfBoth(ApiClient reader, long chart, long dashboard, int status, String code)
            throws Exception {
        for (HttpRequest.Builder request : List.of(Endpoint.SQL.request(this, chart), card(dashboard, chart, "sql"))) {
            HttpResponse<String> response = reader.send(request);
            if (code == null) {
                assertThat(json(response, status).get("sql").asString()).contains("region_name");
            } else {
                assertError(response, status, code);
            }
        }
    }

    private HttpRequest.Builder card(long dashboard, long chart, String what) {
        return request("/api/dashboards/" + dashboard + "/charts/" + chart + "/" + what).POST(body(Map.of()));
    }

    private HttpRequest.Builder filterValues(long dashboard) {
        return request("/api/dashboards/" + dashboard + "/filters/f/values").GET();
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
            List<Map<String, Object>> listed = members(chart);

            JsonNode saved = json(owner.send(request("/api/charts/" + chart).PUT(body(Map.of("name", "renamed", "spec",
                    spec(regions), "version", 0, "visibility",
                    visibility.equals("ALL_USERS") ? "SPECIFIC_USERS" : "ALL_USERS", "userIds", List.of())))), 200);

            assertThat(saved.get("visibility").asString()).isEqualTo(visibility);
            assertThat(row(chart)).containsEntry("name", "renamed").containsEntry("visibility", visibility);
            assertThat(members(chart)).isEqualTo(listed);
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
        long dashboard = publicDashboard(admin, json(admin.send(request("/api/dashboards").POST(body(Map.of(
                "name", name, "layout", List.of(Map.of("chartId", chart, "x", 0, "y", 0, "w", 6, "h", 4)),
                "filters", List.of())))), 201))
                .get("id").asLong();

        assertNotVisible(login(insertUser(Role.EDITOR)).send(Endpoint.DELETE.request(this, chart)));
        JsonNode refused = json(owner.send(Endpoint.DELETE.request(this, chart)), 409);
        assertThat(refused.get("code").asString()).isEqualTo("RESOURCE_IN_USE");
        assertThat(refused.at("/details/total").asLong()).isEqualTo(1);
        assertThat(refused.at("/details/references/0/id").asLong()).isEqualTo(dashboard);
        assertThat(refused.at("/details/references/0/name").asString()).isEqualTo(name);
        assertThat(members(chart)).hasSize(1);

        assertThat(admin.send(request("/api/dashboards/" + dashboard).DELETE()).statusCode()).isEqualTo(204);
        assertThat(owner.send(Endpoint.DELETE.request(this, chart)).statusCode()).isEqualTo(204);
        assertThat(members(chart)).isEmpty();
    }

    // ---- helpers -----------------------------------------------------------------------------------------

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
}
