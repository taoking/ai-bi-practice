package org.aibi.report;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.TestcontainersConfig;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.support.ApiClient;
import org.aibi.support.SamplePg;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What a report uses cannot be deleted (PRD US-72, 数据模型 §6): the answer lists the reports, from the providers in
 * {@code report.references}. A report saved at the same moment stops the delete too, by the foreign keys of V11 where
 * the check cannot see it: the same code without a list (架构 §2.5.4). The names of reports the current user may not see
 * are not hidden yet (CR-008 R-13, Sprint 2).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfig.class)
class ReportReferencesIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String REPORT_NAME = "t530 report";
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String SQL = "SELECT region_code, region_name FROM \"sample\".\"regions\"";

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    CredentialCipher cipher;

    @Autowired
    PlatformTransactionManager transactionManager;

    private ApiClient admin;
    private long owner;
    private long datasource;
    private JsonNode dataset;
    private long datasetId;
    private long report;

    /** A report of an EDITOR on an SQL dataset of the administrator; it uses {@code region_name} only. */
    @BeforeEach
    void setUp() throws Exception {
        admin = new ApiClient(port).withCsrf();
        assertThat(send("POST", "/api/auth/login", Map.of("username", TestcontainersConfig.ADMIN_USERNAME, "password",
                TestcontainersConfig.ADMIN_PASSWORD)).statusCode()).isEqualTo(200);
        admin.withCsrf();
        String name = "t530-" + SEQUENCE.incrementAndGet();
        owner = created("/api/users", Map.of("username", name, "displayName", "Report owner", "role", "EDITOR",
                "password", "Pass12345")).get("id").asLong();
        datasource = jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                SELECT ?, 'POSTGRESQL', ?, ?, ?, ?, ?, 'UTC', 'READ_ONLY', now(), id, now(), now()
                  FROM app_user WHERE username = ?
                RETURNING id""")
                .params(name, SamplePg.host(), SamplePg.port(), SamplePg.DATABASE, SamplePg.READER,
                        cipher.encrypt(SamplePg.READER_PASSWORD), TestcontainersConfig.ADMIN_USERNAME)
                .query(Long.class).single();
        dataset = created("/api/datasets/sql", Map.of("name", name, "datasourceId", datasource, "sql", SQL));
        datasetId = dataset.get("id").asLong();
        report = insertReport();
        use(report);
    }

    @AfterEach
    void cleanUp() {
        jdbc.sql("DELETE FROM report WHERE owner_id = ?").param(owner).update();
        jdbc.sql("DELETE FROM dataset WHERE id = ?").param(datasetId).update();
        jdbc.sql("DELETE FROM datasource WHERE id = ?").param(datasource).update();
        jdbc.sql("DELETE FROM app_user WHERE id = ?").param(owner).update();
    }

    // ---- the list ------------------------------------------------------------------------------

    @Test
    void deletingTheDatasetListsTheReport() throws Exception {
        String path = "/api/datasets/" + datasetId;

        JsonNode error = refused(send("DELETE", path, null), 409, "RESOURCE_IN_USE");

        assertThat(error.get("message").asString()).isEqualTo("该数据集正在被图表、仪表盘筛选器或报表引用，不能删除");
        assertListsTheReport(error);
        assertThat(count("dataset", datasetId)).isOne();

        assertThat(send("DELETE", "/api/reports/" + report, null).statusCode()).isEqualTo(204);
        assertThat(send("DELETE", path, null).statusCode()).isEqualTo(204);
    }

    @Test
    void droppingAFieldListsTheReportAndSavesNothing() throws Exception {
        String path = "/api/datasets/" + datasetId;

        JsonNode error = refused(dropRegionName(), 422, "DATASET_FIELD_IN_USE");

        assertThat(error.at("/details/fields")).hasSize(1);
        assertThat(error.at("/details/fields/0/fieldId")).isEqualTo(dataset.at("/fields/1/id"));
        assertListsTheReport(error);
        JsonNode stored = JSON.readTree(send("GET", path, null).body());
        assertThat(stored.get("version")).isEqualTo(dataset.get("version"));
        assertThat(stored.get("fields")).isEqualTo(dataset.get("fields"));

        // The other field is not used by the report.
        HttpResponse<String> unused = send("PUT", path + "/sql",
                Map.of("sql", "SELECT region_name FROM \"sample\".\"regions\"", "version", 0));
        assertThat(unused.statusCode()).as(unused.body()).isEqualTo(200);
    }

    @Test
    void deletingTheOwnerListsTheReport() throws Exception {
        assertListsTheReport(refused(send("DELETE", "/api/users/" + owner, null), 409, "RESOURCE_IN_USE"));
        assertThat(count("app_user", owner)).isOne();

        assertThat(send("DELETE", "/api/reports/" + report, null).statusCode()).isEqualTo(204);
        assertThat(send("DELETE", "/api/users/" + owner, null).statusCode()).isEqualTo(204);
    }

    /** The first 50 by ID and the exact number; a report using both dropped fields counts once. */
    @Test
    void moreThanFiftyReportsAreCountedOnceEach() throws Exception {
        List<Long> ids = new ArrayList<>(List.of(report));
        for (int i = 0; i < 54; i++) {
            long id = insertReport();
            use(id);
            jdbc.sql("INSERT INTO report_field_usage (report_id, dataset_id, field_id) VALUES (?, ?, ?)")
                    .params(id, datasetId, dataset.at("/fields/0/id").asLong()).update();
            ids.add(id);
        }

        for (HttpResponse<String> response : List.of(send("DELETE", "/api/datasets/" + datasetId, null),
                send("DELETE", "/api/users/" + owner, null),
                send("PUT", "/api/datasets/" + datasetId + "/sql",
                        Map.of("sql", "SELECT country FROM (SELECT 1 AS country) t", "version", 0)))) {
            JsonNode details = JSON.readTree(response.body()).get("details");
            assertThat(details).as(response.body()).isNotNull();
            assertThat(details.get("total").asLong()).isEqualTo(55);
            assertThat(details.get("references").valueStream().map(ref -> ref.get("id").asLong()))
                    .containsExactlyElementsOf(ids.subList(0, 50));
        }
    }

    // ---- at the same time ------------------------------------------------------------------------

    /** This one locks the dataset before the check, so it sees the report after waiting. */
    @Test
    void aReportSavedWhileTheDatasetIsDeletedIsListed() throws Exception {
        assertListsTheReport(refused(whileAReportIsSaved(() -> send("DELETE", "/api/datasets/" + datasetId, null)), 409,
                "RESOURCE_IN_USE"));
        assertThat(count("dataset", datasetId)).isOne();
    }

    @Test
    void aReportSavedWhileTheFieldIsDroppedStopsIt() throws Exception {
        JsonNode error = assertNoList(whileAReportIsSaved(this::dropRegionName), 422, "DATASET_FIELD_IN_USE");

        assertThat(error.at("/details/fields/0/fieldId")).isEqualTo(dataset.at("/fields/1/id"));
        assertThat(JSON.readTree(send("GET", "/api/datasets/" + datasetId, null).body()).get("version"))
                .isEqualTo(dataset.get("version"));
    }

    @Test
    void aReportSavedWhileTheOwnerIsDeletedStopsIt() throws Exception {
        assertNoList(whileAReportIsSaved(() -> send("DELETE", "/api/users/" + owner, null)), 409, "RESOURCE_IN_USE");
        assertThat(count("app_user", owner)).isOne();
    }

    /**
     * Sends the request while the only report is in a transaction that is not committed: the check does not see it, the
     * delete waits for its row locks and fails once it is.
     */
    private HttpResponse<String> whileAReportIsSaved(Callable<HttpResponse<String>> request) throws Exception {
        jdbc.sql("DELETE FROM report WHERE id = ?").param(report).update();
        try (ExecutorService requests = Executors.newSingleThreadExecutor()) {
            return new TransactionTemplate(transactionManager).execute(status -> {
                report = insertReport();
                use(report);
                Future<HttpResponse<String>> sent = requests.submit(request);
                awaitLockWaiter();
                return sent;
            }).get(30, TimeUnit.SECONDS);
        }
    }

    // ---- helpers -------------------------------------------------------------------------------

    private long count(String table, long id) {
        return jdbc.sql("SELECT count(*) FROM " + table + " WHERE id = ?").param(id).query(Long.class).single();
    }

    private long insertReport() {
        return jdbc.sql("""
                INSERT INTO report (name, visibility, template_version, template, owner_id, created_at, updated_at)
                VALUES (?, 'UNPUBLISHED', 1, '{}', ?, now(), now()) RETURNING id""")
                .params(REPORT_NAME, owner).query(Long.class).single();
    }

    private void use(long id) {
        jdbc.sql("INSERT INTO report_dataset (report_id, dataset_id) VALUES (?, ?)").params(id, datasetId).update();
        jdbc.sql("INSERT INTO report_field_usage (report_id, dataset_id, field_id) VALUES (?, ?, ?)")
                .params(id, datasetId, dataset.at("/fields/1/id").asLong()).update();
    }

    private HttpResponse<String> dropRegionName() throws Exception {
        return send("PUT", "/api/datasets/" + datasetId + "/sql",
                Map.of("sql", "SELECT region_code FROM \"sample\".\"regions\"", "version", 0));
    }

    private void awaitLockWaiter() {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(20));
        while (jdbc.sql("""
                SELECT count(*) FROM pg_stat_activity
                 WHERE datname = current_database() AND wait_event_type = 'Lock'""")
                .query(Integer.class).single() == 0) {
            assertThat(Instant.now()).as("the delete waits for the report").isBefore(deadline);
            Thread.onSpinWait();
        }
    }

    private void assertListsTheReport(JsonNode error) {
        assertThat(error.at("/details/total").asLong()).isOne();
        assertThat(error.at("/details/references")).hasSize(1);
        assertThat(error.at("/details/references/0")).isEqualTo(JSON.valueToTree(Map.of("type", "REPORT", "id",
                (int) report, "name", REPORT_NAME, "ownerId", (int) owner, "ownerName", "Report owner",
                "accessible", true)));
    }

    private static JsonNode assertNoList(HttpResponse<String> response, int status, String code) {
        JsonNode error = refused(response, status, code);
        assertThat(error.at("/details/total").asLong()).as(response.body()).isZero();
        assertThat(error.at("/details/references").isEmpty()).as(response.body()).isTrue();
        return error;
    }

    private static JsonNode refused(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        JsonNode error = JSON.readTree(response.body());
        assertThat(error.get("code").asString()).isEqualTo(code);
        return error;
    }

    private JsonNode created(String path, Map<String, ?> body) throws Exception {
        HttpResponse<String> response = send("POST", path, body);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return JSON.readTree(response.body());
    }

    private HttpResponse<String> send(String method, String path, Map<String, ?> body) throws Exception {
        return admin.send(admin.request(path).header("Content-Type", "application/json").method(method,
                body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))));
    }
}
