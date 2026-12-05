package org.aibi.chart;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.TestcontainersConfig;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.datasource.metadata.MetadataSyncService;
import org.aibi.support.ApiClient;
import org.aibi.support.SamplePg;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Verifies {@code GET /api/charts/{id}/data} and {@code POST /api/charts/preview} against a lowered
 * {@code BI_QUERY_MAX_ROWS} ({@code bi.query.max-rows=5}): a previously saved chart whose explicit {@code limit}
 * exceeds the current cap fails cleanly with 422 {@code CHART_SPEC_INVALID} ({@code LIMIT_EXCEEDED}) instead of 500
 * (PRD US-25, openapi {@code getChartData}).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "bi.query.max-rows=5"
})
@Import(TestcontainersConfig.class)
class ChartDataLimitIT {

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

    @Test
    void savedChartExceedingLoweredMaxRowsReturns422AndWithinCapReturns200() throws Exception {
        ApiClient admin = loginAdmin();
        long dsId = saveDatasource();
        sync.sync(dsId);

        HttpResponse<String> dsResp = admin.send(postJson("/api/datasets", Map.of(
                "name", "限行测试数据集", "datasourceId", dsId, "schema", "sample", "table", "sales_orders")));
        assertThat(dsResp.statusCode()).as(dsResp.body()).isEqualTo(201);
        JsonNode dataset = JSON.readTree(dsResp.body());
        long datasetId = dataset.get("id").asLong();
        Map<String, Long> fields = new LinkedHashMap<>();
        dataset.get("fields").forEach(f -> fields.put(f.get("columnName").asString(), f.get("id").asLong()));
        long orderIdField = fields.get("order_id");

        // Preview and create with limit = 5 (at the cap) succeed
        Map<String, Object> withinCapSpec = Map.of(
                "specVersion", 1,
                "chartType", "TABLE",
                "datasetId", datasetId,
                "mode", "DETAIL",
                "columns", List.of(Map.of("fieldId", orderIdField)),
                "limit", 5);
        HttpResponse<String> previewOk = admin.send(postJson("/api/charts/preview", Map.of("spec", withinCapSpec)));
        assertThat(previewOk.statusCode()).as(previewOk.body()).isEqualTo(200);
        JsonNode previewJson = JSON.readTree(previewOk.body());
        assertThat(previewJson.get("limit").asInt()).isEqualTo(5);
        assertThat(previewJson.get("rowCount").asInt()).isEqualTo(5);
        assertThat(previewJson.get("truncated").asBoolean()).isTrue();

        HttpResponse<String> createdResp = admin.send(postJson("/api/charts", Map.of(
                "name", "限行图表", "spec", withinCapSpec)));
        assertThat(createdResp.statusCode()).as(createdResp.body()).isEqualTo(201);
        long chartId = JSON.readTree(createdResp.body()).get("id").asLong();

        HttpResponse<String> dataOk = admin.send(builder("/api/charts/" + chartId + "/data").GET());
        assertThat(dataOk.statusCode()).as(dataOk.body()).isEqualTo(200);
        assertThat(JSON.readTree(dataOk.body()).get("rowCount").asInt()).isEqualTo(5);

        // Simulate a chart that was saved with limit=10 before BI_QUERY_MAX_ROWS was lowered to 5
        Map<String, Object> overCapSpec = Map.of(
                "specVersion", 1,
                "chartType", "TABLE",
                "datasetId", datasetId,
                "mode", "DETAIL",
                "columns", List.of(Map.of("fieldId", orderIdField)),
                "limit", 10);
        jdbc.sql("UPDATE chart SET spec = ?::jsonb WHERE id = ?")
                .params(JSON.writeValueAsString(overCapSpec), chartId)
                .update();

        // GET /api/charts/{id}/data -> 422 CHART_SPEC_INVALID (limit, LIMIT_EXCEEDED)
        HttpResponse<String> dataRejected = admin.send(builder("/api/charts/" + chartId + "/data").GET());
        assertThat(dataRejected.statusCode()).as(dataRejected.body()).isEqualTo(422);
        JsonNode dataErr = JSON.readTree(dataRejected.body());
        assertThat(dataErr.get("code").asString()).isEqualTo("CHART_SPEC_INVALID");
        assertThat(dataErr.at("/details/path").asString()).isEqualTo("limit");
        assertThat(dataErr.at("/details/reason").asString()).isEqualTo("LIMIT_EXCEEDED");

        // POST /api/charts/preview with limit=10 -> 422 CHART_SPEC_INVALID (limit, LIMIT_EXCEEDED)
        HttpResponse<String> previewRejected = admin.send(postJson("/api/charts/preview", Map.of("spec", overCapSpec)));
        assertThat(previewRejected.statusCode()).as(previewRejected.body()).isEqualTo(422);
        JsonNode previewErr = JSON.readTree(previewRejected.body());
        assertThat(previewErr.get("code").asString()).isEqualTo("CHART_SPEC_INVALID");
        assertThat(previewErr.at("/details/path").asString()).isEqualTo("limit");
        assertThat(previewErr.at("/details/reason").asString()).isEqualTo("LIMIT_EXCEEDED");
    }

    private long saveDatasource() {
        return jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                VALUES (?, 'POSTGRESQL', ?, ?, ?, ?, ?, 'UTC', 'READ_ONLY', now(),
                        (SELECT id FROM app_user WHERE username = ?), now(), now())
                RETURNING id""")
                .params("t143lim-" + SEQUENCE.incrementAndGet(), SamplePg.host(), SamplePg.port(), SamplePg.DATABASE,
                        SamplePg.READER, cipher.encrypt(SamplePg.READER_PASSWORD), TestcontainersConfig.ADMIN_USERNAME)
                .query(Long.class).single();
    }

    private ApiClient loginAdmin() throws Exception {
        ApiClient client = new ApiClient(port).withCsrf();
        HttpResponse<String> response = client.send(builder("/api/auth/login")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of(
                        "username", TestcontainersConfig.ADMIN_USERNAME,
                        "password", TestcontainersConfig.ADMIN_PASSWORD))))
                .header("X-Forwarded-For", "198.26.0.1"));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        client.withCsrf();
        return client;
    }

    private HttpRequest.Builder builder(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
    }

    private HttpRequest.Builder postJson(String path, Object body) throws Exception {
        return builder(path).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }
}
