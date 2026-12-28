package org.aibi.dashboard;

import static org.aibi.support.PublicSamples.publicDashboard;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import org.aibi.TestcontainersConfig;
import org.aibi.common.security.Role;
import org.aibi.datasource.metadata.MetadataSyncExecutor;
import org.aibi.support.ApiClient;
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
import tools.jackson.databind.node.ObjectNode;

/**
 * What an EDITOR without a grant for the datasource may save on a dashboard, over real HTTP (PRD US-95, CR-007 §3.2, 架构
 * §2.14.4): what it already has or less, on fewer charts, but no new filter or cross filter. Also the ADMIN-only
 * {@code datasourceId} filter of the list. Every refusal is checked to change nothing. {@link DashboardValidatorAccessTest}
 * has the comparison rules one by one; chart data and filter values, which need no grant, are in {@code QueryAccessIT}.
 *
 * <p>Datasources, datasets and charts are written past the services, nothing here connects to a datasource.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension.class)
@Import(TestcontainersConfig.class)
class DashboardAccessIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    /**
     * Of every name written here. Other tests on the same database search by "contains" ({@code q}), so it must not
     * contain what they search for, nor be part of their names.
     */
    private static final String PREFIX = "t489-";
    private static final String PASSWORD = "Pass-word-1";
    private static final long MISSING = 999_999_999L;

    private static final String NEW_FILTER = "你没有这个数据源的使用授权，不能新增筛选器，也不能改它绑定的字段和类型";
    private static final String WIDER_FILTER = "你没有这个数据源的使用授权，不能让筛选器作用到更多图表，请排除新加的图表";
    private static final String NEW_CROSS_FILTER = "你没有这个数据源的使用授权，不能开启联动，也不能改联动字段";
    private static final String WIDER_CROSS_FILTER = "你没有这个数据源的使用授权，不能让联动作用到更多图表，请排除新加的图表";

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    PasswordEncoder passwords;

    /** Same field name as in {@code ChartAccessIT}, so that both share one application context. */
    @MockitoBean
    MetadataSyncExecutor syncExecutor;

    private ApiClient admin;
    private long adminId;
    private long editorId;
    private ApiClient editor;
    private long datasource;
    private long dataset;

    @BeforeEach
    void setUp() throws Exception {
        admin = login(TestcontainersConfig.ADMIN_USERNAME, TestcontainersConfig.ADMIN_PASSWORD);
        adminId = jdbc.sql("SELECT id FROM app_user WHERE username = ?").param(TestcontainersConfig.ADMIN_USERNAME)
                .query(Long.class).single();
        editorId = insertUser(Role.EDITOR);
        editor = loginAs(editorId);
        datasource = insertDatasource("GRANTED");
        dataset = insertDataset("TABLE", datasource);
    }

    // ---- nothing stored yet: the way around the other checks (PR #479) -----------------------------------

    /** On an empty dashboard, where no chart has to be saved first; {@code hidden} is not in any other answer. */
    @ParameterizedTest
    @ValueSource(strings = {"TABLE", "SQL"})
    void anEmptyDashboardIsNoWayToTheValuesOfADataset(String kind, CapturedOutput output) throws Exception {
        long target = insertDataset(kind, datasource);
        long dashboard = saved(List.of(), List.of());
        // A grant for another datasource and somebody else's grant for this one do not help.
        insertGrant(insertDatasource("GRANTED"), editorId);
        insertGrant(datasource, insertUser(Role.EDITOR));
        List<Map<String, Object>> filters = List.of(select("f", target, field(target, "region")),
                select("f", target, field(target, "hidden")), range("f", target, field(target, "day")),
                // With a grant these are told apart.
                select("f", target, MISSING), select("f", target, field(target, "day")),
                select("f", target, field(target, "odd")));

        for (Map<String, Object> filter : filters) {
            assertNotGranted(create(List.of(), List.of(filter)), "filters[0].fieldId", NEW_FILTER);
            assertNotGranted(update(dashboard, List.of(), List.of(filter)), "filters[0].fieldId", NEW_FILTER);
        }
        assertThat(denials(output)).hasSize(2 * filters.size()).containsOnly("datasourceId=" + datasource + " entry=-");

        // The next request after the grant.
        insertGrant(datasource, editorId);
        for (Map<String, Object> filter : filters.subList(0, 3)) {
            ok(editor.send(create(List.of(), List.of(filter))), 201);
        }
        assertFieldError(editor.send(update(dashboard, List.of(), List.of(filters.get(3)))), "filters[0].fieldId",
                "NOT_FOUND");
        assertFieldError(editor.send(update(dashboard, List.of(), List.of(filters.get(4)))), "filters[0].type",
                "TYPE_MISMATCH");
        assertFieldError(editor.send(update(dashboard, List.of(), List.of(filters.get(5)))), "filters[0].fieldId",
                "TYPE_MISMATCH");
        ok(editor.send(update(dashboard, List.of(), List.of(filters.get(1)))), 200);
        assertThat(jdbc.sql("SELECT access_mode FROM datasource WHERE id = ?").param(datasource).query(String.class)
                .single()).isEqualTo("GRANTED");
    }

    @Test
    void anOpenDatasourceNeedsNoGrant() throws Exception {
        long open = insertDataset("TABLE", insertDatasource("ALL_EDITORS"));
        long chart = insertChart(open, "region");

        ok(editor.send(create(List.of(source(chart, dimensions(open, "region"))),
                List.of(select("f", open, field(open, "region"))))), 201);
    }

    /** Others' charts of the dataset may be placed, but not become a source. */
    @Test
    void aNewDashboardMayShowChartsButNotFilterThem() throws Exception {
        long a = insertChart(dataset, "region");
        long b = insertChart(dataset, "region");

        ok(editor.send(create(List.of(item(a), item(b)), List.of())), 201);
        assertNotGranted(create(List.of(item(b), source(a, dimensions(dataset, "region"))), List.of()),
                "layout[1].crossFilter.fields", NEW_CROSS_FILTER);
        // Neither what the chart offers nor whether the field exists is told.
        assertNotGranted(create(List.of(source(a, List.of(Map.of("fieldId", MISSING)), MISSING)), List.of()),
                "layout[0].crossFilter.fields", NEW_CROSS_FILTER);
    }

    // ---- a dashboard from before the grant was taken away -------------------------------------------------

    @Test
    void savingTheSameOrLessStaysPossible() throws Exception {
        long a = insertChart(dataset, "region");
        long b = insertChart(dataset, "region");
        long c = insertChart(dataset, "region");
        Object fields = dimensions(dataset, "region");
        Map<String, Object> filter = select("f", dataset, field(dataset, "region"), c);
        Map<String, Object> days = range("d", dataset, field(dataset, "day"));
        long dashboard = saved(List.of(source(a, fields, c), item(b), item(c)), List.of(filter, days));

        // Exactly what the page got, as it sends it.
        JsonNode page = ok(editor.send(request("/api/dashboards/" + dashboard).GET()), 200);
        ok(editor.send(update(dashboard, page.get("layout"), page.get("filters"))), 200);
        // Renamed.
        ok(editor.send(put(dashboard, Map.of("name", uniqueName(), "description", "new", "layout", page.get("layout"),
                "filters", page.get("filters"), "version", 1))), 200);
        // Moved and in another order, with another ID, name and default value, and more of them.
        Map<String, Object> moved = source(a, fields, c);
        moved.put("y", 12);
        Map<String, Object> sameFilter = select("renamed", dataset, field(dataset, "region"), c);
        sameFilter.putAll(Map.of("name", "Other", "multiple", true, "defaultValues", List.of("x", "y")));
        ok(editor.send(update(dashboard, List.of(item(c), moved, item(b)), List.of(days, sameFilter, filter))), 200);
        // One more chart, excluded everywhere.
        long d = insertChart(dataset, "region");
        ok(editor.send(update(dashboard, List.of(source(a, fields, c, d), item(b), item(c), item(d)),
                List.of(select("f", dataset, field(dataset, "region"), c, d)))), 200);
        // Fewer charts for each, then fewer charts, then no cross filter, then nothing.
        ok(editor.send(update(dashboard, List.of(source(a, fields, b, c), item(b), item(c)),
                List.of(select("f", dataset, field(dataset, "region"), b, c)))), 200);
        ok(editor.send(update(dashboard, List.of(source(a, fields)), List.of(select("f", dataset, field(dataset, "region"))))),
                200);
        ok(editor.send(update(dashboard, List.of(item(a)), List.of())), 200);
        ok(editor.send(update(dashboard, List.of(), List.of())), 200);

        // And what is gone does not come back.
        assertNotGranted(update(dashboard, List.of(), List.of(filter)), "filters[0].fieldId", NEW_FILTER);
        assertNotGranted(update(dashboard, List.of(source(a, fields)), List.of()), "layout[0].crossFilter.fields",
                NEW_CROSS_FILTER);
        assertThat(editor.send(request("/api/dashboards/" + dashboard).DELETE()).statusCode()).isEqualTo(204);
    }

    @Test
    void aStoredFilterCannotBecomeAnotherOne() throws Exception {
        long day = field(dataset, "day");
        Map<String, Object> filter = select("f", dataset, field(dataset, "region"));
        Map<String, Object> days = range("d", dataset, day);
        long dashboard = saved(List.of(), List.of(filter, days));
        long sql = insertDataset("SQL", datasource);

        // The same ID with another field, or a dataset next to it.
        assertNotGranted(update(dashboard, List.of(), List.of(select("f", dataset, field(dataset, "hidden")), days)),
                "filters[0].fieldId", NEW_FILTER);
        assertNotGranted(update(dashboard, List.of(), List.of(filter, select("d", sql, field(sql, "region")))),
                "filters[1].fieldId", NEW_FILTER);
        // One more next to the stored ones.
        assertNotGranted(update(dashboard, List.of(), List.of(filter, days, select("g", dataset, field(dataset, "hidden")))),
                "filters[2].fieldId", NEW_FILTER);
        // The type of the field has changed: a range of days would become a list of all values.
        jdbc.sql("UPDATE dataset_field SET data_type = 'STRING' WHERE id = ?").param(day).update();
        assertNotGranted(update(dashboard, List.of(), List.of(filter, select("d", dataset, day))),
                "filters[1].fieldId", NEW_FILTER);
    }

    @Test
    void storedConditionsCannotReachMoreCharts() throws Exception {
        long a = insertChart(dataset, "region");
        long b = insertChart(dataset, "region");
        long added = insertChart(dataset, "region");
        long region = field(dataset, "region");
        Object fields = dimensions(dataset, "region");
        Map<String, Object> filter = select("f", dataset, region, b);
        long dashboard = saved(List.of(source(a, fields, b), item(b)), List.of(filter));

        // The excluded chart back.
        assertNotGranted(update(dashboard, List.of(source(a, fields, b), item(b)), List.of(select("f", dataset, region))),
                "filters[0].excludedChartIds", WIDER_FILTER);
        assertNotGranted(update(dashboard, List.of(source(a, fields), item(b)), List.of(filter)),
                "layout[0].crossFilter.excludedChartIds", WIDER_CROSS_FILTER);
        // A new chart that is not excluded.
        assertNotGranted(update(dashboard, List.of(source(a, fields, b, added), item(b), item(added)), List.of(filter)),
                "filters[0].excludedChartIds", WIDER_FILTER);
        assertNotGranted(update(dashboard, List.of(source(a, fields, b), item(b), item(added)),
                List.of(select("f", dataset, region, b, added))), "layout[0].crossFilter.excludedChartIds",
                WIDER_CROSS_FILTER);
        // Another cross filter field.
        assertNotGranted(update(dashboard, List.of(source(a, dimensions(dataset, "hidden"), b), item(b)), List.of(filter)),
                "layout[0].crossFilter.fields", NEW_CROSS_FILTER);

        // A chart that was taken off is a new one, also when it was not excluded before.
        long wide = saved(List.of(source(a, fields), item(b)), List.of(select("f", dataset, region)));
        ok(editor.send(update(wide, List.of(source(a, fields)), List.of(select("f", dataset, region)))), 200);
        assertNotGranted(update(wide, List.of(source(a, fields, b), item(b)), List.of(select("f", dataset, region))),
                "filters[0].excludedChartIds", WIDER_FILTER);
        assertNotGranted(update(wide, List.of(source(a, fields), item(b)), List.of(select("f", dataset, region, b))),
                "layout[0].crossFilter.excludedChartIds", WIDER_CROSS_FILTER);

        insertGrant(datasource, editorId);
        ok(editor.send(update(wide, List.of(source(a, fields), item(b)), List.of(select("f", dataset, region)))), 200);
    }

    /** Both ways a cross filter is suspended, and comes back without the dashboard being saved. */
    enum Suspension {
        CHART("UPDATE chart SET spec = jsonb_set(spec, '{dimensions}', '[]') WHERE id = ?",
                "UPDATE chart SET spec = jsonb_set(spec, '{dimensions}', ?::jsonb) WHERE id = ?"),
        FIELD("UPDATE dataset_field SET data_type = 'DECIMAL' WHERE id = ?",
                "UPDATE dataset_field SET data_type = 'STRING' WHERE id = ?");

        final String suspend;
        final String resume;

        Suspension(String suspend, String resume) {
            this.suspend = suspend;
            this.resume = resume;
        }
    }

    @ParameterizedTest
    @EnumSource(Suspension.class)
    void aSuspendedCrossFilterCannotReachMoreChartsEither(Suspension how) throws Exception {
        long a = insertChart(dataset, "region");
        long b = insertChart(dataset, "region");
        long added = insertChart(dataset, "region");
        Object fields = dimensions(dataset, "region");
        long dashboard = saved(List.of(source(a, fields, b), item(b)), List.of());
        long changed = how == Suspension.CHART ? a : field(dataset, "region");
        jdbc.sql(how.suspend).param(changed).update();
        assertThat(stale(dashboard)).isTrue();

        assertNotGranted(update(dashboard, List.of(source(a, fields, b), item(b), item(added)), List.of()),
                "layout[0].crossFilter.excludedChartIds", WIDER_CROSS_FILTER);
        assertNotGranted(update(dashboard, List.of(source(a, fields), item(b)), List.of()),
                "layout[0].crossFilter.excludedChartIds", WIDER_CROSS_FILTER);
        // As it is, and less.
        ok(editor.send(update(dashboard, List.of(source(a, fields, b), item(b)), List.of())), 200);
        ok(editor.send(update(dashboard, List.of(item(b), source(a, fields, b, added), item(added)), List.of())), 200);

        if (how == Suspension.CHART) {
            jdbc.sql(how.resume).params(JSON.writeValueAsString(fields), a).update();
        } else {
            jdbc.sql(how.resume).param(changed).update();
        }
        assertThat(ok(admin.send(request("/api/dashboards/" + dashboard).GET()), 200)
                .at("/layout/1/crossFilter/stale").asBoolean()).isFalse();
    }

    /** Both sides are compared by the datasets the charts have now, so somebody else's change is no violation. */
    @Test
    void chartsThatWereMovedToTheDatasetSinceDoNotBlockSaving() throws Exception {
        long open = insertDataset("TABLE", insertDatasource("ALL_EDITORS"));
        long a = insertChart(open, "region");
        long b = insertChart(open, "region");
        long c = insertChart(dataset, "region");
        Object fields = dimensions(open, "region");
        Map<String, Object> filter = select("f", dataset, field(dataset, "region"));
        long dashboard = saved(List.of(source(a, fields), item(b), item(c)), List.of(filter));
        jdbc.sql("UPDATE chart SET dataset_id = ? WHERE id IN (?, ?)").params(dataset, a, b).update();

        ok(editor.send(update(dashboard, List.of(source(a, fields), item(b), item(c)), List.of(filter))), 200);
        long added = insertChart(dataset, "region");
        assertNotGranted(update(dashboard, List.of(source(a, fields), item(b), item(c), item(added)),
                List.of(select("f", dataset, field(dataset, "region"), added))),
                "layout[0].crossFilter.excludedChartIds", WIDER_CROSS_FILTER);
    }

    // ---- order of checks and other roles ------------------------------------------------------------------

    @Test
    void ownerAndVersionComeFirstAndOtherProblemsAreStillTold(CapturedOutput output) throws Exception {
        long other = insertDatasource("GRANTED");
        long otherDataset = insertDataset("SQL", other);
        long own = saved(List.of(), List.of());
        long foreign = publicDashboard(admin, ok(admin.send(create(List.of(), List.of())), 201)).get("id").asLong();
        List<Map<String, Object>> refused = List.of(select("f", dataset, field(dataset, "region")));

        assertUnchanged(editor, update(foreign, List.of(), refused), 403, "FORBIDDEN");
        assertUnchanged(editor, update(MISSING, List.of(), refused, 0), 404, "NOT_FOUND");
        assertUnchanged(editor, update(own, List.of(), refused, 7), 409, "VERSION_CONFLICT");
        assertThat(denials(output)).isEmpty();

        JsonNode errors = JSON.readTree(assertUnchanged(editor, create(List.of(item(MISSING)), List.of(
                select("a", MISSING, MISSING), select("b", dataset, MISSING), select("c", dataset, field(dataset, "region")),
                select("d", otherDataset, field(otherDataset, "region")))), 400, "VALIDATION_FAILED").body())
                .get("fieldErrors");
        assertThat(errors.valueStream().map(e -> e.get("field").asString() + " " + e.get("code").asString()))
                .containsExactly("layout[0].chartId NOT_FOUND", "filters[0].datasetId NOT_FOUND",
                        "filters[1].fieldId NOT_GRANTED", "filters[2].fieldId NOT_GRANTED",
                        "filters[3].fieldId NOT_GRANTED");
        // One line for each datasource, without its name.
        assertThat(denials(output))
                .containsExactlyInAnyOrder("datasourceId=" + datasource + " entry=-", "datasourceId=" + other + " entry=-");
    }

    @Test
    void anAdminNeedsNoGrantOnAnybodysDashboard(CapturedOutput output) throws Exception {
        long a = insertChart(dataset, "region");
        long b = insertChart(dataset, "region");
        long dashboard = saved(List.of(item(a)), List.of());
        Object layout = List.of(source(a, dimensions(dataset, "region")), item(b));
        List<Map<String, Object>> filters = List.of(select("f", dataset, field(dataset, "region")),
                select("g", dataset, field(dataset, "hidden")));

        ok(admin.send(create(layout, filters)), 201);
        ok(admin.send(update(dashboard, layout, filters)), 200);
        assertFieldError(admin.send(update(dashboard, layout, List.of(select("f", dataset, MISSING)))),
                "filters[0].fieldId", "NOT_FOUND");
        // What an ADMIN saved on it is then what the owner may keep.
        ok(editor.send(update(dashboard, layout, filters)), 200);
        assertThat(denials(output)).isEmpty();
    }

    /** Refused by role as before, with or without a grant; reading is as before too. */
    @Test
    void aViewerStillReadsButDoesNotSave() throws Exception {
        long a = insertChart(dataset, "region");
        List<Map<String, Object>> layout = List.of(source(a, dimensions(dataset, "region")));
        List<Map<String, Object>> filters = List.of(select("f", dataset, field(dataset, "region")));
        long dashboard = saved(layout, filters);
        publicDashboard(admin, detail(admin, dashboard));
        long viewerId = insertUser(Role.VIEWER);
        ApiClient viewer = loginAs(viewerId);

        for (boolean granted : List.of(false, true)) {
            if (granted) {
                insertGrant(datasource, viewerId);
            }
            assertUnchanged(viewer, create(layout, filters), 403, "FORBIDDEN");
            assertUnchanged(viewer, update(dashboard, layout, filters), 403, "FORBIDDEN");
            JsonNode full = detail(admin, dashboard);
            assertThat(detail(editor, dashboard)).isEqualTo(full);
            // All of it but the visibility of its charts.
            assertThat(full.at("/charts/0/visibility").asString()).isEqualTo("ALL_USERS");
            ((ObjectNode) full.at("/charts/0")).remove("visibility");
            assertThat(detail(viewer, dashboard)).isEqualTo(full);
        }
    }

    // ---- visibility in the responses ---------------------------------------------------------------------

    /** openapi {@code VisibleUserCount}. {@link DashboardVisibilityIT} has who sees the dashboard at all. */
    @Test
    void onlyWhoeverMayChangeADashboardIsToldHowManyUsersSeeIt() throws Exception {
        String prefix = uniqueName();
        // Disabled and promoted users count as well: the number is that of the list.
        long[] listed = {insertUser(Role.VIEWER), insertUser(Role.EDITOR), insertUser(Role.ADMIN)};
        jdbc.sql("UPDATE app_user SET enabled = false WHERE id = ?").param(listed[0]).update();
        List<ApiClient> others = List.of(loginAs(insertUser(Role.EDITOR)), loginAs(insertUser(Role.VIEWER)));
        long readerId = insertUser(Role.EDITOR);
        ApiClient reader = loginAs(readerId);

        JsonNode created = ok(editor.send(request("/api/dashboards").POST(body(Map.of("name", prefix, "layout",
                List.of(), "filters", List.of(), "visibility", "SPECIFIC_USERS")))), 201);
        assertVisibility(created, "ALL_USERS", null);
        long dashboard = created.get("id").asLong();

        setVisibility("dashboard", dashboard, "SPECIFIC_USERS");
        for (Integer count : List.of(0, 3)) {
            if (count > 0) {
                for (long user : listed) {
                    jdbc.sql("INSERT INTO dashboard_visibility_user VALUES (?, ?, ?, 'admin', now())")
                            .params(dashboard, user, adminId).update();
                }
            }
            for (ApiClient manager : List.of(editor, admin)) {
                assertVisibility(detail(manager, dashboard), "SPECIFIC_USERS", count);
                assertVisibility(list(manager, prefix, "").at("/items/0"), "SPECIFIC_USERS", count);
            }
            for (ApiClient other : others) {
                assertError(other.send(request("/api/dashboards/" + dashboard).GET()), 403, "RESOURCE_NOT_VISIBLE");
                assertPage(list(other, prefix, ""), 0);
            }
        }
        jdbc.sql("UPDATE dashboard_visibility_user SET user_id = ? WHERE dashboard_id = ? AND user_id = ?")
                .params(readerId, dashboard, listed[1]).update();
        assertVisibility(detail(reader, dashboard), "SPECIFIC_USERS", null);
        assertVisibility(list(reader, prefix, "").at("/items/0"), "SPECIFIC_USERS", null);

        // Saving neither takes the visibility from the request nor touches the list.
        JsonNode saved = ok(editor.send(put(dashboard, Map.of("name", prefix, "layout", List.of(), "filters",
                List.of(), "version", 0, "visibility", "ALL_USERS"))), 200);
        assertVisibility(saved, "SPECIFIC_USERS", 3);
        assertThat(detail(editor, dashboard)).isEqualTo(saved);

        // The list stays, but does not count.
        setVisibility("dashboard", dashboard, "ALL_USERS");
        assertVisibility(detail(editor, dashboard), "ALL_USERS", null);
        assertVisibility(list(editor, prefix, "").at("/items/0"), "ALL_USERS", null);

        setVisibility("dashboard", dashboard, "SPECIFIC_USERS");
        jdbc.sql("UPDATE app_user SET role = 'VIEWER' WHERE id = ?").param(editorId).update();
        assertError(editor.send(request("/api/dashboards/" + dashboard).GET()), 403, "RESOURCE_NOT_VISIBLE");
        assertPage(list(editor, prefix, ""), 0);
    }

    /**
     * The visibility is only for whoever may change the dashboard, also when the chart is somebody else's, and only for a
     * chart they can see: {@code accessible} says the same as the chart's own endpoint.
     */
    @Test
    void theChartsOfADashboardTellTheirVisibilityToItsOwnerAndAdministrators() throws Exception {
        long open = insertChart(dataset, "region");
        long restricted = insertChart(dataset, "region");
        setVisibility("chart", restricted, "SPECIFIC_USERS");
        jdbc.sql("INSERT INTO chart_visibility_user VALUES (?, ?, ?, 'admin', now())")
                .params(restricted, editorId, adminId).update();
        List<Map<String, Object>> layout = List.of(item(restricted), item(open));

        JsonNode created = ok(editor.send(create(layout, List.of())), 201);
        long dashboard = created.get("id").asLong();
        // For the readers below.
        publicDashboard(editor, created);
        JsonNode updated = ok(editor.send(update(dashboard, layout, List.of())), 200);
        for (JsonNode answer : List.of(created, updated, detail(editor, dashboard), detail(admin, dashboard))) {
            assertThat(answer.at("/charts/0/visibility").asString()).isEqualTo("SPECIFIC_USERS");
            assertThat(answer.at("/charts/1/visibility").asString()).isEqualTo("ALL_USERS");
            assertThat(answer.get("charts").valueStream()).allMatch(chart -> chart.get("accessible").asBoolean());
        }
        for (Role role : List.of(Role.EDITOR, Role.VIEWER)) {
            ApiClient reader = loginAs(insertUser(role));
            JsonNode charts = detail(reader, dashboard).get("charts");
            assertThat(charts).hasSize(2);
            for (JsonNode chart : charts) {
                assertThat(chart.has("visibility")).isFalse();
                assertThat(chart.get("accessible").asBoolean()).isEqualTo(chart.get("id").asLong() != restricted);
                HttpResponse<String> own = reader.send(request("/api/charts/" + chart.get("id").asLong()).GET());
                if (chart.get("id").asLong() == restricted) {
                    assertError(own, 403, "RESOURCE_NOT_VISIBLE");
                } else {
                    ok(own, 200);
                }
            }
        }

        // Off the list of the chart, the owner of the dashboard still has it there, but learns nothing about it.
        jdbc.sql("DELETE FROM chart_visibility_user WHERE chart_id = ?").param(restricted).update();
        JsonNode masked = detail(editor, dashboard).get("charts");
        assertThat(masked.at("/0/accessible").asBoolean()).isFalse();
        assertThat(masked.get(0).has("visibility")).isFalse();
        assertThat(masked.at("/1/visibility").asString()).isEqualTo("ALL_USERS");
        assertThat(detail(admin, dashboard).at("/charts/0/visibility").asString()).isEqualTo("SPECIFIC_USERS");
    }

    // ---- the datasourceId filter -------------------------------------------------------------------------

    @Test
    void anAdminListsWhatIsPublishedOfADatasource() throws Exception {
        String prefix = uniqueName();
        long sql = insertDataset("SQL", datasource);
        long open = insertDataset("TABLE", insertDatasource("ALL_EDITORS"));
        long chart = insertChart(dataset, "region");
        long sqlChart = insertChart(sql, "region");
        long staleChart = insertChart(dataset, "region");
        long openChart = insertChart(open, "region");
        Map<String, Object> filter = select("f", dataset, field(dataset, "region"));
        Map<String, Object> openFilter = select("o", open, field(open, "region"));
        Map<String, Object> openSource = source(openChart, dimensions(open, "region"));

        long filterOnly = createAs(prefix + "-a", List.of(), List.of(filter));
        long crossFilterOnly = createAs(prefix + "-b", List.of(source(sqlChart, dimensions(sql, "region"))), List.of());
        long suspendedOnly = createAs(prefix + "-c", List.of(source(staleChart, dimensions(dataset, "region")),
                openSource), List.of(openFilter));
        // Everything, each of them more than once and next to those of the other datasource.
        long all = createAs(prefix + "-d", List.of(openSource, source(chart, dimensions(dataset, "region")),
                source(sqlChart, dimensions(sql, "region")), source(staleChart, dimensions(dataset, "region"))),
                List.of(filter, openFilter, select("g", sql, field(sql, "region"))));
        // Only shows its charts, or publishes another datasource.
        long shown = createAs(prefix + "-e", List.of(item(chart), item(sqlChart), openSource), List.of(openFilter));
        long nothing = createAs(prefix + "-f", List.of(), List.of());
        // Stored before v1.3: no crossFilter key at all.
        jdbc.sql("UPDATE dashboard SET layout = ?::jsonb WHERE id = ?").params("[{\"chartId\": " + chart
                + ", \"x\": 0, \"y\": 0, \"w\": 6, \"h\": 4}]", nothing).update();
        jdbc.sql("UPDATE chart SET spec = jsonb_set(spec, '{dimensions}', '[]') WHERE id = ?").param(staleChart).update();
        String only = "&datasourceId=" + datasource;

        JsonNode unfiltered = list(admin, prefix, "");
        assertPage(unfiltered, 6, filterOnly, crossFilterOnly, suspendedOnly, all, shown, nothing);
        assertThat(unfiltered.get("items")).allSatisfy(i -> assertThat(i.has("datasourceUsage")).isFalse());

        JsonNode page = list(admin, prefix, only);
        assertPage(page, 4, filterOnly, crossFilterOnly, suspendedOnly, all);
        assertUsage(page, 0, 1, 0, 0);
        assertUsage(page, 1, 0, 1, 0);
        assertUsage(page, 2, 0, 1, 1);
        assertUsage(page, 3, 2, 3, 1);
        assertThat(page.at("/items/3/chartCount").asInt()).isEqualTo(4);

        assertPage(list(admin, prefix, only + "&size=3"), 4, filterOnly, crossFilterOnly, suspendedOnly);
        JsonNode second = list(admin, prefix, only + "&size=3&page=2");
        assertPage(second, 4, all);
        assertUsage(second, 0, 2, 3, 1);
        assertPage(list(admin, prefix, only + "&size=3&page=3"), 4);
        assertPage(list(admin, prefix + "-b", only), 1, crossFilterOnly);
        // The filter alone.
        assertPage(ok(admin.send(request("/api/dashboards?sort=name,asc" + only).GET()), 200), 4, filterOnly,
                crossFilterOnly, suspendedOnly, all);
    }

    /** Nothing on it is an empty list, not an unfiltered one. */
    @Test
    void aDatasourceWithNothingPublishedHasNoDashboards() throws Exception {
        long withoutCharts = insertDatasource("GRANTED");
        insertDataset("TABLE", withoutCharts);
        createAs(uniqueName(), List.of(item(insertChart(dataset, "region"))), List.of());

        for (long empty : List.of(datasource, withoutCharts, insertDatasource("GRANTED"), MISSING)) {
            assertPage(ok(admin.send(request("/api/dashboards?datasourceId=" + empty).GET()), 200), 0);
        }
    }

    /** Whatever they may use, and whether or not it exists; an invalid value is told first (openapi). */
    @ParameterizedTest
    @EnumSource(value = Role.class, names = {"EDITOR", "VIEWER"})
    void onlyAnAdminMayFilterByDatasource(Role role) throws Exception {
        long userId = insertUser(role);
        insertGrant(datasource, userId);
        ApiClient client = loginAs(userId);

        for (long id : List.of(datasource, insertDatasource("GRANTED"), insertDatasource("ALL_EDITORS"), MISSING)) {
            assertError(client.send(request("/api/dashboards?datasourceId=" + id).GET()), 403, "FORBIDDEN");
        }
        for (ApiClient any : List.of(client, admin)) {
            assertError(any.send(request("/api/dashboards?datasourceId=0").GET()), 400, "VALIDATION_FAILED");
            assertError(any.send(request("/api/dashboards?datasourceId=-1").GET()), 400, "VALIDATION_FAILED");
            assertError(any.send(request("/api/dashboards?datasourceId=abc").GET()), 400, "BAD_REQUEST");
        }
        assertError(new ApiClient(port).send(request("/api/dashboards?datasourceId=" + datasource).GET()), 401,
                "UNAUTHENTICATED");

        // Without it, they see what an ADMIN sees.
        String prefix = uniqueName();
        long dashboard = createAs(prefix, List.of(), List.of(select("f", dataset, field(dataset, "region"))));
        publicDashboard(admin, detail(admin, dashboard));
        assertPage(list(client, prefix, ""), 1, dashboard);
        assertThat(list(client, prefix, "")).isEqualTo(list(admin, prefix, ""));
    }

    // ---- helpers -----------------------------------------------------------------------------------------

    /** Everything a refused request must not change. */
    private record State(List<Map<String, Object>> dashboards, Set<Map<String, Object>> charts,
            Set<Map<String, Object>> filterUsage, int auditRows) {
    }

    private State state() {
        return new State(
                jdbc.sql("SELECT * FROM dashboard ORDER BY id").query().listOfRows(),
                new HashSet<>(jdbc.sql("SELECT * FROM dashboard_chart").query().listOfRows()),
                new HashSet<>(jdbc.sql("SELECT * FROM dashboard_filter_usage").query().listOfRows()),
                jdbc.sql("SELECT count(*) FROM audit_log WHERE action NOT LIKE 'LOG%'").query(Integer.class).single());
    }

    /** This one error, no names, and nothing changed. */
    private void assertNotGranted(HttpRequest.Builder request, String field, String message) throws Exception {
        HttpResponse<String> response = assertUnchanged(editor, request, 400, "VALIDATION_FAILED");
        assertThat(JSON.readTree(response.body()).get("fieldErrors")).isEqualTo(JSON.valueToTree(
                List.of(Map.of("field", field, "code", "NOT_GRANTED", "message", message))));
        assertThat(response.body()).doesNotContain(PREFIX);
    }

    private HttpResponse<String> assertUnchanged(ApiClient client, HttpRequest.Builder request, int status, String code)
            throws Exception {
        State before = state();
        HttpResponse<String> response = client.send(request);
        assertError(response, status, code);
        assertThat(state()).isEqualTo(before);
        return response;
    }

    /** What follows {@code datasource.access_denied}, up to the end of the message, in any log format. */
    private static List<String> denials(CapturedOutput output) {
        return Pattern.compile("datasource\\.access_denied ([^\"\\n]*)").matcher(output.getAll()).results()
                .map(match -> match.group(1)).toList();
    }

    /** The EDITOR's dashboard, saved while they had a grant for the datasource that is gone now. */
    private long saved(List<?> layout, List<?> filters) throws Exception {
        insertGrant(datasource, editorId);
        long id = ok(editor.send(create(layout, filters)), 201).get("id").asLong();
        jdbc.sql("DELETE FROM datasource_grant WHERE datasource_id = ? AND user_id = ?").params(datasource, editorId)
                .update();
        return id;
    }

    private long createAs(String name, List<?> layout, List<?> filters) throws Exception {
        return ok(admin.send(request("/api/dashboards").POST(body(
                Map.of("name", name, "layout", layout, "filters", filters)))), 201).get("id").asLong();
    }

    private boolean stale(long dashboard) throws Exception {
        return ok(editor.send(request("/api/dashboards/" + dashboard).GET()), 200)
                .at("/layout/0/crossFilter/stale").asBoolean();
    }

    private JsonNode detail(ApiClient client, long dashboard) throws Exception {
        return ok(client.send(request("/api/dashboards/" + dashboard).GET()), 200);
    }

    /** Straight in the database: other tests are about the endpoint. */
    private void setVisibility(String table, long id, String visibility) {
        jdbc.sql("UPDATE " + table + " SET visibility = ? WHERE id = ?").params(visibility, id).update();
    }

    /** @param count {@code null}: not in the JSON at all */
    private static void assertVisibility(JsonNode dashboard, String visibility, Integer count) {
        assertThat(dashboard.get("visibility").asString()).isEqualTo(visibility);
        assertThat(dashboard.has("visibleUserCount")).isEqualTo(count != null);
        if (count != null) {
            assertThat(dashboard.get("visibleUserCount").asInt()).isEqualTo(count);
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

    private void insertGrant(long datasourceId, long user) {
        jdbc.sql("INSERT INTO datasource_grant VALUES (?, ?, ?, 'admin', now())").params(datasourceId, user, adminId)
                .update();
    }

    /** Owned by the ADMIN: {@code region} and {@code hidden} are text, {@code day} is a date, {@code odd} unknown. */
    private long insertDataset(String kind, long datasourceId) {
        boolean table = kind.equals("TABLE");
        long id = jdbc.sql("""
                INSERT INTO dataset (name, kind, datasource_id, source_schema, source_table, sql_text, owner_id,
                                     created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, now(), now()) RETURNING id""")
                .params(uniqueName(), kind, datasourceId, table ? "sample" : null, table ? "orders" : null,
                        table ? null : "SELECT 1 AS n", adminId).query(Long.class).single();
        jdbc.sql("""
                INSERT INTO dataset_field (dataset_id, column_name, ordinal, db_type, data_type, tz_aware, display_name,
                                           role, default_aggregation, hidden)
                VALUES (:id, 'region', 1, 'text', 'STRING', false, 'region', 'DIMENSION', NULL, false),
                       (:id, 'hidden', 2, 'text', 'STRING', false, 'hidden', 'DIMENSION', NULL, true),
                       (:id, 'day', 3, 'date', 'DATE', false, 'day', 'DIMENSION', NULL, false),
                       (:id, 'odd', 4, 'point', 'UNKNOWN', false, 'odd', 'DIMENSION', NULL, false)""")
                .param("id", id).update();
        return id;
    }

    private long field(long datasetId, String column) {
        return jdbc.sql("SELECT id FROM dataset_field WHERE dataset_id = ? AND column_name = ?").params(datasetId, column)
                .query(Long.class).single();
    }

    /** A summary table of the ADMIN by this column, as saving it would write it. */
    private long insertChart(long datasetId, String column) {
        long id = jdbc.sql("""
                INSERT INTO chart (name, chart_type, dataset_id, spec_version, spec, owner_id, created_at, updated_at)
                VALUES (?, 'TABLE', ?, 1, ?::jsonb, ?, now(), now()) RETURNING id""")
                .params(uniqueName(), datasetId, JSON.writeValueAsString(Map.of("specVersion", 1, "chartType", "TABLE",
                        "mode", "AGGREGATE", "datasetId", datasetId, "dimensions", dimensions(datasetId, column))), adminId)
                .query(Long.class).single();
        jdbc.sql("INSERT INTO chart_field_usage (chart_id, field_id) VALUES (?, ?)").params(id, field(datasetId, column))
                .update();
        return id;
    }

    private List<Map<String, Object>> dimensions(long datasetId, String column) {
        return List.of(Map.of("fieldId", field(datasetId, column)));
    }

    private static Map<String, Object> item(long chart) {
        return new LinkedHashMap<>(Map.of("chartId", chart, "x", 0, "y", 0, "w", 6, "h", 4));
    }

    private static Map<String, Object> source(long chart, Object fields, Long... excluded) {
        Map<String, Object> item = item(chart);
        item.put("crossFilter", Map.of("fields", fields, "excludedChartIds", List.of(excluded)));
        return item;
    }

    private static Map<String, Object> select(String id, long datasetId, long fieldId, Long... excluded) {
        return new LinkedHashMap<>(Map.of("id", id, "name", id, "type", "SELECT", "datasetId", datasetId, "fieldId",
                fieldId, "excludedChartIds", List.of(excluded)));
    }

    private static Map<String, Object> range(String id, long datasetId, long fieldId) {
        Map<String, Object> filter = select(id, datasetId, fieldId);
        filter.put("type", "DATE_RANGE");
        return filter;
    }

    private HttpRequest.Builder create(Object layout, Object filters) {
        return request("/api/dashboards").POST(body(Map.of("name", uniqueName(), "layout", layout, "filters", filters)));
    }

    /** With the version it has now. */
    private HttpRequest.Builder update(long dashboard, Object layout, Object filters) {
        return update(dashboard, layout, filters, jdbc.sql("SELECT version FROM dashboard WHERE id = ?").param(dashboard)
                .query(Long.class).single());
    }

    private HttpRequest.Builder update(long dashboard, Object layout, Object filters, long version) {
        return put(dashboard, Map.of("name", PREFIX + "same", "layout", layout, "filters", filters, "version", version));
    }

    private HttpRequest.Builder put(long dashboard, Map<String, ?> body) {
        return request("/api/dashboards/" + dashboard).PUT(body(body));
    }

    private ApiClient loginAs(long userId) throws Exception {
        return login(jdbc.sql("SELECT username FROM app_user WHERE id = ?").param(userId).query(String.class).single(),
                PASSWORD);
    }

    /** Each login comes from its own client IP (rate limit). */
    private ApiClient login(String username, String password) throws Exception {
        ApiClient client = new ApiClient(port).withCsrf();
        int n = SEQUENCE.incrementAndGet();
        ok(client.send(request("/api/auth/login").header("X-Forwarded-For", "198.28." + n / 250 + "." + (n % 250 + 1))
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
        return ok(client.send(request("/api/dashboards?sort=name,asc&q=" + q + parameters).GET()), 200);
    }

    private static void assertPage(JsonNode page, long total, Long... ids) {
        List<Long> items = new ArrayList<>();
        page.get("items").forEach(item -> items.add(item.get("id").asLong()));
        assertThat(items).containsExactly(ids);
        assertThat(page.get("total").asLong()).isEqualTo(total);
    }

    private static void assertUsage(JsonNode page, int item, int filters, int crossFilters, int staleCrossFilters) {
        assertThat(page.at("/items/" + item + "/datasourceUsage")).as("item %s", item).isEqualTo(JSON.valueToTree(Map.of(
                "filterCount", filters, "crossFilterCount", crossFilters, "staleCrossFilterCount", staleCrossFilters)));
    }

    private static JsonNode ok(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        return JSON.readTree(response.body());
    }

    private static void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(ok(response, status).get("code").asString()).isEqualTo(code);
    }

    /** Exactly this one. */
    private static void assertFieldError(HttpResponse<String> response, String field, String code) {
        assertError(response, 400, "VALIDATION_FAILED");
        JsonNode errors = JSON.readTree(response.body()).get("fieldErrors");
        assertThat(errors).as(response.body()).hasSize(1);
        assertThat(errors.at("/0/field").asString()).isEqualTo(field);
        assertThat(errors.at("/0/code").asString()).isEqualTo(code);
    }
}
