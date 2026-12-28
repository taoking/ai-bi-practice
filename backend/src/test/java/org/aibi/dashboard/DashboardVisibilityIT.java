package org.aibi.dashboard;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.aibi.common.security.Role;
import org.aibi.support.ApiClient;
import org.aibi.support.VisibilityCase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.test.system.CapturedOutput;

import tools.jackson.databind.JsonNode;

/**
 * Dashboards and the charts on them for specific users, over real HTTP (PRD US-98, 按人可见范围设计 §5.2, §6.1～§6.3, 架构
 * §2.18): who gets what from every endpoint of a saved dashboard, and that a refusal neither queries, writes nor tells
 * anything. {@link DashboardVisibilitySettingsIT} is about saving the visibility.
 */
class DashboardVisibilityIT extends DashboardVisibilityFixtures {

    // ---- the shared cases ------------------------------------------------------------------------------

    /** Rows and total of the list and the detail all say what {@code canSee} says. */
    @ParameterizedTest
    @EnumSource(Role.class)
    void listAndDetailAgreeWithTheSharedCases(Role role) throws Exception {
        long readerId = insertUser(role);
        ApiClient reader = login(readerId);
        long somebodyElse = insertUser(Role.EDITOR);
        String prefix = uniqueName();
        Map<Long, VisibilityCase> dashboards = new LinkedHashMap<>();
        for (VisibilityCase c : VisibilityCase.of(role)) {
            long dashboard = insertDashboard(prefix, c.owner() ? readerId : adminId, c.visibility().name(), List.of(),
                    List.of());
            // Always somebody on the list, who must not count for the reader.
            list(dashboard, somebodyElse);
            if (c.onList()) {
                list(dashboard, readerId);
            }
            dashboards.put(dashboard, c);
        }
        List<Long> visible = dashboards.keySet().stream().filter(id -> dashboards.get(id).visible()).toList();

        assertPage(page(reader, prefix, ""), visible.size(), visible);
        // The other condition applies to all alternatives of this one.
        assertPage(page(reader, prefix + "x", ""), 0, List.of());
        // The total is that of all pages, and only the visible ones fill them.
        assertPage(page(reader, prefix, "&size=2&page=2"), visible.size(), visible.subList(2, 4));
        for (long dashboard : dashboards.keySet()) {
            HttpResponse<String> detail = reader.send(request("/api/dashboards/" + dashboard).GET());
            if (visible.contains(dashboard)) {
                assertThat(json(detail, 200).get("id").asLong()).isEqualTo(dashboard);
            } else {
                assertNotVisible(detail, DASHBOARD_REFUSED);
            }
        }
    }

    // ---- every endpoint of one dashboard -----------------------------------------------------------------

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

    /** The endpoints of a saved dashboard, the status of success, what is logged and how many audit rows it leaves. */
    enum Endpoint {
        DETAIL(200, false, false, "-", 0),
        UPDATE(200, true, true, "-", 1),
        DELETE(204, true, true, "-", 1),
        DATA(200, false, false, "DASHBOARD_CHART_DATA", 0),
        EXPORT(200, false, false, "DASHBOARD_CHART_EXPORT", 1),
        SQL(200, true, false, "DASHBOARD_CHART_DATA", 0),
        FILTER_VALUES(200, false, false, "DASHBOARD_FILTER_VALUES", 0),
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

        boolean ofChart() {
            return this == DATA || this == EXPORT || this == SQL;
        }

        HttpRequest.Builder request(DashboardVisibilityIT test, long dashboard, long chart) {
            return request(test, dashboard, chart, 0, Map.of());
        }

        HttpRequest.Builder request(DashboardVisibilityIT test, long dashboard, long chart, long version,
                Map<String, ?> conditions) {
            String path = "/api/dashboards/" + dashboard;
            return switch (this) {
                case DETAIL -> test.request(path).GET();
                case UPDATE -> test.update(dashboard, List.of(item(chart)), List.of(), version);
                case DELETE -> test.request(path).DELETE();
                case DATA -> test.post(path + "/charts/" + chart + "/data", conditions);
                case EXPORT -> test.post(path + "/charts/" + chart + "/export", conditions);
                case SQL -> test.post(path + "/charts/" + chart + "/sql", conditions);
                case FILTER_VALUES -> test.request(path + "/filters/f/values").GET();
                case VISIBILITY -> test.request(path + "/visibility").GET();
                case SAVE_VISIBILITY -> test.saveVisibility(dashboard, "SPECIFIC_USERS", List.of(), version);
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
    void everyEndpointAnswersOnlyWhoeverMaySeeTheDashboard(Endpoint endpoint, CapturedOutput output) throws Exception {
        long chart = insertChart(orders, "region");
        for (Reader reader : Reader.values()) {
            long readerId = insertUser(reader.role);
            ApiClient client = login(readerId);
            long dashboard = insertDashboard(uniqueName(), reader.owner ? readerId : adminId, "SPECIFIC_USERS",
                    List.of(item(chart)), List.of(select("f", orders, "region", List.of())));
            if (reader.listed) {
                list(dashboard, readerId);
            }
            Map<String, Object> before = row(dashboard);
            List<Map<String, Object>> members = members(dashboard);
            int audited = auditCount();
            int logStart = output.getAll().length();

            HttpResponse<String> response = client.send(endpoint.request(this, dashboard, chart));

            String log = output.getAll().substring(logStart);
            String denied = "resource.visibility_denied resourceType=DASHBOARD resourceId=" + dashboard + " entry=";
            String queried = " dashboardId=" + dashboard + " ";
            String refusal = endpoint.refusal(reader);
            if (refusal == null) {
                assertThat(response.statusCode()).as("%s: %s", reader, response.body()).isEqualTo(endpoint.status);
                assertThat(log).doesNotContain("resource.visibility_denied");
                // What the refusals below must not leave.
                assertThat(log.contains(queried)).as("%s: %s", reader, log).isEqualTo(!endpoint.entry.equals("-"));
                assertThat(auditCount() - audited).isEqualTo(endpoint.audited);
                continue;
            }
            if (refusal.equals("RESOURCE_NOT_VISIBLE")) {
                assertNotVisible(response, DASHBOARD_REFUSED);
                assertThat(log).containsOnlyOnce("resource.visibility_denied")
                        .containsOnlyOnce(denied + endpoint.entry + "\"").doesNotContain(before.get("name").toString());
            } else {
                assertError(response, 403, refusal);
                assertThat(log).doesNotContain("resource.visibility_denied");
            }
            assertThat(log).as("no query and no SQL").doesNotContain(queried);
            assertThat(auditCount()).as("no audit row for %s", reader).isEqualTo(audited);
            assertThat(row(dashboard)).isEqualTo(before);
            assertThat(members(dashboard)).isEqualTo(members);
        }
    }

    /** A dashboard for everybody opens none of its charts, whatever is sent with the request (设计 §6.1). */
    @ParameterizedTest
    @EnumSource(value = Endpoint.class, names = {"DATA", "EXPORT", "SQL"})
    void aChartOnAnOpenDashboardAnswersOnlyWhoeverMaySeeTheChart(Endpoint endpoint, CapturedOutput output)
            throws Exception {
        for (Reader reader : Reader.values()) {
            if (reader.role == Role.VIEWER && endpoint.notForViewers) {
                continue;
            }
            long readerId = insertUser(reader.role);
            ApiClient client = login(readerId);
            long chart = insertChart(uniqueName(), orders, "region", reader.owner ? readerId : adminId, "SPECIFIC_USERS");
            if (reader.listed) {
                listOnChart(chart, readerId);
            }
            // Owning the dashboard does not help.
            for (long owner : new long[]{adminId, readerId}) {
                long dashboard = insertDashboard(uniqueName(), owner, "ALL_USERS", List.of(item(chart)),
                        List.of(select("f", orders, "region", List.of()), select("g", products, "category", List.of())));
                int audited = auditCount();
                int logStart = output.getAll().length();
                HttpResponse<String> response = client.send(endpoint.request(this, dashboard, chart));
                if (reader.sees()) {
                    assertThat(response.statusCode()).as("%s: %s", reader, response.body()).isEqualTo(200);
                    continue;
                }
                assertNotVisible(response, CHART_REFUSED);
                // Neither whether a filter reaches it nor whether the request makes sense is told.
                for (Map<String, Object> conditions : List.<Map<String, Object>>of(filterValue("f", "华东"),
                        filterValue("g", "x"), filterValue("missing", "x"), filterValue("f", Map.of()),
                        clicks(click(chart, orders.field("region"), "华东")), clicks(click(MISSING, MISSING, Map.of())))) {
                    HttpResponse<String> again = client.send(endpoint.request(this, dashboard, chart, 0, conditions));
                    assertNotVisible(again, CHART_REFUSED);
                }
                String log = output.getAll().substring(logStart);
                assertThat(log.split("resource\\.visibility_denied resourceType=CHART resourceId=" + chart + " entry="
                        + endpoint.entry + "\"", -1)).hasSize(8);
                assertThat(log).doesNotContain(" dashboardId=" + dashboard + " ");
                assertThat(auditCount()).isEqualTo(audited);
            }
            // Of another dashboard, or none: 404 for everybody, seen or not.
            long without = insertDashboard(uniqueName(), adminId, "ALL_USERS", List.of(), List.of());
            assertError(client.send(endpoint.request(this, without, chart)), 404, "NOT_FOUND");
            assertError(client.send(endpoint.request(this, without, MISSING)), 404, "NOT_FOUND");
        }
    }

    /** Role, existence, visibility, owner, grant, version (按人可见范围设计 §5). */
    @Test
    void visibilityIsCheckedAfterExistenceAndBeforeOwnerGrantAndVersion() throws Exception {
        long editorId = insertUser(Role.EDITOR);
        ApiClient editor = login(editorId);
        long chart = insertHiddenChart(orders, "region");
        long dashboard = insertDashboard(uniqueName(), adminId, "SPECIFIC_USERS", List.of(item(chart)),
                List.of(select("f", orders, "region", List.of())));
        close(orders);
        HttpRequest.Builder staleUpdate = update(dashboard, List.of(item(MISSING)), List.of(), 7);
        HttpRequest.Builder staleOpening = saveVisibility(dashboard, "ALL_USERS", List.of(MISSING, MISSING), 7);

        for (Endpoint endpoint : Endpoint.values()) {
            assertError(editor.send(endpoint.request(this, MISSING, chart)), 404, "NOT_FOUND");
        }
        for (HttpRequest.Builder request : List.of(staleUpdate, staleOpening, Endpoint.SQL.request(this, dashboard, chart),
                // Not on it, not there: not told either.
                Endpoint.SQL.request(this, dashboard, MISSING),
                request("/api/dashboards/" + dashboard + "/filters/missing/values").GET())) {
            assertNotVisible(editor.send(request), DASHBOARD_REFUSED);
        }

        list(dashboard, editorId);
        assertError(editor.send(staleUpdate), 403, "FORBIDDEN");
        assertError(editor.send(staleOpening), 403, "FORBIDDEN");
        assertNotVisible(editor.send(Endpoint.SQL.request(this, dashboard, chart)), CHART_REFUSED);
        assertError(editor.send(Endpoint.SQL.request(this, dashboard, MISSING)), 404, "NOT_FOUND");
        listOnChart(chart, editorId);
        assertError(editor.send(Endpoint.SQL.request(this, dashboard, chart)), 403, "DATASOURCE_NOT_GRANTED");
        // Seeing both is enough for the result.
        json(editor.send(Endpoint.DATA.request(this, dashboard, chart)), 200);

        jdbc.sql("UPDATE dashboard SET owner_id = ? WHERE id = ?").params(editorId, dashboard).update();
        assertError(editor.send(staleUpdate), 409, "VERSION_CONFLICT");
        assertError(editor.send(staleOpening), 403, "DATASOURCE_NOT_GRANTED");
        grant(orders, editorId);
        assertError(editor.send(staleOpening), 409, "VERSION_CONFLICT");
        assertFieldErrors(editor.send(saveVisibility(dashboard, "ALL_USERS", List.of(MISSING, MISSING), 0)),
                "userIds[1] DUPLICATE");
        assertFieldErrors(editor.send(saveVisibility(dashboard, "ALL_USERS", List.of(MISSING), 0)),
                "userIds[0] NOT_FOUND");
    }

    /** In the same session, nothing is cached. */
    @Test
    void everyChangeCountsFromTheNextRequestOn() throws Exception {
        long ownerId = insertUser(Role.EDITOR);
        long readerId = insertUser(Role.VIEWER);
        ApiClient owner = login(ownerId);
        ApiClient reader = login(readerId);
        String name = uniqueName();
        long chart = insertChart(orders, "region");
        long dashboard = insertDashboard(name, ownerId, "ALL_USERS", List.of(item(chart)), List.of());
        assertSees(reader, name, dashboard, chart, true);

        json(owner.send(saveVisibility(dashboard, "SPECIFIC_USERS", List.of(), 0)), 200);
        assertSees(reader, name, dashboard, chart, false);
        json(owner.send(saveVisibility(dashboard, "SPECIFIC_USERS", List.of(readerId), 1)), 200);
        assertSees(reader, name, dashboard, chart, true);
        json(owner.send(saveVisibility(dashboard, "SPECIFIC_USERS", List.of(), 2)), 200);
        assertSees(reader, name, dashboard, chart, false);

        assertSees(owner, name, dashboard, chart, true);
        setRole(ownerId, Role.VIEWER);
        assertSees(owner, name, dashboard, chart, false);
        setRole(ownerId, Role.EDITOR);
        assertSees(owner, name, dashboard, chart, true);

        setRole(readerId, Role.ADMIN);
        assertSees(reader, name, dashboard, chart, true);
        setRole(readerId, Role.EDITOR);
        assertSees(reader, name, dashboard, chart, false);
        json(owner.send(saveVisibility(dashboard, "ALL_USERS", List.of(), 3)), 200);
        assertSees(reader, name, dashboard, chart, true);

        // The chart alone.
        jdbc.sql("UPDATE chart SET visibility = 'SPECIFIC_USERS' WHERE id = ?").param(chart).update();
        assertNotVisible(reader.send(Endpoint.DATA.request(this, dashboard, chart)), CHART_REFUSED);
        listOnChart(chart, readerId);
        assertSees(reader, name, dashboard, chart, true);
    }

    private void assertSees(ApiClient client, String name, long dashboard, long chart, boolean expected)
            throws Exception {
        HttpResponse<String> data = client.send(Endpoint.DATA.request(this, dashboard, chart));
        if (expected) {
            json(data, 200);
            assertPage(page(client, name, ""), 1, List.of(dashboard));
        } else {
            assertNotVisible(data, DASHBOARD_REFUSED);
            assertPage(page(client, name, ""), 0, List.of());
        }
    }

    // ---- a new dashboard -----------------------------------------------------------------------------------

    /**
     * Whatever the request says, only its owner and ADMINs see a new dashboard (按人可见范围设计 §2.3). Sharing it opens
     * the dashboard and not the charts on it: one that is not shared itself is just a placeholder (§6.1).
     */
    @Test
    void aNewDashboardIsForItsOwnerAndAdminsUntilItIsSharedWithoutItsCharts() throws Exception {
        long ownerId = insertUser(Role.EDITOR);
        long editorId = insertUser(Role.EDITOR);
        long viewerId = insertUser(Role.VIEWER);
        ApiClient owner = login(ownerId);
        ApiClient editor = login(editorId);
        ApiClient viewer = login(viewerId);
        String name = uniqueName();
        long open = insertChart(orders, "region");
        long unshared = insertChart(uniqueName(), orders, "region", ownerId, "SPECIFIC_USERS");
        Map<String, Object> chartBefore = chartRow(unshared);
        int audited = auditCount();

        JsonNode created = json(owner.send(post("/api/dashboards", Map.of("name", name, "layout",
                List.of(item(open), item(unshared)), "filters", List.of(), "visibility", "ALL_USERS", "userIds",
                List.of(editorId, viewerId)))), 201);

        long dashboard = created.get("id").asLong();
        assertThat(created.get("visibility").asString()).isEqualTo("SPECIFIC_USERS");
        assertThat(created.get("visibleUserCount").asInt()).isZero();
        assertThat(row(dashboard)).containsEntry("visibility", "SPECIFIC_USERS").containsEntry("version", 0L);
        assertThat(members(dashboard)).isEmpty();
        assertThat(auditCount() - audited).as("created, no change of the visibility").isEqualTo(1);
        for (ApiClient client : List.of(owner, admin)) {
            assertSees(client, name, dashboard, open, true);
            assertThat(accessible(detail(client, dashboard))).containsExactly(true, true);
        }
        for (ApiClient client : List.of(editor, viewer)) {
            assertSees(client, name, dashboard, open, false);
            assertNotVisible(client.send(request("/api/dashboards/" + dashboard).GET()), DASHBOARD_REFUSED);
        }

        json(owner.send(saveVisibility(dashboard, "SPECIFIC_USERS", List.of(editorId), 0)), 200);
        assertSees(editor, name, dashboard, open, true);
        assertSees(viewer, name, dashboard, open, false);

        json(owner.send(saveVisibility(dashboard, "ALL_USERS", List.of(), 1)), 200);
        for (ApiClient client : List.of(editor, viewer)) {
            assertSees(client, name, dashboard, open, true);
            JsonNode shared = detail(client, dashboard);
            assertThat(accessible(shared)).containsExactly(true, false);
            assertThat(shared.at("/charts/1/name").isNull()).isTrue();
            assertNotVisible(client.send(Endpoint.DATA.request(this, dashboard, unshared)), CHART_REFUSED);
            assertNotVisible(client.send(request("/api/charts/" + unshared).GET()), CHART_REFUSED);
        }
        assertThat(chartRow(unshared)).isEqualTo(chartBefore);
        assertThat(jdbc.sql("SELECT count(*) FROM chart_visibility_user WHERE chart_id = ?").param(unshared)
                .query(Integer.class).single()).isZero();
    }

    private static List<Boolean> accessible(JsonNode dashboard) {
        return dashboard.get("charts").valueStream().map(chart -> chart.get("accessible").asBoolean()).toList();
    }

    private Map<String, Object> chartRow(long chart) {
        return jdbc.sql("SELECT visibility, version, updated_at FROM chart WHERE id = ?").param(chart).query().singleRow();
    }

    // ---- what is masked ----------------------------------------------------------------------------------

    /** The same for reading and saving, for the owner as well; only the filters differ (设计 §6.1). */
    @Test
    void aHiddenChartKeepsItsPlaceAndItsOwnerOnly() throws Exception {
        long ownerId = insertUser(Role.EDITOR);
        long readerId = insertUser(Role.VIEWER);
        ApiClient owner = login(ownerId);
        ApiClient reader = login(readerId);
        long open = insertChart(orders, "region");
        long hidden = insertHiddenChart(products, "category");
        Map<String, Object> hiddenItem = source(hidden, List.of(dimension(products, "category")), open);
        hiddenItem.putAll(Map.of("x", 6, "y", 3, "w", 5, "h", 7));
        List<Map<String, Object>> filters = List.of(select("f-open", orders, "region", List.of("华东")),
                select("f-hidden", products, "category", List.of("secret-default")),
                // Nothing it applies to but the hidden chart, or nothing at all.
                select("f-excluded", orders, "city", List.of("secret-city"), open));
        long dashboard = insertDashboard(uniqueName(), ownerId, "ALL_USERS",
                List.of(source(open, List.of(dimension(orders, "region"))), hiddenItem), filters);
        JsonNode full = detail(admin, dashboard);
        assertThat(full.at("/charts/1/accessible").asBoolean()).isTrue();
        assertThat(full.at("/charts/1/visibility").asString()).isEqualTo("SPECIFIC_USERS");
        assertThat(full.at("/layout/1/crossFilter/fields/0/fieldId").asLong()).isEqualTo(products.field("category"));
        assertThat(filterIds(full)).containsExactly("f-open", "f-hidden", "f-excluded");
        String maskedChart = "{\"id\": %d, \"accessible\": false, \"name\": null, \"chartType\": null, \"datasetId\": null,"
                + " \"ownerId\": %d, \"ownerName\": \"Somebody\"}";

        for (ApiClient client : List.of(reader, owner)) {
            HttpResponse<String> response = client.send(request("/api/dashboards/" + dashboard).GET());
            JsonNode masked = json(response, 200);
            assertThat(masked.at("/charts/1")).isEqualTo(JSON.readTree(maskedChart.formatted(hidden, adminId)));
            assertThat(masked.at("/layout/1")).isEqualTo(JSON.readTree("{\"chartId\": " + hidden
                    + ", \"x\": 6, \"y\": 3, \"w\": 5, \"h\": 7, \"crossFilter\": null}"));
            assertThat(masked.at("/layout/0")).isEqualTo(full.at("/layout/0"));
            assertThat(masked.at("/charts/0/name")).isEqualTo(full.at("/charts/0/name"));
            assertThat(masked.at("/charts/0/accessible").asBoolean()).isTrue();
            assertThat(filterIds(masked)).containsExactlyElementsOf(client == owner
                    ? List.of("f-open", "f-hidden", "f-excluded") : List.of("f-open"));
            assertThat(response.body()).doesNotContain(chartName(hidden));
            if (client == reader) {
                assertThat(response.body()).doesNotContain("secret", "f-hidden", "f-excluded");
            }
        }

        // Saving answers like reading, for an ADMIN with everything.
        JsonNode page = detail(owner, dashboard);
        JsonNode saved = json(owner.send(update(dashboard, page.get("layout"), page.get("filters"), 0)), 200);
        assertThat(saved).isEqualTo(detail(owner, dashboard));
        assertThat(saved.at("/charts/1")).isEqualTo(JSON.readTree(maskedChart.formatted(hidden, adminId)));
        JsonNode byAdmin = json(admin.send(update(dashboard, full.get("layout"), full.get("filters"), 1)), 200);
        assertThat(byAdmin).isEqualTo(detail(admin, dashboard));
        assertThat(byAdmin.get("charts")).isEqualTo(full.get("charts"));

        listOnChart(hidden, readerId);
        JsonNode complete = detail(reader, dashboard);
        assertThat(complete.at("/charts/1/name")).isEqualTo(full.at("/charts/1/name"));
        assertThat(complete.at("/charts/1").has("visibility")).isFalse();
        assertThat(complete.get("layout")).isEqualTo(full.get("layout"));
        assertThat(filterIds(complete)).containsExactly("f-open", "f-hidden");
    }

    /** Asking for the values directly tells no more than the page does (设计 §6.2). */
    @Test
    void theValuesOfAFilterNeedAVisibleChartItAppliesTo(CapturedOutput output) throws Exception {
        long ownerId = insertUser(Role.EDITOR);
        long readerId = insertUser(Role.VIEWER);
        ApiClient owner = login(ownerId);
        ApiClient reader = login(readerId);
        long open = insertChart(orders, "region");
        long hidden = insertHiddenChart(products, "category");
        long dashboard = insertDashboard(uniqueName(), ownerId, "ALL_USERS", List.of(item(open), item(hidden)),
                List.of(select("f-open", orders, "region", List.of()), select("f-hidden", products, "category", List.of()),
                        select("f-excluded", orders, "city", List.of(), open), range("f-date", orders, "order_date")));
        long empty = insertDashboard(uniqueName(), ownerId, "ALL_USERS", List.of(),
                List.of(select("f-open", orders, "region", List.of())));

        for (ApiClient client : List.of(owner, reader)) {
            int logStart = output.getAll().length();
            assertThat(json(client.send(values(dashboard, "f-open")), 200).get("values")).isNotEmpty();
            assertNotVisible(client.send(values(dashboard, "f-hidden")), FILTER_REFUSED);
            assertNotVisible(client.send(values(dashboard, "f-excluded")), FILTER_REFUSED);
            // No chart at all: the page of the dashboard would show it to nobody.
            assertNotVisible(client.send(values(empty, "f-open")), FILTER_REFUSED);
            // Existence and type first.
            assertError(client.send(values(dashboard, "missing")), 404, "NOT_FOUND");
            assertFieldErrors(client.send(values(dashboard, "f-date")), "filterId TYPE_MISMATCH");
            String log = output.getAll().substring(logStart);
            assertThat(log.split("query\\.executed entry=DASHBOARD_FILTER_VALUES", -1)).hasSize(2);
            assertThat(log).contains("resource.visibility_denied resourceType=DASHBOARD resourceId=" + dashboard
                    + " entry=DASHBOARD_FILTER_VALUES\"");
        }
        for (String filter : List.of("f-open", "f-hidden", "f-excluded")) {
            assertThat(json(admin.send(values(dashboard, filter)), 200).get("values")).as(filter).isNotEmpty();
        }
        json(admin.send(values(empty, "f-open")), 200);

        listOnChart(hidden, readerId);
        assertThat(json(reader.send(values(dashboard, "f-hidden")), 200).get("values")).isNotEmpty();
        assertNotVisible(owner.send(values(dashboard, "f-hidden")), FILTER_REFUSED);
    }

    // ---- cross filters (设计 §6.3) -------------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(value = Endpoint.class, names = {"DATA", "EXPORT", "SQL"})
    void aCrossFilterNeedsBothItsSourceAndItsTarget(Endpoint endpoint) throws Exception {
        String region = "华东";
        for (boolean sourceVisible : new boolean[]{true, false}) {
            for (boolean targetVisible : new boolean[]{true, false}) {
                ApiClient reader = login(insertUser(endpoint == Endpoint.SQL ? Role.EDITOR : Role.VIEWER));
                long source = sourceVisible ? insertChart(orders, "region") : insertHiddenChart(orders, "region");
                long target = targetVisible ? insertChart(orders, "region") : insertHiddenChart(orders, "region");
                long dashboard = insertDashboard(uniqueName(), adminId, "ALL_USERS",
                        List.of(source(source, List.of(dimension(orders, "region"))), item(target)), List.of());
                Map<String, Object> valid = clicks(click(source, orders.field("region"), region));

                HttpResponse<String> response = reader.send(endpoint.request(this, dashboard, target, 0, valid));

                if (!targetVisible) {
                    assertNotVisible(response, CHART_REFUSED);
                    continue;
                }
                if (endpoint == Endpoint.EXPORT) {
                    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
                    assertThat(exportedSources(dashboard)).isEqualTo(sourceVisible ? List.of(source) : List.of());
                    continue;
                }
                JsonNode answer = json(response, 200);
                String conditions = endpoint == Endpoint.SQL ? "params" : "rows";
                JsonNode unfiltered = json(reader.send(endpoint.request(this, dashboard, target)), 200).get(conditions);
                assertThat(ignored(answer)).isEqualTo(sourceVisible ? List.of() : List.of(source));
                if (sourceVisible) {
                    assertThat(answer.get(conditions)).hasSize(1).isNotEqualTo(unfiltered);
                } else {
                    assertThat(answer.get(conditions)).isEqualTo(unfiltered);
                }
            }
        }
    }

    /** Whether it is a source, by which fields, and with which values: all the same answer. */
    @Test
    void nothingIsToldAboutAHiddenSource() throws Exception {
        ApiClient reader = login(insertUser(Role.VIEWER));
        long target = insertChart(orders, "region");
        long enabled = insertHiddenChart(orders, "region");
        long notEnabled = insertHiddenChart(orders, "region");
        long elsewhere = insertHiddenChart(products, "category");
        long dashboard = insertDashboard(uniqueName(), adminId, "ALL_USERS", List.of(item(target),
                source(enabled, List.of(dimension(orders, "region"))), item(notEnabled),
                source(elsewhere, List.of(dimension(products, "category")))), List.of());
        JsonNode unfiltered = json(reader.send(Endpoint.DATA.request(this, dashboard, target)), 200).get("rows");

        for (long source : new long[]{enabled, notEnabled, elsewhere}) {
            for (Map<String, Object> click : List.of(click(source, orders.field("region"), "华东"),
                    click(source, orders.field("city"), "上海"), click(source, MISSING, Map.of("a", 1)),
                    click(source, products.field("category"), 5))) {
                JsonNode answer = json(reader.send(Endpoint.DATA.request(this, dashboard, target, 0, clicks(click))), 200);
                assertThat(ignored(answer)).containsExactly(source);
                assertThat(answer.get("rows")).isEqualTo(unfiltered);
            }
        }
        // Whoever sees it is told what is wrong.
        assertFieldErrors(admin.send(Endpoint.DATA.request(this, dashboard, target, 0,
                clicks(click(enabled, orders.field("city"), "上海")))), "crossFilters[0].selections[0].fieldId NOT_FOUND");
        // Not on the dashboard: as before, hidden or not.
        long outside = insertHiddenChart(orders, "region");
        assertFieldErrors(reader.send(Endpoint.DATA.request(this, dashboard, target, 0,
                clicks(click(outside, orders.field("region"), "华东")))), "crossFilters[0].sourceChartId NOT_FOUND");
    }

    /**
     * Only charts of the same dataset are excluded from a filter or a cross filter, so an ID there would tell the
     * dataset that {@code charts} withholds (设计 §6.1). Whoever may save needs all of them to send them back.
     */
    @Test
    void anExclusionDoesNotTellTheDatasetOfAHiddenChart() throws Exception {
        long ownerId = insertUser(Role.EDITOR);
        long viewerId = insertUser(Role.VIEWER);
        ApiClient owner = login(ownerId);
        ApiClient viewer = login(viewerId);
        ApiClient editor = login(insertUser(Role.EDITOR));
        long open = insertChart(orders, "region");
        long excluded = insertChart(orders, "city");
        long hidden = insertHiddenChart(orders, "region");
        long dashboard = insertDashboard(uniqueName(), ownerId, "ALL_USERS",
                List.of(source(open, List.of(dimension(orders, "region")), hidden, excluded), item(excluded),
                        item(hidden)),
                List.of(select("f", orders, "region", List.of(), hidden, excluded)));

        for (ApiClient client : List.of(viewer, editor)) {
            assertExcluded(detail(client, dashboard), excluded);
        }
        for (ApiClient client : List.of(owner, admin)) {
            JsonNode page = detail(client, dashboard);
            assertExcluded(page, hidden, excluded);
            JsonNode saved = json(client.send(update(dashboard, page.get("layout"), page.get("filters"),
                    page.get("version").asLong())), 200);
            assertExcluded(saved, hidden, excluded);
        }
        assertExcluded(detail(viewer, dashboard), excluded);
        listOnChart(hidden, viewerId);
        assertExcluded(detail(viewer, dashboard), hidden, excluded);
    }

    private static void assertExcluded(JsonNode dashboard, Long... charts) {
        assertThat(ids(dashboard.at("/filters/0/excludedChartIds"))).containsExactly(charts);
        assertThat(ids(dashboard.at("/layout/0/crossFilter/excludedChartIds"))).containsExactly(charts);
    }

    // ---- saving a dashboard with hidden charts (设计 §6.1 rule 3) -------------------------------------------

    @Test
    void aHiddenChartCanBeMovedAndRemovedButNeitherAddedNorConfigured(CapturedOutput output) throws Exception {
        long ownerId = insertUser(Role.EDITOR);
        ApiClient owner = login(ownerId);
        long open = insertChart(orders, "region");
        long hidden = insertHiddenChart(orders, "region");
        List<?> fields = List.of(dimension(orders, "region"));
        long dashboard = insertDashboard(uniqueName(), ownerId, "ALL_USERS",
                List.of(item(open), source(hidden, fields, open)), List.of());
        Map<String, Object> before = row(dashboard);

        // A cross filter on it, the same as stored or any other.
        for (Map<String, Object> configured : List.of(source(hidden, fields, open), source(hidden, fields),
                source(hidden, List.of(Map.of("fieldId", MISSING)), MISSING),
                source(hidden, List.of(dimension(products, "category"))))) {
            assertFieldErrors(owner.send(update(dashboard, List.of(item(open), configured), List.of(), 0)),
                    "layout[1].crossFilter NOT_VISIBLE");
        }
        // Another hidden chart, on this dashboard or a new one.
        long added = insertHiddenChart(products, "category");
        for (Map<String, Object> item : List.of(item(added), source(added, List.of(dimension(products, "category"))))) {
            assertFieldErrors(owner.send(update(dashboard, List.of(item(open), item(hidden), item), List.of(), 0)),
                    "layout[2].chartId NOT_VISIBLE");
            assertFieldErrors(owner.send(post("/api/dashboards", Map.of("name", uniqueName(), "layout", List.of(item)))),
                    "layout[0].chartId NOT_VISIBLE");
        }
        assertThat(row(dashboard)).isEqualTo(before);
        assertThat(output.getAll()).contains("resource.visibility_denied resourceType=CHART resourceId=" + added
                + " entry=-\"");

        // Moved, which takes its cross filter away.
        Map<String, Object> moved = item(hidden);
        moved.put("y", 20);
        JsonNode saved = json(owner.send(update(dashboard, List.of(moved, item(open)), List.of(), 0)), 200);
        assertThat(saved.at("/layout/0/y").asInt()).isEqualTo(20);
        assertThat(saved.at("/charts/0/accessible").asBoolean()).isFalse();
        assertThat(detail(admin, dashboard).at("/layout/0/crossFilter").isNull()).isTrue();
        // Removed, and then it cannot come back.
        json(owner.send(update(dashboard, List.of(item(open)), List.of(), 1)), 200);
        assertFieldErrors(owner.send(update(dashboard, List.of(item(open), item(hidden)), List.of(), 2)),
                "layout[1].chartId NOT_VISIBLE");
        // An ADMIN, and whoever is on the list.
        json(admin.send(update(dashboard, List.of(item(open), source(hidden, fields)), List.of(), 2)), 200);
        listOnChart(added, ownerId);
        json(owner.send(update(dashboard, List.of(item(hidden), source(added, List.of(dimension(products, "category")))),
                List.of(), 3)), 200);
    }

    /**
     * Without a grant, a stored filter may not reach more charts. That a new hidden chart uses its dataset would show if
     * the refusal said so (设计 §6.1 rule 3.2). A stored hidden chart still counts for the filter.
     */
    @Test
    void anErrorDoesNotTellTheDatasetOfAHiddenChart() throws Exception {
        long ownerId = insertUser(Role.EDITOR);
        ApiClient owner = login(ownerId);
        long open = insertChart(orders, "region");
        long stored = insertHiddenChart(orders, "region");
        Map<String, Object> filter = select("f", orders, "region", List.of(), stored);
        long dashboard = insertDashboard(uniqueName(), ownerId, "ALL_USERS", List.of(item(open), item(stored)),
                List.of(filter));
        close(orders);

        for (Dataset dataset : List.of(orders, products)) {
            long added = insertHiddenChart(dataset, dataset == orders ? "region" : "category");
            assertFieldErrors(owner.send(update(dashboard, List.of(item(open), item(stored), item(added)),
                    List.of(filter), 0)), "layout[2].chartId NOT_VISIBLE");
        }
        // Told for a chart the owner sees, and for the stored one: it was there when the filter was saved.
        long visible = insertChart(orders, "region");
        assertFieldErrors(owner.send(update(dashboard, List.of(item(open), item(stored), item(visible)), List.of(filter),
                0)), "filters[0].excludedChartIds NOT_GRANTED");
        assertFieldErrors(owner.send(update(dashboard, List.of(item(open), item(stored)),
                List.of(select("f", orders, "region", List.of())), 0)), "filters[0].excludedChartIds NOT_GRANTED");
        json(owner.send(update(dashboard, List.of(item(stored), item(open)), List.of(filter), 0)), 200);
    }

    /**
     * Excluding stored hidden charts is less and allowed; taking it back is refused alike for each of them, or the
     * second save would tell which one uses the dataset (设计 §6.1 rule 3.3).
     */
    @Test
    void excludingAHiddenChartAndTakingItBackDoesNotTellItsDataset() throws Exception {
        long ownerId = insertUser(Role.EDITOR);
        ApiClient owner = login(ownerId);
        long open = insertChart(orders, "region");
        long same = insertHiddenChart(orders, "region");
        long other = insertHiddenChart(products, "category");
        List<?> fields = List.of(dimension(orders, "region"));
        List<Map<String, Object>> layout = List.of(source(open, fields), item(same), item(other));
        List<Map<String, Object>> filters = List.of(select("f", orders, "region", List.of()));
        long dashboard = insertDashboard(uniqueName(), ownerId, "ALL_USERS", layout, filters);
        close(orders);

        // As stored, moved, and with both excluded.
        json(owner.send(update(dashboard, layout, filters, 0)), 200);
        Map<String, Object> moved = item(other);
        moved.put("y", 20);
        json(owner.send(update(dashboard, List.of(moved, source(open, fields), item(same)), filters, 1)), 200);
        List<Map<String, Object>> excluding = List.of(select("f", orders, "region", List.of(), same, other));
        List<Map<String, Object>> excluded = List.of(source(open, fields, same, other), item(same), item(other));
        json(owner.send(update(dashboard, excluded, excluding, 2)), 200);

        Map<String, Object> before = row(dashboard);
        for (long kept : List.of(same, other)) {
            assertFieldErrors(owner.send(update(dashboard, excluded,
                    List.of(select("f", orders, "region", List.of(), kept)), 3)), "filters[0].excludedChartIds NOT_GRANTED");
            assertFieldErrors(owner.send(update(dashboard, List.of(source(open, fields, kept), item(same), item(other)),
                    excluding, 3)), "layout[0].crossFilter.excludedChartIds NOT_GRANTED");
        }
        assertThat(row(dashboard)).isEqualTo(before);

        // As stored now, and without either of them.
        json(owner.send(update(dashboard, excluded, excluding, 3)), 200);
        json(owner.send(update(dashboard, List.of(source(open, fields, same), item(same)),
                List.of(select("f", orders, "region", List.of(), same)), 4)), 200);
        json(owner.send(update(dashboard, List.of(source(open, fields)), filters, 5)), 200);
    }

    @Test
    void savingTheContentKeepsTheVisibilityAndItsList() throws Exception {
        long ownerId = insertUser(Role.EDITOR);
        long readerId = insertUser(Role.VIEWER);
        ApiClient owner = login(ownerId);
        ApiClient reader = login(readerId);
        ApiClient other = login(insertUser(Role.VIEWER));
        for (String visibility : List.of("SPECIFIC_USERS", "ALL_USERS")) {
            long dashboard = insertDashboard(uniqueName(), ownerId, visibility, List.of(), List.of());
            list(dashboard, readerId);
            List<Map<String, Object>> listed = members(dashboard);

            JsonNode saved = json(owner.send(request("/api/dashboards/" + dashboard).PUT(body(Map.of("name", "renamed",
                    "layout", List.of(), "filters", List.of(), "version", 0, "visibility",
                    visibility.equals("ALL_USERS") ? "SPECIFIC_USERS" : "ALL_USERS", "userIds", List.of())))), 200);

            assertThat(saved.get("visibility").asString()).isEqualTo(visibility);
            assertThat(row(dashboard)).containsEntry("name", "renamed").containsEntry("visibility", visibility);
            assertThat(members(dashboard)).isEqualTo(listed);
            assertThat(detail(reader, dashboard).get("name").asString()).isEqualTo("renamed");
            HttpResponse<String> others = other.send(request("/api/dashboards/" + dashboard).GET());
            if (visibility.equals("ALL_USERS")) {
                json(others, 200);
            } else {
                assertNotVisible(others, DASHBOARD_REFUSED);
            }
        }
    }

    // ---- helpers -----------------------------------------------------------------------------------------

    private HttpRequest.Builder values(long dashboard, String filter) {
        return request("/api/dashboards/" + dashboard + "/filters/" + filter + "/values").GET();
    }

    private static List<String> filterIds(JsonNode dashboard) {
        List<String> ids = new ArrayList<>();
        dashboard.get("filters").forEach(filter -> ids.add(filter.get("id").asString()));
        return ids;
    }

    private String chartName(long chart) {
        return jdbc.sql("SELECT name FROM chart WHERE id = ?").param(chart).query(String.class).single();
    }

    /** {@code crossFilterChartIds} of the one export from this dashboard. */
    private List<Long> exportedSources(long dashboard) {
        return ids(JSON.readTree(jdbc.sql("""
                SELECT details::text FROM audit_log
                 WHERE action = 'CHART_EXPORTED' AND (details ->> 'dashboardId')::bigint = ?""").param(dashboard)
                .query(String.class).single()).get("crossFilterChartIds"));
    }

    private static List<Long> ignored(JsonNode answer) {
        return ids(answer.get("ignoredCrossFilterChartIds"));
    }

    private static List<Long> ids(JsonNode array) {
        return array.valueStream().map(JsonNode::asLong).toList();
    }

    private static Map<String, Object> filterValue(String filter, Object value) {
        return Map.of("filterValues", List.of(Map.of("filterId", filter, "values", List.of(value))));
    }

    @SafeVarargs
    private static Map<String, Object> clicks(Map<String, Object>... clicks) {
        return Map.of("crossFilters", List.of(clicks));
    }

    private static Map<String, Object> click(long source, long field, Object value) {
        return Map.of("sourceChartId", source, "selections", List.of(Map.of("fieldId", field, "value", value)));
    }
}
