package org.aibi.datasource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.TestcontainersConfig;
import org.aibi.support.ApiClient;
import org.aibi.support.SamplePg;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * #85: proves the second line of defence of #82 (架构 §2.10) on its own. {@link DatasourceConstraintLoggingIT}
 * runs with the first one on ({@code logServerErrorDetail=false} on the metadata pool), so its log assertions
 * would pass without {@code LogSafeExceptions}. This context turns the driver's detail back on, so PostgreSQL's
 * {@code Failing row contains (...)}, {@code password_ciphertext} included, reaches the exceptions, and only
 * {@code LogSafeExceptions} keeps it out of the log.
 *
 * <p>Same added CHECK as {@link DatasourceConstraintLoggingIT}: the request passes validation, the row breaks it.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.datasource.hikari.data-source-properties.logServerErrorDetail=true")
@Import(TestcontainersConfig.class)
@ExtendWith(OutputCaptureExtension.class)
class DatasourceConstraintLoggingWithDetailIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String CONSTRAINT = "ck_it_log_scrub_detail";
    private static final String REJECTED = "rejected-by-" + CONSTRAINT;

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    ApiClient admin;

    @BeforeEach
    void setUp() throws Exception {
        admin = new ApiClient(port).withCsrf();
        HttpResponse<String> login = admin.send(post("/api/auth/login", Map.of(
                "username", TestcontainersConfig.ADMIN_USERNAME, "password", TestcontainersConfig.ADMIN_PASSWORD))
                .header("X-Forwarded-For", "203.0.113." + (SEQUENCE.incrementAndGet() % 250 + 1)));
        assertThat(login.statusCode()).as(login.body()).isEqualTo(200);
        admin.withCsrf();
        jdbc.sql("ALTER TABLE datasource ADD CONSTRAINT " + CONSTRAINT
                + " CHECK (description IS DISTINCT FROM '" + REJECTED + "') NOT VALID").update();
    }

    @AfterEach
    void dropConstraint() {
        jdbc.sql("ALTER TABLE datasource DROP CONSTRAINT IF EXISTS " + CONSTRAINT).update();
    }

    /**
     * Precondition of the other tests: in this context the metadata pool's driver does put the row, ciphertext
     * included, into the exception message, so the first line of defence is really off.
     */
    @Test
    void metadataPoolPutsTheRowIntoDriverMessages() throws Exception {
        long id = createDatasource().get("id").asLong();

        assertThatThrownBy(() -> jdbc.sql("UPDATE datasource SET description = ? WHERE id = ?")
                .params(REJECTED, id).update())
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining(CONSTRAINT)
                .hasMessageContaining("Failing row contains").hasMessageContaining("v1:");
    }

    @Test
    void checkViolationOnInsertIsLoggedWithoutTheRow(CapturedOutput output) throws Exception {
        Map<String, Object> body = readerBody();
        body.put("description", REJECTED);

        HttpResponse<String> response = admin.send(post("/api/datasources", body));

        assertInternalError(response);
        assertLoggedWithoutRow(output);
    }

    @Test
    void checkViolationOnUpdateIsLoggedWithoutTheRow(CapturedOutput output) throws Exception {
        JsonNode datasource = createDatasource();
        long id = datasource.get("id").asLong();

        // Name, description and time zone only: no connection, straight to the save.
        Map<String, Object> update = new LinkedHashMap<>();
        for (String field : new String[] {"name", "type", "host", "port", "database", "username", "timezone"}) {
            update.put(field, JSON.treeToValue(datasource.get(field), Object.class));
        }
        update.put("description", REJECTED);
        update.put("version", datasource.get("version").asLong());

        HttpResponse<String> response = admin.send(put("/api/datasources/" + id, update));

        assertInternalError(response);
        assertLoggedWithoutRow(output);
    }

    private JsonNode createDatasource() throws Exception {
        HttpResponse<String> created = admin.send(post("/api/datasources", readerBody()));
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        return JSON.readTree(created.body());
    }

    private static void assertInternalError(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(500);
        JsonNode body = JSON.readTree(response.body());
        assertThat(body.get("code").asString()).isEqualTo("INTERNAL_ERROR");
        assertThat(response.body()).doesNotContain("v1:", "Failing row", CONSTRAINT);
    }

    private static void assertLoggedWithoutRow(CapturedOutput output) {
        String log = output.getAll();
        // The row first: without LogSafeExceptions this is the assertion that fails.
        assertThat(log).doesNotContain("v1:").doesNotContain("Failing row").doesNotContain(SamplePg.READER_PASSWORD);
        // The error is still logged, with what is needed to find it: SQLState, table and constraint.
        assertThat(log).contains("unexpected error").contains("SQLState 23514").contains("table datasource")
                .contains("constraint " + CONSTRAINT).contains("DataIntegrityViolationException");
    }

    private static Map<String, Object> readerBody() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", "log-scrub-detail-" + System.nanoTime());
        body.put("type", "POSTGRESQL");
        body.put("host", SamplePg.host());
        body.put("port", SamplePg.port());
        body.put("database", SamplePg.DATABASE);
        body.put("username", SamplePg.READER);
        body.put("password", SamplePg.READER_PASSWORD);
        body.put("timezone", "UTC");
        return body;
    }

    private HttpRequest.Builder post(String path, Map<String, ?> body) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }

    private HttpRequest.Builder put(String path, Map<String, ?> body) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }
}
