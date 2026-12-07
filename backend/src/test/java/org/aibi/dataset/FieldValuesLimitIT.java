package org.aibi.dataset;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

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

/** Verifies {@code bi.query.field-values-limit} ({@code BI_FIELD_VALUES_LIMIT}) caps field values and sets {@code truncated = true}. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "bi.query.field-values-limit=3")
@Import(TestcontainersConfig.class)
class FieldValuesLimitIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    CredentialCipher cipher;

    @Autowired
    MetadataSyncService sync;

    @Test
    void fieldValuesRespectsConfiguredLimitAndSetsTruncatedTrue() throws Exception {
        long adminId = jdbc.sql("SELECT id FROM app_user WHERE username = ?")
                .param(TestcontainersConfig.ADMIN_USERNAME).query(Long.class).single();
        long dsId = jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                VALUES (?, 'POSTGRESQL', ?, ?, ?, ?, ?, 'UTC', 'READ_ONLY', now(), ?, now(), now())
                RETURNING id""")
                .params("t182-limit-pg", SamplePg.host(), SamplePg.port(), SamplePg.DATABASE, SamplePg.READER,
                        cipher.encrypt(SamplePg.READER_PASSWORD), adminId)
                .query(Long.class).single();
        sync.sync(dsId);

        ApiClient admin = new ApiClient(port).withCsrf();
        HttpResponse<String> login = admin.send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/api/auth/login"))
                .header("Content-Type", "application/json")
                .header("X-Forwarded-For", "198.24.183.1")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of(
                        "username", TestcontainersConfig.ADMIN_USERNAME,
                        "password", TestcontainersConfig.ADMIN_PASSWORD)))));
        assertThat(login.statusCode()).as(login.body()).isEqualTo(200);
        admin = admin.withCsrf();

        HttpResponse<String> created = admin.send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/api/datasets"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of(
                        "name", "t182-limit-regions", "datasourceId", dsId, "schema", "sample", "table", "regions")))));
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        JsonNode ds = JSON.readTree(created.body());
        long datasetId = ds.get("id").asLong();
        long codeFieldId = -1;
        for (JsonNode f : ds.get("fields")) {
            if ("region_code".equals(f.get("columnName").asString())) {
                codeFieldId = f.get("id").asLong();
            }
        }
        assertThat(codeFieldId).isPositive();

        // 5 distinct region_code values -> limit 3 returns first 3 ascending with truncated = true.
        HttpResponse<String> response = admin.send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/api/datasets/" + datasetId + "/fields/" + codeFieldId + "/values"))
                .GET());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        JsonNode body = JSON.readTree(response.body());
        assertThat(body.get("truncated").asBoolean()).isTrue();
        List<String> values = new ArrayList<>();
        body.get("values").forEach(v -> values.add(v.asString()));
        assertThat(values).containsExactly("CENTRAL", "EAST", "NORTH");
    }
}
