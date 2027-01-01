package org.aibi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.common.reference.ResourceRef;
import org.aibi.common.reference.ResourceType;
import org.aibi.common.security.AdminOnly;
import org.aibi.common.security.Role;
import org.aibi.datasource.metadata.MetadataSyncExecutor;
import org.aibi.support.ApiClient;
import org.aibi.support.ApiOperations;
import org.aibi.support.SamplePg;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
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
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * No endpoint without a decision what it does about charts, dashboards and reports that are only for some users (PRD
 * US-98, 架构 §2.18.4, 按人可见范围设计 §4.6, §7.2). Every endpoint, GETs included, has one {@code x-resource-visibility}
 * value: in {@link #NONE}, in {@link #ADMIN_ONLY}, or as a {@link Checked} one, for which a VIEWER and an EDITOR who
 * does not own the resource really send requests below, before and after they are put on its list. A new endpoint fails
 * the first test until somebody decides; the second one holds the decisions against openapi.yaml. Which roles are let in
 * and whether only the owner is comes from {@code x-roles} and {@code x-owner-check}, so these are held against the
 * application as well. The order of the checks, what is masked and the edge cases are tested in the
 * {@code *VisibilityIT} of each module.
 *
 * <p>The editor may use the datasource all the time: a grant opens nothing that is not visible.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Import(TestcontainersConfig.class)
class ResourceVisibilityCoverageIT {

    /** Same names as {@code x-resource-visibility} in openapi.yaml. */
    enum Visibility {
        NONE, ADMIN_ONLY, FILTERED, REQUIRED, REQUIRED_AND_MASKED_REFERENCES, MASKED_REFERENCES, DASHBOARD_AND_CHART,
        DASHBOARD_FILTER, REQUIRED_FOR_NEW_CHART
    }

    /** Nothing of a saved chart, dashboard or report in them. */
    private static final Set<String> NONE = Set.of(
            "GET /api/health",
            "GET /api/auth/csrf",
            "POST /api/auth/login",
            "POST /api/auth/logout",
            "GET /api/auth/me",
            "GET /api/users/options",
            "GET /api/datasources",
            "GET /api/datasources/{id}",
            "GET /api/datasources/{id}/tables",
            "GET /api/datasources/{id}/columns",
            "GET /api/datasources/{id}/table-preview",
            "GET /api/datasets",
            "POST /api/datasets",
            "GET /api/datasets/{id}",
            "PUT /api/datasets/{id}",
            "GET /api/datasets/{id}/preview",
            "GET /api/datasets/{id}/fields/{fieldId}/values",
            "POST /api/charts",
            "POST /api/charts/preview",
            "POST /api/charts/preview/sql",
            "POST /api/reports",
            "POST /api/reports/preview",
            "POST /api/reports/preview/sql",
            "POST /api/reports/template-import");

    /** ADMINs see everything, and nobody else gets in: tested with the roles of each module. */
    private static final Set<String> ADMIN_ONLY = Set.of(
            "GET /api/users",
            "POST /api/users",
            "GET /api/users/{id}",
            "PUT /api/users/{id}",
            "DELETE /api/users/{id}",
            "POST /api/users/{id}/reset-password",
            "POST /api/users/{id}/enable",
            "POST /api/users/{id}/disable",
            "POST /api/datasources",
            "POST /api/datasources/connection-test",
            "PUT /api/datasources/{id}",
            "DELETE /api/datasources/{id}",
            "GET /api/datasources/{id}/access",
            "PUT /api/datasources/{id}/access",
            "POST /api/datasources/{id}/sync",
            "POST /api/datasets/sql",
            "POST /api/datasets/sql/dry-run",
            "PUT /api/datasets/{id}/sql",
            "GET /api/audit-logs");

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    /** Of every name written here, for {@link #cleanUp}, and in no answer that refuses. */
    private static final String PREFIX = "visibility-coverage-";
    private static final String PASSWORD = "Pass-word-1";
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(90);
    private static final String REGION = "EAST";
    /** The three names of 按人可见范围设计 §6.4, written out: a change of the constants is a change of the API. */
    private static final Map<ResourceType, String> MASKED_NAMES = Map.of(
            ResourceType.CHART, "（无权查看的图表）",
            ResourceType.DASHBOARD, "（无权查看的仪表盘）",
            ResourceType.REPORT, "（无权查看的报表）");

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    PasswordEncoder passwords;

    @Autowired
    List<RequestMappingHandlerMapping> handlerMappings;

    /** Same field name as in {@code AuditCoverageIT}, so that both share one application context. */
    @MockitoBean
    MetadataSyncExecutor syncExecutor;

    private record User(long id, Role role, ApiClient client) {
    }

    /** What follows the path of the endpoint, the values of its path variables in order, and the body or {@code null}. */
    private record Sample(String query, List<Object> path, Map<String, ?> body) {

        static Sample get(Object... path) {
            return new Sample("", List.of(path), null);
        }

        static Sample with(Map<String, ?> body, Object... path) {
            return new Sample("", List.of(path), body);
        }
    }

    @FunctionalInterface
    private interface Arrangement {
        /** A request about this resource that would succeed for its owner, at its current version. */
        Sample prepare(ResourceVisibilityCoverageIT test, long id) throws Exception;
    }

    private static final Arrangement PATH_ONLY = (test, id) -> Sample.get(id);

    /** The endpoints that depend on who sees what; {@code entry} is what a refusal is logged with. */
    enum Checked {
        LIST_CHARTS("GET /api/charts", Visibility.FILTERED, ResourceType.CHART, null, null),
        LIST_DASHBOARDS("GET /api/dashboards", Visibility.FILTERED, ResourceType.DASHBOARD, null, null),
        LIST_REPORTS("GET /api/reports", Visibility.FILTERED, ResourceType.REPORT, null, null),

        GET_CHART("GET /api/charts/{id}", Visibility.REQUIRED, ResourceType.CHART, "-", PATH_ONLY),
        UPDATE_CHART("PUT /api/charts/{id}", Visibility.REQUIRED, ResourceType.CHART, "-",
                (test, id) -> Sample.with(Map.of("name", uniqueName(), "spec", spec(test.dataset), "version",
                        test.version(ResourceType.CHART, id)), id)),
        GET_CHART_DATA("GET /api/charts/{id}/data", Visibility.REQUIRED, ResourceType.CHART, "CHART_DATA", PATH_ONLY),
        EXPORT_CHART("POST /api/charts/{id}/export", Visibility.REQUIRED, ResourceType.CHART, "CHART_EXPORT", PATH_ONLY),
        GET_CHART_SQL("GET /api/charts/{id}/sql", Visibility.REQUIRED, ResourceType.CHART, "CHART_DATA", PATH_ONLY),
        GET_CHART_VISIBILITY("GET /api/charts/{id}/visibility", Visibility.REQUIRED, ResourceType.CHART, "-", PATH_ONLY),
        UPDATE_CHART_VISIBILITY("PUT /api/charts/{id}/visibility", Visibility.REQUIRED, ResourceType.CHART, "-",
                (test, id) -> test.opening(ResourceType.CHART, id)),
        DELETE_CHART("DELETE /api/charts/{id}", Visibility.REQUIRED_AND_MASKED_REFERENCES, ResourceType.CHART, "-",
                PATH_ONLY),

        GET_DASHBOARD("GET /api/dashboards/{id}", Visibility.REQUIRED, ResourceType.DASHBOARD, "-", PATH_ONLY),
        DELETE_DASHBOARD("DELETE /api/dashboards/{id}", Visibility.REQUIRED, ResourceType.DASHBOARD, "-", PATH_ONLY),
        GET_DASHBOARD_VISIBILITY("GET /api/dashboards/{id}/visibility", Visibility.REQUIRED, ResourceType.DASHBOARD, "-",
                PATH_ONLY),
        UPDATE_DASHBOARD_VISIBILITY("PUT /api/dashboards/{id}/visibility", Visibility.REQUIRED, ResourceType.DASHBOARD,
                "-", (test, id) -> test.opening(ResourceType.DASHBOARD, id)),
        CREATE_DASHBOARD("POST /api/dashboards", Visibility.REQUIRED_FOR_NEW_CHART, ResourceType.CHART, "-", null),
        UPDATE_DASHBOARD("PUT /api/dashboards/{id}", Visibility.REQUIRED_FOR_NEW_CHART, ResourceType.DASHBOARD, "-",
                (test, id) -> test.update(id, List.of(), List.of())),
        GET_DASHBOARD_CHART_DATA("POST /api/dashboards/{id}/charts/{chartId}/data", Visibility.DASHBOARD_AND_CHART,
                ResourceType.DASHBOARD, "DASHBOARD_CHART_DATA", null),
        EXPORT_DASHBOARD_CHART("POST /api/dashboards/{id}/charts/{chartId}/export", Visibility.DASHBOARD_AND_CHART,
                ResourceType.DASHBOARD, "DASHBOARD_CHART_EXPORT", null),
        /** Logged like the data of the chart: there is no entry of its own. */
        GET_DASHBOARD_CHART_SQL("POST /api/dashboards/{id}/charts/{chartId}/sql", Visibility.DASHBOARD_AND_CHART,
                ResourceType.DASHBOARD, "DASHBOARD_CHART_DATA", null),
        LIST_FILTER_VALUES("GET /api/dashboards/{id}/filters/{filterId}/values", Visibility.DASHBOARD_FILTER,
                ResourceType.DASHBOARD, "DASHBOARD_FILTER_VALUES", null),

        GET_REPORT("GET /api/reports/{id}", Visibility.REQUIRED, ResourceType.REPORT, "-", PATH_ONLY),
        UPDATE_REPORT("PUT /api/reports/{id}", Visibility.REQUIRED, ResourceType.REPORT, "-",
                (test, id) -> Sample.with(Map.of("name", uniqueName(), "template", template(test.dataset), "version",
                        test.version(ResourceType.REPORT, id)), id)),
        DELETE_REPORT("DELETE /api/reports/{id}", Visibility.REQUIRED, ResourceType.REPORT, "-", PATH_ONLY),
        GET_REPORT_TEMPLATE("GET /api/reports/{id}/template", Visibility.REQUIRED, ResourceType.REPORT, "-", PATH_ONLY),
        PUBLISH_REPORT("POST /api/reports/{id}/publish", Visibility.REQUIRED, ResourceType.REPORT, "-",
                (test, id) -> Sample.with(Map.of("version", test.version(ResourceType.REPORT, id)), id)),
        UNPUBLISH_REPORT("POST /api/reports/{id}/unpublish", Visibility.REQUIRED, ResourceType.REPORT, "-",
                (test, id) -> Sample.with(Map.of("version", test.version(ResourceType.REPORT, id)), id)),
        RENDER_REPORT("POST /api/reports/{id}/render", Visibility.REQUIRED, ResourceType.REPORT, "REPORT_DATA",
                (test, id) -> Sample.with(Map.of(), id)),
        /** The entry is that of its queries, also for a published report. */
        GET_REPORT_SQL("POST /api/reports/{id}/sql", Visibility.REQUIRED, ResourceType.REPORT, "REPORT_PREVIEW",
                (test, id) -> Sample.with(Map.of(), id)),
        EXPORT_REPORT("POST /api/reports/{id}/export", Visibility.REQUIRED, ResourceType.REPORT, "REPORT_EXPORT",
                (test, id) -> Sample.with(Map.of(), id)),
        LIST_REPORT_PARAMETER_VALUES("GET /api/reports/{id}/parameters/{parameterId}/values", Visibility.REQUIRED,
                ResourceType.REPORT, "REPORT_PARAMETER_VALUES", (test, id) -> Sample.get(id, "p-region")),
        GET_REPORT_VISIBILITY("GET /api/reports/{id}/visibility", Visibility.REQUIRED, ResourceType.REPORT, "-",
                PATH_ONLY),
        UPDATE_REPORT_VISIBILITY("PUT /api/reports/{id}/visibility", Visibility.REQUIRED, ResourceType.REPORT, "-",
                (test, id) -> test.opening(ResourceType.REPORT, id)),

        DELETE_DATASET("DELETE /api/datasets/{id}", Visibility.MASKED_REFERENCES, ResourceType.DATASET, null, PATH_ONLY);

        final String endpoint;
        final Visibility visibility;
        final ResourceType type;
        final String entry;
        /** {@code null} where the request needs more than one resource and the test makes it. */
        final Arrangement arrangement;

        Checked(String endpoint, Visibility visibility, ResourceType type, String entry, Arrangement arrangement) {
            this.endpoint = endpoint;
            this.visibility = visibility;
            this.type = type;
            this.entry = entry;
            this.arrangement = arrangement;
        }
    }

    private Map<String, Map<String, Object>> contract;
    private User admin;
    private User viewer;
    /** With the right to use the datasource. */
    private User editor;
    /** An EDITOR without it. */
    private User ungranted;
    private long datasource;
    private JsonNode dataset;

    /** Users and the dataset are for all tests, what they send requests about is made by each of them. */
    @BeforeAll
    void setUp() throws Exception {
        contract = ApiOperations.ofContract();
        // The first sync is over when the create returns, so the tables can be used.
        when(syncExecutor.submit(any())).thenAnswer(invocation -> {
            invocation.<Runnable>getArgument(0).run();
            return true;
        });
        admin = signIn(Role.ADMIN);
        viewer = signIn(Role.VIEWER);
        editor = signIn(Role.EDITOR);
        ungranted = signIn(Role.EDITOR);
        datasource = id(create("POST /api/datasources", Map.of("name", uniqueName(), "type", "POSTGRESQL",
                "host", SamplePg.host(), "port", SamplePg.port(), "database", SamplePg.DATABASE,
                "username", SamplePg.READER, "password", SamplePg.READER_PASSWORD, "timezone", "UTC")));
        json(send(admin, "PUT /api/datasources/{id}/access", Sample.with(Map.of("accessMode", "GRANTED",
                "userIds", List.of(editor.id()), "version", 0), datasource)), 200);
        dataset = createDataset();
    }

    @AfterAll
    void cleanUp() throws Exception {
        for (String table : List.of("dashboard", "chart", "report", "dataset")) {
            jdbc.sql("DELETE FROM " + table + " WHERE owner_id IN (SELECT id FROM app_user WHERE username LIKE ?)")
                    .param(PREFIX + "%").update();
        }
        // Not past the service, which closes the connection pool too.
        assertThat(send(admin, "DELETE /api/datasources/{id}", Sample.get(datasource)).statusCode()).isEqualTo(204);
        jdbc.sql("DELETE FROM app_user WHERE username LIKE ?").param(PREFIX + "%").update();
    }

    // ---- the registry ------------------------------------------------------------------------------------

    @Test
    void everyEndpointHasExactlyOneDecision() {
        List<String> decided = new ArrayList<>(NONE);
        decided.addAll(ADMIN_ONLY);
        Arrays.stream(Checked.values()).map(checked -> checked.endpoint).forEach(decided::add);
        decided.addAll(ApiOperations.EXEMPT.keySet());

        // Also fails for an entry whose endpoint is gone or does not exist yet, or that is listed twice.
        assertThat(decided).as("registered endpoints against those of the application")
                .containsExactlyInAnyOrderElementsOf(ApiOperations.mapped(handlerMappings));
    }

    @Test
    void decisionsAreThoseOfTheContract() {
        Map<String, String> decisions = new LinkedHashMap<>();
        NONE.forEach(endpoint -> decisions.put(endpoint, Visibility.NONE.name()));
        ADMIN_ONLY.forEach(endpoint -> decisions.put(endpoint, Visibility.ADMIN_ONLY.name()));
        for (Checked checked : Checked.values()) {
            decisions.put(checked.endpoint, checked.visibility.name());
        }
        ApiOperations.NOT_YET.forEach((endpoint, notYet) -> assertThat(
                decisions.put(endpoint, notYet.resourceVisibility()))
                .as(endpoint + " is decided and in NOT_YET").isNull());
        Map<String, Object> annotated = new LinkedHashMap<>();
        contract.forEach((endpoint, operation) -> annotated.put(endpoint, operation.get("x-resource-visibility")));

        assertThat(annotated).containsExactlyInAnyOrderEntriesOf(new LinkedHashMap<>(decisions));
        assertThat(annotated.values()).as("no value without an endpoint")
                .containsOnly(Arrays.stream(Visibility.values()).map(Enum::name).toArray());
        assertThat(contract).allSatisfy((endpoint, operation) -> {
            Visibility visibility = Visibility.valueOf((String) operation.get("x-resource-visibility"));
            boolean mayRefuse = switch (visibility) {
                case REQUIRED, REQUIRED_AND_MASKED_REFERENCES, DASHBOARD_AND_CHART, DASHBOARD_FILTER -> true;
                // For the dashboard itself. A chart is an error of its field.
                case REQUIRED_FOR_NEW_CHART -> endpoint.startsWith("PUT ");
                case NONE, ADMIN_ONLY, FILTERED, MASKED_REFERENCES -> false;
            };
            assertThat(((List<?>) operation.get("x-error-codes")).contains("RESOURCE_NOT_VISIBLE"))
                    .as(endpoint + " may answer RESOURCE_NOT_VISIBLE").isEqualTo(mayRefuse);
        });
    }

    /** By the contract, by its other annotation, and by what really guards the endpoint. */
    @Test
    void adminOnlyIsExactlyWhatOnlyAdministratorsMayCall() {
        assertThat(contract.keySet().stream().filter(endpoint -> roles(endpoint).equals(List.of("ADMIN"))))
                .as("x-roles").containsExactlyInAnyOrderElementsOf(ADMIN_ONLY);
        assertThat(contract.keySet().stream()
                .filter(endpoint -> "ADMIN_ONLY".equals(contract.get(endpoint).get("x-datasource-access"))))
                .as("x-datasource-access").containsExactlyInAnyOrderElementsOf(ADMIN_ONLY);
        assertThat(ApiOperations.mapped(handlerMappings, handler -> handler.hasMethodAnnotation(AdminOnly.class)))
                .as("@AdminOnly").containsExactlyInAnyOrderElementsOf(ADMIN_ONLY);
    }

    // ---- the requests ------------------------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(Checked.class)
    void whoeverDoesNotSeeItGetsWhatTheDecisionSays(Checked checked, CapturedOutput output) throws Exception {
        for (User reader : List.of(viewer, editor)) {
            switch (checked.visibility) {
                case FILTERED -> assertFiltered(checked, reader);
                case REQUIRED, REQUIRED_AND_MASKED_REFERENCES -> assertRequired(checked, reader, output);
                case DASHBOARD_AND_CHART -> assertDashboardAndChart(checked, reader, output);
                case DASHBOARD_FILTER -> assertDashboardFilter(checked, reader, output);
                case REQUIRED_FOR_NEW_CHART -> {
                    if (checked == Checked.UPDATE_DASHBOARD) {
                        assertRequired(checked, reader, output);
                    } else {
                        assertNewChart(checked, reader, output);
                    }
                }
                case MASKED_REFERENCES -> {
                    // Its reader sees what refers to it only as the owner, see the test below.
                    if (reader == viewer) {
                        long own = id(createDataset());
                        assertRefused(checked, reader, checked.arrangement.prepare(this, own), "FORBIDDEN", null, own,
                                output);
                    }
                }
                case NONE, ADMIN_ONLY -> throw new AssertionError("registered only, no request to send");
            }
        }
    }

    /** The list and its total. */
    private void assertFiltered(Checked checked, User reader) throws Exception {
        String name = uniqueName();
        long open = create(checked.type, name);
        saveVisibility(checked.type, open, "ALL_USERS");
        long restricted = create(checked.type, name);
        share(checked.type, restricted);
        Sample sample = new Sample("?sort=name,asc&q=" + name, List.of(), null);

        assertPage(send(reader, checked.endpoint, sample), open);
        share(checked.type, restricted, reader);
        assertPage(send(reader, checked.endpoint, sample), open, restricted);
        share(checked.type, restricted);
        assertPage(send(reader, checked.endpoint, sample), open);
    }

    /** The role first, then the list, then the owner: being on the list is no right to change anything. */
    private void assertRequired(Checked checked, User reader, CapturedOutput output) throws Exception {
        long id = create(checked.type, uniqueName());
        share(checked.type, id);
        boolean allowed = roles(checked.endpoint).contains(reader.role().name());

        assertRefused(checked, reader, checked.arrangement.prepare(this, id),
                allowed ? "RESOURCE_NOT_VISIBLE" : "FORBIDDEN", checked.type, id, output);

        share(checked.type, id, reader);
        Sample sample = checked.arrangement.prepare(this, id);
        if (!allowed || ownersOnly(checked.endpoint)) {
            assertRefused(checked, reader, sample, "FORBIDDEN", checked.type, id, output);
        } else {
            HttpResponse<String> response = send(reader, checked.endpoint, sample);
            assertThat(response.statusCode()).as("%s on the list: %s", reader.role(), response.body()).isEqualTo(200);
        }
    }

    /** The dashboard, then the chart on it; the source of a cross filter is left out without a word but its ID. */
    private void assertDashboardAndChart(Checked checked, User reader, CapturedOutput output) throws Exception {
        long source = createRestricted(ResourceType.CHART);
        long target = createRestricted(ResourceType.CHART);
        long dashboard = createDashboard(uniqueName(), List.of(source(source), item(target)), List.of());
        share(ResourceType.DASHBOARD, dashboard);
        Sample sample = Sample.with(Map.of("filterValues", List.of(), "crossFilters", List.of(Map.of(
                "sourceChartId", source, "selections", List.of(Map.of("fieldId", fieldId(dataset), "value", REGION))))),
                dashboard, target);
        if (!roles(checked.endpoint).contains(reader.role().name())) {
            share(ResourceType.DASHBOARD, dashboard, reader);
            share(ResourceType.CHART, target, reader);
            assertRefused(checked, reader, sample, "FORBIDDEN", ResourceType.DASHBOARD, dashboard, output);
            return;
        }

        share(ResourceType.CHART, target, reader);
        assertRefused(checked, reader, sample, "RESOURCE_NOT_VISIBLE", ResourceType.DASHBOARD, dashboard, output);
        share(ResourceType.CHART, target);
        share(ResourceType.DASHBOARD, dashboard, reader);
        assertRefused(checked, reader, sample, "RESOURCE_NOT_VISIBLE", ResourceType.CHART, target, output);
        // Seeing the source does not help either.
        share(ResourceType.CHART, source, reader);
        assertRefused(checked, reader, sample, "RESOURCE_NOT_VISIBLE", ResourceType.CHART, target, output);

        share(ResourceType.CHART, target, reader);
        assertThat(ignoredSources(checked, reader, sample, source)).isEmpty();
        share(ResourceType.CHART, source);
        assertThat(ignoredSources(checked, reader, sample, source)).containsExactly(source);
    }

    /** Of a request that succeeds. A file cannot name them, so there it is what the audit row does not. */
    private List<Long> ignoredSources(Checked checked, User reader, Sample sample, long source) throws Exception {
        HttpResponse<String> response = send(reader, checked.endpoint, sample);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        if (checked != Checked.EXPORT_DASHBOARD_CHART) {
            return ids(JSON.readTree(response.body()).get("ignoredCrossFilterChartIds"));
        }
        assertThat(response.body()).startsWith("PK");
        List<Long> applied = ids(JSON.readTree(jdbc.sql("SELECT details::text FROM audit_log WHERE request_id = ?")
                .param(response.headers().firstValue("X-Request-Id").orElseThrow()).query(String.class).single())
                .get("crossFilterChartIds"));
        return applied.isEmpty() ? List.of(source) : List.of();
    }

    private void assertDashboardFilter(Checked checked, User reader, CapturedOutput output) throws Exception {
        long chart = createRestricted(ResourceType.CHART);
        long dashboard = createDashboard(uniqueName(), List.of(item(chart)), List.of(filter(dataset)));
        share(ResourceType.DASHBOARD, dashboard);
        Sample sample = Sample.get(dashboard, "f-region");

        share(ResourceType.CHART, chart, reader);
        assertRefused(checked, reader, sample, "RESOURCE_NOT_VISIBLE", ResourceType.DASHBOARD, dashboard, output);
        share(ResourceType.CHART, chart);
        share(ResourceType.DASHBOARD, dashboard, reader);
        assertRefused(checked, reader, sample, "RESOURCE_NOT_VISIBLE", ResourceType.DASHBOARD, dashboard, output);
        share(ResourceType.CHART, chart, reader);
        assertThat(json(send(reader, checked.endpoint, sample), 200).get("values")).isNotEmpty();
    }

    private void assertNewChart(Checked checked, User reader, CapturedOutput output) throws Exception {
        long chart = createRestricted(ResourceType.CHART);
        Sample sample = Sample.with(Map.of("name", uniqueName(), "layout", List.of(item(chart)), "filters", List.of()));
        if (!roles(checked.endpoint).contains(reader.role().name())) {
            share(ResourceType.CHART, chart, reader);
            assertRefused(checked, reader, sample, "FORBIDDEN", ResourceType.CHART, chart, output);
            return;
        }
        assertRefused(checked, reader, sample, "layout[0].chartId NOT_VISIBLE", ResourceType.CHART, chart, output);
        share(ResourceType.CHART, chart, reader);
        assertThat(json(send(reader, checked.endpoint, sample), 201).at("/charts/0/id").asLong()).isEqualTo(chart);
    }

    /**
     * {@code updateDashboard}, the other half: its owner, who sees the dashboard but not the chart. The owner may not use
     * the datasource either, and the filter would reach the new chart: to say so would tell which dataset it is on.
     */
    @Test
    void theOwnerOfADashboardCannotAddAChartTheyDoNotSee(CapturedOutput output) throws Exception {
        long open = create(ResourceType.CHART, uniqueName());
        saveVisibility(ResourceType.CHART, open, "ALL_USERS");
        long hidden = createRestricted(ResourceType.CHART);
        long dashboard = createDashboard(uniqueName(), List.of(item(open)), List.of(filter(dataset)));
        own(ResourceType.DASHBOARD, dashboard, ungranted);
        Sample adding = update(dashboard, List.of(item(open), item(hidden)), List.of(filter(dataset)));

        assertRefused(Checked.UPDATE_DASHBOARD, ungranted, adding, "layout[1].chartId NOT_VISIBLE", ResourceType.CHART,
                hidden, output);
        // Whoever sees the chart is told.
        share(ResourceType.CHART, hidden, ungranted);
        assertRefused(Checked.UPDATE_DASHBOARD, ungranted, adding, "filters[0].excludedChartIds NOT_GRANTED",
                ResourceType.CHART, hidden, output);
        json(send(ungranted, Checked.UPDATE_DASHBOARD.endpoint, update(dashboard, List.of(item(open), item(hidden)),
                List.of(filter(dataset, hidden)))), 200);
    }

    // ---- references (设计 §6.4) ----------------------------------------------------------------------------

    /** {@code deleteChart}, the other half: its owner, stopped by a dashboard they do not see. */
    @Test
    void theOwnerOfAChartIsToldAboutHiddenDashboardsWithoutTheirNames() throws Exception {
        long chart = createRestricted(ResourceType.CHART);
        own(ResourceType.CHART, chart, editor);
        String hiddenName = uniqueName();
        long hidden = createDashboard(hiddenName, List.of(item(chart)), List.of());
        share(ResourceType.DASHBOARD, hidden);
        String openName = uniqueName();
        long open = createDashboard(openName, List.of(item(chart)), List.of());
        saveVisibility(ResourceType.DASHBOARD, open, "ALL_USERS");

        assertInUse(Checked.DELETE_CHART, chart, hiddenName, masked(ResourceType.DASHBOARD, hidden),
                shown(ResourceType.DASHBOARD, open, openName));
        share(ResourceType.DASHBOARD, hidden, editor);
        assertInUse(Checked.DELETE_CHART, chart, null, shown(ResourceType.DASHBOARD, hidden, hiddenName),
                shown(ResourceType.DASHBOARD, open, openName));
    }

    /** All three kinds at once. Whoever does not own the dataset is told nothing about them. */
    @Test
    void theOwnerOfADatasetIsToldAboutWhatTheyDoNotSeeWithoutItsName(CapturedOutput output) throws Exception {
        JsonNode used = createDataset();
        Map<ResourceType, Long> referrers = new LinkedHashMap<>();
        Map<ResourceType, String> names = new HashMap<>();
        for (ResourceType type : List.of(ResourceType.CHART, ResourceType.DASHBOARD, ResourceType.REPORT)) {
            names.put(type, uniqueName());
            referrers.put(type, create(type, names.get(type), used));
            share(type, referrers.get(type));
        }
        assertRefused(Checked.DELETE_DATASET, editor, Sample.get(id(used)), "FORBIDDEN", null, id(used), output);

        own(ResourceType.DATASET, id(used), editor);
        assertInUse(Checked.DELETE_DATASET, id(used), PREFIX, referrers.entrySet().stream()
                .map(referrer -> masked(referrer.getKey(), referrer.getValue())).toArray(ResourceRef[]::new));
        for (ResourceType type : referrers.keySet()) {
            share(type, referrers.get(type), editor);
        }
        assertInUse(Checked.DELETE_DATASET, id(used), null, referrers.entrySet().stream()
                .map(referrer -> shown(referrer.getKey(), referrer.getValue(), names.get(referrer.getKey())))
                .toArray(ResourceRef[]::new));
    }

    /** 409 for the editor, with exactly these, in this order; {@code secret} is not in the answer. */
    private void assertInUse(Checked checked, long id, String secret, ResourceRef... references) throws Exception {
        String before = state(checked.type, id);
        HttpResponse<String> response = send(editor, checked.endpoint, checked.arrangement.prepare(this, id));

        JsonNode body = json(response, 409);
        assertThat(body.get("code").asString()).isEqualTo("RESOURCE_IN_USE");
        assertThat(body.get("details")).isEqualTo(JSON.readTree(JSON.writeValueAsString(
                Map.of("references", references, "total", references.length))));
        if (secret != null) {
            assertThat(response.body()).doesNotContain(secret);
        }
        assertThat(state(checked.type, id)).isEqualTo(before);
    }

    private ResourceRef masked(ResourceType type, long id) {
        return new ResourceRef(type, id, MASKED_NAMES.get(type), admin.id(), "Coverage", false);
    }

    private ResourceRef shown(ResourceType type, long id, String name) {
        return new ResourceRef(type, id, name, admin.id(), "Coverage", true);
    }

    // ---- refusals ----------------------------------------------------------------------------------------

    /**
     * Nothing about the resource in the answer, one line in the log if it is not visible, no query, nothing changed and
     * nothing audited.
     *
     * @param refusal a code of 403, or {@code field code} of the only field error of a 400
     * @param type    of the resource {@code id} that is not visible, for the log; {@code null} if it is about none
     */
    private void assertRefused(Checked checked, User reader, Sample sample, String refusal, ResourceType type, long id,
            CapturedOutput output) throws Exception {
        String before = state();
        int audited = auditCount();
        int logStart = output.getAll().length();

        HttpResponse<String> response = send(reader, checked.endpoint, sample);

        String log = output.getAll().substring(logStart);
        String as = "%s by %s: %s".formatted(checked, reader.role(), response.body());
        boolean fieldError = refusal.contains(" ");
        assertThat(response.statusCode()).as(as).isEqualTo(fieldError ? 400 : 403);
        JsonNode body = JSON.readTree(response.body());
        if (fieldError) {
            assertThat(body.get("fieldErrors").valueStream()
                    .map(error -> error.get("field").asString() + " " + error.get("code").asString())).as(as)
                    .containsExactly(refusal);
        } else {
            assertThat(body.get("code").asString()).as(as).isEqualTo(refusal);
            assertThat(body.has("details")).as(as).isFalse();
        }
        assertThat(response.body()).doesNotContain(PREFIX);
        if (refusal.endsWith("NOT_VISIBLE")) {
            assertThat(log).as(as).containsOnlyOnce("resource.visibility_denied").containsOnlyOnce(
                    "resource.visibility_denied resourceType=%s resourceId=%d entry=%s\"".formatted(type, id, checked.entry));
        } else {
            assertThat(log).as(as).doesNotContain("resource.visibility_denied");
        }
        assertThat(log).as(as).doesNotContain("query.executed", "query.failed", "query.sql_viewed", PREFIX);
        assertThat(state()).as(as).isEqualTo(before);
        assertThat(auditCount()).as(as).isEqualTo(audited);
    }

    /** Everything that a refused request could have changed. */
    private String state() {
        StringBuilder state = new StringBuilder();
        for (String table : List.of("chart", "dashboard", "report", "chart_visibility_user", "dashboard_visibility_user",
                "report_visibility_user", "dataset")) {
            state.append(jdbc.sql("SELECT coalesce(string_agg(t::text, E'\\n' ORDER BY t::text), '') FROM " + table + " t")
                    .query(String.class).single()).append('\n');
        }
        return state.toString();
    }

    private String state(ResourceType type, long id) {
        return jdbc.sql("SELECT t::text FROM " + table(type) + " t WHERE id = ?").param(id).query(String.class).single();
    }

    private int auditCount() {
        return jdbc.sql("SELECT count(*) FROM audit_log").query(Integer.class).single();
    }

    private static void assertPage(HttpResponse<String> response, Long... ids) {
        JsonNode page = json(response, 200);
        assertThat(page.get("items").valueStream().map(ResourceVisibilityCoverageIT::id)).containsExactlyInAnyOrder(ids);
        assertThat(page.get("total").asInt()).isEqualTo(ids.length);
    }

    // ---- the contract ------------------------------------------------------------------------------------

    private List<?> roles(String endpoint) {
        return (List<?>) contract.get(endpoint).get("x-roles");
    }

    private boolean ownersOnly(String endpoint) {
        return (Boolean) contract.get(endpoint).get("x-owner-check");
    }

    // ---- resources, all of the ADMIN ---------------------------------------------------------------------

    private static String table(ResourceType type) {
        return type.name().toLowerCase();
    }

    /** On the shared dataset; a dashboard has a filter on it but no chart. */
    private long create(ResourceType type, String name) throws Exception {
        return create(type, name, dataset);
    }

    private long create(ResourceType type, String name, JsonNode dataset) throws Exception {
        return switch (type) {
            case CHART -> id(create("POST /api/charts", Map.of("name", name, "spec", spec(dataset))));
            case DASHBOARD -> createDashboard(name, List.of(), List.of(filter(dataset)));
            case REPORT -> id(create("POST /api/reports", Map.of("name", name, "template", template(dataset))));
            default -> throw new AssertionError(type);
        };
    }

    private long createRestricted(ResourceType type) throws Exception {
        long id = create(type, uniqueName());
        share(type, id);
        return id;
    }

    private long createDashboard(String name, List<?> layout, List<?> filters) throws Exception {
        return id(create("POST /api/dashboards", Map.of("name", name, "layout", layout, "filters", filters)));
    }

    private JsonNode createDataset() throws Exception {
        return create("POST /api/datasets", Map.of("name", uniqueName(), "datasourceId", datasource, "schema", "sample",
                "table", "regions"));
    }

    private JsonNode create(String endpoint, Map<String, ?> body) throws Exception {
        return json(send(admin, endpoint, Sample.with(body)), 201);
    }

    /** With these users and nobody else but the owner and ADMINs, whatever a new one starts with. */
    private void share(ResourceType type, long id, User... users) throws Exception {
        saveVisibility(type, id, "SPECIFIC_USERS", users);
    }

    private void saveVisibility(ResourceType type, long id, String visibility, User... users) throws Exception {
        json(send(admin, "PUT /api/" + table(type) + "s/{id}/visibility", Sample.with(Map.of("visibility", visibility,
                "userIds", Arrays.stream(users).map(User::id).toList(), "version", version(type, id)), id)), 200);
    }

    private void own(ResourceType type, long id, User owner) {
        assertThat(jdbc.sql("UPDATE " + table(type) + " SET owner_id = ? WHERE id = ?").params(owner.id(), id).update())
                .isOne();
    }

    private long version(ResourceType type, long id) {
        return jdbc.sql("SELECT version FROM " + table(type) + " WHERE id = ?").param(id).query(Long.class).single();
    }

    private Sample opening(ResourceType type, long id) {
        return Sample.with(Map.of("visibility", "ALL_USERS", "userIds", List.of(), "version", version(type, id)), id);
    }

    private Sample update(long dashboard, List<?> layout, List<?> filters) {
        return Sample.with(Map.of("name", uniqueName(), "layout", layout, "filters", filters, "version",
                version(ResourceType.DASHBOARD, dashboard)), dashboard);
    }

    private static Map<String, Object> spec(JsonNode dataset) {
        return Map.of("specVersion", 1, "chartType", "TABLE", "mode", "AGGREGATE", "datasetId", id(dataset),
                "dimensions", List.of(Map.of("fieldId", fieldId(dataset))),
                "measures", List.of(Map.of("fieldId", fieldId(dataset), "aggregation", "COUNT")));
    }

    private static Map<String, Object> item(long chart) {
        return Map.of("chartId", chart, "x", 0, "y", 0, "w", 6, "h", 4);
    }

    /** With a cross filter by its dimension. */
    private Map<String, Object> source(long chart) {
        Map<String, Object> item = new HashMap<>(item(chart));
        item.put("crossFilter", Map.of("fields", List.of(Map.of("fieldId", fieldId(dataset))),
                "excludedChartIds", List.of()));
        return item;
    }

    private static Map<String, Object> filter(JsonNode dataset, Long... excluded) {
        return Map.of("id", "f-region", "name", "region", "type", "SELECT", "multiple", true, "datasetId", id(dataset),
                "fieldId", fieldId(dataset), "excludedChartIds", List.of(excluded), "defaultValues", List.of());
    }

    /** One number and a parameter with values to choose from. */
    private static Map<String, Object> template(JsonNode dataset) {
        return Map.of("templateVersion", 1, "rowCount", 1, "columnCount", 1,
                "parameters", List.of(Map.of("id", "p-region", "name", "区域", "type", "SINGLE_SELECT",
                        "optionSource", Map.of("datasetId", id(dataset), "fieldId", fieldId(dataset)))),
                "sources", List.of(Map.of("id", "s1", "name", "regions", "datasetId", id(dataset))),
                "cells", List.of(Map.of("id", "c1", "row", 1, "column", 1, "content", Map.of("type", "AGGREGATE",
                        "sourceId", "s1", "fieldId", fieldId(dataset), "aggregation", "COUNT"))));
    }

    /** {@code region_code}, text. */
    private static long fieldId(JsonNode dataset) {
        return dataset.at("/fields/0/id").asLong();
    }

    // ---- requests and users ------------------------------------------------------------------------------

    /** The path comes from the registered endpoint, so a sample cannot be sent to another one. */
    private static HttpResponse<String> send(User sender, String endpoint, Sample sample) throws Exception {
        return send(sender.client(), endpoint, sample);
    }

    private static HttpResponse<String> send(ApiClient client, String endpoint, Sample sample)
            throws IOException, InterruptedException {
        String method = endpoint.substring(0, endpoint.indexOf(' '));
        String path = endpoint.substring(endpoint.indexOf(' ') + 1);
        for (Object value : sample.path()) {
            path = path.replaceFirst("\\{\\w+}", value.toString());
        }
        assertThat(path).as("a value for each path variable").doesNotContain("{");
        return client.send(client.request(path + sample.query()).timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/json")
                .method(method, sample.body() == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(sample.body()))));
    }

    private static JsonNode json(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        return JSON.readTree(response.body());
    }

    private static long id(JsonNode resource) {
        return resource.get("id").asLong();
    }

    private static List<Long> ids(JsonNode array) {
        return array.valueStream().map(JsonNode::asLong).toList();
    }

    /** The user is written past the service, there is nobody signed in yet. */
    private User signIn(Role role) throws Exception {
        String username = uniqueName();
        long id = jdbc.sql("""
                INSERT INTO app_user (username, display_name, role, enabled, password_hash, password_changed_at,
                                      created_at, updated_at)
                VALUES (?, 'Coverage', ?, true, ?, now(), now(), now()) RETURNING id""")
                .params(username, role.name(), passwords.encode(PASSWORD)).query(Long.class).single();
        ApiClient client = new ApiClient(port).withCsrf();
        json(send(client, "POST /api/auth/login", Sample.with(Map.of("username", username, "password", PASSWORD))), 200);
        return new User(id, role, client.withCsrf());
    }

    private static String uniqueName() {
        return PREFIX + SEQUENCE.incrementAndGet() + "-";
    }
}
