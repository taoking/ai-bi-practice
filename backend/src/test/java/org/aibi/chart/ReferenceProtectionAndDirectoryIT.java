package org.aibi.chart;

import static org.aibi.support.PublicSamples.publicChart;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.TestcontainersConfig;
import org.aibi.chart.api.ChartDirectory;
import org.aibi.chart.api.ChartSnapshot;
import org.aibi.chart.api.ChartSummary;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.common.reference.ReferenceRegistry;
import org.aibi.common.reference.ReferencedType;
import org.aibi.common.reference.References;
import org.aibi.common.reference.ResourceInUseDetails;
import org.aibi.common.reference.ResourceRef;
import org.aibi.common.reference.ResourceType;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.ResourceVisibility;
import org.aibi.common.security.Role;
import org.aibi.datasource.metadata.MetadataSyncService;
import org.aibi.query.spec.ChartType;
import org.aibi.support.ApiClient;
import org.aibi.support.SamplePg;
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
 * Integration tests for UX-09 / PRD US-72 reference providers ({@code dataset.references}, {@code chart.references})
 * and {@link ChartDirectory} (架构 §2.2, §2.3, 数据模型 §6):
 * <ul>
 *   <li>deleting a user with datasources, datasets, and charts returns 409 {@code RESOURCE_IN_USE} ordered by
 *       {@code DATASOURCE → DATASET → CHART} then ID ascending;</li>
 *   <li>deleting a datasource or dataset referenced by another user's resources lists cross-owner referrers;</li>
 *   <li>updating a SQL dataset to drop a chart-referenced field returns 422 {@code DATASET_FIELD_IN_USE} purely via
 *       {@code FieldRefsFromCharts} + {@link ReferenceRegistry};</li>
 *   <li>more than 50 referrers are truncated to 50 by ID ascending while {@code details.total} reports the true count;</li>
 *   <li>{@link ChartDirectory} batch-loads summaries and normalised specs cleanly.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfig.class)
class ReferenceProtectionAndDirectoryIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    CredentialCipher cipher;

    @Autowired
    MetadataSyncService sync;

    @Autowired
    ChartDirectory chartDirectory;

    @Autowired
    ReferenceRegistry references;

    ApiClient admin;
    long adminId;

    @BeforeEach
    void setUp() throws Exception {
        admin = login(TestcontainersConfig.ADMIN_USERNAME, TestcontainersConfig.ADMIN_PASSWORD);
        adminId = jdbc.sql("SELECT id FROM app_user WHERE username = ?")
                .param(TestcontainersConfig.ADMIN_USERNAME).query(Long.class).single();
    }

    @Test
    void userDeleteAggregatesDatasourceDatasetAndChartRefsInTypeAndIdOrder() throws Exception {
        long targetUserId = createUser("EDITOR", "多资源所有者");
        ApiClient targetUser = loginAs(targetUserId);

        long ownedDs = saveDatasourceOwnedBy(targetUserId);
        sync.sync(ownedDs);
        JsonNode ownedDataset = createTableDataset(targetUser, ownedDs, "用户数据集", "regions");
        long datasetId = ownedDataset.get("id").asLong();
        long regionField = fieldId(ownedDataset, "region_name");
        long ownedChart = createChart(targetUser, "用户图表", pieCountSpec(datasetId, regionField)).get("id").asLong();

        HttpResponse<String> delUser = admin.send(delete("/api/users/" + targetUserId));
        assertError(delUser, 409, "RESOURCE_IN_USE");
        JsonNode details = JSON.readTree(delUser.body()).get("details");
        assertThat(details.get("total").asLong()).isEqualTo(3L);
        JsonNode refs = details.get("references");
        assertThat(refs).hasSize(3);
        assertRef(refs.get(0), "DATASOURCE", ownedDs, targetUserId, "多资源所有者");
        assertRef(refs.get(1), "DATASET", datasetId, targetUserId, "多资源所有者");
        assertRef(refs.get(2), "CHART", ownedChart, targetUserId, "多资源所有者");
    }

    @Test
    void crossOwnerReferencesBlockDatasourceDatasetAndSqlFieldRemoval() throws Exception {
        long ownerAId = createUser("EDITOR", "编辑A");
        long ownerBId = createUser("EDITOR", "编辑B");
        ApiClient editorA = loginAs(ownerAId);
        ApiClient editorB = loginAs(ownerBId);

        long dsId = saveDatasourceOwnedBy(adminId);
        sync.sync(dsId);

        // Dataset owned by A, SQL dataset owned by ADMIN, charts owned by B (cross-owner).
        JsonNode tableDs = createTableDataset(editorA, dsId, "A的表数据集", "regions");
        long tableDsId = tableDs.get("id").asLong();
        long chartByB = createChart(editorB, "B引用的表图表",
                pieCountSpec(tableDsId, fieldId(tableDs, "region_name"))).get("id").asLong();

        // A cannot delete its own dataset because B's chart references it; B's chart is listed with B's name.
        HttpResponse<String> delTableDs = editorA.send(delete("/api/datasets/" + tableDsId));
        assertError(delTableDs, 409, "RESOURCE_IN_USE");
        JsonNode dsDetails = JSON.readTree(delTableDs.body()).get("details");
        assertThat(dsDetails.get("total").asLong()).isEqualTo(1L);
        assertRef(dsDetails.get("references").get(0), "CHART", chartByB, ownerBId, "编辑B");

        // SQL dataset field referenced by B's chart -> 422 DATASET_FIELD_IN_USE via ReferenceRegistry (FieldRefsFromCharts).
        JsonNode sqlDs = createSqlDataset(dsId, "SQL字段引用测试",
                "SELECT region_code, region_name FROM \"sample\".\"regions\"");
        long sqlDsId = sqlDs.get("id").asLong();
        long regionNameFieldId = fieldId(sqlDs, "region_name");
        long sqlChartByB = createChart(editorB, "B的SQL饼图",
                pieCountSpec(sqlDsId, regionNameFieldId)).get("id").asLong();

        HttpResponse<String> updateSql = admin.send(putJson("/api/datasets/" + sqlDsId + "/sql", Map.of(
                "sql", "SELECT region_code FROM \"sample\".\"regions\"",
                "version", 0)));
        assertError(updateSql, 422, "DATASET_FIELD_IN_USE");
        JsonNode fieldDetails = JSON.readTree(updateSql.body()).get("details");
        assertThat(fieldDetails.get("total").asLong()).isEqualTo(1L);
        assertThat(fieldDetails.at("/fields/0/fieldId").asLong()).isEqualTo(regionNameFieldId);
        assertThat(fieldDetails.at("/fields/0/columnName").asString()).isEqualTo("region_name");
        assertRef(fieldDetails.at("/references/0"), "CHART", sqlChartByB, ownerBId, "编辑B");

        // Deleting datasource lists both A's table dataset and ADMIN's SQL dataset by ID ascending.
        HttpResponse<String> delDs = admin.send(delete("/api/datasources/" + dsId));
        assertError(delDs, 409, "RESOURCE_IN_USE");
        JsonNode sourceDetails = JSON.readTree(delDs.body()).get("details");
        assertThat(sourceDetails.get("total").asLong()).isEqualTo(2L);
        assertRef(sourceDetails.at("/references/0"), "DATASET", tableDsId, ownerAId, "编辑A");
        String adminDisplayName = jdbc.sql("SELECT display_name FROM app_user WHERE id = ?")
                .param(adminId).query(String.class).single();
        assertRef(sourceDetails.at("/references/1"), "DATASET", sqlDsId, adminId, adminDisplayName);
    }

    @Test
    void moreThanFiftyReferrersTruncatesToFiftyByIdAscendingWithExactTotal() throws Exception {
        long dsId = saveDatasourceOwnedBy(adminId);
        sync.sync(dsId);

        // 1. 55 datasets on one datasource -> delete datasource returns 50 refs (ID asc) and total = 55.
        List<Long> datasetIds = new ArrayList<>();
        for (int i = 0; i < 55; i++) {
            long id = jdbc.sql("""
                    INSERT INTO dataset (name, kind, datasource_id, source_schema, source_table, owner_id, created_at, updated_at)
                    VALUES (?, 'TABLE', ?, 'sample', 'regions', ?, now(), now())
                    RETURNING id""")
                    .params("批量数据集-" + i, dsId, adminId).query(Long.class).single();
            datasetIds.add(id);
        }
        HttpResponse<String> delDs = admin.send(delete("/api/datasources/" + dsId));
        assertError(delDs, 409, "RESOURCE_IN_USE");
        JsonNode dsDetails = JSON.readTree(delDs.body()).get("details");
        assertThat(dsDetails.get("total").asLong()).isEqualTo(55L);
        assertThat(dsDetails.get("references")).hasSize(ReferenceRegistry.LIMIT);
        List<Long> returnedDsIds = new ArrayList<>();
        dsDetails.get("references").forEach(r -> returnedDsIds.add(r.get("id").asLong()));
        assertThat(returnedDsIds).containsExactlyElementsOf(datasetIds.subList(0, ReferenceRegistry.LIMIT));

        // 2. 55 charts referencing a SQL dataset and its field -> both dataset delete (409) and SQL update (422)
        //    return 50 charts ordered by ID ascending and total = 55.
        JsonNode sqlDs = createSqlDataset(dsId, "55引用SQL数据集",
                "SELECT region_code, region_name FROM \"sample\".\"regions\"");
        long sqlDsId = sqlDs.get("id").asLong();
        long regionCodeFieldId = fieldId(sqlDs, "region_code");
        long regionNameFieldId = fieldId(sqlDs, "region_name");
        Map<String, Object> spec = new HashMap<>(pieCountSpec(sqlDsId, regionNameFieldId));
        spec.put("measures", List.of(Map.of("fieldId", regionCodeFieldId, "aggregation", "COUNT")));
        String specJson = JSON.writeValueAsString(spec);

        List<Long> chartIds = new ArrayList<>();
        for (int i = 0; i < 55; i++) {
            long chartId = jdbc.sql("""
                    INSERT INTO chart (name, chart_type, dataset_id, spec_version, spec, owner_id, created_at, updated_at)
                    VALUES (?, 'PIE', ?, 1, CAST(? AS jsonb), ?, now(), now())
                    RETURNING id""")
                    .params("批量图表-" + i, sqlDsId, specJson, adminId).query(Long.class).single();
            jdbc.sql("INSERT INTO chart_field_usage (chart_id, field_id) VALUES (?, ?), (?, ?)")
                    .params(chartId, regionCodeFieldId, chartId, regionNameFieldId).update();
            chartIds.add(chartId);
        }

        HttpResponse<String> delDataset = admin.send(delete("/api/datasets/" + sqlDsId));
        assertError(delDataset, 409, "RESOURCE_IN_USE");
        JsonNode chartDetails = JSON.readTree(delDataset.body()).get("details");
        assertThat(chartDetails.get("total").asLong()).isEqualTo(55L);
        assertThat(chartDetails.get("references")).hasSize(ReferenceRegistry.LIMIT);
        List<Long> returnedChartIds = new ArrayList<>();
        chartDetails.get("references").forEach(r -> returnedChartIds.add(r.get("id").asLong()));
        assertThat(returnedChartIds).containsExactlyElementsOf(chartIds.subList(0, ReferenceRegistry.LIMIT));

        HttpResponse<String> dropField = admin.send(putJson("/api/datasets/" + sqlDsId + "/sql", Map.of(
                "sql", "SELECT region_code FROM \"sample\".\"regions\"",
                "version", 0)));
        assertError(dropField, 422, "DATASET_FIELD_IN_USE");
        JsonNode fieldDetails = JSON.readTree(dropField.body()).get("details");
        assertThat(fieldDetails.get("total").asLong()).isEqualTo(55L);
        assertThat(fieldDetails.get("references")).hasSize(ReferenceRegistry.LIMIT);
        List<Long> fieldChartIds = new ArrayList<>();
        fieldDetails.get("references").forEach(r -> fieldChartIds.add(r.get("id").asLong()));
        assertThat(fieldChartIds).containsExactlyElementsOf(chartIds.subList(0, ReferenceRegistry.LIMIT));

        // Those whose names are hidden keep their place and count towards both numbers.
        long editorId = createUser("EDITOR", "只见一部分");
        List<Long> hidden = List.of(chartIds.get(0), chartIds.get(30), chartIds.get(49), chartIds.get(54));
        jdbc.sql("UPDATE chart SET visibility = 'SPECIFIC_USERS' WHERE id IN (:ids)").param("ids", hidden).update();
        CurrentUser editor = new CurrentUser(editorId, Role.EDITOR);
        for (References masked : List.of(references.find(ReferencedType.DATASET, sqlDsId, editor),
                references.find(ReferencedType.DATASET_FIELD, regionNameFieldId, editor))) {
            assertThat(masked.total()).isEqualTo(55L);
            assertThat(masked.references()).extracting(ResourceRef::id)
                    .containsExactlyElementsOf(chartIds.subList(0, ReferenceRegistry.LIMIT));
            assertThat(masked.references().stream().filter(ref -> !ref.accessible()).map(ResourceRef::id))
                    .containsExactlyElementsOf(hidden.subList(0, 3));
            assertThat(masked.references()).allSatisfy(ref -> assertThat(ref.name())
                    .matches(ref.accessible() ? "批量图表-\\d+" : "（无权查看的图表）"));
        }

        // The same 55 charts and one dashboard reference both fields. The dashboard binds one field twice.
        HttpResponse<String> dashboard = admin.send(postJson("/api/dashboards", Map.of(
                "name", "批量引用看板",
                "filters", List.of(
                        selectFilter("code-1", sqlDsId, regionCodeFieldId),
                        selectFilter("code-2", sqlDsId, regionCodeFieldId),
                        selectFilter("name", sqlDsId, regionNameFieldId)))));
        assertThat(dashboard.statusCode()).as(dashboard.body()).isEqualTo(201);

        HttpResponse<String> dropBoth = admin.send(putJson("/api/datasets/" + sqlDsId + "/sql", Map.of(
                "sql", "SELECT region_name AS renamed FROM \"sample\".\"regions\"",
                "version", 0)));
        assertError(dropBoth, 422, "DATASET_FIELD_IN_USE");
        JsonNode bothDetails = JSON.readTree(dropBoth.body()).get("details");
        assertThat(bothDetails.get("total").asLong()).isEqualTo(56L);
        assertThat(bothDetails.get("fields")).hasSize(2);
        assertThat(bothDetails.at("/fields/0/fieldId").asLong()).isEqualTo(regionCodeFieldId);
        assertThat(bothDetails.at("/fields/1/fieldId").asLong()).isEqualTo(regionNameFieldId);
        assertThat(bothDetails.get("references")).isEqualTo(fieldDetails.get("references"));

        HttpResponse<String> readDataset = admin.send(HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + "/api/datasets/" + sqlDsId)).GET());
        assertThat(readDataset.statusCode()).as(readDataset.body()).isEqualTo(200);
        JsonNode stored = JSON.readTree(readDataset.body());
        assertThat(stored.get("version")).isEqualTo(sqlDs.get("version"));
        assertThat(stored.get("sql")).isEqualTo(sqlDs.get("sql"));
        assertThat(stored.get("fields")).isEqualTo(sqlDs.get("fields"));
    }

    /** 按人可见范围设计 §6.4: only the name goes, for the dataset and for its fields alike. */
    @Test
    void referencesHideTheNamesOfChartsTheirReaderMayNotSee() throws Exception {
        long dsId = saveDatasourceOwnedBy(adminId);
        sync.sync(dsId);
        long deleterId = createUser("EDITOR", "数据集所有者");
        long chartOwnerId = createUser("EDITOR", "图表所有者");
        ApiClient deleter = loginAs(deleterId);
        ApiClient chartOwner = loginAs(chartOwnerId);
        JsonNode dataset = createTableDataset(deleter, dsId, "遮名数据集", "regions");
        long datasetId = dataset.get("id").asLong();
        long field = fieldId(dataset, "region_name");
        Map<String, Object> spec = pieCountSpec(datasetId, field);
        long open = publicChart(chartOwner, createChart(chartOwner, "公开图表", spec)).get("id").asLong();
        long hidden = createChart(chartOwner, "薪资图表", spec).get("id").asLong();
        long listed = createChart(chartOwner, "指定图表", spec).get("id").asLong();
        long own = createChart(deleter, "自己的图表", spec).get("id").asLong();
        jdbc.sql("UPDATE chart SET visibility = 'SPECIFIC_USERS' WHERE id IN (?, ?, ?)").params(hidden, listed, own)
                .update();
        putOnList(listed, deleterId);
        // Somebody else's place on the list does not help.
        putOnList(hidden, chartOwnerId);
        ResourceRef openRef = new ResourceRef(ResourceType.CHART, open, "公开图表", chartOwnerId, "图表所有者", true);
        ResourceRef hiddenRef = new ResourceRef(ResourceType.CHART, hidden, "（无权查看的图表）", chartOwnerId, "图表所有者", false);
        ResourceRef seenRef = new ResourceRef(ResourceType.CHART, hidden, "薪资图表", chartOwnerId, "图表所有者", true);
        ResourceRef listedRef = new ResourceRef(ResourceType.CHART, listed, "指定图表", chartOwnerId, "图表所有者", true);
        ResourceRef ownRef = new ResourceRef(ResourceType.CHART, own, "自己的图表", deleterId, "数据集所有者", true);

        HttpResponse<String> refused = deleter.send(delete("/api/datasets/" + datasetId));
        assertError(refused, 409, "RESOURCE_IN_USE");
        assertThat(refused.body()).doesNotContain("薪资");
        assertThat(JSON.readTree(refused.body()).get("details")).isEqualTo(
                asSent(new ResourceInUseDetails(List.of(openRef, hiddenRef, listedRef, ownRef), 4)));
        HttpResponse<String> toAdmin = admin.send(delete("/api/datasets/" + datasetId));
        assertError(toAdmin, 409, "RESOURCE_IN_USE");
        assertThat(JSON.readTree(toAdmin.body()).get("details")).isEqualTo(
                asSent(new ResourceInUseDetails(List.of(openRef, seenRef, listedRef, ownRef), 4)));

        // Only ADMINs change SQL datasets over HTTP, so the fields are asked for directly.
        CurrentUser reader = new CurrentUser(deleterId, Role.EDITOR);
        for (ReferencedType type : List.of(ReferencedType.DATASET, ReferencedType.DATASET_FIELD)) {
            long id = type == ReferencedType.DATASET ? datasetId : field;
            assertThat(references.find(type, id, reader).references())
                    .containsExactly(openRef, hiddenRef, listedRef, ownRef);
            assertThat(references.find(type, id, reader).total()).isEqualTo(4);
            assertThat(references.find(type, id, new CurrentUser(adminId, Role.ADMIN)).references())
                    .containsExactly(openRef, seenRef, listedRef, ownRef);
        }

        putOnList(hidden, deleterId);
        for (ReferencedType type : List.of(ReferencedType.DATASET, ReferencedType.DATASET_FIELD)) {
            assertThat(references.find(type, type == ReferencedType.DATASET ? datasetId : field, reader).references())
                    .containsExactly(openRef, seenRef, listedRef, ownRef);
        }
    }

    @Test
    void chartDirectoryBatchLoadsSummariesAndSpecsAndHandlesEmptyAndMissingIds() throws Exception {
        long dsId = saveDatasourceOwnedBy(adminId);
        sync.sync(dsId);
        JsonNode dataset = createTableDataset(admin, dsId, "目录测试数据集", "regions");
        long datasetId = dataset.get("id").asLong();
        long regionField = fieldId(dataset, "region_name");

        JsonNode pie = createChart(admin, "目录饼图", pieCountSpec(datasetId, regionField));
        long pieId = pie.get("id").asLong();
        JsonNode kpi = createChart(admin, "目录指标卡", Map.of(
                "specVersion", 1, "chartType", "KPI", "datasetId", datasetId,
                "measures", List.of(Map.of("fieldId", regionField, "aggregation", "COUNT"))));
        long kpiId = kpi.get("id").asLong();
        long missingId = kpiId + 999_999L;

        assertThat(chartDirectory.findSummaries(List.of())).isEmpty();
        assertThat(chartDirectory.findSnapshots(List.of())).isEmpty();
        assertThat(chartDirectory.find(missingId)).isEmpty();

        Map<Long, ChartSummary> summaries = chartDirectory.findSummaries(List.of(pieId, kpiId, missingId));
        assertThat(summaries).containsOnlyKeys(pieId, kpiId);
        assertThat(summaries.get(pieId)).isEqualTo(new ChartSummary(pieId, "目录饼图", ChartType.PIE, datasetId,
                ResourceVisibility.valueOf(pie.get("visibility").asString()), adminId));
        assertThat(summaries.get(kpiId)).isEqualTo(new ChartSummary(kpiId, "目录指标卡", ChartType.KPI, datasetId,
                ResourceVisibility.valueOf(kpi.get("visibility").asString()), adminId));

        Map<Long, ChartSnapshot> snapshots = chartDirectory.findSnapshots(List.of(pieId, kpiId, missingId));
        assertThat(snapshots).containsOnlyKeys(pieId, kpiId);
        assertThat(snapshots.get(pieId).summary()).isEqualTo(summaries.get(pieId));
        assertThat(snapshots.get(pieId).spec().get("chartType").asString()).isEqualTo("PIE");
        assertThat(snapshots.get(kpiId).spec().get("chartType").asString()).isEqualTo("KPI");
        assertThat(chartDirectory.find(pieId)).contains(snapshots.get(pieId));
    }

    // ---- helpers -------------------------------------------------------------------------------

    private static Map<String, Object> pieCountSpec(long datasetId, long fieldId) {
        return Map.of(
                "specVersion", 1,
                "chartType", "PIE",
                "datasetId", datasetId,
                "dimensions", List.of(Map.of("fieldId", fieldId)),
                "measures", List.of(Map.of("fieldId", fieldId, "aggregation", "COUNT")));
    }

    private static Map<String, Object> selectFilter(String id, long datasetId, long fieldId) {
        return Map.of("id", id, "name", id, "type", "SELECT", "multiple", false, "datasetId", datasetId,
                "fieldId", fieldId, "excludedChartIds", List.of(), "defaultValues", List.of());
    }

    private static JsonNode asSent(ResourceInUseDetails details) {
        return JSON.readTree(JSON.writeValueAsString(details));
    }

    private void putOnList(long chartId, long userId) {
        jdbc.sql("INSERT INTO chart_visibility_user VALUES (?, ?, ?, 'admin', now())").params(chartId, userId, adminId)
                .update();
    }

    private long saveDatasourceOwnedBy(long ownerId) {
        return jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                VALUES (?, 'POSTGRESQL', ?, ?, ?, ?, ?, 'UTC', 'READ_ONLY', now(), ?, now(), now())
                RETURNING id""")
                .params("t182-ref-" + SEQUENCE.incrementAndGet(), SamplePg.host(), SamplePg.port(), SamplePg.DATABASE,
                        SamplePg.READER, cipher.encrypt(SamplePg.READER_PASSWORD), ownerId)
                .query(Long.class).single();
    }

    private JsonNode createTableDataset(ApiClient client, long dsId, String name, String table) throws Exception {
        HttpResponse<String> response = client.send(postJson("/api/datasets", Map.of(
                "name", name, "datasourceId", dsId, "schema", "sample", "table", table)));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return JSON.readTree(response.body());
    }

    private JsonNode createSqlDataset(long dsId, String name, String sql) throws Exception {
        HttpResponse<String> response = admin.send(postJson("/api/datasets/sql", Map.of(
                "name", name, "datasourceId", dsId, "sql", sql)));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return JSON.readTree(response.body());
    }

    private JsonNode createChart(ApiClient client, String name, Map<String, Object> spec) throws Exception {
        HttpResponse<String> response = client.send(postJson("/api/charts", Map.of("name", name, "spec", spec)));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return JSON.readTree(response.body());
    }

    private static long fieldId(JsonNode dataset, String columnName) {
        Map<String, Long> map = new HashMap<>();
        dataset.get("fields").forEach(f -> map.put(f.get("columnName").asString(), f.get("id").asLong()));
        Long id = map.get(columnName);
        assertThat(id).as("field %s", columnName).isNotNull();
        return id;
    }

    private long createUser(String role, String displayName) throws Exception {
        int n = SEQUENCE.incrementAndGet();
        HttpResponse<String> res = admin.send(postJson("/api/users", Map.of(
                "username", "t182ref_" + n,
                "displayName", displayName,
                "role", role,
                "password", "Pass12345")));
        assertThat(res.statusCode()).as(res.body()).isEqualTo(201);
        return JSON.readTree(res.body()).get("id").asLong();
    }

    private ApiClient loginAs(long userId) throws Exception {
        String username = jdbc.sql("SELECT username FROM app_user WHERE id = ?")
                .param(userId).query(String.class).single();
        return login(username, "Pass12345");
    }

    private ApiClient login(String username, String password) throws Exception {
        ApiClient client = new ApiClient(port).withCsrf();
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/api/auth/login"))
                .header("Content-Type", "application/json")
                .header("X-Forwarded-For", "198.24.184." + (SEQUENCE.incrementAndGet() % 200 + 1))
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of(
                        "username", username, "password", password)))));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return client.withCsrf();
    }

    private HttpRequest.Builder delete(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).DELETE();
    }

    private HttpRequest.Builder postJson(String path, Object body) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }

    private HttpRequest.Builder putJson(String path, Object body) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }

    private static void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(JSON.readTree(response.body()).get("code").asString()).isEqualTo(code);
    }

    private static void assertRef(JsonNode ref, String type, long id, long ownerId, String ownerName) {
        assertThat(ref.get("type").asString()).isEqualTo(type);
        assertThat(ref.get("id").asLong()).isEqualTo(id);
        assertThat(ref.get("ownerId").asLong()).isEqualTo(ownerId);
        assertThat(ref.get("ownerName").asString()).isEqualTo(ownerName);
    }
}
