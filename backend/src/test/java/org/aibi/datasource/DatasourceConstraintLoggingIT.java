package org.aibi.datasource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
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
import org.testcontainers.postgresql.PostgreSQLContainer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * #82 (架构 §2.10): a constraint violation while saving a datasource ends in the 500 fallback, and PostgreSQL's
 * detail of a CHECK violation, {@code Failing row contains (...)}, holds the whole row, {@code password_ciphertext}
 * included. Two defences: the metadata pool's driver leaves the detail out ({@code logServerErrorDetail=false}),
 * and the fallback logs database errors without their messages ({@code LogSafeExceptions}).
 *
 * <p>The table's own CHECKs match the request validation, so the test adds a CHECK of its own that the request
 * passes but the row breaks, and removes it afterwards (no migration).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfig.class)
@ExtendWith(OutputCaptureExtension.class)
class DatasourceConstraintLoggingIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String CONSTRAINT = "ck_it_log_scrub";
    private static final String REJECTED = "rejected-by-" + CONSTRAINT;

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    PostgreSQLContainer metadb;

    ApiClient admin;

    @BeforeEach
    void setUp() throws Exception {
        admin = new ApiClient(port).withCsrf();
        HttpResponse<String> login = admin.send(post("/api/auth/login", Map.of(
                "username", TestcontainersConfig.ADMIN_USERNAME, "password", TestcontainersConfig.ADMIN_PASSWORD))
                .header("X-Forwarded-For", "198.51.100." + (SEQUENCE.incrementAndGet() % 250 + 1)));
        assertThat(login.statusCode()).as(login.body()).isEqualTo(200);
        admin.withCsrf();
        jdbc.sql("ALTER TABLE datasource ADD CONSTRAINT " + CONSTRAINT
                + " CHECK (description IS DISTINCT FROM '" + REJECTED + "') NOT VALID").update();
    }

    @AfterEach
    void dropConstraint() {
        jdbc.sql("ALTER TABLE datasource DROP CONSTRAINT IF EXISTS " + CONSTRAINT).update();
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
        HttpResponse<String> created = admin.send(post("/api/datasources", readerBody()));
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        JsonNode datasource = JSON.readTree(created.body());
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

    /**
     * First line of defence: {@code logServerErrorDetail=false} in application.yml keeps PostgreSQL's detail out of
     * the driver's messages on the metadata database's pool. The control connection is opened with the driver
     * directly and {@code logServerErrorDetail=true}, outside that pool: it proves the same statement does put the
     * row, ciphertext included, into the message, so the assertions of this class are not vacuous.
     */
    @Test
    void metadataPoolLeavesTheDetailOutOfDriverMessages() throws Exception {
        HttpResponse<String> created = admin.send(post("/api/datasources", readerBody()));
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        long id = JSON.readTree(created.body()).get("id").asLong();

        assertThatThrownBy(() -> jdbc.sql("UPDATE datasource SET description = ? WHERE id = ?")
                .params(REJECTED, id).update())
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining(CONSTRAINT)
                .hasMessageNotContaining("Failing row").hasMessageNotContaining("v1:");

        Properties control = new Properties();
        control.setProperty("user", metadb.getUsername());
        control.setProperty("password", metadb.getPassword());
        control.setProperty("logServerErrorDetail", "true");
        try (Connection connection = DriverManager.getConnection(metadb.getJdbcUrl(), control);
                PreparedStatement update = connection.prepareStatement(
                        "UPDATE datasource SET description = ? WHERE id = ?")) {
            update.setString(1, REJECTED);
            update.setLong(2, id);
            assertThatThrownBy(update::executeUpdate).isInstanceOf(SQLException.class)
                    .hasMessageContaining("Failing row contains").hasMessageContaining("v1:");
        }
    }

    private static void assertInternalError(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(500);
        JsonNode body = JSON.readTree(response.body());
        assertThat(body.get("code").asString()).isEqualTo("INTERNAL_ERROR");
        assertThat(response.body()).doesNotContain("v1:", "Failing row", CONSTRAINT);
    }

    private static void assertLoggedWithoutRow(CapturedOutput output) {
        String log = output.getAll();
        // The error is still logged, with what is needed to find it: SQLState, table and constraint.
        assertThat(log).contains("unexpected error").contains("SQLState 23514").contains("table datasource")
                .contains("constraint " + CONSTRAINT).contains("DataIntegrityViolationException");
        assertThat(log).doesNotContain("v1:").doesNotContain("Failing row").doesNotContain(SamplePg.READER_PASSWORD);
    }

    private static Map<String, Object> readerBody() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", "log-scrub-" + System.nanoTime());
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
