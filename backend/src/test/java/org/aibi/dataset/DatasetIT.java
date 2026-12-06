package org.aibi.dataset;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.TestcontainersConfig;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.common.type.DataType;
import org.aibi.datasource.metadata.MetadataSyncService;
import org.aibi.query.result.Aggregation;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.query.spi.FieldRole;
import org.aibi.support.ApiClient;
import org.aibi.support.SampleMysql;
import org.aibi.support.SamplePg;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code /api/datasets*} CRUD, field metadata editing, optimistic locking, foreign-key reference protection,
 * {@link DatasetLookup}, and authorization/ownership checks over real HTTP (PRD US-30, US-31, US-70, US-72, §2.3,
 * §2.5-§2.8; openapi tag {@code datasets}).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfig.class, DatasetIT.SaveHooks.class})
class DatasetIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String USER_PASSWORD = "Pass-word-1";
    /** PG table with all major types including UNKNOWN (jsonb) and timestamptz; dropped in @AfterAll. */
    private static final String MIXED_TABLE = "t141_mixed_types";

    static Long pg;
    static Long mysql;

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    PasswordEncoder passwords;

    @Autowired
    CredentialCipher cipher;

    @Autowired
    MetadataSyncService sync;

    @Autowired
    DatasetLookup datasetLookup;

    @Autowired
    SaveHooks hooks;

    ApiClient admin;

    @BeforeEach
    void setUp() throws Exception {
        admin = login(TestcontainersConfig.ADMIN_USERNAME, TestcontainersConfig.ADMIN_PASSWORD);
        if (pg == null) {
            SamplePg.asSuperuser(
                    "CREATE TABLE sample." + MIXED_TABLE + " ("
                            + "id integer, "
                            + "amount numeric(10,2), "
                            + "title text, "
                            + "active boolean, "
                            + "event_date date, "
                            + "created_at timestamptz, "
                            + "payload jsonb)",
                    "GRANT SELECT ON sample." + MIXED_TABLE + " TO bi_reader");
            pg = saveDatasource("POSTGRESQL", SamplePg.host(), SamplePg.port(), SamplePg.DATABASE, SamplePg.READER,
                    SamplePg.READER_PASSWORD);
            mysql = saveDatasource("MYSQL", SampleMysql.host(), SampleMysql.port(), SampleMysql.DATABASE,
                    SampleMysql.READER, SampleMysql.READER_PASSWORD);
            sync.sync(pg);
            sync.sync(mysql);
        }
    }

    @AfterEach
    void disarmHooks() {
        hooks.disarm();
    }

    @AfterAll
    static void dropTables() throws SQLException {
        SamplePg.asSuperuser("DROP TABLE IF EXISTS sample." + MIXED_TABLE);
    }

    // ---- US-30: create single-table dataset & field defaults -----------------------------------

    @Test
    void createTableDatasetBuildsFieldsWithUs30DefaultsAndAllowsDuplicateNames() throws Exception {
        long editorId = createUser("EDITOR");
        ApiClient editor = loginAs(editorId);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", "  全类型数据集  ");
        body.put("description", "测试描述");
        body.put("datasourceId", pg);
        body.put("schema", "sample");
        body.put("table", MIXED_TABLE);
        // Unknown / read-only fields must be ignored (PRD §2.8)
        body.put("id", 999999);
        body.put("ownerId", 999999);
        body.put("kind", "SQL");
        body.put("version", 42);

        HttpResponse<String> created = editor.send(postJson("/api/datasets", body));
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        JsonNode ds = JSON.readTree(created.body());

        assertThat(ds.get("id").asLong()).isPositive().isNotEqualTo(999999L);
        assertThat(ds.get("name").asString()).isEqualTo("全类型数据集");
        assertThat(ds.get("description").asString()).isEqualTo("测试描述");
        assertThat(ds.get("kind").asString()).isEqualTo("TABLE");
        assertThat(ds.get("datasourceId").asLong()).isEqualTo(pg);
        assertThat(ds.get("datasourceName").asString()).isNotBlank();
        assertThat(ds.get("datasourceType").asString()).isEqualTo("POSTGRESQL");
        assertThat(ds.at("/source/schema").asString()).isEqualTo("sample");
        assertThat(ds.at("/source/table").asString()).isEqualTo(MIXED_TABLE);
        assertThat(ds.has("sql")).isFalse();
        assertThat(ds.get("ownerId").asLong()).isEqualTo(editorId);
        assertThat(ds.get("ownerName").asString()).isNotBlank();
        assertThat(ds.get("version").asLong()).isZero();
        assertThat(ds.get("createdAt").asString()).isNotBlank();
        assertThat(ds.get("updatedAt").asString()).isNotBlank();

        // Check US-30 defaults for every dataType
        JsonNode fields = ds.get("fields");
        assertThat(fields).hasSize(7);
        assertField(fields.get(0), "id", 1, "INTEGER", "id", "MEASURE", "SUM", false);
        assertField(fields.get(1), "amount", 2, "DECIMAL", "amount", "MEASURE", "SUM", false);
        assertField(fields.get(2), "title", 3, "STRING", "title", "DIMENSION", null, false);
        assertField(fields.get(3), "active", 4, "BOOLEAN", "active", "DIMENSION", null, false);
        assertField(fields.get(4), "event_date", 5, "DATE", "event_date", "DIMENSION", null, false);
        assertField(fields.get(5), "created_at", 6, "DATETIME", "created_at", "DIMENSION", null, false);
        assertField(fields.get(6), "payload", 7, "UNKNOWN", "payload", "DIMENSION", null, true);

        // Duplicate name is allowed (PRD §2.8)
        HttpResponse<String> dup = editor.send(postJson("/api/datasets", Map.of(
                "name", "全类型数据集", "datasourceId", mysql, "schema", "sample", "table", "regions")));
        assertThat(dup.statusCode()).as(dup.body()).isEqualTo(201);
        JsonNode mysqlDs = JSON.readTree(dup.body());
        assertThat(mysqlDs.get("datasourceType").asString()).isEqualTo("MYSQL");
        assertThat(mysqlDs.get("fields").size()).isPositive();
    }

    @Test
    void createTableRejectsMissingDatasourceUnsyncedMetadataAndInvalidBodies() throws Exception {
        // Missing datasource -> 404 DATASOURCE
        assertNotFound(admin.send(postJson("/api/datasets", Map.of(
                "name", "x", "datasourceId", pg + 100_000, "schema", "sample", "table", "regions"))), "DATASOURCE");

        // Table not in metadata & case mismatch -> 404 TABLE
        assertNotFound(admin.send(postJson("/api/datasets", Map.of(
                "name", "x", "datasourceId", pg, "schema", "sample", "table", "no_such_table"))), "TABLE");
        assertNotFound(admin.send(postJson("/api/datasets", Map.of(
                "name", "x", "datasourceId", pg, "schema", "sample", "table", "Regions"))), "TABLE");

        // Never-synced datasource (lastSucceededAt == null) -> 404 TABLE
        long unsynced = saveDatasource("POSTGRESQL", SamplePg.host(), SamplePg.port(), SamplePg.DATABASE,
                SamplePg.READER, SamplePg.READER_PASSWORD);
        assertNotFound(admin.send(postJson("/api/datasets", Map.of(
                "name", "x", "datasourceId", unsynced, "schema", "sample", "table", "regions"))), "TABLE");

        // Validation errors -> 400 VALIDATION_FAILED
        assertError(admin.send(postJson("/api/datasets", Map.of(
                "name", "   ", "datasourceId", pg, "schema", "sample", "table", "regions"))), 400, "VALIDATION_FAILED");
        assertError(admin.send(postJson("/api/datasets", Map.of(
                "name", "a".repeat(65), "datasourceId", pg, "schema", "sample", "table", "regions"))), 400, "VALIDATION_FAILED");
        assertError(admin.send(postJson("/api/datasets", Map.of(
                "name", "x", "description", "a".repeat(501), "datasourceId", pg, "schema", "sample", "table", "regions"))),
                400, "VALIDATION_FAILED");
        assertError(admin.send(postJson("/api/datasets", Map.of(
                "name", "x", "datasourceId", 0, "schema", "sample", "table", "regions"))), 400, "VALIDATION_FAILED");
        assertError(admin.send(postJson("/api/datasets", Map.of(
                "name", "x", "datasourceId", pg, "schema", "", "table", "regions"))), 400, "VALIDATION_FAILED");

        // Wrong Content-Type -> 415
        HttpResponse<String> wrongType = admin.send(builder("/api/datasets")
                .header("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofString("{}")));
        assertError(wrongType, 415, "UNSUPPORTED_MEDIA_TYPE");
    }

    // ---- US-70 / PRD §2.6: list pagination, sort, search, datasourceId filter ------------------

    @Test
    void listSupportsPaginationSortingSpecialCharSearchAndDatasourceFilter() throws Exception {
        String tag = "u70-" + SEQUENCE.incrementAndGet();
        long d1 = createDataset(admin, tag + "-Alpha 50%", pg, "sample", "regions").get("id").asLong();
        long d2 = createDataset(admin, tag + "-Beta_item", pg, "sample", "regions").get("id").asLong();
        long d3 = createDataset(admin, tag + "-Gamma\\slash", mysql, "sample", "regions").get("id").asLong();

        // Case-insensitive contains with literal %, _, \
        JsonNode pct = ok(admin.send(get("/api/datasets?q=" + encode(tag + "-alpha 50%"))));
        assertThat(ids(pct.get("items"))).containsExactly(d1);
        assertThat(pct.get("total").asLong()).isEqualTo(1);
        JsonNode item = pct.get("items").get(0);
        assertThat(item.get("fieldCount").asInt()).isPositive();
        assertThat(item.has("fields")).isFalse();
        assertThat(item.get("datasourceName").asString()).isNotBlank();
        assertThat(item.get("ownerName").asString()).isNotBlank();

        JsonNode underscore = ok(admin.send(get("/api/datasets?q=" + encode(tag + "-beta_"))));
        assertThat(ids(underscore.get("items"))).containsExactly(d2);

        JsonNode backslash = ok(admin.send(get("/api/datasets?q=" + encode(tag + "-gamma\\"))));
        assertThat(ids(backslash.get("items"))).containsExactly(d3);

        // Sort + pagination + datasourceId filter
        JsonNode sorted = ok(admin.send(get("/api/datasets?q=" + encode(tag) + "&sort=name,asc&page=1&size=2")));
        assertThat(ids(sorted.get("items"))).containsExactly(d1, d2);
        assertThat(sorted.get("total").asLong()).isEqualTo(3);

        JsonNode page2 = ok(admin.send(get("/api/datasets?q=" + encode(tag) + "&sort=name,asc&page=2&size=2")));
        assertThat(ids(page2.get("items"))).containsExactly(d3);

        JsonNode pastEnd = ok(admin.send(get("/api/datasets?q=" + encode(tag) + "&page=9&size=2")));
        assertThat(pastEnd.get("items")).isEmpty();
        assertThat(pastEnd.get("total").asLong()).isEqualTo(3);

        JsonNode filtered = ok(admin.send(get("/api/datasets?q=" + encode(tag) + "&datasourceId=" + mysql)));
        assertThat(ids(filtered.get("items"))).containsExactly(d3);

        // Invalid sort / datasourceId -> 400
        assertError(admin.send(get("/api/datasets?sort=unknown,asc")), 400, "VALIDATION_FAILED");
        assertError(admin.send(get("/api/datasets?datasourceId=0")), 400, "VALIDATION_FAILED");
        assertError(admin.send(get("/api/datasets?datasourceId=abc")), 400, "BAD_REQUEST");
    }

    // ---- US-31: detail, field metadata edit, stable field IDs, SQL visibility ------------------

    @Test
    void updateEditsNameDescriptionAndFieldsWithStableFieldIdsAndValidatesRules() throws Exception {
        JsonNode created = createDataset(admin, "字段编辑原名", pg, "sample", MIXED_TABLE);
        long id = created.get("id").asLong();
        List<Long> originalFieldIds = new ArrayList<>();
        created.get("fields").forEach(f -> originalFieldIds.add(f.get("id").asLong()));

        // Update name & description without fields -> fields intact, version 0 -> 1
        JsonNode renamed = ok(admin.send(putJson("/api/datasets/" + id, Map.of(
                "name", "  新数据集名  ", "description", "说明文字", "version", 0))));
        assertThat(renamed.get("name").asString()).isEqualTo("新数据集名");
        assertThat(renamed.get("description").asString()).isEqualTo("说明文字");
        assertThat(renamed.get("version").asLong()).isEqualTo(1);
        assertThat(ids(renamed.get("fields"))).containsExactlyElementsOf(originalFieldIds);

        // Update fields: change non-numeric STRING to MEASURE + COUNT (#145 gap #2), hide/unhide, try to tamper columnName/dataType
        List<Map<String, Object>> fieldUpdates = new ArrayList<>();
        for (JsonNode f : renamed.get("fields")) {
            Map<String, Object> u = new LinkedHashMap<>();
            u.put("id", f.get("id").asLong());
            u.put("columnName", "hacked_col");
            u.put("dataType", "STRING");
            switch (f.get("columnName").asString()) {
                case "id" -> {
                    u.put("displayName", "编号");
                    u.put("role", "DIMENSION");
                    u.put("defaultAggregation", null);
                    u.put("hidden", true);
                    u.put("description", "主键");
                }
                case "amount" -> {
                    u.put("displayName", "  金额  ");
                    u.put("role", "MEASURE");
                    u.put("defaultAggregation", "AVG");
                    u.put("hidden", false);
                    u.put("description", "人民币");
                }
                case "title" -> {
                    u.put("displayName", "标题计数");
                    u.put("role", "MEASURE");
                    u.put("defaultAggregation", "COUNT");
                    u.put("hidden", false);
                    u.put("description", null);
                }
                case "payload" -> {
                    u.put("displayName", "原始报文");
                    u.put("role", "DIMENSION");
                    u.put("defaultAggregation", null);
                    u.put("hidden", false);
                    u.put("description", null);
                }
                default -> {
                    u.put("displayName", f.get("displayName").asString());
                    u.put("role", f.get("role").asString());
                    u.put("defaultAggregation", f.get("defaultAggregation").isNull() ? null
                            : f.get("defaultAggregation").asString());
                    u.put("hidden", f.get("hidden").asBoolean());
                    u.put("description", null);
                }
            }
            fieldUpdates.add(u);
        }

        Map<String, Object> updateBody = new LinkedHashMap<>();
        updateBody.put("name", "新数据集名");
        updateBody.put("description", null); // PUT clears description
        updateBody.put("fields", fieldUpdates);
        updateBody.put("version", 1);

        JsonNode updated = ok(admin.send(putJson("/api/datasets/" + id, updateBody)));
        assertThat(updated.get("version").asLong()).isEqualTo(2);
        assertThat(updated.get("description").isNull()).isTrue();
        // Field IDs, columnName and dataType stayed identical (ADR-005 rule 4, US-31)
        assertThat(ids(updated.get("fields"))).containsExactlyElementsOf(originalFieldIds);
        assertField(updated.get("fields").get(0), "id", 1, "INTEGER", "编号", "DIMENSION", null, true);
        assertThat(updated.get("fields").get(0).get("description").asString()).isEqualTo("主键");
        assertField(updated.get("fields").get(1), "amount", 2, "DECIMAL", "金额", "MEASURE", "AVG", false);
        assertField(updated.get("fields").get(2), "title", 3, "STRING", "标题计数", "MEASURE", "COUNT", false);
        assertField(updated.get("fields").get(6), "payload", 7, "UNKNOWN", "原始报文", "DIMENSION", null, false);

        // Incompatible aggregation (STRING + SUM) -> 400 VALIDATION_FAILED pointing to fields[i].defaultAggregation
        List<Map<String, Object>> badAgg = copyFieldUpdates(updated.get("fields"));
        badAgg.get(2).put("role", "MEASURE");
        badAgg.get(2).put("defaultAggregation", "SUM");
        HttpResponse<String> badAggResp = admin.send(putJson("/api/datasets/" + id, Map.of(
                "name", "新数据集名", "fields", badAgg, "version", 2)));
        assertError(badAggResp, 400, "VALIDATION_FAILED");
        assertThat(JSON.readTree(badAggResp.body()).at("/fieldErrors/0/field").asString())
                .isEqualTo("fields[2].defaultAggregation");

        // Missing field in fields array -> 400 VALIDATION_FAILED
        List<Map<String, Object>> missingOne = copyFieldUpdates(updated.get("fields")).subList(0, 6);
        assertError(admin.send(putJson("/api/datasets/" + id, Map.of(
                "name", "新数据集名", "fields", missingOne, "version", 2))), 400, "VALIDATION_FAILED");

        // UNKNOWN as MEASURE -> 400 VALIDATION_FAILED
        List<Map<String, Object>> badUnknown = copyFieldUpdates(updated.get("fields"));
        badUnknown.get(6).put("role", "MEASURE");
        badUnknown.get(6).put("defaultAggregation", "COUNT");
        HttpResponse<String> badUnknownResp = admin.send(putJson("/api/datasets/" + id, Map.of(
                "name", "新数据集名", "fields", badUnknown, "version", 2)));
        assertError(badUnknownResp, 400, "VALIDATION_FAILED");
        assertThat(JSON.readTree(badUnknownResp.body()).at("/fieldErrors/0/field").asString())
                .isEqualTo("fields[6].role");

        // Failed updates did not bump version
        assertThat(ok(admin.send(get("/api/datasets/" + id))).get("version").asLong()).isEqualTo(2);
    }

    @Test
    void sqlDatasetReturnsSqlTextOnlyToAdmin() throws Exception {
        long editorId = createUser("EDITOR");
        ApiClient editor = loginAs(editorId);
        long sqlId = jdbc.sql("""
                INSERT INTO dataset (name, kind, datasource_id, sql_text, owner_id, created_at, updated_at)
                VALUES ('sql-ds', 'SQL', ?, 'SELECT 1 AS n', ?, now(), now()) RETURNING id""")
                .params(pg, editorId).query(Long.class).single();

        JsonNode asAdmin = ok(admin.send(get("/api/datasets/" + sqlId)));
        assertThat(asAdmin.get("sql").asString()).isEqualTo("SELECT 1 AS n");
        assertThat(asAdmin.get("source").isNull()).isTrue();

        JsonNode asEditor = ok(editor.send(get("/api/datasets/" + sqlId)));
        assertThat(asEditor.has("sql")).isFalse();
    }

    // ---- PRD §2.7: optimistic locking & concurrent updates -------------------------------------

    @Test
    void staleVersionAndConcurrentUpdatesReturn409WithCurrentVersion() throws Exception {
        JsonNode created = createDataset(admin, "版本测试", pg, "sample", "regions");
        long id = created.get("id").asLong();

        // Missing version -> 400 VALIDATION_FAILED
        assertError(admin.send(putJson("/api/datasets/" + id, Map.of("name", "无版本"))), 400, "VALIDATION_FAILED");

        // Bump version 0 -> 1
        ok(admin.send(putJson("/api/datasets/" + id, Map.of("name", "版本1", "version", 0))));

        // Stale version 0 -> 409 VERSION_CONFLICT with currentVersion = 1, data unchanged
        HttpResponse<String> stale = admin.send(putJson("/api/datasets/" + id, Map.of("name", "过时", "version", 0)));
        assertError(stale, 409, "VERSION_CONFLICT");
        assertThat(JSON.readTree(stale.body()).at("/details/currentVersion").asLong()).isEqualTo(1);
        assertThat(ok(admin.send(get("/api/datasets/" + id))).get("name").asString()).isEqualTo("版本1");

        // Concurrent update with same version 1 -> exactly one 200 and one 409 with currentVersion = 2
        hooks.armBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<HttpResponse<String>> f1 = pool.submit(() -> admin.send(putJson("/api/datasets/" + id,
                    Map.of("name", "并发A", "version", 1))));
            Future<HttpResponse<String>> f2 = pool.submit(() -> admin.send(putJson("/api/datasets/" + id,
                    Map.of("name", "并发B", "version", 1))));
            HttpResponse<String> r1 = f1.get(15, TimeUnit.SECONDS);
            HttpResponse<String> r2 = f2.get(15, TimeUnit.SECONDS);

            List<HttpResponse<String>> both = List.of(r1, r2);
            List<HttpResponse<String>> okResponses = both.stream().filter(r -> r.statusCode() == 200).toList();
            List<HttpResponse<String>> conflicts = both.stream().filter(r -> r.statusCode() == 409).toList();
            assertThat(okResponses).hasSize(1);
            assertThat(conflicts).hasSize(1);
            assertError(conflicts.getFirst(), 409, "VERSION_CONFLICT");
            assertThat(JSON.readTree(conflicts.getFirst().body()).at("/details/currentVersion").asLong()).isEqualTo(2);
        } finally {
            pool.shutdownNow();
        }
    }

    // ---- US-72 (Sprint 3 FK) & #89 item 4: reference protection --------------------------------

    @Test
    void deletingReferencedDatasourceOrOwnerHitsForeignKeyAndReturns409ResourceInUse() throws Exception {
        long tempDs = saveDatasource("POSTGRESQL", SamplePg.host(), SamplePg.port(), SamplePg.DATABASE,
                SamplePg.READER, SamplePg.READER_PASSWORD);
        sync.sync(tempDs);
        long tempEditorId = createUser("EDITOR");
        ApiClient tempEditor = loginAs(tempEditorId);

        long datasetId = createDataset(tempEditor, "引用保护测试", tempDs, "sample", "regions").get("id").asLong();

        // Deleting referenced datasource -> 409 RESOURCE_IN_USE with DATASET referrer list (UX-09 / US-72)
        HttpResponse<String> delDs = admin.send(delete("/api/datasources/" + tempDs));
        assertError(delDs, 409, "RESOURCE_IN_USE");
        JsonNode delDsBody = JSON.readTree(delDs.body());
        assertThat(delDsBody.at("/details/total").asLong()).isEqualTo(1L);
        assertThat(delDsBody.at("/details/references")).hasSize(1);
        assertThat(delDsBody.at("/details/references/0/type").asString()).isEqualTo("DATASET");
        assertThat(delDsBody.at("/details/references/0/id").asLong()).isEqualTo(datasetId);
        assertThat(delDsBody.at("/details/references/0/name").asString()).isEqualTo("引用保护测试");
        assertThat(delDsBody.at("/details/references/0/ownerId").asLong()).isEqualTo(tempEditorId);
        assertThat(delDsBody.at("/details/references/0/ownerName").asString()).isNotBlank();
        assertThat(admin.send(get("/api/datasources/" + tempDs)).statusCode()).isEqualTo(200);

        // Deleting dataset owner -> 409 RESOURCE_IN_USE with DATASET referrer list (UX-09 / US-72)
        HttpResponse<String> delUser = admin.send(delete("/api/users/" + tempEditorId));
        assertError(delUser, 409, "RESOURCE_IN_USE");
        JsonNode delUserBody = JSON.readTree(delUser.body());
        assertThat(delUserBody.at("/details/total").asLong()).isEqualTo(1L);
        assertThat(delUserBody.at("/details/references")).hasSize(1);
        assertThat(delUserBody.at("/details/references/0/type").asString()).isEqualTo("DATASET");
        assertThat(delUserBody.at("/details/references/0/id").asLong()).isEqualTo(datasetId);
        assertThat(delUserBody.at("/details/references/0/name").asString()).isEqualTo("引用保护测试");
        assertThat(delUserBody.at("/details/references/0/ownerId").asLong()).isEqualTo(tempEditorId);
        assertThat(admin.send(get("/api/users/" + tempEditorId)).statusCode()).isEqualTo(200);

        // After deleting the dataset, both datasource and user can be deleted
        assertThat(tempEditor.send(delete("/api/datasets/" + datasetId)).statusCode()).isEqualTo(204);
        assertNotFound(admin.send(get("/api/datasets/" + datasetId)), "DATASET");
        assertThat(jdbc.sql("SELECT count(*) FROM dataset_field WHERE dataset_id = ?").param(datasetId)
                .query(Long.class).single()).isZero();
        assertThat(admin.send(delete("/api/datasources/" + tempDs)).statusCode()).isEqualTo(204);
        assertThat(admin.send(delete("/api/users/" + tempEditorId)).statusCode()).isEqualTo(204);
    }

    // ---- query.spi.DatasetLookup (DatasetLookupImpl) -------------------------------------------

    @Test
    void datasetLookupReturnsStoredDefinitionAndFieldsInOrdinalOrder() throws Exception {
        JsonNode created = createDataset(admin, "lookup测试", pg, "sample", MIXED_TABLE);
        long id = created.get("id").asLong();

        Optional<DatasetLookup.Dataset> found = datasetLookup.find(id);
        assertThat(found).isPresent();
        DatasetLookup.Dataset ds = found.get();
        assertThat(ds.id()).isEqualTo(id);
        assertThat(ds.datasourceId()).isEqualTo(pg);
        assertThat(ds.kind()).isEqualTo(DatasetKind.TABLE);
        assertThat(ds.schema()).isEqualTo("sample");
        assertThat(ds.table()).isEqualTo(MIXED_TABLE);
        assertThat(ds.sql()).isNull();
        assertThat(ds.fields()).hasSize(7);
        assertThat(ds.fields().get(1)).satisfies(f -> {
            assertThat(f.columnName()).isEqualTo("amount");
            assertThat(f.dataType()).isEqualTo(DataType.DECIMAL);
            assertThat(f.role()).isEqualTo(FieldRole.MEASURE);
            assertThat(f.defaultAggregation()).isEqualTo(Aggregation.SUM);
            assertThat(f.hidden()).isFalse();
        });
        assertThat(ds.fields().get(5)).satisfies(f -> {
            assertThat(f.columnName()).isEqualTo("created_at");
            assertThat(f.dataType()).isEqualTo(DataType.DATETIME);
            assertThat(f.tzAware()).isTrue();
        });
        assertThat(ds.fields().get(6)).satisfies(f -> {
            assertThat(f.columnName()).isEqualTo("payload");
            assertThat(f.dataType()).isEqualTo(DataType.UNKNOWN);
            assertThat(f.hidden()).isTrue();
        });
        long firstFieldId = ds.fields().getFirst().id();
        assertThat(ds.field(firstFieldId)).contains(ds.fields().getFirst());
        assertThat(ds.field(firstFieldId + 99999)).isEmpty();
        assertThat(datasetLookup.find(id + 99999)).isEmpty();
    }

    // ---- PRD §2.3: role & ownership authorization on ALL 6 endpoints ---------------------------

    @Test
    void readEndpointsRequireEditorOrAdminAndRejectUnauthenticatedAndViewer() throws Exception {
        long editorId = createUser("EDITOR");
        ApiClient owner = loginAs(editorId);
        ApiClient otherEditor = loginAs(createUser("EDITOR"));
        ApiClient viewer = loginAs(createUser("VIEWER"));
        long id = createDataset(owner, "读权限测试", pg, "sample", "regions").get("id").asLong();

        for (String path : List.of("/api/datasets", "/api/datasets/" + id, "/api/datasets/" + id + "/preview")) {
            assertError(new ApiClient(port).send(get(path)), 401, "UNAUTHENTICATED");
            assertError(viewer.send(get(path)), 403, "FORBIDDEN");
            assertThat(otherEditor.send(get(path)).statusCode()).as("other EDITOR on " + path).isEqualTo(200);
            assertThat(admin.send(get(path)).statusCode()).as("ADMIN on " + path).isEqualTo(200);
        }
    }

    @Test
    void createWriteAuthorizationCoversCsrf401403AndLeavesDataUnchanged() throws Exception {
        long before = countDatasets();
        Map<String, Object> validBody = Map.of("name", "越权新建", "datasourceId", pg, "schema", "sample", "table", "regions");

        // Unauthenticated without CSRF token -> 403 CSRF_INVALID
        assertError(new ApiClient(port).send(postJson("/api/datasets", validBody)), 403, "CSRF_INVALID");

        // Case 1: unauthenticated with valid CSRF token -> 401 UNAUTHENTICATED
        ApiClient anonWithCsrf = new ApiClient(port).withCsrf();
        assertError(anonWithCsrf.send(postJson("/api/datasets", validBody)), 401, "UNAUTHENTICATED");

        // Case 2: VIEWER with valid CSRF token -> 403 FORBIDDEN
        ApiClient viewer = loginAs(createUser("VIEWER"));
        assertError(viewer.send(postJson("/api/datasets", validBody)), 403, "FORBIDDEN");

        // Case 5: nothing was created
        assertThat(countDatasets()).isEqualTo(before);
    }

    @Test
    void updateWriteAuthorizationCovers401403NonOwnerAdminAndLeavesDataUnchanged() throws Exception {
        ApiClient owner = loginAs(createUser("EDITOR"));
        ApiClient otherEditor = loginAs(createUser("EDITOR"));
        ApiClient viewer = loginAs(createUser("VIEWER"));

        JsonNode created = createDataset(owner, "原所有者名", pg, "sample", "regions");
        long id = created.get("id").asLong();
        Map<String, Object> validUpdate = Map.of("name", "被篡改", "description", "hack", "version", 0);

        // Case 1: unauthenticated (with valid CSRF) -> 401
        assertError(new ApiClient(port).withCsrf().send(putJson("/api/datasets/" + id, validUpdate)),
                401, "UNAUTHENTICATED");
        // Case 2: VIEWER -> 403
        assertError(viewer.send(putJson("/api/datasets/" + id, validUpdate)), 403, "FORBIDDEN");
        // Case 3: non-owner EDITOR -> 403
        assertError(otherEditor.send(putJson("/api/datasets/" + id, validUpdate)), 403, "FORBIDDEN");

        // Case 5: data unchanged after cases 1-3
        JsonNode unchanged = ok(admin.send(get("/api/datasets/" + id)));
        assertThat(unchanged.get("name").asString()).isEqualTo("原所有者名");
        assertThat(unchanged.get("version").asLong()).isZero();

        // Case 4: ADMIN modifying another user's dataset -> 200
        JsonNode adminEdited = ok(admin.send(putJson("/api/datasets/" + id,
                Map.of("name", "管理员改名", "version", 0))));
        assertThat(adminEdited.get("name").asString()).isEqualTo("管理员改名");
        assertThat(adminEdited.get("version").asLong()).isEqualTo(1);
    }

    @Test
    void deleteWriteAuthorizationCovers401403NonOwnerAdminAndLeavesDataUnchanged() throws Exception {
        ApiClient owner = loginAs(createUser("EDITOR"));
        ApiClient otherEditor = loginAs(createUser("EDITOR"));
        ApiClient viewer = loginAs(createUser("VIEWER"));

        long id = createDataset(owner, "删除权限测试", pg, "sample", "regions").get("id").asLong();

        // Case 1: unauthenticated (with valid CSRF) -> 401
        assertError(new ApiClient(port).withCsrf().send(delete("/api/datasets/" + id)), 401, "UNAUTHENTICATED");
        // Case 2: VIEWER -> 403
        assertError(viewer.send(delete("/api/datasets/" + id)), 403, "FORBIDDEN");
        // Case 3: non-owner EDITOR -> 403
        assertError(otherEditor.send(delete("/api/datasets/" + id)), 403, "FORBIDDEN");

        // Case 5: dataset still exists unchanged
        JsonNode stillThere = ok(admin.send(get("/api/datasets/" + id)));
        assertThat(stillThere.get("name").asString()).isEqualTo("删除权限测试");
        assertThat(stillThere.get("version").asLong()).isZero();

        // Case 4: ADMIN deleting another user's dataset -> 204
        assertThat(admin.send(delete("/api/datasets/" + id)).statusCode()).isEqualTo(204);
        assertNotFound(admin.send(get("/api/datasets/" + id)), "DATASET");
    }

    // ---- helpers -------------------------------------------------------------------------------

    private JsonNode createDataset(ApiClient client, String name, long datasourceId, String schema, String table)
            throws Exception {
        HttpResponse<String> response = client.send(postJson("/api/datasets", Map.of(
                "name", name, "datasourceId", datasourceId, "schema", schema, "table", table)));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return JSON.readTree(response.body());
    }

    private long countDatasets() {
        return jdbc.sql("SELECT count(*) FROM dataset").query(Long.class).single();
    }

    private long saveDatasource(String type, String host, int port, String database, String username, String password) {
        return jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'UTC', 'READ_ONLY', now(),
                        (SELECT id FROM app_user WHERE username = ?), now(), now())
                RETURNING id""")
                .params("t141-" + SEQUENCE.incrementAndGet(), type, host, port, database, username,
                        cipher.encrypt(password), TestcontainersConfig.ADMIN_USERNAME)
                .query(Long.class).single();
    }

    private long createUser(String role) {
        String username = "dsuser" + SEQUENCE.incrementAndGet();
        return jdbc.sql("""
                INSERT INTO app_user (username, display_name, role, enabled, password_hash, password_changed_at,
                                      created_at, updated_at)
                VALUES (?, ?, ?, true, ?, now(), now(), now()) RETURNING id""")
                .params(username, "用户 " + username, role, passwords.encode(USER_PASSWORD))
                .query(Long.class).single();
    }

    private ApiClient loginAs(long userId) throws Exception {
        String username = jdbc.sql("SELECT username FROM app_user WHERE id = ?").param(userId).query(String.class).single();
        return login(username, USER_PASSWORD);
    }

    private ApiClient login(String username, String password) throws Exception {
        ApiClient client = new ApiClient(port).withCsrf();
        int n = SEQUENCE.incrementAndGet();
        HttpResponse<String> response = client.send(builder("/api/auth/login").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(
                        Map.of("username", username, "password", password))))
                .header("X-Forwarded-For", "198.24." + (n / 250 % 250) + "." + (n % 250 + 1)));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        client.withCsrf();
        return client;
    }

    private HttpRequest.Builder builder(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
    }

    private HttpRequest.Builder get(String path) {
        return builder(path).GET();
    }

    private HttpRequest.Builder delete(String path) {
        return builder(path).DELETE();
    }

    private HttpRequest.Builder postJson(String path, Object body) throws Exception {
        return builder(path).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }

    private HttpRequest.Builder putJson(String path, Object body) throws Exception {
        return builder(path).header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static List<Long> ids(JsonNode array) {
        List<Long> values = new ArrayList<>();
        array.forEach(node -> values.add(node.get("id").asLong()));
        return values;
    }

    private static List<Map<String, Object>> copyFieldUpdates(JsonNode fields) {
        List<Map<String, Object>> list = new ArrayList<>();
        fields.forEach(f -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", f.get("id").asLong());
            m.put("displayName", f.get("displayName").asString());
            m.put("role", f.get("role").asString());
            m.put("defaultAggregation", f.get("defaultAggregation").isNull() ? null
                    : f.get("defaultAggregation").asString());
            m.put("hidden", f.get("hidden").asBoolean());
            m.put("description", f.get("description").isNull() ? null : f.get("description").asString());
            list.add(m);
        });
        return list;
    }

    private static void assertField(JsonNode field, String columnName, int ordinal, String dataType,
            String displayName, String role, String defaultAggregation, boolean hidden) {
        assertThat(field.get("columnName").asString()).isEqualTo(columnName);
        assertThat(field.get("ordinal").asInt()).isEqualTo(ordinal);
        assertThat(field.get("dataType").asString()).isEqualTo(dataType);
        assertThat(field.get("displayName").asString()).isEqualTo(displayName);
        assertThat(field.get("role").asString()).isEqualTo(role);
        if (defaultAggregation == null) {
            assertThat(field.get("defaultAggregation").isNull()).isTrue();
        } else {
            assertThat(field.get("defaultAggregation").asString()).isEqualTo(defaultAggregation);
        }
        assertThat(field.get("hidden").asBoolean()).isEqualTo(hidden);
    }

    private static JsonNode ok(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private static void assertNotFound(HttpResponse<String> response, String resourceType) {
        assertError(response, 404, "NOT_FOUND");
        assertThat(JSON.readTree(response.body()).at("/details/resourceType").asString()).isEqualTo(resourceType);
    }

    private static void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        JsonNode json = JSON.readTree(response.body());
        assertThat(json.get("code").asString()).as(response.body()).isEqualTo(code);
        assertThat(json.get("message").asString()).isNotBlank();
        assertThat(json.get("requestId").asString()).isEqualTo(response.headers().firstValue("X-Request-Id").orElseThrow());
    }

    /** Synchronizes concurrent {@code DatasetRepository.save} calls so optimistic locking races are deterministic. */
    static class SaveHooks implements BeanPostProcessor {

        private volatile Runnable saveHook;

        void armBarrier(int parties) {
            CyclicBarrier barrier = new CyclicBarrier(parties);
            AtomicInteger remaining = new AtomicInteger(parties);
            this.saveHook = () -> {
                if (remaining.getAndDecrement() > 0) {
                    try {
                        barrier.await(15, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }
            };
        }

        void disarm() {
            this.saveHook = null;
        }

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) {
            if (!(bean instanceof DatasetRepository target)) {
                return bean;
            }
            return Proxy.newProxyInstance(DatasetRepository.class.getClassLoader(),
                    new Class<?>[] {DatasetRepository.class}, (proxy, method, args) -> {
                        if ("save".equals(method.getName())) {
                            Runnable hook = saveHook;
                            if (hook != null) {
                                hook.run();
                            }
                        }
                        try {
                            return method.invoke(target, args);
                        } catch (InvocationTargetException e) {
                            throw e.getTargetException();
                        }
                    });
        }
    }
}
