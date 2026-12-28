package org.aibi.dashboard;

import static org.aibi.support.PublicSamples.publicDashboard;
import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.TestcontainersConfig;
import org.aibi.support.ApiClient;
import org.junit.jupiter.api.AfterEach;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Audit rows of dashboard writes over real HTTP (PRD US-93, CR-005 §3.2, §3.3, §3.5; openapi {@code AuditLog.details}):
 * one row per successful write, none for a refused one, and no change without its row.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension.class)
@Import(TestcontainersConfig.class)
class DashboardAuditIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String PASSWORD = "Pass-word-1";
    private static final String CLIENT_IP = "203.0.113.67";
    private static final long MISSING = 999_999_999L;
    /** Contents that must never reach the audit log (CR-005 §3.3). */
    private static final String REGION = "secret-region-a";
    private static final String NEW_REGION = "secret-region-b";
    private static final String FILTER_NAME = "secret-filter-name";
    private static final String DESCRIPTION = "secret-description-a";
    private static final String NEW_DESCRIPTION = "secret-description-b";
    private static final String[] SECRETS = {
            REGION, NEW_REGION, FILTER_NAME, DESCRIPTION, NEW_DESCRIPTION, "987654.5", "2031-01-31"};

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    PasswordEncoder passwords;

    @Autowired
    PlatformTransactionManager transactionManager;

    private long ownerId;
    private String ownerName;
    private ApiClient owner;
    private long datasetId;
    private long regionField;
    private long amountField;
    private long quantityField;
    private long dateField;
    private long chartA;
    private long chartB;

    @BeforeEach
    void setUp() throws Exception {
        ownerId = createUser("EDITOR");
        ownerName = username(ownerId);
        owner = login(ownerId);
        // Saving a dashboard only reads metadata, so nothing has to listen at this address.
        long datasourceId = jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                VALUES (?, 'POSTGRESQL', 'db', 5432, 'd', 'u', 'x', 'UTC', 'READ_ONLY', now(), ?, now(), now())
                RETURNING id""")
                .params("dashboard-audit-" + ownerId, ownerId).query(Long.class).single();
        datasetId = jdbc.sql("""
                INSERT INTO dataset (name, kind, datasource_id, source_schema, source_table, owner_id, created_at,
                                     updated_at)
                VALUES ('Audited', 'TABLE', ?, 'sample', 'sales_orders', ?, now(), now()) RETURNING id""")
                .params(datasourceId, ownerId).query(Long.class).single();
        regionField = createField("region", 1, "STRING", "DIMENSION", null);
        amountField = createField("amount", 2, "DECIMAL", "MEASURE", "SUM");
        quantityField = createField("quantity", 3, "INTEGER", "MEASURE", "SUM");
        dateField = createField("order_date", 4, "DATE", "DIMENSION", null);
        chartA = createChart();
        chartB = createChart();
    }

    /** The database is shared with other tests, which must not find a datasource without a usable password. */
    @AfterEach
    void cleanUp() {
        jdbc.sql("ALTER TABLE audit_log DROP CONSTRAINT IF EXISTS ck_test_reject").update();
        jdbc.sql("DELETE FROM dashboard WHERE owner_id = ?").param(ownerId).update();
        jdbc.sql("DELETE FROM chart WHERE owner_id = ?").param(ownerId).update();
        jdbc.sql("DELETE FROM dataset WHERE owner_id = ?").param(ownerId).update();
        jdbc.sql("DELETE FROM datasource WHERE owner_id = ?").param(ownerId).update();
    }

    /** Dashboard writes of openapi: the audit row and the application log event each of them must leave. */
    enum Write {
        CREATE("DASHBOARD_CREATED", "Made", 2, 4, null) {
            @Override
            HttpRequest.Builder request(DashboardAuditIT test, long target) {
                return test.create(Map.of("name", " Made ", "description", DESCRIPTION, "layout", test.layout(),
                        "filters", test.filters()));
            }
        },
        CREATE_EMPTY("DASHBOARD_CREATED", "Made", 0, 0, null) {
            @Override
            HttpRequest.Builder request(DashboardAuditIT test, long target) {
                return test.create(Map.of("name", "Made"));
            }
        },
        UPDATE_NAME("DASHBOARD_UPDATED", "Renamed", 2, 4, "[\"name\"]") {
            @Override
            HttpRequest.Builder request(DashboardAuditIT test, long target) {
                return test.update(target, "Renamed", DESCRIPTION, test.layout(), test.filters());
            }
        },
        UPDATE_DESCRIPTION("DASHBOARD_UPDATED", "Before", 2, 4, "[\"description\"]") {
            @Override
            HttpRequest.Builder request(DashboardAuditIT test, long target) {
                return test.update(target, "Before", NEW_DESCRIPTION, test.layout(), test.filters());
            }
        },
        CLEAR_DESCRIPTION("DASHBOARD_UPDATED", "Before", 2, 4, "[\"description\"]") {
            @Override
            HttpRequest.Builder request(DashboardAuditIT test, long target) {
                return test.update(target, "Before", null, test.layout(), test.filters());
            }
        },
        MOVE_CARD("DASHBOARD_UPDATED", "Before", 2, 4, "[\"layout\"]") {
            @Override
            HttpRequest.Builder request(DashboardAuditIT test, long target) {
                return test.update(target, "Before", DESCRIPTION,
                        List.of(card(test.chartA, 0, 0), card(test.chartB, 6, 1)), test.filters());
            }
        },
        /** {@code details} hold the counts after the change. */
        REMOVE_CARD("DASHBOARD_UPDATED", "Before", 1, 4, "[\"layout\"]") {
            @Override
            HttpRequest.Builder request(DashboardAuditIT test, long target) {
                return test.update(target, "Before", DESCRIPTION, List.of(card(test.chartB, 6, 0)), test.filters());
            }
        },
        CHANGE_TEXT_DEFAULT("DASHBOARD_UPDATED", "Before", 2, 4, "[\"filters\"]") {
            @Override
            HttpRequest.Builder request(DashboardAuditIT test, long target) {
                return test.update(target, "Before", DESCRIPTION, test.layout(),
                        test.filters(NEW_REGION, new BigDecimal("987654.50"), new BigDecimal("100")));
            }
        },
        CHANGE_NUMBER_DEFAULT("DASHBOARD_UPDATED", "Before", 2, 4, "[\"filters\"]") {
            @Override
            HttpRequest.Builder request(DashboardAuditIT test, long target) {
                return test.update(target, "Before", DESCRIPTION, test.layout(),
                        test.filters(REGION, new BigDecimal("987654.51"), new BigDecimal("100")));
            }
        },
        REMOVE_FILTERS("DASHBOARD_UPDATED", "Before", 2, 0, "[\"filters\"]") {
            @Override
            HttpRequest.Builder request(DashboardAuditIT test, long target) {
                return test.update(target, "Before", DESCRIPTION, test.layout(), List.of());
            }
        },
        UPDATE_EVERYTHING("DASHBOARD_UPDATED", "Renamed", 0, 0,
                "[\"name\", \"description\", \"layout\", \"filters\"]") {
            @Override
            HttpRequest.Builder request(DashboardAuditIT test, long target) {
                return test.update(target, "Renamed", NEW_DESCRIPTION, List.of(), List.of());
            }
        },
        UPDATE_NOTHING("DASHBOARD_UPDATED", "Before", 2, 4, "[]") {
            @Override
            HttpRequest.Builder request(DashboardAuditIT test, long target) {
                return test.update(target, "Before", DESCRIPTION, test.layout(), test.filters());
            }
        },
        /** Compared as stored: trimmed names, omitted {@code multiple}, no unknown keys, numbers by value. */
        UPDATE_NOTHING_WRITTEN_DIFFERENTLY("DASHBOARD_UPDATED", "Before", 2, 4, "[]") {
            @Override
            HttpRequest.Builder request(DashboardAuditIT test, long target) {
                List<Map<String, Object>> filters =
                        test.filters(REGION, new BigDecimal("987654.5"), new BigDecimal("1E+2"));
                Map<String, Object> region = filters.getFirst();
                region.put("name", "  " + region.get("name") + " ");
                region.put("excludedChartIds", List.of(test.chartB, test.chartB));
                region.put("unknown", "dropped");
                filters.getLast().remove("multiple");
                return test.update(target, "  Before  ", DESCRIPTION, test.layout(), filters);
            }
        },
        DELETE("DASHBOARD_DELETED", "Before", 2, 4, null) {
            @Override
            HttpRequest.Builder request(DashboardAuditIT test, long target) {
                return test.delete(target);
            }
        };

        final String action;
        final String name;
        final int charts;
        final int filters;
        final String changedFields;

        Write(String action, String name, int charts, int filters, String changedFields) {
            this.action = action;
            this.name = name;
            this.charts = charts;
            this.filters = filters;
            this.changedFields = changedFields;
        }

        abstract HttpRequest.Builder request(DashboardAuditIT test, long target);

        boolean creates() {
            return this == CREATE || this == CREATE_EMPTY;
        }

        String logEvent() {
            return creates() ? "dashboard created" : this == DELETE ? "dashboard deleted" : "dashboard updated";
        }
    }

    @ParameterizedTest
    @EnumSource(Write.class)
    void successfulWriteLeavesExactlyOneRow(Write write, CapturedOutput output) throws Exception {
        long existing = createDashboard();
        int rowsBefore = auditCount();
        int logStart = output.getAll().length();

        HttpResponse<String> response = owner.send(write.request(this, existing).header("X-Forwarded-For", CLIENT_IP));

        assertThat(response.statusCode()).as(response.body())
                .isEqualTo(write.creates() ? 201 : write == Write.DELETE ? 204 : 200);
        assertThat(auditCount()).isEqualTo(rowsBefore + 1);
        long target = write.creates() ? JSON.readTree(response.body()).get("id").asLong() : existing;
        String requestId = response.headers().firstValue("X-Request-Id").orElseThrow();
        Map<String, Object> row = jdbc.sql("SELECT * FROM audit_log WHERE request_id = ?").param(requestId)
                .query().singleRow();
        assertThat(row).containsEntry("action", write.action)
                .containsEntry("actor_type", "USER").containsEntry("actor_id", ownerId)
                .containsEntry("actor_username", ownerName).containsEntry("actor_role", "EDITOR")
                .containsEntry("target_type", "DASHBOARD").containsEntry("target_id", target)
                .containsEntry("target_name", write.name)
                .containsEntry("client_ip", CLIENT_IP);
        String details = "{\"chartCount\": " + write.charts + ", \"filterCount\": " + write.filters
                + (write.changedFields == null ? "" : ", \"changedFields\": " + write.changedFields) + "}";
        assertThat(JSON.readTree(row.get("details").toString())).isEqualTo(JSON.readTree(details));

        // The whole row, not only details.
        String wholeRow = jdbc.sql("SELECT row_to_json(a)::text FROM audit_log a WHERE request_id = ?")
                .param(requestId).query(String.class).single();
        assertThat(wholeRow).doesNotContain(SECRETS);

        // The application log events are as before the audit log.
        String logLine = write.logEvent() + " id=" + target
                + (write == Write.DELETE ? "" : " charts=" + write.charts + " filters=" + write.filters);
        assertThat(output.getAll().substring(logStart)).containsOnlyOnce("\"" + logLine + "\"");
    }

    /** CR-005 §3.5: the audit row cannot be written, so the operation does not happen either. */
    @ParameterizedTest
    @EnumSource(Write.class)
    void failedAuditInsertRollsTheWriteBack(Write write, CapturedOutput output) throws Exception {
        long target = createDashboard();
        List<List<Map<String, Object>>> before = allDashboardTables();
        int rowsBefore = auditCount();
        int logStart = output.getAll().length();
        // NOT VALID: rows of earlier tests stay.
        jdbc.sql("ALTER TABLE audit_log ADD CONSTRAINT ck_test_reject CHECK (action NOT LIKE 'DASHBOARD%') NOT VALID")
                .update();

        HttpResponse<String> response = owner.send(write.request(this, target));

        assertError(response, 500, "INTERNAL_ERROR");
        assertThat(allDashboardTables()).isEqualTo(before);
        assertThat(auditCount()).isEqualTo(rowsBefore);
        assertThat(response.body()).doesNotContain("audit", "ck_test_reject");
        // The success event is not logged for something that was rolled back, nor is any content of the request.
        assertThat(output.getAll().substring(logStart)).doesNotContain(write.logEvent() + " id=")
                .doesNotContain(SECRETS);
    }

    @Test
    void refusedWritesLeaveNoRow() throws Exception {
        // Everybody sees it, so the other EDITOR is refused for not being its owner.
        JsonNode dashboard = publicDashboard(owner, createdDashboard());
        long target = dashboard.get("id").asLong();
        long version = dashboard.get("version").asLong();
        ApiClient otherEditor = login(createUser("EDITOR"));
        ApiClient viewer = login(createUser("VIEWER"));
        ApiClient anonymous = new ApiClient(port).withCsrf();
        List<Map<String, Object>> missingChart = List.of(card(MISSING, 0, 0));
        List<Map<String, Object>> badFilters = filters(REGION, new BigDecimal("1"), new BigDecimal("2"));
        badFilters.getFirst().put("defaultValues", List.of(5));
        Map<String, Object> valid = Map.of("name", "X");
        List<List<Map<String, Object>>> before = allDashboardTables();
        int rowsBefore = auditCount();

        assertError(owner.send(create(Map.of("name", " "))), 400, "VALIDATION_FAILED");
        assertError(owner.send(create(Map.of("name", "X", "layout", missingChart))), 400, "VALIDATION_FAILED");
        assertError(owner.send(create(Map.of("name", "X", "layout", layout(), "filters", badFilters))), 400,
                "VALIDATION_FAILED");
        assertError(viewer.send(create(valid)), 403, "FORBIDDEN");
        assertError(anonymous.send(create(valid)), 401, "UNAUTHENTICATED");

        assertError(owner.send(update(target, " ", null, layout(), filters(), version)), 400, "VALIDATION_FAILED");
        assertError(owner.send(update(target, "X", null, missingChart, List.of(), version)), 400, "VALIDATION_FAILED");
        assertError(owner.send(update(target, "X", null, layout(), badFilters, version)), 400, "VALIDATION_FAILED");
        assertError(owner.send(update(target, "X", null, layout(), filters(), version + 5)), 409, "VERSION_CONFLICT");
        assertError(owner.send(update(MISSING, "X", null, layout(), filters())), 404, "NOT_FOUND");
        assertError(otherEditor.send(update(target, "X", null, layout(), filters(), version)), 403, "FORBIDDEN");
        assertError(viewer.send(update(target, "X", null, layout(), filters(), version)), 403, "FORBIDDEN");
        assertError(anonymous.send(update(target, "X", null, layout(), filters(), version)), 401, "UNAUTHENTICATED");

        assertError(owner.send(delete(MISSING)), 404, "NOT_FOUND");
        assertError(otherEditor.send(delete(target)), 403, "FORBIDDEN");
        assertError(viewer.send(delete(target)), 403, "FORBIDDEN");
        assertError(anonymous.send(delete(target)), 401, "UNAUTHENTICATED");

        assertThat(allDashboardTables()).isEqualTo(before);
        assertThat(auditCount()).isEqualTo(rowsBefore);
    }

    /** Two deletes wait behind an uncommitted update: one deletes and records its result, the other finds nothing. */
    @Test
    void concurrentDeletesLeaveOneRowWithTheLastState() throws Exception {
        long target = createDashboard();
        int rowsBefore = auditCount();
        try (ExecutorService requests = Executors.newFixedThreadPool(2)) {
            List<Future<HttpResponse<String>>> deletes = new TransactionTemplate(transactionManager).execute(status -> {
                jdbc.sql("UPDATE dashboard SET name = 'Renamed', filters = '[]', version = version + 1 WHERE id = ?")
                        .param(target).update();
                List<Future<HttpResponse<String>>> started = List.of(
                        requests.submit(() -> owner.send(delete(target))),
                        requests.submit(() -> owner.send(delete(target))));
                awaitLockWaiters(2);
                return started;
            });

            assertThat(List.of(deletes.get(0).get(30, TimeUnit.SECONDS).statusCode(),
                    deletes.get(1).get(30, TimeUnit.SECONDS).statusCode())).containsExactlyInAnyOrder(204, 404);
        }

        assertThat(auditCount()).isEqualTo(rowsBefore + 1);
        Map<String, Object> row = jdbc.sql("""
                SELECT target_name, details::text AS details FROM audit_log
                 WHERE action = 'DASHBOARD_DELETED' AND target_id = ?""").param(target).query().singleRow();
        assertThat(row).containsEntry("target_name", "Renamed");
        assertThat(JSON.readTree((String) row.get("details")))
                .isEqualTo(JSON.readTree("{\"chartCount\": 2, \"filterCount\": 0}"));
    }

    // ---- helpers -----------------------------------------------------------------------------------

    private void awaitLockWaiters(int expected) {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(20));
        while (jdbc.sql("""
                SELECT count(*) FROM pg_stat_activity
                 WHERE datname = current_database() AND wait_event_type = 'Lock'""")
                .query(Integer.class).single() < expected) {
            assertThat(Instant.now()).as("requests waiting for the row lock").isBefore(deadline);
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }

    private static void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(JSON.readTree(response.body()).get("code").asString()).isEqualTo(code);
    }

    private static HttpRequest.BodyPublisher body(Object value) {
        return HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(value));
    }

    private HttpRequest.Builder create(Map<String, Object> request) {
        return owner.request("/api/dashboards").header("Content-Type", "application/json").POST(body(request));
    }

    private HttpRequest.Builder update(long id, String name, String description, List<Map<String, Object>> layout,
            List<Map<String, Object>> filters) {
        return update(id, name, description, layout, filters, 0);
    }

    private HttpRequest.Builder update(long id, String name, String description, List<Map<String, Object>> layout,
            List<Map<String, Object>> filters, long version) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("name", name);
        request.put("description", description);
        request.put("layout", layout);
        request.put("filters", filters);
        request.put("version", version);
        return owner.request("/api/dashboards/" + id).header("Content-Type", "application/json").PUT(body(request));
    }

    private HttpRequest.Builder delete(long id) {
        return owner.request("/api/dashboards/" + id).DELETE();
    }

    /** A dashboard "Before" with {@link #DESCRIPTION}, {@link #layout()}, {@link #filters()} and version 0. */
    private long createDashboard() throws Exception {
        return createdDashboard().get("id").asLong();
    }

    private JsonNode createdDashboard() throws Exception {
        return created(owner.send(create(Map.of("name", "Before", "description", DESCRIPTION, "layout", layout(),
                "filters", filters()))));
    }

    private long createChart() throws Exception {
        return createdId(owner.send(owner.request("/api/charts").header("Content-Type", "application/json")
                .POST(body(Map.of("name", "Placed", "spec", Map.of(
                        "specVersion", 1, "chartType", "KPI", "datasetId", datasetId,
                        "measures", List.of(Map.of("fieldId", amountField, "aggregation", "SUM"))))))));
    }

    private static long createdId(HttpResponse<String> response) {
        return created(response).get("id").asLong();
    }

    private static JsonNode created(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return JSON.readTree(response.body());
    }

    private static Map<String, Object> card(long chartId, int x, int y) {
        return Map.of("chartId", chartId, "x", x, "y", y, "w", 6, "h", 4);
    }

    private List<Map<String, Object>> layout() {
        return List.of(card(chartA, 0, 0), card(chartB, 6, 0));
    }

    private List<Map<String, Object>> filters() {
        return filters(REGION, new BigDecimal("987654.50"), new BigDecimal("100"));
    }

    /** One filter per kind of default value: text, decimals, integers beyond and within {@code int}, dates. */
    private List<Map<String, Object>> filters(String region, BigDecimal amount, BigDecimal otherAmount) {
        return List.of(
                filter("f-region", "SELECT", true, regionField, List.of(chartB), List.of(region)),
                filter("f-amount", "SELECT", true, amountField, List.of(), List.of(amount, otherAmount)),
                filter("f-quantity", "SELECT", true, quantityField, List.of(), List.of(7, 9_000_000_000L)),
                filter("f-date", "DATE_RANGE", false, dateField, List.of(), Arrays.asList("2031-01-31", null)));
    }

    private Map<String, Object> filter(String id, String type, boolean multiple, long fieldId,
            List<Long> excludedChartIds, List<Object> defaultValues) {
        Map<String, Object> filter = new LinkedHashMap<>();
        filter.put("id", id);
        filter.put("name", FILTER_NAME);
        filter.put("type", type);
        filter.put("multiple", multiple);
        filter.put("datasetId", datasetId);
        filter.put("fieldId", fieldId);
        filter.put("excludedChartIds", excludedChartIds);
        filter.put("defaultValues", defaultValues);
        return filter;
    }

    private long createField(String column, int ordinal, String dataType, String role, String aggregation) {
        return jdbc.sql("""
                INSERT INTO dataset_field (dataset_id, column_name, ordinal, db_type, data_type, display_name, role,
                                           default_aggregation)
                VALUES (?, ?, ?, 'x', ?, ?, ?, ?) RETURNING id""")
                .params(datasetId, column, ordinal, dataType, column, role, aggregation)
                .query(Long.class).single();
    }

    private long createUser(String role) {
        return jdbc.sql("""
                INSERT INTO app_user (username, display_name, role, enabled, password_hash, password_changed_at,
                                      created_at, updated_at)
                VALUES (?, 'Dashboard audit', ?, true, ?, now(), now(), now()) RETURNING id""")
                .params("dbaudit" + SEQUENCE.incrementAndGet(), role, passwords.encode(PASSWORD))
                .query(Long.class).single();
    }

    private String username(long id) {
        return jdbc.sql("SELECT username FROM app_user WHERE id = ?").param(id).query(String.class).single();
    }

    private ApiClient login(long userId) throws Exception {
        ApiClient client = new ApiClient(port).withCsrf();
        HttpResponse<String> response = client.send(client.request("/api/auth/login")
                .header("Content-Type", "application/json")
                .POST(body(Map.of("username", username(userId), "password", PASSWORD))));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return client.withCsrf();
    }

    /** {@code dashboard} and its two derived tables. */
    private List<List<Map<String, Object>>> allDashboardTables() {
        return List.of(
                jdbc.sql("SELECT id, row_to_json(d)::text AS dashboard FROM dashboard d ORDER BY id")
                        .query().listOfRows(),
                jdbc.sql("SELECT * FROM dashboard_chart ORDER BY dashboard_id, chart_id").query().listOfRows(),
                jdbc.sql("SELECT * FROM dashboard_filter_usage ORDER BY dashboard_id, filter_id")
                        .query().listOfRows());
    }

    private int auditCount() {
        return jdbc.sql("SELECT count(*) FROM audit_log").query(Integer.class).single();
    }
}
