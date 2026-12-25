package org.aibi.report;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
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

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Deleting what a report uses is refused by the foreign keys of V11 and answered with 409 / 422, not 500 (架构 §2.5.4,
 * 数据模型 §6, #530). The report is inserted with SQL. No reference provider knows reports yet, so the answers have no
 * list; #532 adds the providers and with them the lists.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfig.class)
class ReportForeignKeyFallbackIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String SQL = "SELECT region_code, region_name FROM \"sample\".\"regions\"";

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    CredentialCipher cipher;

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
        report = jdbc.sql("""
                INSERT INTO report (name, visibility, template_version, template, owner_id, created_at, updated_at)
                VALUES (?, 'UNPUBLISHED', 1, '{}', ?, now(), now()) RETURNING id""")
                .params(name, owner).query(Long.class).single();
        jdbc.sql("INSERT INTO report_dataset (report_id, dataset_id) VALUES (?, ?)").params(report, datasetId).update();
        jdbc.sql("INSERT INTO report_field_usage (report_id, dataset_id, field_id) VALUES (?, ?, ?)")
                .params(report, datasetId, dataset.at("/fields/1/id").asLong()).update();
    }

    @AfterEach
    void cleanUp() {
        jdbc.sql("DELETE FROM report WHERE id = ?").param(report).update();
        jdbc.sql("DELETE FROM dataset WHERE id = ?").param(datasetId).update();
        jdbc.sql("DELETE FROM datasource WHERE id = ?").param(datasource).update();
        jdbc.sql("DELETE FROM app_user WHERE id = ?").param(owner).update();
    }

    @Test
    void deletingTheDatasetIsResourceInUse() throws Exception {
        JsonNode error = refused(send("DELETE", "/api/datasets/" + datasetId, null), 409, "RESOURCE_IN_USE");

        assertThat(error.get("message").asString()).isEqualTo("该数据集正在被图表、仪表盘筛选器或报表引用，不能删除");
        assertThat(error.at("/details/total").asLong()).isZero();
        assertThat(count("dataset", datasetId)).isOne();

        jdbc.sql("DELETE FROM report WHERE id = ?").param(report).update();
        assertThat(send("DELETE", "/api/datasets/" + datasetId, null).statusCode()).isEqualTo(204);
    }

    @Test
    void droppingAFieldInUseIsDatasetFieldInUseAndSavesNothing() throws Exception {
        String path = "/api/datasets/" + datasetId;

        JsonNode error = refused(send("PUT", path + "/sql",
                Map.of("sql", "SELECT region_code FROM \"sample\".\"regions\"", "version", 0)), 422,
                "DATASET_FIELD_IN_USE");

        assertThat(error.at("/details/fields")).hasSize(1);
        assertThat(error.at("/details/fields/0/fieldId")).isEqualTo(dataset.at("/fields/1/id"));
        assertThat(error.at("/details/total").asLong()).isZero();
        JsonNode stored = JSON.readTree(send("GET", path, null).body());
        assertThat(stored.get("version")).isEqualTo(dataset.get("version"));
        assertThat(stored.get("fields")).isEqualTo(dataset.get("fields"));

        // The other field is not used by the report.
        HttpResponse<String> unused = send("PUT", path + "/sql",
                Map.of("sql", "SELECT region_name FROM \"sample\".\"regions\"", "version", 0));
        assertThat(unused.statusCode()).as(unused.body()).isEqualTo(200);
    }

    @Test
    void deletingTheOwnerIsResourceInUse() throws Exception {
        JsonNode error = refused(send("DELETE", "/api/users/" + owner, null), 409, "RESOURCE_IN_USE");

        assertThat(error.at("/details/total").asLong()).isZero();
        assertThat(count("app_user", owner)).isOne();

        jdbc.sql("DELETE FROM report WHERE id = ?").param(report).update();
        assertThat(send("DELETE", "/api/users/" + owner, null).statusCode()).isEqualTo(204);
    }

    // ---- helpers -------------------------------------------------------------------------------

    private long count(String table, long id) {
        return jdbc.sql("SELECT count(*) FROM " + table + " WHERE id = ?").param(id).query(Long.class).single();
    }

    private static JsonNode refused(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        JsonNode error = JSON.readTree(response.body());
        assertThat(error.get("code").asString()).isEqualTo(code);
        assertThat(error.at("/details/references").isEmpty()).as(response.body()).isTrue();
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
