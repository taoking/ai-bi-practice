package org.aibi.dataset;

import static org.aibi.support.PublicSamples.publicChart;
import static org.aibi.support.PublicSamples.publicDashboard;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.TestcontainersConfig;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.reference.ResourceRef;
import org.aibi.common.reference.ResourceType;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.aibi.datasource.metadata.MetadataSyncService;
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

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end integration tests for 409 ({@code RESOURCE_IN_USE}) and 422 ({@code DATASET_FIELD_IN_USE}) reference
 * masking in {@code org.aibi.dataset} (CR-008 R-13, #559, 按人可见范围设计 §6.4 &amp; Q5).
 *
 * <p>Covers table dataset deletion, SQL dataset deletion, and SQL dataset field removal across non-owner EDITOR,
 * report owner EDITOR, and ADMIN viewers, including mixed referrers (chart, dashboard filter, published report,
 * own unpublished report, and other users' unpublished report). Over HTTP only an ADMIN changes the SQL of a dataset and
 * sees everything, so what the 422 hides is checked at the service.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfig.class)
class DatasetReferenceMaskingIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String PREFIX = "t559-";
    private static final String PASSWORD = "Pass-word-1";
    private static final String MASKED_REPORT_NAME = "（无权查看的报表）";

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    CredentialCipher cipher;

    @Autowired
    MetadataSyncService sync;

    @Autowired
    SqlDatasetService sqlDatasetService;

    private ApiClient admin;
    private long adminId;
    private long datasourceId;
    private long editorAId;
    private long editorBId;
    private ApiClient editorA;
    private ApiClient editorB;

    @BeforeEach
    void setUp() throws Exception {
        admin = login(TestcontainersConfig.ADMIN_USERNAME, TestcontainersConfig.ADMIN_PASSWORD);
        adminId = jdbc.sql("SELECT id FROM app_user WHERE username = ?")
                .param(TestcontainersConfig.ADMIN_USERNAME).query(Long.class).single();

        editorAId = createEditor("编辑者甲");
        editorBId = createEditor("编辑者乙");
        editorA = loginAs(editorAId);
        editorB = loginAs(editorBId);

        datasourceId = insertOpenPgDatasource();
        sync.sync(datasourceId);
    }

    @AfterEach
    void cleanUp() {
        jdbc.sql("DELETE FROM dashboard WHERE name LIKE ?").param(PREFIX + "%").update();
        jdbc.sql("DELETE FROM chart WHERE name LIKE ?").param(PREFIX + "%").update();
        jdbc.sql("DELETE FROM report WHERE name LIKE ?").param(PREFIX + "%").update();
        jdbc.sql("DELETE FROM dataset WHERE name LIKE ?").param(PREFIX + "%").update();
        jdbc.sql("DELETE FROM datasource WHERE id = ?").param(datasourceId).update();
        jdbc.sql("DELETE FROM app_user WHERE id IN (?, ?)").params(editorAId, editorBId).update();
    }

    // ---- 409 RESOURCE_IN_USE: table dataset deletion over HTTP ----------------------------------

    @Test
    void deleteTableDataset409MasksOnlyOthersUnpublishedReportsOverHttp() throws Exception {
        JsonNode dataset = createTableDataset(editorA, unique("表数据集-甲"), "sample", "sales_orders");
        long datasetId = dataset.get("id").asLong();
        Map<String, Long> fields = fieldIdsByColumn(dataset);
        long regionId = fields.get("region");
        long amountId = fields.get("amount");

        String chartName = unique("可见图表-C1");
        long chartId = createPublicChart(editorB, chartName, datasetId, regionId, amountId);

        String dashboardName = unique("筛选仪表盘-D1");
        long dashboardId = createPublicDashboardWithFilter(editorB, dashboardName, datasetId, regionId);

        String secretReportB = unique("绝密未发布月报-R1");
        long reportBUnpublished = createReport(editorB, secretReportB, datasetId, regionId, amountId);

        String publishedReportB = unique("公开销售月报-R2");
        long reportBPublished = createReport(editorB, publishedReportB, datasetId, regionId, null);
        publishReport(editorB, reportBPublished, 0L);

        String draftReportA = unique("甲的草稿报表-R3");
        long reportAOwnDraft = createReport(editorA, draftReportA, datasetId, regionId, null);

        // 0. Another EDITOR who does not own the dataset is refused with 403 FORBIDDEN before listing references
        HttpResponse<String> nonDatasetOwnerResp = editorB.send(request("/api/datasets/" + datasetId).DELETE());
        assertError(nonDatasetOwnerResp, 403, "FORBIDDEN");
        assertThat(nonDatasetOwnerResp.body()).doesNotContain(draftReportA, secretReportB);

        // 1. Non-report-owner EDITOR (editorA) deletes their own table dataset -> 409 with mixed referrers
        HttpResponse<String> editorResp = editorA.send(request("/api/datasets/" + datasetId).DELETE());
        JsonNode editorErr = assertError(editorResp, 409, "RESOURCE_IN_USE");
        assertThat(editorResp.body()).doesNotContain(secretReportB, "未发布");
        assertThat(editorErr.at("/details/total").asLong()).isEqualTo(5L);
        assertThat(editorErr.at("/details/references")).hasSize(5);
        assertThat(editorErr.at("/details/references/0")).isEqualTo(
                refJson("CHART", chartId, chartName, editorBId, "编辑者乙", true));
        assertThat(editorErr.at("/details/references/1")).isEqualTo(
                refJson("DASHBOARD", dashboardId, dashboardName, editorBId, "编辑者乙", true));
        assertThat(editorErr.at("/details/references/2")).isEqualTo(
                refJson("REPORT", reportBUnpublished, MASKED_REPORT_NAME, editorBId, "编辑者乙", false));
        assertThat(editorErr.at("/details/references/3")).isEqualTo(
                refJson("REPORT", reportBPublished, publishedReportB, editorBId, "编辑者乙", true));
        assertThat(editorErr.at("/details/references/4")).isEqualTo(
                refJson("REPORT", reportAOwnDraft, draftReportA, editorAId, "编辑者甲", true));
        assertThat(datasetExists(datasetId)).isTrue();

        // 2. ADMIN deletes the same dataset -> every report (including unpublished ones) is unmasked & accessible
        JsonNode adminErr = assertError(admin.send(request("/api/datasets/" + datasetId).DELETE()),
                409, "RESOURCE_IN_USE");
        assertThat(adminErr.at("/details/total").asLong()).isEqualTo(5L);
        assertThat(adminErr.at("/details/references")).hasSize(5);
        assertThat(adminErr.at("/details/references/0")).isEqualTo(
                refJson("CHART", chartId, chartName, editorBId, "编辑者乙", true));
        assertThat(adminErr.at("/details/references/1")).isEqualTo(
                refJson("DASHBOARD", dashboardId, dashboardName, editorBId, "编辑者乙", true));
        assertThat(adminErr.at("/details/references/2")).isEqualTo(
                refJson("REPORT", reportBUnpublished, secretReportB, editorBId, "编辑者乙", true));
        assertThat(adminErr.at("/details/references/3")).isEqualTo(
                refJson("REPORT", reportBPublished, publishedReportB, editorBId, "编辑者乙", true));
        assertThat(adminErr.at("/details/references/4")).isEqualTo(
                refJson("REPORT", reportAOwnDraft, draftReportA, editorAId, "编辑者甲", true));

        // 3. Publishing reportBUnpublished immediately unmasks it for editorA; unpublishing masks it again
        publishReport(editorB, reportBUnpublished, 0L);
        JsonNode afterPublish = assertError(editorA.send(request("/api/datasets/" + datasetId).DELETE()),
                409, "RESOURCE_IN_USE");
        assertThat(afterPublish.at("/details/references/2")).isEqualTo(
                refJson("REPORT", reportBUnpublished, secretReportB, editorBId, "编辑者乙", true));

        unpublishReport(editorB, reportBUnpublished, 1L);
        HttpResponse<String> afterUnpublishResp = editorA.send(request("/api/datasets/" + datasetId).DELETE());
        JsonNode afterUnpublish = assertError(afterUnpublishResp, 409, "RESOURCE_IN_USE");
        assertThat(afterUnpublishResp.body()).doesNotContain(secretReportB);
        assertThat(afterUnpublish.at("/details/references/2")).isEqualTo(
                refJson("REPORT", reportBUnpublished, MASKED_REPORT_NAME, editorBId, "编辑者乙", false));

        // 4. Report owner (editorB) deleting their own dataset sees their unpublished report unmasked,
        //    while another editor's unpublished report on the same dataset is masked
        JsonNode datasetB = createTableDataset(editorB, unique("表数据集-乙"), "sample", "regions");
        long datasetBId = datasetB.get("id").asLong();
        long regionNameId = fieldIdsByColumn(datasetB).get("region_name");

        String ownDraftBName = unique("乙的自有草稿");
        long ownDraftB = createReport(editorB, ownDraftBName, datasetBId, regionNameId, null);
        String otherDraftAName = unique("甲的秘密草稿");
        long otherDraftA = createReport(editorA, otherDraftAName, datasetBId, regionNameId, null);

        HttpResponse<String> ownerResp = editorB.send(request("/api/datasets/" + datasetBId).DELETE());
        JsonNode ownerErr = assertError(ownerResp, 409, "RESOURCE_IN_USE");
        assertThat(ownerResp.body()).doesNotContain(otherDraftAName);
        assertThat(ownerErr.at("/details/total").asLong()).isEqualTo(2L);
        assertThat(ownerErr.at("/details/references/0")).isEqualTo(
                refJson("REPORT", ownDraftB, ownDraftBName, editorBId, "编辑者乙", true));
        assertThat(ownerErr.at("/details/references/1")).isEqualTo(
                refJson("REPORT", otherDraftA, MASKED_REPORT_NAME, editorAId, "编辑者甲", false));

        JsonNode adminOnDatasetB = assertError(admin.send(request("/api/datasets/" + datasetBId).DELETE()),
                409, "RESOURCE_IN_USE");
        assertThat(adminOnDatasetB.at("/details/total").asLong()).isEqualTo(2L);
        assertThat(adminOnDatasetB.at("/details/references/0")).isEqualTo(
                refJson("REPORT", ownDraftB, ownDraftBName, editorBId, "编辑者乙", true));
        assertThat(adminOnDatasetB.at("/details/references/1")).isEqualTo(
                refJson("REPORT", otherDraftA, otherDraftAName, editorAId, "编辑者甲", true));
    }

    // ---- 409 RESOURCE_IN_USE: SQL dataset deletion over HTTP ------------------------------------

    @Test
    void deleteSqlDataset409MasksInvisibleReportsOverHttp() throws Exception {
        JsonNode sqlDataset = createSqlDataset(unique("SQL数据集-删除"),
                "SELECT region, amount FROM \"sample\".\"sales_orders\"");
        long datasetId = sqlDataset.get("id").asLong();
        long regionId = fieldIdsByColumn(sqlDataset).get("region");

        String secretName = unique("SQL未发布机密报表");
        long unpublishedId = createReport(editorB, secretName, datasetId, regionId, null);
        String publicName = unique("SQL已发布公开报表");
        long publishedId = createReport(editorB, publicName, datasetId, regionId, null);
        publishReport(editorB, publishedId, 0L);

        // ADMIN sees both reports unmasked
        JsonNode adminErr = assertError(admin.send(request("/api/datasets/" + datasetId).DELETE()),
                409, "RESOURCE_IN_USE");
        assertThat(adminErr.at("/details/total").asLong()).isEqualTo(2L);
        assertThat(adminErr.at("/details/references/0")).isEqualTo(
                refJson("REPORT", unpublishedId, secretName, editorBId, "编辑者乙", true));
        assertThat(adminErr.at("/details/references/1")).isEqualTo(
                refJson("REPORT", publishedId, publicName, editorBId, "编辑者乙", true));

        // Non-report-owner EDITOR owning this SQL dataset sees unpublished masked, published unmasked
        jdbc.sql("UPDATE dataset SET owner_id = ? WHERE id = ?").params(editorAId, datasetId).update();
        HttpResponse<String> otherEditorResp = editorA.send(request("/api/datasets/" + datasetId).DELETE());
        JsonNode otherEditorErr = assertError(otherEditorResp, 409, "RESOURCE_IN_USE");
        assertThat(otherEditorResp.body()).doesNotContain(secretName, "未发布");
        assertThat(otherEditorErr.at("/details/total").asLong()).isEqualTo(2L);
        assertThat(otherEditorErr.at("/details/references/0")).isEqualTo(
                refJson("REPORT", unpublishedId, MASKED_REPORT_NAME, editorBId, "编辑者乙", false));
        assertThat(otherEditorErr.at("/details/references/1")).isEqualTo(
                refJson("REPORT", publishedId, publicName, editorBId, "编辑者乙", true));

        // Report owner EDITOR owning this SQL dataset sees their own unpublished report unmasked
        jdbc.sql("UPDATE dataset SET owner_id = ? WHERE id = ?").params(editorBId, datasetId).update();
        JsonNode ownerErr = assertError(editorB.send(request("/api/datasets/" + datasetId).DELETE()),
                409, "RESOURCE_IN_USE");
        assertThat(ownerErr.at("/details/total").asLong()).isEqualTo(2L);
        assertThat(ownerErr.at("/details/references/0")).isEqualTo(
                refJson("REPORT", unpublishedId, secretName, editorBId, "编辑者乙", true));
        assertThat(ownerErr.at("/details/references/1")).isEqualTo(
                refJson("REPORT", publishedId, publicName, editorBId, "编辑者乙", true));
    }

    // ---- 422 DATASET_FIELD_IN_USE: SQL dataset field removal (HTTP + service viewer check) ------

    @Test
    void updateSqlDataset422MasksInvisibleReportsForMixedReferrers() throws Exception {
        JsonNode sqlDataset = createSqlDataset(unique("SQL数据集-删字段"),
                "SELECT region, amount, quantity FROM \"sample\".\"sales_orders\"");
        long datasetId = sqlDataset.get("id").asLong();
        Map<String, Long> fields = fieldIdsByColumn(sqlDataset);
        long regionId = fields.get("region");
        long amountId = fields.get("amount");

        String chartName = unique("SQL图表-C1");
        long chartId = createPublicChart(editorB, chartName, datasetId, regionId, amountId);

        String dashboardName = unique("SQL筛选仪表盘-D1");
        long dashboardId = createPublicDashboardWithFilter(editorB, dashboardName, datasetId, regionId);

        // Unpublished report by editorB uses BOTH dropped columns (region & amount) to verify deduplication too
        String secretReportB = unique("SQL机密未发布报表-R1");
        long reportBUnpublished = createReport(editorB, secretReportB, datasetId, regionId, amountId);

        String publishedReportB = unique("SQL公开月报-R2");
        long reportBPublished = createReport(editorB, publishedReportB, datasetId, regionId, null);
        publishReport(editorB, reportBPublished, 0L);

        String draftReportA = unique("甲的SQL草稿-R3");
        long reportAOwnDraft = createReport(editorA, draftReportA, datasetId, regionId, null);

        String dropBothColumnsSql = "SELECT quantity FROM \"sample\".\"sales_orders\"";

        // 1. Over HTTP: PUT /api/datasets/{id}/sql is @AdminOnly per openapi.yaml (EDITOR -> 403 FORBIDDEN)
        assertError(editorA.send(request("/api/datasets/" + datasetId + "/sql")
                .PUT(body(Map.of("sql", dropBothColumnsSql, "version", 0)))), 403, "FORBIDDEN");

        // 2. Over HTTP: ADMIN sees all 5 mixed referrers unmasked with accessible = true and deduplicated total = 5
        HttpResponse<String> adminHttpResp = admin.send(request("/api/datasets/" + datasetId + "/sql")
                .PUT(body(Map.of("sql", dropBothColumnsSql, "version", 0))));
        JsonNode adminHttpErr = assertError(adminHttpResp, 422, "DATASET_FIELD_IN_USE");
        assertThat(adminHttpErr.at("/details/fields")).hasSize(2);
        assertThat(adminHttpErr.at("/details/fields/0/fieldId").asLong()).isEqualTo(regionId);
        assertThat(adminHttpErr.at("/details/fields/0/columnName").asString()).isEqualTo("region");
        assertThat(adminHttpErr.at("/details/fields/1/fieldId").asLong()).isEqualTo(amountId);
        assertThat(adminHttpErr.at("/details/fields/1/columnName").asString()).isEqualTo("amount");
        assertThat(adminHttpErr.at("/details/total").asLong()).isEqualTo(5L);
        assertThat(adminHttpErr.at("/details/references")).hasSize(5);
        assertThat(adminHttpErr.at("/details/references/0")).isEqualTo(
                refJson("CHART", chartId, chartName, editorBId, "编辑者乙", true));
        assertThat(adminHttpErr.at("/details/references/1")).isEqualTo(
                refJson("DASHBOARD", dashboardId, dashboardName, editorBId, "编辑者乙", true));
        assertThat(adminHttpErr.at("/details/references/2")).isEqualTo(
                refJson("REPORT", reportBUnpublished, secretReportB, editorBId, "编辑者乙", true));
        assertThat(adminHttpErr.at("/details/references/3")).isEqualTo(
                refJson("REPORT", reportBPublished, publishedReportB, editorBId, "编辑者乙", true));
        assertThat(adminHttpErr.at("/details/references/4")).isEqualTo(
                refJson("REPORT", reportAOwnDraft, draftReportA, editorAId, "编辑者甲", true));

        // 3. Full-stack service check with real ReferenceRegistry & PG (按人可见范围设计 §6.4):
        //    Non-report-owner EDITOR (editorA) sees reportBUnpublished masked, while chart/dashboard/published/own are visible
        DatasetRequests.UpdateSql dropReq = new DatasetRequests.UpdateSql(dropBothColumnsSql, 0L);
        DatasetFieldInUseDetails editorADetails = expectFieldInUse(
                datasetId, dropReq, new CurrentUser(editorAId, Role.EDITOR));
        assertThat(editorADetails.fields()).containsExactly(
                new DatasetFieldInUseDetails.FieldRef(regionId, "region"),
                new DatasetFieldInUseDetails.FieldRef(amountId, "amount"));
        assertThat(editorADetails.total()).isEqualTo(5L);
        assertThat(editorADetails.references()).containsExactly(
                new ResourceRef(ResourceType.CHART, chartId, chartName, editorBId, "编辑者乙", true),
                new ResourceRef(ResourceType.DASHBOARD, dashboardId, dashboardName, editorBId, "编辑者乙", true),
                new ResourceRef(ResourceType.REPORT, reportBUnpublished, MASKED_REPORT_NAME, editorBId, "编辑者乙", false),
                new ResourceRef(ResourceType.REPORT, reportBPublished, publishedReportB, editorBId, "编辑者乙", true),
                new ResourceRef(ResourceType.REPORT, reportAOwnDraft, draftReportA, editorAId, "编辑者甲", true));
        assertThat(JSON.writeValueAsString(editorADetails)).doesNotContain(secretReportB, "未发布");

        // 4. Report owner EDITOR (editorB) sees reportBUnpublished unmasked, while editorA's unpublished draft is masked
        DatasetFieldInUseDetails editorBDetails = expectFieldInUse(
                datasetId, dropReq, new CurrentUser(editorBId, Role.EDITOR));
        assertThat(editorBDetails.total()).isEqualTo(5L);
        assertThat(editorBDetails.references()).containsExactly(
                new ResourceRef(ResourceType.CHART, chartId, chartName, editorBId, "编辑者乙", true),
                new ResourceRef(ResourceType.DASHBOARD, dashboardId, dashboardName, editorBId, "编辑者乙", true),
                new ResourceRef(ResourceType.REPORT, reportBUnpublished, secretReportB, editorBId, "编辑者乙", true),
                new ResourceRef(ResourceType.REPORT, reportBPublished, publishedReportB, editorBId, "编辑者乙", true),
                new ResourceRef(ResourceType.REPORT, reportAOwnDraft, MASKED_REPORT_NAME, editorAId, "编辑者甲", false));
        assertThat(JSON.writeValueAsString(editorBDetails)).doesNotContain(draftReportA);

        // 5. ADMIN via service also sees all 5 unmasked
        DatasetFieldInUseDetails adminDetails = expectFieldInUse(
                datasetId, dropReq, new CurrentUser(adminId, Role.ADMIN));
        assertThat(adminDetails.total()).isEqualTo(5L);
        assertThat(adminDetails.references()).allSatisfy(ref -> {
            assertThat(ref.accessible()).isTrue();
            assertThat(ref.name()).isNotEqualTo(MASKED_REPORT_NAME);
        });

        // 6. Publishing reportBUnpublished reveals it to editorA in 422; unpublishing masks it again
        publishReport(editorB, reportBUnpublished, 0L);
        DatasetFieldInUseDetails afterPublish = expectFieldInUse(
                datasetId, dropReq, new CurrentUser(editorAId, Role.EDITOR));
        assertThat(afterPublish.references().get(2)).isEqualTo(
                new ResourceRef(ResourceType.REPORT, reportBUnpublished, secretReportB, editorBId, "编辑者乙", true));

        unpublishReport(editorB, reportBUnpublished, 1L);
        DatasetFieldInUseDetails afterUnpublish = expectFieldInUse(
                datasetId, dropReq, new CurrentUser(editorAId, Role.EDITOR));
        assertThat(afterUnpublish.references().get(2)).isEqualTo(
                new ResourceRef(ResourceType.REPORT, reportBUnpublished, MASKED_REPORT_NAME, editorBId, "编辑者乙", false));

        // 7. A chart and a dashboard for nobody but their owner are masked the same way, until editorA is on the list
        for (List<Long> listed : List.of(List.<Long>of(), List.of(editorAId))) {
            boolean seen = !listed.isEmpty();
            for (String path : List.of("/api/charts/" + chartId, "/api/dashboards/" + dashboardId)) {
                long version = json(editorB.send(request(path).GET()), 200).get("version").asLong();
                json(editorB.send(request(path + "/visibility").PUT(body(Map.of(
                        "visibility", "SPECIFIC_USERS", "userIds", listed, "version", version)))), 200);
            }
            DatasetFieldInUseDetails restricted = expectFieldInUse(
                    datasetId, dropReq, new CurrentUser(editorAId, Role.EDITOR));
            assertThat(restricted.total()).isEqualTo(5L);
            assertThat(restricted.references().subList(0, 2)).containsExactly(
                    new ResourceRef(ResourceType.CHART, chartId, seen ? chartName : "（无权查看的图表）", editorBId,
                            "编辑者乙", seen),
                    new ResourceRef(ResourceType.DASHBOARD, dashboardId, seen ? dashboardName : "（无权查看的仪表盘）",
                            editorBId, "编辑者乙", seen));
        }

        // Dataset remained untouched throughout all refused attempts
        JsonNode stored = json(admin.send(request("/api/datasets/" + datasetId).GET()), 200);
        assertThat(stored.get("version").asLong()).isZero();
        assertThat(stored.get("fields")).hasSize(3);
    }

    // ---- helpers -------------------------------------------------------------------------------

    private DatasetFieldInUseDetails expectFieldInUse(long datasetId, DatasetRequests.UpdateSql req,
            CurrentUser viewer) {
        ApiException ex = catchThrowableOfType(ApiException.class,
                () -> sqlDatasetService.updateSql(datasetId, req, viewer));
        assertThat(ex).isNotNull();
        assertThat(ex.code()).isEqualTo(ErrorCode.DATASET_FIELD_IN_USE);
        assertThat(ex.details()).isInstanceOf(DatasetFieldInUseDetails.class);
        return (DatasetFieldInUseDetails) ex.details();
    }

    private long insertOpenPgDatasource() {
        return jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, access_mode, owner_id, created_at,
                                        updated_at)
                VALUES (?, 'POSTGRESQL', ?, ?, ?, ?, ?, 'UTC', 'READ_ONLY', now(), 'ALL_EDITORS', ?, now(), now())
                RETURNING id""")
                .params(unique("pg-ds"), SamplePg.host(), SamplePg.port(), SamplePg.DATABASE, SamplePg.READER,
                        cipher.encrypt(SamplePg.READER_PASSWORD), adminId)
                .query(Long.class).single();
    }

    private long createEditor(String displayName) throws Exception {
        String username = unique("editor");
        JsonNode created = json(admin.send(request("/api/users").POST(body(Map.of(
                "username", username,
                "displayName", displayName,
                "role", "EDITOR",
                "password", PASSWORD)))), 201);
        return created.get("id").asLong();
    }

    private JsonNode createTableDataset(ApiClient client, String name, String schema, String table) throws Exception {
        return json(client.send(request("/api/datasets").POST(body(Map.of(
                "name", name,
                "datasourceId", datasourceId,
                "schema", schema,
                "table", table)))), 201);
    }

    private JsonNode createSqlDataset(String name, String sql) throws Exception {
        return json(admin.send(request("/api/datasets/sql").POST(body(Map.of(
                "name", name,
                "datasourceId", datasourceId,
                "sql", sql)))), 201);
    }

    private long createPublicChart(ApiClient client, String name, long datasetId, long dimFieldId,
            long measureFieldId) throws Exception {
        JsonNode created = json(client.send(request("/api/charts").POST(body(Map.of(
                "name", name,
                "spec", Map.of(
                        "specVersion", 1,
                        "datasetId", datasetId,
                        "chartType", "BAR",
                        "dimensions", List.of(Map.of("fieldId", dimFieldId)),
                        "measures", List.of(Map.of("fieldId", measureFieldId, "aggregation", "SUM"))))))), 201);
        return publicChart(client, created).get("id").asLong();
    }

    private long createPublicDashboardWithFilter(ApiClient client, String name, long datasetId, long fieldId)
            throws Exception {
        Map<String, Object> filter = new LinkedHashMap<>();
        filter.put("id", "f-region");
        filter.put("name", "大区");
        filter.put("type", "SELECT");
        filter.put("multiple", true);
        filter.put("datasetId", datasetId);
        filter.put("fieldId", fieldId);
        filter.put("excludedChartIds", List.of());
        filter.put("defaultValues", List.of());

        JsonNode created = json(client.send(request("/api/dashboards").POST(body(Map.of(
                "name", name,
                "layout", List.of(),
                "filters", List.of(filter))))), 201);
        return publicDashboard(client, created).get("id").asLong();
    }

    private long createReport(ApiClient client, String name, long datasetId, long primaryFieldId, Long extraFieldId)
            throws Exception {
        long sortFieldId = extraFieldId != null ? extraFieldId : primaryFieldId;
        Map<String, Object> detailContent = new LinkedHashMap<>();
        detailContent.put("type", "DETAIL");
        detailContent.put("sourceId", "s1");
        detailContent.put("fieldId", primaryFieldId);
        detailContent.put("sorts", List.of(Map.of("fieldId", sortFieldId, "direction", "ASC")));
        Map<String, Object> template = Map.of(
                "templateVersion", 1,
                "rowCount", 2,
                "columnCount", 2,
                "cells", List.of(Map.of(
                        "id", "c-a1",
                        "row", 1,
                        "column", 1,
                        "expand", "DOWN",
                        "content", detailContent)),
                "sources", List.of(Map.of(
                        "id", "s1",
                        "name", "source-1",
                        "datasetId", datasetId,
                        "filters", List.of())));
        JsonNode created = json(client.send(request("/api/reports").POST(body(Map.of(
                "name", name,
                "template", template)))), 201);
        return created.get("id").asLong();
    }

    private void publishReport(ApiClient client, long reportId, long version) throws Exception {
        json(client.send(request("/api/reports/" + reportId + "/publish")
                .POST(body(Map.of("version", version)))), 200);
    }

    private void unpublishReport(ApiClient client, long reportId, long version) throws Exception {
        json(client.send(request("/api/reports/" + reportId + "/unpublish")
                .POST(body(Map.of("version", version)))), 200);
    }

    private boolean datasetExists(long datasetId) {
        return jdbc.sql("SELECT count(*) FROM dataset WHERE id = ?").param(datasetId).query(Long.class).single() == 1;
    }

    private static Map<String, Long> fieldIdsByColumn(JsonNode dataset) {
        Map<String, Long> map = new LinkedHashMap<>();
        for (JsonNode field : dataset.get("fields")) {
            map.put(field.get("columnName").asString(), field.get("id").asLong());
        }
        return map;
    }

    private static JsonNode refJson(String type, long id, String name, long ownerId, String ownerName,
            boolean accessible) {
        Map<String, Object> ref = new LinkedHashMap<>();
        ref.put("type", type);
        ref.put("id", id);
        ref.put("name", name);
        ref.put("ownerId", ownerId);
        ref.put("ownerName", ownerName);
        ref.put("accessible", accessible);
        return JSON.readTree(JSON.writeValueAsString(ref));
    }

    private static String unique(String label) {
        return PREFIX + SEQUENCE.incrementAndGet() + "-" + label;
    }

    private HttpRequest.Builder request(String path) {
        return new ApiClient(port).request(path).header("Content-Type", "application/json");
    }

    private static HttpRequest.BodyPublisher body(Object payload) {
        return HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(payload));
    }

    private ApiClient loginAs(long userId) throws Exception {
        String username = jdbc.sql("SELECT username FROM app_user WHERE id = ?")
                .param(userId).query(String.class).single();
        return login(username, PASSWORD);
    }

    private ApiClient login(String username, String password) throws Exception {
        ApiClient client = new ApiClient(port).withCsrf();
        int n = SEQUENCE.incrementAndGet();
        json(client.send(request("/api/auth/login")
                .header("X-Forwarded-For", "198.55." + n / 250 + "." + (n % 250 + 1))
                .POST(body(Map.of("username", username, "password", password)))), 200);
        return client.withCsrf();
    }

    private static JsonNode json(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        return JSON.readTree(response.body());
    }

    private static JsonNode assertError(HttpResponse<String> response, int status, String code) {
        JsonNode parsed = json(response, status);
        assertThat(parsed.get("code").asString()).as(response.body()).isEqualTo(code);
        return parsed;
    }
}
