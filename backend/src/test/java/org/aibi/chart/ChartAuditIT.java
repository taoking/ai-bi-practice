package org.aibi.chart;

import static org.aibi.support.PublicSamples.publicChart;
import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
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
 * Audit rows of chart writes over real HTTP (PRD US-93, CR-005 §3.2, §3.3, §3.5; openapi {@code AuditLog.details}):
 * one row per successful write, none for a refused one, and no change without its row.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension.class)
@Import(TestcontainersConfig.class)
class ChartAuditIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String PASSWORD = "Pass-word-1";
    private static final String CLIENT_IP = "203.0.113.66";
    /** Must never reach the audit log (CR-005 §3.3). */
    private static final String FILTER_VALUE = "secret-region-a";
    private static final String NEW_FILTER_VALUE = "secret-region-b";
    private static final String DESCRIPTION = "secret-description-a";
    private static final String NEW_DESCRIPTION = "secret-description-b";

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
    private long datasourceId;
    private Dataset dataset;
    private Dataset otherDataset;

    private record Dataset(long id, long region, long amount) {
    }

    @BeforeEach
    void setUp() throws Exception {
        ownerId = createUser("EDITOR");
        ownerName = username(ownerId);
        owner = login(ownerId);
        // Saving a chart only reads the dataset's metadata, so nothing has to listen at this address.
        datasourceId = jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                VALUES (?, 'POSTGRESQL', 'db', 5432, 'd', 'u', 'x', 'UTC', 'READ_ONLY', now(), ?, now(), now())
                RETURNING id""")
                .params("chart-audit-" + ownerId, ownerId).query(Long.class).single();
        dataset = createDataset();
        otherDataset = createDataset();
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

    /** Every chart write of openapi, with the changed fields and the application log event it must leave. */
    enum Write {
        CREATE("CHART_CREATED", null, "chart created") {
            @Override
            HttpRequest.Builder request(ChartAuditIT test, long target) {
                return test.owner.request("/api/charts").header("Content-Type", "application/json")
                        .POST(body(Map.of("name", "Made", "description", DESCRIPTION, "spec", test.spec())));
            }
        },
        UPDATE_NAME("CHART_UPDATED", "[\"name\"]", "chart updated") {
            @Override
            HttpRequest.Builder request(ChartAuditIT test, long target) {
                return test.update(target, "Renamed", DESCRIPTION, test.spec());
            }
        },
        UPDATE_DESCRIPTION("CHART_UPDATED", "[\"description\"]", "chart updated") {
            @Override
            HttpRequest.Builder request(ChartAuditIT test, long target) {
                return test.update(target, "Before", NEW_DESCRIPTION, test.spec());
            }
        },
        CLEAR_DESCRIPTION("CHART_UPDATED", "[\"description\"]", "chart updated") {
            @Override
            HttpRequest.Builder request(ChartAuditIT test, long target) {
                return test.update(target, "Before", null, test.spec());
            }
        },
        UPDATE_FILTER_VALUE("CHART_UPDATED", "[\"spec\"]", "chart updated") {
            @Override
            HttpRequest.Builder request(ChartAuditIT test, long target) {
                return test.update(target, "Before", DESCRIPTION,
                        test.spec(test.dataset, new BigDecimal("100.50"), NEW_FILTER_VALUE));
            }
        },
        UPDATE_TARGET("CHART_UPDATED", "[\"spec\"]", "chart updated") {
            @Override
            HttpRequest.Builder request(ChartAuditIT test, long target) {
                return test.update(target, "Before", DESCRIPTION,
                        test.spec(test.dataset, new BigDecimal("100.51"), FILTER_VALUE));
            }
        },
        /** Another type on another dataset: {@code details} hold the new ones. */
        UPDATE_EVERYTHING("CHART_UPDATED", "[\"name\", \"description\", \"spec\"]", "chart updated") {
            @Override
            HttpRequest.Builder request(ChartAuditIT test, long target) {
                return test.update(target, "Renamed", NEW_DESCRIPTION, Map.of(
                        "specVersion", 1, "chartType", "BAR", "datasetId", test.otherDataset.id(),
                        "dimensions", List.of(Map.of("fieldId", test.otherDataset.region())),
                        "measures", List.of(Map.of("fieldId", test.otherDataset.amount(), "aggregation", "SUM"))));
            }
        },
        UPDATE_NOTHING("CHART_UPDATED", "[]", "chart updated") {
            @Override
            HttpRequest.Builder request(ChartAuditIT test, long target) {
                return test.update(target, "Before", DESCRIPTION, test.spec());
            }
        },
        /** Compared as stored: trimmed name, normalised spec, numbers by value. */
        UPDATE_NOTHING_WRITTEN_DIFFERENTLY("CHART_UPDATED", "[]", "chart updated") {
            @Override
            HttpRequest.Builder request(ChartAuditIT test, long target) {
                Map<String, Object> spec = new LinkedHashMap<>();
                spec.put("unknown", "dropped");
                spec.putAll(test.spec(test.dataset, new BigDecimal("100.5"), FILTER_VALUE));
                return test.update(target, "  Before  ", DESCRIPTION, spec);
            }
        },
        DELETE("CHART_DELETED", null, "chart deleted") {
            @Override
            HttpRequest.Builder request(ChartAuditIT test, long target) {
                return test.owner.request("/api/charts/" + target).DELETE();
            }
        };

        final String action;
        final String changedFields;
        final String logEvent;

        Write(String action, String changedFields, String logEvent) {
            this.action = action;
            this.changedFields = changedFields;
            this.logEvent = logEvent;
        }

        abstract HttpRequest.Builder request(ChartAuditIT test, long target);
    }

    @ParameterizedTest
    @EnumSource(Write.class)
    void successfulWriteLeavesExactlyOneRow(Write write, CapturedOutput output) throws Exception {
        long existing = createChart();
        int rowsBefore = auditCount();
        int logStart = output.getAll().length();

        HttpResponse<String> response = owner.send(write.request(this, existing).header("X-Forwarded-For", CLIENT_IP));

        assertThat(response.statusCode()).as(response.body()).isBetween(200, 204);
        assertThat(auditCount()).isEqualTo(rowsBefore + 1);
        long target = write == Write.CREATE ? JSON.readTree(response.body()).get("id").asLong() : existing;
        String name = switch (write) {
            case CREATE -> "Made";
            case UPDATE_NAME, UPDATE_EVERYTHING -> "Renamed";
            default -> "Before";
        };
        boolean moved = write == Write.UPDATE_EVERYTHING;
        String chartType = moved ? "BAR" : "KPI";
        long datasetId = moved ? otherDataset.id() : dataset.id();
        Map<String, Object> row = jdbc.sql("SELECT * FROM audit_log WHERE request_id = ?").param(requestId(response))
                .query().singleRow();
        assertThat(row).containsEntry("action", write.action)
                .containsEntry("actor_type", "USER").containsEntry("actor_id", ownerId)
                .containsEntry("actor_username", ownerName).containsEntry("actor_role", "EDITOR")
                .containsEntry("target_type", "CHART").containsEntry("target_id", target)
                .containsEntry("target_name", name)
                .containsEntry("client_ip", CLIENT_IP);
        String details = "{\"chartType\": \"" + chartType + "\", \"datasetId\": " + datasetId
                + (write.changedFields == null ? "" : ", \"changedFields\": " + write.changedFields) + "}";
        assertThat(JSON.readTree(row.get("details").toString())).isEqualTo(JSON.readTree(details));

        // The whole row, not only details.
        String wholeRow = jdbc.sql("SELECT row_to_json(a)::text FROM audit_log a WHERE request_id = ?")
                .param(requestId(response)).query(String.class).single();
        assertThat(wholeRow).doesNotContain(FILTER_VALUE, NEW_FILTER_VALUE, DESCRIPTION, NEW_DESCRIPTION, "100.5");

        // The application log events are as before the audit log.
        String logLine = write.logEvent + " id=" + target
                + (write == Write.DELETE ? "" : " type=" + chartType + " datasetId=" + datasetId + " fields=2");
        assertThat(output.getAll().substring(logStart)).containsOnlyOnce("\"" + logLine + "\"");
    }

    /** CR-005 §3.5: the audit row cannot be written, so the operation does not happen either. */
    @ParameterizedTest
    @EnumSource(Write.class)
    void failedAuditInsertRollsTheWriteBack(Write write, CapturedOutput output) throws Exception {
        long target = createChart();
        List<Map<String, Object>> chartsBefore = allCharts();
        List<Map<String, Object>> fieldUsageBefore = allFieldUsage();
        int rowsBefore = auditCount();
        int logStart = output.getAll().length();
        // NOT VALID: rows of earlier tests stay.
        jdbc.sql("ALTER TABLE audit_log ADD CONSTRAINT ck_test_reject CHECK (action NOT LIKE 'CHART%') NOT VALID").update();

        HttpResponse<String> response = owner.send(write.request(this, target));

        assertError(response, 500, "INTERNAL_ERROR");
        assertThat(allCharts()).isEqualTo(chartsBefore);
        assertThat(allFieldUsage()).isEqualTo(fieldUsageBefore);
        assertThat(auditCount()).isEqualTo(rowsBefore);
        assertThat(response.body()).doesNotContain("audit", "ck_test_reject");
        // The success event is not logged for something that was rolled back, nor is any content of the request.
        assertThat(output.getAll().substring(logStart)).doesNotContain(write.logEvent + " id=", FILTER_VALUE,
                NEW_FILTER_VALUE, DESCRIPTION, NEW_DESCRIPTION);
    }

    @Test
    void refusedWritesLeaveNoRow() throws Exception {
        // Everybody sees it, so the other EDITOR is refused for not being its owner.
        JsonNode chart = publicChart(owner, createdChart());
        long target = chart.get("id").asLong();
        long version = chart.get("version").asLong();
        long placed = createChart();
        long dashboard = jdbc.sql("""
                INSERT INTO dashboard (name, owner_id, created_at, updated_at) VALUES ('Uses it', ?, now(), now())
                RETURNING id""").param(ownerId).query(Long.class).single();
        jdbc.sql("INSERT INTO dashboard_chart (dashboard_id, chart_id) VALUES (?, ?)").params(dashboard, placed).update();
        ApiClient otherEditor = login(createUser("EDITOR"));
        ApiClient viewer = login(createUser("VIEWER"));
        ApiClient anonymous = new ApiClient(port).withCsrf();
        Map<String, Object> badSpec = Map.of("specVersion", 1, "chartType", "KPI", "datasetId", dataset.id());
        long missing = 999_999_999L;
        List<Map<String, Object>> chartsBefore = allCharts();
        List<Map<String, Object>> fieldUsageBefore = allFieldUsage();
        int rowsBefore = auditCount();

        assertError(owner.send(create(" ", spec())), 400, "VALIDATION_FAILED");
        assertError(owner.send(create("X", badSpec)), 422, "CHART_SPEC_INVALID");
        assertError(viewer.send(create("X", spec())), 403, "FORBIDDEN");
        assertError(anonymous.send(create("X", spec())), 401, "UNAUTHENTICATED");

        assertError(owner.send(update(target, " ", null, spec(), version)), 400, "VALIDATION_FAILED");
        assertError(owner.send(update(target, "X", null, badSpec, version)), 422, "CHART_SPEC_INVALID");
        assertError(owner.send(update(target, "X", null, spec(), version + 5)), 409, "VERSION_CONFLICT");
        assertError(owner.send(update(missing, "X", null, spec())), 404, "NOT_FOUND");
        assertError(otherEditor.send(update(target, "X", null, spec(), version)), 403, "FORBIDDEN");
        assertError(viewer.send(update(target, "X", null, spec(), version)), 403, "FORBIDDEN");

        assertError(owner.send(delete(placed)), 409, "RESOURCE_IN_USE");
        assertError(owner.send(delete(missing)), 404, "NOT_FOUND");
        assertError(otherEditor.send(delete(target)), 403, "FORBIDDEN");
        assertError(viewer.send(delete(target)), 403, "FORBIDDEN");

        assertThat(allCharts()).isEqualTo(chartsBefore);
        assertThat(allFieldUsage()).isEqualTo(fieldUsageBefore);
        assertThat(auditCount()).isEqualTo(rowsBefore);
    }

    /** Two deletes wait behind an uncommitted rename: one deletes and records the new name, the other finds nothing. */
    @Test
    void concurrentDeletesLeaveOneRowWithTheLastName() throws Exception {
        long target = createChart();
        int rowsBefore = auditCount();
        try (ExecutorService requests = Executors.newFixedThreadPool(2)) {
            List<Future<HttpResponse<String>>> deletes = new TransactionTemplate(transactionManager).execute(status -> {
                jdbc.sql("UPDATE chart SET name = 'Renamed', version = version + 1 WHERE id = ?").param(target).update();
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
        assertThat(jdbc.sql("SELECT target_name FROM audit_log WHERE action = 'CHART_DELETED' AND target_id = ?")
                .param(target).query(String.class).list()).containsExactly("Renamed");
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

    private static String requestId(HttpResponse<String> response) {
        return response.headers().firstValue("X-Request-Id").orElseThrow();
    }

    private static HttpRequest.BodyPublisher body(Object value) {
        return HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(value));
    }

    private HttpRequest.Builder create(String name, Map<String, Object> spec) {
        return owner.request("/api/charts").header("Content-Type", "application/json")
                .POST(body(Map.of("name", name, "spec", spec)));
    }

    private HttpRequest.Builder update(long id, String name, String description, Map<String, Object> spec) {
        return update(id, name, description, spec, 0);
    }

    private HttpRequest.Builder update(long id, String name, String description, Map<String, Object> spec,
            long version) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("name", name);
        request.put("description", description);
        request.put("spec", spec);
        request.put("version", version);
        return owner.request("/api/charts/" + id).header("Content-Type", "application/json").PUT(body(request));
    }

    private HttpRequest.Builder delete(long id) {
        return owner.request("/api/charts/" + id).DELETE();
    }

    /** A chart "Before" with {@link #DESCRIPTION}, {@link #spec()} and version 0. */
    private long createChart() throws Exception {
        return createdChart().get("id").asLong();
    }

    private JsonNode createdChart() throws Exception {
        HttpResponse<String> response = owner.send(owner.request("/api/charts")
                .header("Content-Type", "application/json")
                .POST(body(Map.of("name", "Before", "description", DESCRIPTION, "spec", spec()))));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return JSON.readTree(response.body());
    }

    private Map<String, Object> spec() {
        return spec(dataset, new BigDecimal("100.50"), FILTER_VALUE);
    }

    private static Map<String, Object> spec(Dataset dataset, BigDecimal target, String filterValue) {
        return Map.of("specVersion", 1, "chartType", "KPI", "datasetId", dataset.id(),
                "measures", List.of(Map.of("fieldId", dataset.amount(), "aggregation", "SUM")),
                "filters", List.of(Map.of("fieldId", dataset.region(), "operator", "EQ",
                        "values", List.of(filterValue))),
                "options", Map.of("target", target));
    }

    private Dataset createDataset() {
        long id = jdbc.sql("""
                INSERT INTO dataset (name, kind, datasource_id, source_schema, source_table, owner_id, created_at,
                                     updated_at)
                VALUES ('Audited', 'TABLE', ?, 'sample', 'sales_orders', ?, now(), now()) RETURNING id""")
                .params(datasourceId, ownerId).query(Long.class).single();
        return new Dataset(id, createField(id, "region", 1, "STRING", "DIMENSION", null),
                createField(id, "amount", 2, "DECIMAL", "MEASURE", "SUM"));
    }

    private long createField(long datasetId, String column, int ordinal, String dataType, String role,
            String aggregation) {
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
                VALUES (?, 'Chart audit', ?, true, ?, now(), now(), now()) RETURNING id""")
                .params("chaudit" + SEQUENCE.incrementAndGet(), role, passwords.encode(PASSWORD))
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

    private List<Map<String, Object>> allCharts() {
        return jdbc.sql("SELECT id, row_to_json(c)::text AS chart FROM chart c ORDER BY id").query().listOfRows();
    }

    private List<Map<String, Object>> allFieldUsage() {
        return jdbc.sql("SELECT * FROM chart_field_usage ORDER BY chart_id, field_id").query().listOfRows();
    }

    private int auditCount() {
        return jdbc.sql("SELECT count(*) FROM audit_log").query(Integer.class).single();
    }
}
