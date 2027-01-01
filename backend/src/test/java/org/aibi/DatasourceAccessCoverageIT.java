package org.aibi;

import static org.aibi.support.PublicSamples.publicChart;
import static org.aibi.support.PublicSamples.publicDashboard;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.common.security.Role;
import org.aibi.datasource.metadata.MetadataSyncExecutor;
import org.aibi.support.ApiClient;
import org.aibi.support.ApiOperations;
import org.aibi.support.SamplePg;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * No endpoint without a decision whether it needs a grant for the datasource (PRD US-95, 架构 §2.14.7). Every endpoint,
 * GETs included, has one {@code x-datasource-access} value: in {@link #NONE}, in {@link #ADMIN_ONLY}, or as a
 * {@link Checked} request, which an EDITOR without a grant really sends below. A new endpoint fails the first test until
 * somebody decides; the second one holds the decisions against openapi.yaml. The order of the checks, revoking and the
 * edge cases are tested in the {@code *AccessIT} of each module.
 *
 * <p>The datasource is created over the API and its access mode is never set before the refusals, so all of them also
 * fail when a new datasource is open to every editor.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfig.class)
class DatasourceAccessCoverageIT {

    /** Same names as {@code x-datasource-access} in openapi.yaml. */
    enum Access {
        NONE, ADMIN_ONLY, FILTERED, REQUIRED, REQUIRED_FOR_NEW, REQUIRED_FOR_EXPAND, PUBLISHED, REQUIRED_UNLESS_PUBLISHED
    }

    /** Nothing of a datasource in them, a grant makes no difference. */
    private static final Set<String> NONE = Set.of(
            "GET /api/health",
            "GET /api/charts/{id}/visibility",
            "GET /api/dashboards/{id}/visibility",
            "GET /api/auth/csrf",
            "POST /api/auth/login",
            "POST /api/auth/logout",
            "GET /api/auth/me",
            "GET /api/users/options",
            "DELETE /api/charts/{id}",
            "DELETE /api/dashboards/{id}",
            "DELETE /api/reports/{id}",
            "POST /api/reports/{id}/unpublish",
            "GET /api/reports/{id}/visibility");

    /** 403 {@code FORBIDDEN} for every EDITOR, tested with the roles of each module. */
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
    /** Of every user and datasource of this test, for {@link #cleanUp}. */
    private static final String PREFIX = "access-coverage-";
    private static final String PASSWORD = "Pass-word-1";
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(90);
    private static final String TABLE_QUERY = "?schema=sample&table=regions";
    private static final Map<String, Object> NO_FILTER_VALUES = Map.of("filterValues", List.of());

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

    private ApiClient admin;
    private ApiClient editor;
    private long editorId;
    private long datasource;
    private String datasourceName;
    private JsonNode dataset;

    /** What follows the path of the endpoint, the values of its path variables in order, and the body or {@code null}. */
    private record Sample(String query, List<Object> path, Map<String, ?> body) {

        static Sample get(String query, Object... path) {
            return new Sample(query, List.of(path), null);
        }

        static Sample with(Map<String, ?> body, Object... path) {
            return new Sample("", List.of(path), body);
        }
    }

    @FunctionalInterface
    private interface Arrangement {
        Sample prepare(DatasourceAccessCoverageIT test) throws Exception;
    }

    /**
     * The endpoints for which a grant can make a difference, each with a request that succeeds once the sender has one.
     * What it changes or deletes belongs to the sender, or the owner check would refuse first.
     */
    enum Checked {
        LIST_DATASOURCES("GET /api/datasources", Access.FILTERED,
                test -> Sample.get("?q=" + test.datasourceName)),
        LIST_DATASETS("GET /api/datasets", Access.FILTERED,
                test -> Sample.get("?q=" + test.dataset.get("name").asString())),

        GET_DATASOURCE("GET /api/datasources/{id}", Access.REQUIRED,
                test -> Sample.get("", test.datasource)),
        LIST_TABLES("GET /api/datasources/{id}/tables", Access.REQUIRED,
                test -> Sample.get("", test.datasource)),
        LIST_COLUMNS("GET /api/datasources/{id}/columns", Access.REQUIRED,
                test -> Sample.get(TABLE_QUERY, test.datasource)),
        PREVIEW_TABLE("GET /api/datasources/{id}/table-preview", Access.REQUIRED,
                test -> Sample.get(TABLE_QUERY, test.datasource)),
        CREATE_DATASET("POST /api/datasets", Access.REQUIRED,
                test -> Sample.with(test.datasetBody())),
        GET_DATASET("GET /api/datasets/{id}", Access.REQUIRED,
                test -> Sample.get("", id(test.dataset))),
        UPDATE_DATASET("PUT /api/datasets/{id}", Access.REQUIRED,
                test -> Sample.with(Map.of("name", uniqueName(), "version", 0), test.own("dataset", test.dataset))),
        DELETE_DATASET("DELETE /api/datasets/{id}", Access.REQUIRED,
                test -> Sample.get("", test.own("dataset", test.dataset))),
        PREVIEW_DATASET("GET /api/datasets/{id}/preview", Access.REQUIRED,
                test -> Sample.get("", id(test.dataset))),
        LIST_FIELD_VALUES("GET /api/datasets/{id}/fields/{fieldId}/values", Access.REQUIRED,
                test -> Sample.get("", id(test.dataset), test.fieldId())),
        CREATE_CHART("POST /api/charts", Access.REQUIRED,
                test -> Sample.with(test.chartBody())),
        PREVIEW_CHART("POST /api/charts/preview", Access.REQUIRED,
                test -> Sample.with(Map.of("spec", test.spec()))),
        PREVIEW_CHART_SQL("POST /api/charts/preview/sql", Access.REQUIRED,
                test -> Sample.with(Map.of("spec", test.spec()))),
        UPDATE_CHART("PUT /api/charts/{id}", Access.REQUIRED,
                test -> Sample.with(Map.of("name", uniqueName(), "spec", test.spec(), "version", 0),
                        test.own("chart", test.createChart()))),
        // Opening it to everybody publishes its result.
        UPDATE_CHART_VISIBILITY("PUT /api/charts/{id}/visibility", Access.REQUIRED_FOR_EXPAND, test -> {
            long chart = test.own("chart", test.createChart());
            test.jdbc.sql("UPDATE chart SET visibility = 'SPECIFIC_USERS' WHERE id = ?").param(chart).update();
            return Sample.with(Map.of("visibility", "ALL_USERS", "userIds", List.of(), "version", 0), chart);
        }),
        GET_CHART_SQL("GET /api/charts/{id}/sql", Access.REQUIRED,
                test -> Sample.get("", test.own("chart", test.createChart()))),
        GET_DASHBOARD_CHART_SQL("POST /api/dashboards/{id}/charts/{chartId}/sql", Access.REQUIRED, test -> {
            JsonNode dashboard = test.createPublicDashboard();
            return Sample.with(NO_FILTER_VALUES, test.own("dashboard", dashboard), chartOf(dashboard));
        }),

        CREATE_REPORT("POST /api/reports", Access.REQUIRED,
                test -> Sample.with(test.reportBody())),
        PREVIEW_REPORT("POST /api/reports/preview", Access.REQUIRED,
                test -> Sample.with(Map.of("template", test.queriedReportTemplate()))),
        PREVIEW_REPORT_SQL("POST /api/reports/preview/sql", Access.REQUIRED,
                test -> Sample.with(Map.of("template", test.queriedReportTemplate()))),
        UPDATE_REPORT("PUT /api/reports/{id}", Access.REQUIRED, test -> {
            Map<String, Object> body = test.reportBody();
            body.put("version", 0);
            return Sample.with(body, test.own("report", test.createReport()));
        }),
        GET_REPORT_TEMPLATE("GET /api/reports/{id}/template", Access.REQUIRED,
                test -> Sample.get("", test.own("report", test.createReport()))),
        /** Of a published one, which {@link #RENDER_REPORT} opens without a grant. */
        GET_REPORT_SQL("POST /api/reports/{id}/sql", Access.REQUIRED, test -> {
            JsonNode report = test.createQueriedReport();
            test.publishReport(report);
            return Sample.with(Map.of(), test.own("report", report));
        }),
        PUBLISH_REPORT("POST /api/reports/{id}/publish", Access.REQUIRED,
                test -> Sample.with(Map.of("version", 0), test.own("report", test.createReport()))),

        /** To nobody, which publishes the draft all the same. Narrowing is in {@link #onlyOpeningToMoreUsersNeedsAGrant}. */
        UPDATE_REPORT_VISIBILITY("PUT /api/reports/{id}/visibility", Access.REQUIRED_FOR_EXPAND,
                test -> Sample.with(Map.of("visibility", "SPECIFIC_USERS", "userIds", List.of(), "version", 0),
                        test.own("report", test.createReport()))),

        RENDER_REPORT("POST /api/reports/{id}/render", Access.REQUIRED_UNLESS_PUBLISHED,
                test -> Sample.with(Map.of(), test.own("report", test.createQueriedReport())),
                test -> Sample.with(Map.of(), test.publishReport(test.createQueriedReport()))),
        EXPORT_REPORT("POST /api/reports/{id}/export", Access.REQUIRED_UNLESS_PUBLISHED,
                test -> Sample.with(Map.of(), test.own("report", test.createQueriedReport())),
                test -> Sample.with(Map.of(), test.publishReport(test.createQueriedReport()))),
        LIST_REPORT_PARAMETER_VALUES("GET /api/reports/{id}/parameters/{parameterId}/values",
                Access.REQUIRED_UNLESS_PUBLISHED,
                test -> Sample.get("", test.own("report", test.createParameterizedReport()), "p-region"),
                test -> Sample.get("", test.publishReport(test.createParameterizedReport()), "p-region")),

        CREATE_DASHBOARD("POST /api/dashboards", Access.REQUIRED_FOR_NEW,
                test -> Sample.with(test.dashboardBody(id(test.createPublicChart()), true))),
        UPDATE_DASHBOARD("PUT /api/dashboards/{id}", Access.REQUIRED_FOR_NEW, test -> {
            JsonNode dashboard = test.createDashboard(false);
            Map<String, Object> body = test.dashboardBody(chartOf(dashboard), true);
            body.put("version", 0);
            return Sample.with(body, test.own("dashboard", dashboard));
        }),
        // Opening it to everybody publishes the values of its filter.
        UPDATE_DASHBOARD_VISIBILITY("PUT /api/dashboards/{id}/visibility", Access.REQUIRED_FOR_EXPAND, test -> {
            long dashboard = test.own("dashboard", test.createDashboard(true));
            test.jdbc.sql("UPDATE dashboard SET visibility = 'SPECIFIC_USERS' WHERE id = ?").param(dashboard).update();
            return Sample.with(Map.of("visibility", "ALL_USERS", "userIds", List.of(), "version", 0), dashboard);
        }),

        LIST_CHARTS("GET /api/charts", Access.PUBLISHED,
                test -> Sample.get("?q=" + test.createPublicChart().get("name").asString())),
        GET_CHART("GET /api/charts/{id}", Access.PUBLISHED,
                test -> Sample.get("", id(test.createPublicChart()))),
        GET_CHART_DATA("GET /api/charts/{id}/data", Access.PUBLISHED,
                test -> Sample.get("", id(test.createPublicChart()))),
        EXPORT_CHART("POST /api/charts/{id}/export", Access.PUBLISHED,
                test -> Sample.with(null, id(test.createPublicChart()))),
        LIST_DASHBOARDS("GET /api/dashboards", Access.PUBLISHED,
                test -> Sample.get("?q=" + test.createPublicDashboard().get("name").asString())),
        GET_DASHBOARD("GET /api/dashboards/{id}", Access.PUBLISHED,
                test -> Sample.get("", id(test.createPublicDashboard()))),
        GET_DASHBOARD_CHART_DATA("POST /api/dashboards/{id}/charts/{chartId}/data", Access.PUBLISHED, test -> {
            JsonNode dashboard = test.createPublicDashboard();
            return Sample.with(NO_FILTER_VALUES, id(dashboard), chartOf(dashboard));
        }),
        EXPORT_DASHBOARD_CHART("POST /api/dashboards/{id}/charts/{chartId}/export", Access.PUBLISHED, test -> {
            JsonNode dashboard = test.createPublicDashboard();
            return Sample.with(NO_FILTER_VALUES, id(dashboard), chartOf(dashboard));
        }),
        LIST_FILTER_VALUES("GET /api/dashboards/{id}/filters/{filterId}/values", Access.PUBLISHED,
                test -> Sample.get("", id(test.createPublicDashboard()), "f-region")),
        LIST_REPORTS("GET /api/reports", Access.PUBLISHED, test -> {
            JsonNode report = test.createReport();
            test.own("report", report);
            return Sample.get("?q=" + report.get("name").asString());
        }),
        GET_REPORT("GET /api/reports/{id}", Access.PUBLISHED,
                test -> Sample.get("", test.own("report", test.createReport())));

        final String endpoint;
        final Access access;
        final Arrangement arrangement;
        final Arrangement publishedArrangement;

        Checked(String endpoint, Access access, Arrangement arrangement) {
            this(endpoint, access, arrangement, null);
        }

        Checked(String endpoint, Access access, Arrangement arrangement, Arrangement publishedArrangement) {
            this.endpoint = endpoint;
            this.access = access;
            this.arrangement = arrangement;
            this.publishedArrangement = publishedArrangement;
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        // The first sync is over when the create returns, so the tables can be used.
        when(syncExecutor.submit(any())).thenAnswer(invocation -> {
            invocation.<Runnable>getArgument(0).run();
            return true;
        });
        admin = login(createUser(Role.ADMIN));
        String username = createUser(Role.EDITOR);
        editor = login(username);
        editorId = jdbc.sql("SELECT id FROM app_user WHERE username = ?").param(username).query(Long.class).single();
    }

    @AfterEach
    void cleanUp() throws Exception {
        for (String table : List.of("dashboard", "chart", "report", "dataset")) {
            jdbc.sql("DELETE FROM " + table + " WHERE owner_id IN (SELECT id FROM app_user WHERE username LIKE ?)")
                    .param(PREFIX + "%").update();
        }
        // Not past the service, which closes the connection pool too.
        for (long id : jdbc.sql("SELECT id FROM datasource WHERE name LIKE ?").param(PREFIX + "%").query(Long.class)
                .list()) {
            assertThat(send(admin, "DELETE /api/datasources/{id}", Sample.get("", id)).statusCode()).isEqualTo(204);
        }
        jdbc.sql("DELETE FROM app_user WHERE username LIKE ?").param(PREFIX + "%").update();
    }

    // ---- the registry --------------------------------------------------------------------------

    @Test
    void everyEndpointHasExactlyOneDecision() {
        List<String> decided = new ArrayList<>(NONE);
        decided.addAll(ADMIN_ONLY);
        for (Checked checked : Checked.values()) {
            decided.add(checked.endpoint);
        }
        decided.addAll(ApiOperations.EXEMPT.keySet());

        // Also fails for an entry whose endpoint is gone or that is listed twice.
        assertThat(decided).as("registered endpoints against those of the application")
                .containsExactlyInAnyOrderElementsOf(ApiOperations.mapped(handlerMappings));
    }

    @Test
    void notYetImplementedEndpointsAreReallyMissing() {
        List<String> endpoints = ApiOperations.mapped(handlerMappings);
        assertThat(ApiOperations.NOT_YET).allSatisfy((endpoint, notYet) -> assertThat(endpoints)
                .as("%s of %s exists now: move it from NOT_YET to the decisions", endpoint, notYet.issue())
                .doesNotContain(endpoint));
    }

    @Test
    void decisionsAreThoseOfTheContract() throws IOException {
        Map<String, String> decisions = new LinkedHashMap<>();
        NONE.forEach(endpoint -> decisions.put(endpoint, Access.NONE.name()));
        ADMIN_ONLY.forEach(endpoint -> decisions.put(endpoint, Access.ADMIN_ONLY.name()));
        for (Checked checked : Checked.values()) {
            decisions.put(checked.endpoint, checked.access.name());
        }
        ApiOperations.NOT_YET.forEach((endpoint, notYet) -> assertThat(
                decisions.put(endpoint, notYet.datasourceAccess()))
                .as(endpoint + " is decided and in NOT_YET").isNull());
        Map<String, Map<String, Object>> operations = ApiOperations.ofContract();
        Map<String, Object> contract = new LinkedHashMap<>();
        operations.forEach((endpoint, operation) -> contract.put(endpoint, operation.get("x-datasource-access")));

        assertThat(contract).containsExactlyInAnyOrderEntriesOf(new LinkedHashMap<>(decisions));
        assertThat(operations).allSatisfy((endpoint, operation) -> {
            Object access = operation.get("x-datasource-access");
            assertThat(List.of(Role.ADMIN.name()).equals(operation.get("x-roles"))).as(endpoint + " is for ADMINs only")
                    .isEqualTo(Access.ADMIN_ONLY.name().equals(access));
            assertThat(((List<?>) operation.get("x-error-codes")).contains("DATASOURCE_NOT_GRANTED"))
                    .as(endpoint + " may answer DATASOURCE_NOT_GRANTED")
                    .isEqualTo(Access.REQUIRED.name().equals(access)
                            || Access.REQUIRED_FOR_EXPAND.name().equals(access)
                            || Access.REQUIRED_UNLESS_PUBLISHED.name().equals(access));
        });
    }

    // ---- the requests --------------------------------------------------------------------------

    /** Refused without a grant, and the very same request goes through with one. */
    @ParameterizedTest
    @EnumSource(Checked.class)
    void anEditorWithoutAGrantGetsWhatTheDecisionSays(Checked checked) throws Exception {
        createDatasourceAndDataset();
        if (checked.access == Access.REQUIRED_UNLESS_PUBLISHED) {
            // Two requests without a grant: unpublished is refused with 403, published succeeds with 200 (架构 §2.14.7).
            Sample unpublished = checked.arrangement.prepare(this);
            Sample published = checked.publishedArrangement.prepare(this);

            HttpResponse<String> withoutUnpublished = send(editor, checked.endpoint, unpublished);
            HttpResponse<String> withoutPublished = send(editor, checked.endpoint, published);
            assertError(withoutUnpublished, 403, "DATASOURCE_NOT_GRANTED");
            assertThat(withoutPublished.statusCode()).as("published without a grant: " + withoutPublished.body())
                    .isEqualTo(200);

            grant();
            HttpResponse<String> withUnpublished = send(editor, checked.endpoint, unpublished);
            HttpResponse<String> withPublished = send(editor, checked.endpoint, published);
            assertThat(withUnpublished.statusCode()).as("unpublished with a grant: " + withUnpublished.body())
                    .isBetween(200, 204);
            assertThat(withPublished.statusCode()).as("published with a grant: " + withPublished.body())
                    .isEqualTo(200);
            if (checked == Checked.EXPORT_REPORT) {
                // Files, not JSON. ReportExportIT compares what is in them.
                assertThat(List.of(withoutPublished, withUnpublished, withPublished))
                        .allSatisfy(file -> assertThat(file.body()).startsWith("PK"));
                return;
            }
            assertThat(withoutGeneratedAt(withoutPublished.body()))
                    .isNotEmpty()
                    .isEqualTo(withoutGeneratedAt(withPublished.body()));
            return;
        }

        Sample sample = checked.arrangement.prepare(this);

        HttpResponse<String> without = send(editor, checked.endpoint, sample);
        grant();
        HttpResponse<String> with = send(editor, checked.endpoint, sample);

        switch (checked.access) {
            case REQUIRED, REQUIRED_FOR_EXPAND -> assertError(without, 403, "DATASOURCE_NOT_GRANTED");
            case REQUIRED_FOR_NEW -> {
                assertError(without, 400, "VALIDATION_FAILED");
                assertThat(JSON.readTree(without.body()).get("fieldErrors").valueStream()
                        .map(error -> error.get("field").asString() + " " + error.get("code").asString()))
                        .containsExactly("filters[0].fieldId NOT_GRANTED");
            }
            case FILTERED -> {
                assertPage(without, 0);
                assertPage(with, 1);
            }
            case PUBLISHED -> {
                assertThat(without.statusCode()).as(without.body()).isEqualTo(200);
                if (checked == Checked.EXPORT_CHART || checked == Checked.EXPORT_DASHBOARD_CHART) {
                    assertThat(without.body()).startsWith("PK");
                    assertThat(with.body()).startsWith("PK");
                } else {
                    assertThat(JSON.readTree(without.body())).isNotEmpty().isEqualTo(JSON.readTree(with.body()));
                }
            }
            case REQUIRED_UNLESS_PUBLISHED, NONE, ADMIN_ONLY -> throw new AssertionError(
                    "handled above or registered only, no request to send");
        }
        assertThat(with.statusCode()).as("with a grant: " + with.body()).isBetween(200, 204);
    }

    /** {@code REQUIRED_FOR_EXPAND}: the other half. Each starts open to everybody, which only the ADMIN could do. */
    @ParameterizedTest
    @EnumSource(value = Checked.class, names = {"UPDATE_CHART_VISIBILITY", "UPDATE_DASHBOARD_VISIBILITY",
            "UPDATE_REPORT_VISIBILITY"})
    void onlyOpeningToMoreUsersNeedsAGrant(Checked checked) throws Exception {
        createDatasourceAndDataset();
        String table = switch (checked) {
            case UPDATE_CHART_VISIBILITY -> "chart";
            case UPDATE_DASHBOARD_VISIBILITY -> "dashboard";
            default -> "report";
        };
        long resource = own(table, switch (table) {
            case "chart" -> createChart();
            case "dashboard" -> createDashboard(true);
            default -> createReport();
        });
        long a = createViewer();
        long b = createViewer();
        saveVisibility(admin, checked, table, resource, "ALL_USERS", List.of(a, b), 200);

        saveVisibility(editor, checked, table, resource, "SPECIFIC_USERS", List.of(a, b), 200);
        saveVisibility(editor, checked, table, resource, "SPECIFIC_USERS", List.of(b, a), 200);
        saveVisibility(editor, checked, table, resource, "SPECIFIC_USERS", List.of(a), 200);
        // More users, another one instead, everybody.
        saveVisibility(editor, checked, table, resource, "SPECIFIC_USERS", List.of(a, b), 403);
        saveVisibility(editor, checked, table, resource, "SPECIFIC_USERS", List.of(b), 403);
        saveVisibility(editor, checked, table, resource, "ALL_USERS", List.of(a), 403);
        saveVisibility(editor, checked, table, resource, "SPECIFIC_USERS", List.of(), 200);
        if (table.equals("report")) {
            saveVisibility(editor, checked, table, resource, "UNPUBLISHED", List.of(), 200);
            // To nobody publishes it all the same.
            saveVisibility(editor, checked, table, resource, "SPECIFIC_USERS", List.of(), 403);
        }

        grant();
        saveVisibility(editor, checked, table, resource, "SPECIFIC_USERS", List.of(b), 200);
        saveVisibility(editor, checked, table, resource, "ALL_USERS", List.of(b), 200);
    }

    /** Without filters and cross filters a dashboard opens nothing: its charts have a visibility of their own. */
    @Test
    void openingADashboardOfChartsOnlyNeedsNoGrant() throws Exception {
        createDatasourceAndDataset();
        long dashboard = own("dashboard", createDashboard(false));
        Checked checked = Checked.UPDATE_DASHBOARD_VISIBILITY;
        saveVisibility(admin, checked, "dashboard", dashboard, "SPECIFIC_USERS", List.of(), 200);

        saveVisibility(editor, checked, "dashboard", dashboard, "SPECIFIC_USERS", List.of(createViewer()), 200);
        saveVisibility(editor, checked, "dashboard", dashboard, "ALL_USERS", List.of(), 200);
    }

    /** With the current version, so that only the grant can refuse it; a refusal changes nothing. */
    private void saveVisibility(ApiClient client, Checked checked, String table, long resource, String visibility,
            List<Long> userIds, int status) throws Exception {
        Map<String, Object> before = visibilityOf(table, resource);
        HttpResponse<String> response = send(client, checked.endpoint, Sample.with(Map.of("visibility", visibility,
                "userIds", userIds, "version", before.get("version")), resource));
        if (status == 403) {
            assertError(response, 403, "DATASOURCE_NOT_GRANTED");
            assertThat(visibilityOf(table, resource)).isEqualTo(before);
            return;
        }
        assertThat(response.statusCode()).as("%s %s: %s", visibility, userIds, response.body()).isEqualTo(status);
        assertThat(visibilityOf(table, resource)).containsEntry("visibility", visibility)
                .containsEntry("users", userIds.stream().sorted().toList().toString());
    }

    private Map<String, Object> visibilityOf(String table, long resource) {
        return jdbc.sql("""
                SELECT visibility, version, updated_at,
                       '[' || (SELECT coalesce(string_agg(user_id::text, ', ' ORDER BY user_id), '')
                                 FROM %1$s_visibility_user WHERE %1$s_id = %1$s.id) || ']' AS users
                  FROM %1$s WHERE id = ?""".formatted(table)).param(resource).query().singleRow();
    }

    private long createViewer() {
        return jdbc.sql("SELECT id FROM app_user WHERE username = ?").param(createUser(Role.VIEWER)).query(Long.class)
                .single();
    }

    private static JsonNode withoutGeneratedAt(String body) {
        JsonNode tree = JSON.readTree(body);
        if (tree instanceof tools.jackson.databind.node.ObjectNode obj) {
            obj.remove("generatedAt");
        }
        return tree;
    }

    private static void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as("without a grant: " + response.body()).isEqualTo(status);
        assertThat(JSON.readTree(response.body()).get("code").asString()).isEqualTo(code);
    }

    private static void assertPage(HttpResponse<String> response, int size) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        JsonNode page = JSON.readTree(response.body());
        assertThat(page.get("items").size()).as(response.body()).isEqualTo(size);
        assertThat(page.get("total").asInt()).as(response.body()).isEqualTo(size);
    }

    // ---- helpers -------------------------------------------------------------------------------

    /** The path comes from the registered endpoint, so a sample cannot be sent to another one. */
    private static HttpResponse<String> send(ApiClient client, String endpoint, Sample sample) throws Exception {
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

    /** By the administrator, 201. */
    private JsonNode create(String endpoint, Map<String, ?> body) throws Exception {
        HttpResponse<String> response = send(admin, endpoint, Sample.with(body));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return JSON.readTree(response.body());
    }

    private void createDatasourceAndDataset() throws Exception {
        datasourceName = uniqueName();
        datasource = id(create("POST /api/datasources", Map.of("name", datasourceName, "type", "POSTGRESQL",
                "host", SamplePg.host(), "port", SamplePg.port(), "database", SamplePg.DATABASE,
                "username", SamplePg.READER, "password", SamplePg.READER_PASSWORD, "timezone", "UTC")));
        dataset = create("POST /api/datasets", datasetBody());
    }

    private void grant() throws Exception {
        HttpResponse<String> response = send(admin, "PUT /api/datasources/{id}/access",
                Sample.with(Map.of("accessMode", "GRANTED", "userIds", List.of(editorId), "version", 0), datasource));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    }

    /** Hands a resource to the editor and returns its ID; without a grant they could not have created it themselves. */
    private long own(String table, JsonNode created) {
        assertThat(jdbc.sql("UPDATE " + table + " SET owner_id = ? WHERE id = ?").params(editorId, id(created)).update())
                .isOne();
        return id(created);
    }

    private JsonNode createChart() throws Exception {
        return create("POST /api/charts", chartBody());
    }

    /** With one chart, and with or without a filter on its dataset. */
    private JsonNode createDashboard(boolean filtered) throws Exception {
        return create("POST /api/dashboards", dashboardBody(id(createChart()), filtered));
    }

    /** For {@link Access#PUBLISHED}: everybody sees it, whoever owns it. */
    private JsonNode createPublicChart() throws Exception {
        return publicChart(admin, createChart());
    }

    /** With a public chart and a filter on its dataset. */
    private JsonNode createPublicDashboard() throws Exception {
        return publicDashboard(admin, create("POST /api/dashboards", dashboardBody(id(createPublicChart()), true)));
    }

    private JsonNode createReport() throws Exception {
        return create("POST /api/reports", reportBody());
    }

    private JsonNode createQueriedReport() throws Exception {
        return create("POST /api/reports", new LinkedHashMap<>(Map.of("name", uniqueName(),
                "template", queriedReportTemplate())));
    }

    private JsonNode createParameterizedReport() throws Exception {
        return create("POST /api/reports", new LinkedHashMap<>(Map.of("name", uniqueName(),
                "template", parameterizedReportTemplate())));
    }

    private long publishReport(JsonNode created) {
        assertThat(jdbc.sql("UPDATE report SET visibility = 'ALL_USERS' WHERE id = ?").param(id(created)).update())
                .isOne();
        return id(created);
    }

    private Map<String, Object> datasetBody() {
        return Map.of("name", uniqueName(), "datasourceId", datasource, "schema", "sample", "table", "regions");
    }

    private Map<String, Object> chartBody() {
        return Map.of("name", uniqueName(), "spec", spec());
    }

    private Map<String, Object> spec() {
        return Map.of("specVersion", 1, "chartType", "TABLE", "datasetId", id(dataset), "mode", "DETAIL",
                "columns", List.of(Map.of("fieldId", fieldId())));
    }

    private Map<String, Object> dashboardBody(long chart, boolean filtered) {
        Map<String, Object> filter = Map.of("id", "f-region", "name", "region", "type", "SELECT", "multiple", true,
                "datasetId", id(dataset), "fieldId", fieldId(), "excludedChartIds", List.of(),
                "defaultValues", List.of());
        return new LinkedHashMap<>(Map.of("name", uniqueName(),
                "layout", List.of(Map.of("chartId", chart, "x", 0, "y", 0, "w", 6, "h", 4)),
                "filters", filtered ? List.of(filter) : List.of()));
    }

    /** No cell uses the source, it counts all the same. */
    private Map<String, Object> reportBody() {
        return new LinkedHashMap<>(Map.of("name", uniqueName(), "template", Map.of("templateVersion", 1, "rowCount", 1,
                "columnCount", 1, "cells", List.of(),
                "sources", List.of(Map.of("id", "s1", "name", "regions", "datasetId", id(dataset))))));
    }

    /** Queries the dataset so preview/render exercise both report and query access rules. */
    private Map<String, Object> queriedReportTemplate() {
        return Map.of("templateVersion", 1, "rowCount", 1, "columnCount", 1,
                "sources", List.of(Map.of("id", "s1", "name", "regions", "datasetId", id(dataset))),
                "cells", List.of(Map.of("id", "c1", "row", 1, "column", 1, "content",
                        Map.of("type", "AGGREGATE", "sourceId", "s1", "fieldId", fieldId(), "aggregation", "COUNT"))));
    }

    /** Parameter optionSource uses the dataset without any source, testing parameter-values access rules. */
    private Map<String, Object> parameterizedReportTemplate() {
        return Map.of("templateVersion", 1, "rowCount", 1, "columnCount", 1,
                "parameters", List.of(Map.of("id", "p-region", "name", "区域", "type", "SINGLE_SELECT",
                        "optionSource", Map.of("datasetId", id(dataset), "fieldId", fieldId()))),
                "sources", List.of(),
                "cells", List.of());
    }

    private static long chartOf(JsonNode dashboard) {
        return dashboard.at("/layout/0/chartId").asLong();
    }

    /** {@code region_code}, text. */
    private long fieldId() {
        return dataset.at("/fields/0/id").asLong();
    }

    private static long id(JsonNode created) {
        return created.get("id").asLong();
    }

    private ApiClient login(String username) throws Exception {
        ApiClient client = new ApiClient(port).withCsrf();
        HttpResponse<String> response = send(client, "POST /api/auth/login",
                Sample.with(Map.of("username", username, "password", PASSWORD)));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return client.withCsrf();
    }

    /** Written past the service, there is nobody signed in yet. */
    private String createUser(Role role) {
        String username = uniqueName();
        jdbc.sql("""
                INSERT INTO app_user (username, display_name, role, enabled, password_hash, password_changed_at,
                                      created_at, updated_at)
                VALUES (?, 'Coverage', ?, true, ?, now(), now(), now())""")
                .params(username, role.name(), passwords.encode(PASSWORD)).update();
        return username;
    }

    private static String uniqueName() {
        return PREFIX + SEQUENCE.incrementAndGet() + "-";
    }
}
