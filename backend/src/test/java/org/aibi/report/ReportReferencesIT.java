package org.aibi.report;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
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
import org.aibi.common.reference.ReferenceRegistry;
import org.aibi.common.reference.ReferencedType;
import org.aibi.common.reference.References;
import org.aibi.common.reference.ResourceRef;
import org.aibi.common.reference.ResourceType;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What a report uses cannot be deleted (PRD US-72, 数据模型 §6): the answer lists the reports, from the providers in
 * {@code report.references}. A report saved at the same moment stops the delete too, by the foreign keys of V11 where
 * the check cannot see it: the same code without a list (架构 §2.5.4). Reports invisible to the viewer are masked as
 * {@value ReportAccess#MASKED_NAME} with {@code accessible = false} (CR-008 R-12, 按人可见范围设计 §6.4 & Q5).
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

    @Autowired
    ReferenceRegistry referenceRegistry;

    private ApiClient admin;
    private long owner;
    private long otherEditor;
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
        otherEditor = created("/api/users", Map.of("username", name + "-other", "displayName", "Dataset owner",
                "role", "EDITOR", "password", "Pass12345")).get("id").asLong();
        datasource = jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, access_mode, owner_id, created_at,
                                        updated_at)
                SELECT ?, 'POSTGRESQL', ?, ?, ?, ?, ?, 'UTC', 'READ_ONLY', now(), 'ALL_EDITORS', id, now(), now()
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
        jdbc.sql("DELETE FROM report WHERE owner_id IN (?, ?)").params(owner, otherEditor).update();
        jdbc.sql("DELETE FROM dataset WHERE id = ?").param(datasetId).update();
        jdbc.sql("DELETE FROM datasource WHERE id = ?").param(datasource).update();
        jdbc.sql("DELETE FROM app_user WHERE id IN (?, ?)").params(owner, otherEditor).update();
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

    // ---- masking invisible reports (CR-008 R-12, 按人可见范围设计 §6.4 & Q5) -------------------------

    /**
     * Over real HTTP {@code DELETE /api/datasets/{id}}: an EDITOR deleting their own dataset sees invisible reports
     * masked as {@code （无权查看的报表）} with {@code accessible = false} (never exposing the real name or unpublished
     * status), while published reports and their own unpublished reports keep real names with {@code accessible = true}.
     */
    @Test
    void deletingDatasetOverHttpMasksOnlyInvisibleReportsForNonOwnerEditor() throws Exception {
        // Hand the dataset to otherEditor so otherEditor can call DELETE /api/datasets/{id}.
        jdbc.sql("UPDATE dataset SET owner_id = ? WHERE id = ?").params(otherEditor, datasetId).update();
        long publishedByOwner = insertReport("Secret-Free Published", "ALL_USERS", owner);
        use(publishedByOwner);
        long ownDraft = insertReport("My Own Draft", "UNPUBLISHED", otherEditor);
        use(ownDraft);

        ApiClient datasetOwner = login(otherEditor);
        JsonNode error = refused(sendAs(datasetOwner, "DELETE", "/api/datasets/" + datasetId, null),
                409, "RESOURCE_IN_USE");
        assertThat(error.at("/details/total").asLong()).isEqualTo(3);
        assertThat(error.at("/details/references")).hasSize(3);
        assertThat(error.toString()).doesNotContain(REPORT_NAME, "未发布");
        assertThat(error.at("/details/references/0")).isEqualTo(JSON.valueToTree(Map.of(
                "type", "REPORT", "id", (int) report, "name", "（无权查看的报表）",
                "ownerId", (int) owner, "ownerName", "Report owner", "accessible", false)));
        assertThat(error.at("/details/references/1")).isEqualTo(JSON.valueToTree(Map.of(
                "type", "REPORT", "id", (int) publishedByOwner, "name", "Secret-Free Published",
                "ownerId", (int) owner, "ownerName", "Report owner", "accessible", true)));
        assertThat(error.at("/details/references/2")).isEqualTo(JSON.valueToTree(Map.of(
                "type", "REPORT", "id", (int) ownDraft, "name", "My Own Draft",
                "ownerId", (int) otherEditor, "ownerName", "Dataset owner", "accessible", true)));

        // Publishing the invisible report via POST /publish immediately reveals its name with accessible = true.
        assertThat(send("POST", "/api/reports/" + report + "/publish", Map.of("version", 0)).statusCode())
                .isEqualTo(200);
        JsonNode afterPublish = refused(sendAs(datasetOwner, "DELETE", "/api/datasets/" + datasetId, null),
                409, "RESOURCE_IN_USE");
        assertThat(afterPublish.at("/details/references/0")).isEqualTo(JSON.valueToTree(Map.of(
                "type", "REPORT", "id", (int) report, "name", REPORT_NAME,
                "ownerId", (int) owner, "ownerName", "Report owner", "accessible", true)));

        // Unpublishing via POST /unpublish masks it again.
        assertThat(send("POST", "/api/reports/" + report + "/unpublish", Map.of("version", 1)).statusCode())
                .isEqualTo(200);
        JsonNode afterUnpublish = refused(sendAs(datasetOwner, "DELETE", "/api/datasets/" + datasetId, null),
                409, "RESOURCE_IN_USE");
        assertThat(afterUnpublish.at("/details/references/0/name").asString()).isEqualTo("（无权查看的报表）");
        assertThat(afterUnpublish.at("/details/references/0/accessible").asBoolean()).isFalse();

        // ADMIN always sees every report's real name with accessible = true.
        JsonNode adminError = refused(send("DELETE", "/api/datasets/" + datasetId, null), 409, "RESOURCE_IN_USE");
        assertThat(adminError.at("/details/references").valueStream()).allSatisfy(ref -> {
            assertThat(ref.get("accessible").asBoolean()).isTrue();
            assertThat(ref.get("name").asString()).isNotEqualTo("（无权查看的报表）");
        });
    }

    /**
     * All three report reference providers ({@code DatasetRefsFromReports}, {@code FieldRefsFromReports},
     * {@code UserRefsFromReports}) consistently mask via {@link ReportAccess#canSee}, including for a downgraded VIEWER
     * owner, and preserve ID ordering and the 50-item quota without reordering by accessibility.
     */
    @Test
    void allThreeProvidersMaskInvisibleReportsConsistentlyAcrossRolesAndKeepQuotaOrder() {
        long publishedReport = insertReport("Published Report", "ALL_USERS", owner);
        use(publishedReport);
        long fieldId = dataset.at("/fields/1/id").asLong();

        CurrentUser adminViewer = new CurrentUser(999L, Role.ADMIN);
        CurrentUser ownerEditor = new CurrentUser(owner, Role.EDITOR);
        CurrentUser otherEditorViewer = new CurrentUser(otherEditor, Role.EDITOR);
        CurrentUser viewerUser = new CurrentUser(888L, Role.VIEWER);
        CurrentUser downgradedOwnerViewer = new CurrentUser(owner, Role.VIEWER);

        Map<ReferencedType, Long> targets = Map.of(
                ReferencedType.DATASET, datasetId,
                ReferencedType.DATASET_FIELD, fieldId,
                ReferencedType.USER, owner);

        for (Map.Entry<ReferencedType, Long> target : targets.entrySet()) {
            // ADMIN and owner EDITOR see both reports unmasked.
            for (CurrentUser canSeeBoth : List.of(adminViewer, ownerEditor)) {
                References refs = referenceRegistry.find(target.getKey(), target.getValue(), canSeeBoth);
                assertThat(refs.total()).isEqualTo(2);
                assertThat(refs.references()).containsExactly(
                        new ResourceRef(ResourceType.REPORT, report, REPORT_NAME, owner, "Report owner", true),
                        new ResourceRef(ResourceType.REPORT, publishedReport, "Published Report", owner,
                                "Report owner", true));
            }
            // Non-owner EDITOR, VIEWER, and downgraded owner VIEWER see unpublished masked, published visible.
            for (CurrentUser maskedViewer : List.of(otherEditorViewer, viewerUser, downgradedOwnerViewer)) {
                References refs = referenceRegistry.find(target.getKey(), target.getValue(), maskedViewer);
                assertThat(refs.total()).isEqualTo(2);
                assertThat(refs.references()).containsExactly(
                        new ResourceRef(ResourceType.REPORT, report, "（无权查看的报表）", owner, "Report owner", false),
                        new ResourceRef(ResourceType.REPORT, publishedReport, "Published Report", owner,
                                "Report owner", true));
            }
        }

        // > 50 reports: invisible reports still count in total and occupy their ID-sorted slots (no reordering).
        List<Long> allIds = new ArrayList<>(List.of(report, publishedReport));
        for (int i = 0; i < 53; i++) {
            String vis = i % 2 == 0 ? "UNPUBLISHED" : "ALL_USERS";
            long id = insertReport("Report-" + i, vis, owner);
            use(id);
            allIds.add(id);
        }
        for (Map.Entry<ReferencedType, Long> target : targets.entrySet()) {
            References refs = referenceRegistry.find(target.getKey(), target.getValue(), otherEditorViewer);
            assertThat(refs.total()).isEqualTo(55);
            assertThat(refs.references()).extracting(ResourceRef::id).containsExactlyElementsOf(allIds.subList(0, 50));
            assertThat(refs.references().get(0).accessible()).isFalse();
            assertThat(refs.references().get(0).name()).isEqualTo("（无权查看的报表）");
            assertThat(refs.references().get(1).accessible()).isTrue();
            assertThat(refs.references().get(1).name()).isEqualTo("Published Report");
        }
    }

    /**
     * Reports for specific users, in all three lists: the name for whoever sees the report by the shared cases, the
     * masked one for everybody else, whatever else is on the list.
     */
    @ParameterizedTest
    @EnumSource(Role.class)
    void allThreeProvidersFollowTheVisibilityList(Role role) {
        jdbc.sql("DELETE FROM report WHERE id = ?").param(report).update();
        long readerId = otherEditor;
        CurrentUser reader = new CurrentUser(readerId, role);
        Map<Long, VisibilityCase> reports = new LinkedHashMap<>();
        for (VisibilityCase c : VisibilityCase.of(role)) {
            long id = insertReport(REPORT_NAME, c.visibility().name(), c.owner() ? readerId : owner);
            use(id);
            insertVisibleUser(id, owner);
            if (c.onList()) {
                insertVisibleUser(id, readerId);
            }
            reports.put(id, c);
        }

        for (Map.Entry<ReferencedType, Long> target : Map.of(ReferencedType.DATASET, datasetId,
                ReferencedType.DATASET_FIELD, dataset.at("/fields/1/id").asLong(),
                ReferencedType.USER, owner).entrySet()) {
            List<ResourceRef> expected = new ArrayList<>();
            reports.forEach((id, c) -> {
                // The third list has the reports of one user only.
                if (target.getKey() != ReferencedType.USER || !c.owner()) {
                    expected.add(new ResourceRef(ResourceType.REPORT, id, c.visible() ? REPORT_NAME : "（无权查看的报表）",
                            c.owner() ? readerId : owner, c.owner() ? "Dataset owner" : "Report owner", c.visible()));
                }
            });

            References refs = referenceRegistry.find(target.getKey(), target.getValue(), reader);

            assertThat(refs.references()).as("%s", target.getKey()).containsExactlyElementsOf(expected);
            assertThat(refs.total()).isEqualTo(expected.size());
        }
    }

    /** Over HTTP, for whoever may delete the dataset but not see the report; saved over the API. */
    @Test
    void theNameAppearsOnceTheDatasetOwnerIsOnTheList() throws Exception {
        jdbc.sql("UPDATE dataset SET owner_id = ? WHERE id = ?").params(otherEditor, datasetId).update();
        ApiClient datasetOwner = login(otherEditor);
        String path = "/api/reports/" + report + "/visibility";
        int version = 0;
        for (List<Long> userIds : List.of(List.<Long>of(), List.of(otherEditor), List.<Long>of())) {
            assertThat(send("PUT", path, Map.of("visibility", "SPECIFIC_USERS", "userIds", userIds, "version",
                    version++)).statusCode()).isEqualTo(200);

            JsonNode error = refused(sendAs(datasetOwner, "DELETE", "/api/datasets/" + datasetId, null), 409,
                    "RESOURCE_IN_USE");

            boolean visible = !userIds.isEmpty();
            assertThat(error.at("/details/total").asLong()).isOne();
            assertThat(error.at("/details/references/0")).isEqualTo(JSON.valueToTree(Map.of("type", "REPORT", "id",
                    (int) report, "name", visible ? REPORT_NAME : "（无权查看的报表）", "ownerId", (int) owner, "ownerName",
                    "Report owner", "accessible", visible)));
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
        return insertReport(REPORT_NAME, "UNPUBLISHED", owner);
    }

    private long insertReport(String name, String visibility, long reportOwner) {
        return jdbc.sql("""
                INSERT INTO report (name, visibility, template_version, template, owner_id, created_at, updated_at)
                VALUES (?, ?, 1, '{}', ?, now(), now()) RETURNING id""")
                .params(name, visibility, reportOwner).query(Long.class).single();
    }

    private void insertVisibleUser(long id, long userId) {
        jdbc.sql("INSERT INTO report_visibility_user VALUES (?, ?, ?, 'admin', now())").params(id, userId, owner)
                .update();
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
        return sendAs(admin, method, path, body);
    }

    private HttpResponse<String> sendAs(ApiClient client, String method, String path, Map<String, ?> body)
            throws Exception {
        return client.send(client.request(path).header("Content-Type", "application/json").method(method,
                body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))));
    }

    private ApiClient login(long userId) throws Exception {
        String username = jdbc.sql("SELECT username FROM app_user WHERE id = ?").param(userId)
                .query(String.class).single();
        ApiClient client = new ApiClient(port).withCsrf();
        int n = SEQUENCE.incrementAndGet();
        HttpResponse<String> resp = client.send(client.request("/api/auth/login")
                .header("Content-Type", "application/json")
                .header("X-Forwarded-For", "198.54." + n / 250 + "." + (n % 250 + 1))
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(
                        Map.of("username", username, "password", "Pass12345")))));
        assertThat(resp.statusCode()).as(resp.body()).isEqualTo(200);
        return client.withCsrf();
    }

    /**
     * CR-008 §7.2: a dataset and field referenced ONLY by a report parameter's {@code optionSource} block deleting the
     * dataset (409) and dropping the SQL dataset field (422), and mask the unpublished report's name for other editors.
     */
    @Test
    void parameterOptionSourceDatasetAndFieldBlockDeleteAndDropWithMasking() throws Exception {
        // Delete the pre-created report so only our optionSource-only report references datasetId / region_code.
        assertThat(send("DELETE", "/api/reports/" + report, null).statusCode()).isEqualTo(204);

        long regionCodeFieldId = dataset.at("/fields/0/id").asLong();
        String secretName = "t530-param-only-" + SEQUENCE.incrementAndGet();
        Map<String, Object> tpl = Map.of(
                "templateVersion", 1, "rowCount", 1, "columnCount", 1,
                "parameters", List.of(Map.of(
                        "id", "p-code", "name", "区域码", "type", "SINGLE_SELECT",
                        "optionSource", Map.of("datasetId", datasetId, "fieldId", regionCodeFieldId))),
                "sources", List.of(), "cells", List.of());
        long paramReportId = created("/api/reports", Map.of("name", secretName, "template", tpl)).get("id").asLong();
        jdbc.sql("UPDATE report SET owner_id = ? WHERE id = ?").params(owner, paramReportId).update();
        // Hand the dataset to otherEditor so they can attempt DELETE and observe masking.
        jdbc.sql("UPDATE dataset SET owner_id = ? WHERE id = ?").params(otherEditor, datasetId).update();

        // 1. Admin sees real name on 409 DELETE dataset and 422 drop SQL field.
        JsonNode delAdmin = refused(send("DELETE", "/api/datasets/" + datasetId, null), 409, "RESOURCE_IN_USE");
        assertThat(delAdmin.at("/details/references/0/id").asLong()).isEqualTo(paramReportId);
        assertThat(delAdmin.at("/details/references/0/name").asString()).isEqualTo(secretName);
        assertThat(delAdmin.at("/details/references/0/accessible").asBoolean()).isTrue();

        JsonNode dropAdmin = refused(send("PUT", "/api/datasets/" + datasetId + "/sql",
                Map.of("sql", "SELECT region_name FROM \"sample\".\"regions\"", "version", 0)),
                422, "DATASET_FIELD_IN_USE");
        assertThat(dropAdmin.at("/details/fields/0/fieldId").asLong()).isEqualTo(regionCodeFieldId);
        assertThat(dropAdmin.at("/details/references/0/id").asLong()).isEqualTo(paramReportId);

        // 2. Other editor cannot see the unpublished report -> masked name & accessible = false.
        ApiClient otherClient = login(otherEditor);
        JsonNode delOther = refused(sendAs(otherClient, "DELETE", "/api/datasets/" + datasetId, null),
                409, "RESOURCE_IN_USE");
        assertThat(delOther.at("/details/references/0/id").asLong()).isEqualTo(paramReportId);
        assertThat(delOther.at("/details/references/0/name").asString()).isEqualTo(ReportAccess.MASKED_NAME);
        assertThat(delOther.at("/details/references/0/accessible").asBoolean()).isFalse();
        assertThat(delOther.toString()).doesNotContain(secretName);
    }
}
