package org.aibi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.common.security.Role;
import org.aibi.datasource.metadata.MetadataSyncExecutor;
import org.aibi.support.ApiClient;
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
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * No write endpoint without its audit rows (PRD US-93, CR-005 A-14, 架构 §2.13.5). Every endpoint that is not a GET is
 * either a {@link Write}, sent for real below, or {@link #EXEMPT} with a reason; a new one fails the first test until
 * somebody decides which. Contents of the rows, refused writes and rollbacks are tested in the {@code *AuditIT} of each
 * module, and so are the rows whose actor is not a signed-in user.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfig.class)
class AuditCoverageIT {

    /** Endpoints that leave no audit row, and why. */
    private static final Map<String, String> EXEMPT = Map.ofEntries(
            Map.entry("POST /api/datasources/connection-test", "tries a connection, saves nothing"),
            Map.entry("POST /api/datasets/sql/dry-run", "runs the SQL on the datasource, saves nothing"),
            Map.entry("POST /api/charts/preview", "a query; POST only because the spec is in the body"),
            Map.entry("POST /api/charts/preview/sql", "shows SQL; views are not audited but logged (query.sql_viewed)"),
            Map.entry("POST /api/dashboards/{id}/charts/{chartId}/data", "a query; POST only because of the filter values"),
            Map.entry("POST /api/dashboards/{id}/charts/{chartId}/sql", "shows SQL, like /api/charts/preview/sql"),
            Map.entry("POST /api/reports/preview", "a query; POST only because the template is in the body"),
            Map.entry("POST /api/reports/preview/sql", "shows SQL, like /api/charts/preview/sql"),
            Map.entry("POST /api/reports/template-import", "reads the file that is sent, saves nothing"),
            Map.entry("POST /api/reports/{id}/render", "a query; POST only because parameters are in the body"),
            Map.entry("POST /api/reports/{id}/sql", "shows SQL, like /api/charts/preview/sql"),
            Map.entry("ANY /error", "target of the servlet error dispatch, not an API operation (not in openapi.yaml)"));

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    /** Of every user and datasource of this test, for {@link #cleanUp}. */
    private static final String PREFIX = "coverage-";
    private static final String PASSWORD = "Pass-word-1";
    private static final String SQL = "SELECT region_code, region_name FROM \"sample\".\"regions\"";
    private static final long SYNC_SECONDS = 60;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(90);

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    PasswordEncoder passwords;

    @Autowired
    List<RequestMappingHandlerMapping> handlerMappings;

    /** Same field name as in {@code DatasourceAuditIT}, so that both share one application context. */
    @MockitoBean
    MetadataSyncExecutor syncExecutor;

    private final ExecutorService syncThread = Executors.newSingleThreadExecutor();

    /** Owns what the requests work on. Never the sender, so that a row naming the owner does not pass. */
    private ApiClient owner;

    private record User(long id, String username, Role role) {
    }

    /** A request that will succeed: the {@code {id}} of its path and its body, both {@code null} if it has none. */
    private record Sample(Long id, Long chartId, Map<String, ?> body) {
        Sample(Long id, Map<String, ?> body) {
            this(id, null, body);
        }
    }

    @FunctionalInterface
    private interface Arrangement {
        Sample prepare(AuditCoverageIT test, User sender) throws Exception;
    }

    /** The audited endpoints: a sample request for each, and exactly the actions it must record, in this order. */
    enum Write {
        LOGIN("POST /api/auth/login",
                (test, sender) -> new Sample(null, credentials(sender)), "LOGIN_SUCCEEDED"),
        LOGOUT("POST /api/auth/logout",
                (test, sender) -> new Sample(null, null), "LOGOUT"),

        CREATE_USER("POST /api/users",
                (test, sender) -> new Sample(null, Map.of("username", uniqueName(), "displayName", "Made",
                        "role", "VIEWER", "password", PASSWORD)), "USER_CREATED"),
        UPDATE_USER("PUT /api/users/{id}",
                (test, sender) -> new Sample(test.createUser(Role.VIEWER).id(),
                        Map.of("displayName", "Renamed", "role", "VIEWER", "version", 0)), "USER_UPDATED"),
        DELETE_USER("DELETE /api/users/{id}",
                (test, sender) -> new Sample(test.createUser(Role.VIEWER).id(), null), "USER_DELETED"),
        RESET_PASSWORD("POST /api/users/{id}/reset-password",
                (test, sender) -> new Sample(test.createUser(Role.VIEWER).id(), Map.of("newPassword", "Pass-word-2")),
                "USER_PASSWORD_RESET"),
        ENABLE_USER("POST /api/users/{id}/enable",
                (test, sender) -> new Sample(test.createUser(Role.VIEWER).id(), null), "USER_ENABLED"),
        DISABLE_USER("POST /api/users/{id}/disable",
                (test, sender) -> new Sample(test.createUser(Role.VIEWER).id(), null), "USER_DISABLED"),

        /** With the first sync, which runs in the background on behalf of whoever created the datasource. */
        CREATE_DATASOURCE("POST /api/datasources",
                (test, sender) -> new Sample(null, datasourceBody()),
                "DATASOURCE_CREATED", "DATASOURCE_SYNC_STARTED", "DATASOURCE_SYNC_FINISHED"),
        UPDATE_DATASOURCE("PUT /api/datasources/{id}",
                (test, sender) -> new Sample(test.createDatasource(), with(datasourceBody(), "version", 0)),
                "DATASOURCE_UPDATED"),
        UPDATE_DATASOURCE_ACCESS("PUT /api/datasources/{id}/access",
                (test, sender) -> new Sample(test.createDatasource(), Map.of("accessMode", "GRANTED",
                        "userIds", List.of(test.createUser(Role.EDITOR).id()), "version", 0)),
                "DATASOURCE_ACCESS_CHANGED"),
        DELETE_DATASOURCE("DELETE /api/datasources/{id}",
                (test, sender) -> new Sample(test.createDatasource(), null), "DATASOURCE_DELETED"),
        SYNC_DATASOURCE("POST /api/datasources/{id}/sync",
                (test, sender) -> new Sample(test.createDatasource(), null),
                "DATASOURCE_SYNC_STARTED", "DATASOURCE_SYNC_FINISHED"),

        CREATE_TABLE_DATASET("POST /api/datasets",
                (test, sender) -> new Sample(null, tableDatasetBody(test.createDatasource())), "DATASET_CREATED"),
        CREATE_SQL_DATASET("POST /api/datasets/sql",
                (test, sender) -> new Sample(null, sqlDatasetBody(test.createDatasource())), "DATASET_CREATED"),
        UPDATE_DATASET("PUT /api/datasets/{id}",
                (test, sender) -> new Sample(id(test.createTableDataset()), Map.of("name", "Renamed", "version", 0)),
                "DATASET_UPDATED"),
        UPDATE_DATASET_SQL("PUT /api/datasets/{id}/sql",
                (test, sender) -> new Sample(id(test.create("POST /api/datasets/sql",
                        sqlDatasetBody(test.createDatasource()))), Map.of("sql", SQL + " WHERE 1 = 1", "version", 0)),
                "DATASET_SQL_UPDATED"),
        DELETE_DATASET("DELETE /api/datasets/{id}",
                (test, sender) -> new Sample(id(test.createTableDataset()), null), "DATASET_DELETED"),

        CREATE_CHART("POST /api/charts",
                (test, sender) -> new Sample(null, chartBody(test.createTableDataset())), "CHART_CREATED"),
        UPDATE_CHART("PUT /api/charts/{id}", (test, sender) -> {
            Map<String, Object> body = chartBody(test.createTableDataset());
            long id = id(test.create("POST /api/charts", body));
            return new Sample(id, with(with(body, "name", "Renamed"), "version", 0));
        }, "CHART_UPDATED"),
        EXPORT_CHART("POST /api/charts/{id}/export",
                (test, sender) -> new Sample(id(test.create("POST /api/charts",
                        chartBody(test.createTableDataset()))), null), "CHART_EXPORTED"),
        UPDATE_CHART_VISIBILITY("PUT /api/charts/{id}/visibility",
                (test, sender) -> new Sample(id(test.create("POST /api/charts",
                        chartBody(test.createTableDataset()))),
                        Map.of("visibility", "SPECIFIC_USERS", "userIds", List.of(), "version", 0)),
                "CHART_VISIBILITY_CHANGED"),
        DELETE_CHART("DELETE /api/charts/{id}",
                (test, sender) -> new Sample(id(test.create("POST /api/charts",
                        chartBody(test.createTableDataset()))), null), "CHART_DELETED"),

        CREATE_DASHBOARD("POST /api/dashboards",
                (test, sender) -> new Sample(null, Map.of("name", "Made")), "DASHBOARD_CREATED"),
        UPDATE_DASHBOARD("PUT /api/dashboards/{id}",
                (test, sender) -> new Sample(test.createDashboard(),
                        Map.of("name", "Renamed", "layout", List.of(), "filters", List.of(), "version", 0)),
                "DASHBOARD_UPDATED"),
        EXPORT_DASHBOARD_CHART("POST /api/dashboards/{id}/charts/{chartId}/export", (test, sender) -> {
            long chart = id(test.create("POST /api/charts", chartBody(test.createTableDataset())));
            long dashboard = id(test.create("POST /api/dashboards", Map.of("name", "Export",
                    "layout", List.of(Map.of("chartId", chart, "x", 0, "y", 0, "w", 4, "h", 4)))));
            return new Sample(dashboard, chart, Map.of());
        }, "CHART_EXPORTED"),
        UPDATE_DASHBOARD_VISIBILITY("PUT /api/dashboards/{id}/visibility",
                (test, sender) -> new Sample(test.createDashboard(),
                        Map.of("visibility", "SPECIFIC_USERS", "userIds", List.of(), "version", 0)),
                "DASHBOARD_VISIBILITY_CHANGED"),
        DELETE_DASHBOARD("DELETE /api/dashboards/{id}",
                (test, sender) -> new Sample(test.createDashboard(), null), "DASHBOARD_DELETED"),

        CREATE_REPORT("POST /api/reports",
                (test, sender) -> new Sample(null, reportBody(test.createTableDataset())), "REPORT_CREATED"),
        UPDATE_REPORT("PUT /api/reports/{id}", (test, sender) -> {
            Map<String, Object> body = reportBody(test.createTableDataset());
            long id = id(test.create("POST /api/reports", body));
            return new Sample(id, with(with(body, "name", "Renamed"), "version", 0));
        }, "REPORT_UPDATED"),
        DELETE_REPORT("DELETE /api/reports/{id}",
                (test, sender) -> new Sample(id(test.create("POST /api/reports",
                        reportBody(test.createTableDataset()))), null), "REPORT_DELETED"),
        PUBLISH_REPORT("POST /api/reports/{id}/publish",
                (test, sender) -> new Sample(id(test.create("POST /api/reports",
                        reportBody(test.createTableDataset()))), Map.of("version", 0)),
                "REPORT_PUBLISHED"),
        UNPUBLISH_REPORT("POST /api/reports/{id}/unpublish", (test, sender) -> {
            long id = id(test.create("POST /api/reports", reportBody(test.createTableDataset())));
            assertThat(send(test.owner, "POST /api/reports/{id}/publish", new Sample(id, Map.of("version", 0)))
                    .statusCode()).isEqualTo(200);
            return new Sample(id, Map.of("version", 1));
        }, "REPORT_UNPUBLISHED"),
        UPDATE_REPORT_VISIBILITY("PUT /api/reports/{id}/visibility",
                (test, sender) -> new Sample(id(test.create("POST /api/reports",
                        reportBody(test.createTableDataset()))),
                        Map.of("visibility", "SPECIFIC_USERS", "userIds",
                                List.of(test.createUser(Role.VIEWER).id()), "version", 0)),
                "REPORT_VISIBILITY_CHANGED"),
        /** Not a write, but what leaves the system is audited (CR-008 §6.3). */
        EXPORT_REPORT("POST /api/reports/{id}/export",
                (test, sender) -> new Sample(id(test.create("POST /api/reports",
                        reportBody(test.createTableDataset()))), Map.of()),
                "REPORT_EXPORTED");

        final String endpoint;
        final Arrangement arrangement;
        final List<String> actions;

        Write(String endpoint, Arrangement arrangement, String... actions) {
            this.endpoint = endpoint;
            this.arrangement = arrangement;
            this.actions = List.of(actions);
        }
    }

    /**
     * The first sync runs on a thread of its own, as in production, and the create waits for its end. On the thread of
     * the request a sync that looks up the signed-in user by itself would find one and pass. No MDC copy either: the
     * request ID must come from the origin handed over.
     */
    @BeforeEach
    void setUp() throws Exception {
        when(syncExecutor.submit(any())).thenAnswer(invocation -> {
            CompletableFuture.runAsync(invocation.getArgument(0), syncThread).get(SYNC_SECONDS, TimeUnit.SECONDS);
            return true;
        });
        owner = login(createUser(Role.ADMIN));
    }

    @AfterEach
    void cleanUp() throws Exception {
        syncThread.shutdownNow();
        boolean ended = syncThread.awaitTermination(SYNC_SECONDS, TimeUnit.SECONDS);
        for (String table : List.of("dashboard", "chart", "report", "dataset")) {
            jdbc.sql("DELETE FROM " + table + " WHERE owner_id IN (SELECT id FROM app_user WHERE username LIKE ?)")
                    .param(PREFIX + "%").update();
        }
        // Not past the service: that closes the connection pools too, and the sample database, which all tests of this
        // JVM share, has only so many connections.
        List<Long> datasources = jdbc.sql("SELECT id FROM datasource WHERE name LIKE ?").param(PREFIX + "%")
                .query(Long.class).list();
        for (long id : datasources) {
            assertThat(send(owner, Write.DELETE_DATASOURCE.endpoint, new Sample(id, null)).statusCode()).isEqualTo(204);
        }
        jdbc.sql("DELETE FROM app_user WHERE username LIKE ?").param(PREFIX + "%").update();
        assertThat(ended).as("the background sync has ended").isTrue();
    }

    @Test
    void everyWriteEndpointIsAuditedOrExempt() {
        List<String> decided = new ArrayList<>(EXEMPT.keySet());
        Arrays.stream(Write.values()).map(write -> write.endpoint).forEach(decided::add);

        // Also fails for an entry whose endpoint is gone, listed twice, or both audited and exempt.
        assertThat(decided).as("audited (Write) and exempt (EXEMPT) endpoints against those of the application")
                .containsExactlyInAnyOrderElementsOf(writeEndpoints());
        assertThat(Write.values()).hasSize(35);
    }

    @ParameterizedTest
    @EnumSource(Write.class)
    void writeRecordsExactlyItsActionsForItsSender(Write write) throws Exception {
        User sender = createUser(write == Write.LOGIN || write == Write.LOGOUT ? Role.VIEWER : Role.ADMIN);
        ApiClient client = write == Write.LOGIN ? new ApiClient(port).withCsrf() : login(sender);
        Sample sample = write.arrangement.prepare(this, sender);
        int rowsBefore = auditCount();

        HttpResponse<String> response = send(client, write.endpoint, sample);

        assertThat(response.statusCode()).as(response.body()).isBetween(200, 204);
        List<Map<String, Object>> rows = jdbc.sql("SELECT * FROM audit_log WHERE request_id = ? ORDER BY id")
                .param(response.headers().firstValue("X-Request-Id").orElseThrow()).query().listOfRows();
        assertThat(rows).extracting(row -> row.get("action")).isEqualTo(write.actions);
        assertThat(rows).allSatisfy(row -> assertThat(row)
                .containsEntry("actor_type", "USER").containsEntry("actor_id", sender.id())
                .containsEntry("actor_username", sender.username())
                .containsEntry("actor_role", sender.role().name()));
        // Nor any row under another request ID or without one.
        assertThat(auditCount()).isEqualTo(rowsBefore + rows.size());
    }

    // ---- helpers -----------------------------------------------------------------------------------

    /** {@code METHOD /pattern} of every mapping but the GETs; {@code ANY} for one that does not name its methods. */
    private List<String> writeEndpoints() {
        List<String> endpoints = new ArrayList<>();
        for (RequestMappingHandlerMapping mapping : handlerMappings) {
            for (RequestMappingInfo info : mapping.getHandlerMethods().keySet()) {
                Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
                List<String> names = methods.isEmpty() ? List.of("ANY")
                        : methods.stream().filter(method -> method != RequestMethod.GET).map(Enum::name).toList();
                names.forEach(name -> info.getPatternValues().forEach(pattern -> endpoints.add(name + " " + pattern)));
            }
        }
        return endpoints;
    }

    /** The path comes from the registered endpoint, so a sample cannot be sent to another one. */
    private static HttpResponse<String> send(ApiClient client, String endpoint, Sample sample) throws Exception {
        String method = endpoint.substring(0, endpoint.indexOf(' '));
        String path = endpoint.substring(endpoint.indexOf(' ') + 1);
        if (sample.chartId() != null) {
            path = path.replace("{chartId}", sample.chartId().toString());
        }
        return client.send(client.request(sample.id() == null ? path : path.replace("{id}", sample.id().toString()))
                .timeout(REQUEST_TIMEOUT).header("Content-Type", "application/json")
                .method(method, sample.body() == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(sample.body()))));
    }

    private ApiClient login(User user) throws Exception {
        ApiClient client = new ApiClient(port).withCsrf();
        HttpResponse<String> response = send(client, Write.LOGIN.endpoint, new Sample(null, credentials(user)));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return client.withCsrf();
    }

    private static Map<String, Object> credentials(User user) {
        return Map.of("username", user.username(), "password", PASSWORD);
    }

    /** Written past the service, there is nobody signed in yet. Enabled, version 0. */
    private User createUser(Role role) {
        String username = uniqueName();
        long id = jdbc.sql("""
                INSERT INTO app_user (username, display_name, role, enabled, password_hash, password_changed_at,
                                      created_at, updated_at)
                VALUES (?, 'Coverage', ?, true, ?, now(), now(), now()) RETURNING id""")
                .params(username, role.name(), passwords.encode(PASSWORD)).query(Long.class).single();
        return new User(id, username, role);
    }

    /** Created by {@link #owner}, version 0. */
    private JsonNode create(String endpoint, Map<String, ?> body) throws Exception {
        HttpResponse<String> response = send(owner, endpoint, new Sample(null, body));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return JSON.readTree(response.body());
    }

    /** Synced when this returns, so its tables can be used. */
    private long createDatasource() throws Exception {
        return id(create("POST /api/datasources", datasourceBody()));
    }

    private JsonNode createTableDataset() throws Exception {
        return create("POST /api/datasets", tableDatasetBody(createDatasource()));
    }

    private long createDashboard() throws Exception {
        return id(create("POST /api/dashboards", Map.of("name", "Before")));
    }

    private static long id(JsonNode created) {
        return created.get("id").asLong();
    }

    private static Map<String, Object> datasourceBody() {
        return Map.of("name", uniqueName(), "type", "POSTGRESQL", "host", SamplePg.host(), "port", SamplePg.port(),
                "database", SamplePg.DATABASE, "username", SamplePg.READER, "password", SamplePg.READER_PASSWORD,
                "timezone", "UTC");
    }

    private static Map<String, Object> tableDatasetBody(long datasourceId) {
        return Map.of("name", "Before", "datasourceId", datasourceId, "schema", "sample", "table", "regions");
    }

    private static Map<String, Object> sqlDatasetBody(long datasourceId) {
        return Map.of("name", "Before", "datasourceId", datasourceId, "sql", SQL);
    }

    private static Map<String, Object> chartBody(JsonNode dataset) {
        return Map.of("name", "Before", "spec", Map.of("specVersion", 1, "chartType", "TABLE", "datasetId", id(dataset),
                "mode", "DETAIL", "columns", List.of(Map.of("fieldId", dataset.at("/fields/0/id").asLong()))));
    }

    private static Map<String, Object> reportBody(JsonNode dataset) {
        return Map.of("name", "Before", "template", Map.of("templateVersion", 1, "rowCount", 1, "columnCount", 1,
                "sources", List.of(Map.of("id", "s1", "name", "Regions", "datasetId", id(dataset))),
                "cells", List.of(Map.of("id", "c1", "row", 1, "column", 1, "content", Map.of("type", "AGGREGATE",
                        "sourceId", "s1", "fieldId", dataset.at("/fields/0/id").asLong(), "aggregation", "COUNT")))));
    }

    private static Map<String, Object> with(Map<String, Object> body, String key, Object value) {
        Map<String, Object> changed = new HashMap<>(body);
        changed.put(key, value);
        return changed;
    }

    private static String uniqueName() {
        return PREFIX + SEQUENCE.incrementAndGet();
    }

    private int auditCount() {
        return jdbc.sql("SELECT count(*) FROM audit_log").query(Integer.class).single();
    }
}
