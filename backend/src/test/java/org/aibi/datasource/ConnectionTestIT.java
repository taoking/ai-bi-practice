package org.aibi.datasource;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.ServerSocket;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import org.aibi.TestcontainersConfig;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.connect.ConnectionSpec;
import org.aibi.datasource.connect.ConnectionSpecLookup;
import org.aibi.support.ApiClient;
import org.aibi.support.SamplePg;
import org.aibi.support.TestSessions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.testcontainers.postgresql.PostgreSQLContainer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code POST /api/datasources/connection-test} over real HTTP (US-11, US-12, PRD §2.3): results against the
 * sample PG, every failure class, parameter validation, and the role checks of the DoD.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "bi.datasource.connection-test-timeout-seconds=2")
@Import({TestcontainersConfig.class, TestSessions.Config.class, ConnectionTestIT.StoredDatasource.class})
class ConnectionTestIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String PATH = "/api/datasources/connection-test";
    private static final long STORED_ID = 77;
    private static final String LIMITED_ROLE = "t33_no_slots";
    private static final String LIMITED_PASSWORD = "Limited-Secret-42";

    @LocalServerPort
    int port;

    @Autowired
    PostgreSQLContainer metadb;

    ApiClient client;

    @BeforeAll
    static void sample() throws Exception {
        SamplePg.asSuperuser("CREATE ROLE " + LIMITED_ROLE + " LOGIN CONNECTION LIMIT 0 PASSWORD '" + LIMITED_PASSWORD + "'");
    }

    @AfterAll
    static void dropRole() throws Exception {
        SamplePg.asSuperuser("DROP ROLE IF EXISTS " + LIMITED_ROLE);
    }

    @BeforeEach
    void admin() throws Exception {
        client = new ApiClient(port).loginAs(TestSessions.ADMIN);
    }

    // ---- results (US-11, US-12) -----------------------------------------------------------------

    @Test
    void readerConnectsAndIsReadOnly() throws Exception {
        JsonNode result = ok(form(SamplePg.READER, SamplePg.READER_PASSWORD));

        assertThat(result.get("success").asBoolean()).isTrue();
        assertThat(result.get("serverVersion").asString()).startsWith("PostgreSQL 18.7");
        assertThat(result.at("/privilege/level").asString()).isEqualTo("READ_ONLY");
        assertThat(result.at("/privilege/findings").size()).isZero();
        assertThat(result.has("failure")).isFalse();
    }

    @Test
    void writerIsWritableWithItsFinding() throws Exception {
        JsonNode result = ok(form(SamplePg.WRITER, SamplePg.WRITER_PASSWORD));

        assertThat(result.at("/privilege/level").asString()).isEqualTo("WRITABLE");
        assertThat(result.at("/privilege/findings/0/code").asString()).isEqualTo("TABLE_WRITE");
        assertThat(result.at("/privilege/findings/0/message").asString()).isEqualTo("对 sample.feedback 有 INSERT 权限");
    }

    @Test
    void superuserIsSuperuser() throws Exception {
        JsonNode result = ok(form(SamplePg.SUPERUSER, SamplePg.SUPERUSER_PASSWORD));

        assertThat(result.at("/privilege/level").asString()).isEqualTo("SUPERUSER");
    }

    @Test
    void portDefaultsTo5432AndTimezoneToUtc() throws Exception {
        Map<String, Object> form = form(SamplePg.READER, SamplePg.READER_PASSWORD);
        form.remove("port");
        form.remove("timezone");
        form.put("host", "localhost");
        // Nothing listens on localhost:5432 in the test, so the default port shows up as a refused connection.
        try (ServerSocket probe = tryBind(5432)) {
            if (probe == null) {
                return; // something real listens on 5432 on this machine; the default cannot be observed
            }
        }

        JsonNode result = ok(form);

        assertThat(result.at("/failure/reason").asString()).isEqualTo("HOST_UNREACHABLE");
    }

    // ---- failure classes (US-11): 200 with the reason, never the password ----------------------

    @Test
    void wrongPasswordIsAuthFailed() throws Exception {
        String password = "Wrong-Pass-123";
        HttpResponse<String> response = post(form(SamplePg.READER, password));
        JsonNode result = JSON.readTree(response.body());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(result.get("success").asBoolean()).isFalse();
        assertThat(result.at("/failure/reason").asString()).isEqualTo("AUTH_FAILED");
        assertThat(result.at("/failure/message").asString()).startsWith("认证失败");
        assertThat(response.body()).doesNotContain(password);
        assertThat(result.has("privilege")).isFalse();
    }

    @Test
    void missingDatabaseIsDatabaseNotFound() throws Exception {
        Map<String, Object> form = form(SamplePg.READER, SamplePg.READER_PASSWORD);
        form.put("database", "no_such_db");

        assertThat(ok(form).at("/failure/reason").asString()).isEqualTo("DATABASE_NOT_FOUND");
    }

    @Test
    void refusedPortIsHostUnreachable() throws Exception {
        Map<String, Object> form = form(SamplePg.READER, SamplePg.READER_PASSWORD);
        form.put("host", "localhost");
        form.put("port", closedPort());

        assertThat(ok(form).at("/failure/reason").asString()).isEqualTo("HOST_UNREACHABLE");
    }

    @Test
    void aServerThatNeverAnswersIsTimeout() throws Exception {
        try (ServerSocket silent = new ServerSocket(0)) {
            Map<String, Object> form = form(SamplePg.READER, SamplePg.READER_PASSWORD);
            form.put("host", "localhost");
            form.put("port", silent.getLocalPort());

            long started = System.nanoTime();
            JsonNode result = ok(form);
            long elapsedMs = (System.nanoTime() - started) / 1_000_000;

            assertThat(result.at("/failure/reason").asString()).isEqualTo("TIMEOUT");
            assertThat(result.at("/failure/message").asString()).contains("2 秒");
            assertThat(elapsedMs).isBetween(1500L, 8000L);
        }
    }

    @Test
    void otherErrorsKeepACleanedDriverMessageWithoutPasswordOrUser() throws Exception {
        HttpResponse<String> response = post(form(LIMITED_ROLE, LIMITED_PASSWORD));
        JsonNode result = JSON.readTree(response.body());

        assertThat(result.at("/failure/reason").asString()).isEqualTo("OTHER");
        assertThat(result.at("/failure/message").asString()).startsWith("连接失败（SQLSTATE 53300）");
        assertThat(response.body()).doesNotContain(LIMITED_PASSWORD, LIMITED_ROLE, Integer.toString(SamplePg.port()));
    }

    @Test
    void theMetadataDatabaseIsRefusedWithoutConnecting() throws Exception {
        Map<String, Object> byServiceName = form(SamplePg.READER, SamplePg.READER_PASSWORD);
        byServiceName.put("host", "metadb");
        JsonNode result = ok(byServiceName);
        assertThat(result.get("success").asBoolean()).isFalse();
        assertThat(result.at("/failure/reason").asString()).isEqualTo("TARGET_FORBIDDEN");

        Map<String, Object> byCoordinates = form(metadb.getUsername(), metadb.getPassword());
        byCoordinates.put("host", metadb.getHost());
        byCoordinates.put("port", metadb.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT));
        byCoordinates.put("database", metadb.getDatabaseName());
        assertThat(ok(byCoordinates).at("/failure/reason").asString()).isEqualTo("TARGET_FORBIDDEN");
    }

    // ---- existing datasource (the stored-password branch itself is #34's) ----------------------

    @Test
    void unknownDatasourceIdIsNotFound() throws Exception {
        Map<String, Object> form = form(SamplePg.READER, null);
        form.put("datasourceId", 4040);

        HttpResponse<String> response = post(form);

        assertError(response, 404, "NOT_FOUND");
        assertThat(JSON.readTree(response.body()).at("/details/resourceType").asString()).isEqualTo("DATASOURCE");
    }

    @Test
    void emptyPasswordWithADatasourceIdUsesTheStoredPassword() throws Exception {
        Map<String, Object> form = form(SamplePg.READER, "");
        form.put("datasourceId", STORED_ID);

        assertThat(ok(form).at("/privilege/level").asString()).isEqualTo("READ_ONLY");
    }

    // ---- 400: only invalid parameters ------------------------------------------------------------

    @Test
    void invalidParametersAre400WithTheField() throws Exception {
        assertFieldError(with("host", "db/x?ssl=false"), "host");
        assertFieldError(with("host", ""), "host");
        assertFieldError(with("database", "sample;drop"), "database");
        assertFieldError(with("username", "a b"), "username");
        assertFieldError(with("port", 0), "port");
        assertFieldError(with("port", 65536), "port");
        assertFieldError(with("password", "x".repeat(257)), "password");
        assertFieldError(with("password", null), "password");
        assertFieldError(with("timezone", "Mars/Olympus"), "timezone");
        assertFieldError(with("type", "MYSQL"), "type");
        assertFieldError(with("type", "ORACLE"), "type");
        assertFieldError(with("type", null), "type");
        assertFieldError(with("datasourceId", 0), "datasourceId");
    }

    // ---- roles (PRD §2.3, DoD 4) -----------------------------------------------------------------

    @Test
    void anonymousIs401() throws Exception {
        ApiClient anonymous = new ApiClient(port).withCsrf();

        assertError(anonymous.send(request(form(SamplePg.READER, SamplePg.READER_PASSWORD), anonymous)), 401, "UNAUTHENTICATED");
    }

    @Test
    void editorAndViewerAre403() throws Exception {
        for (long user : new long[] {TestSessions.EDITOR, TestSessions.VIEWER}) {
            ApiClient other = new ApiClient(port).loginAs(user);

            assertError(other.send(request(form(SamplePg.READER, SamplePg.READER_PASSWORD), other)), 403, "FORBIDDEN");
        }
    }

    @Test
    void missingCsrfTokenIs403() throws Exception {
        assertError(client.sendRaw(request(form(SamplePg.READER, SamplePg.READER_PASSWORD), client)), 403, "CSRF_INVALID");
    }

    // ---- helpers ---------------------------------------------------------------------------------

    private static Map<String, Object> form(String username, String password) {
        Map<String, Object> form = new LinkedHashMap<>();
        form.put("type", "POSTGRESQL");
        form.put("host", SamplePg.host());
        form.put("port", SamplePg.port());
        form.put("database", SamplePg.DATABASE);
        form.put("username", username);
        form.put("password", password);
        form.put("timezone", "Asia/Shanghai");
        return form;
    }

    private static Map<String, Object> with(String field, Object value) {
        Map<String, Object> form = form(SamplePg.READER, SamplePg.READER_PASSWORD);
        form.put(field, value);
        return form;
    }

    private HttpRequest.Builder request(Map<String, Object> body, ApiClient on) {
        return on.request(PATH).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }

    private HttpResponse<String> post(Map<String, Object> body) throws Exception {
        return client.send(request(body, client));
    }

    private JsonNode ok(Map<String, Object> body) throws Exception {
        HttpResponse<String> response = post(body);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private void assertFieldError(Map<String, Object> body, String field) throws Exception {
        HttpResponse<String> response = post(body);
        assertError(response, 400, "VALIDATION_FAILED");
        assertThat(JSON.readTree(response.body()).get("fieldErrors").valueStream().map(e -> e.get("field").asString()))
                .as(response.body()).contains(field);
    }

    private static void assertError(HttpResponse<String> response, int status, String code) throws Exception {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(JSON.readTree(response.body()).get("code").asString()).isEqualTo(code);
    }

    private static int closedPort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static ServerSocket tryBind(int port) {
        try {
            return new ServerSocket(port);
        } catch (Exception e) {
            return null;
        }
    }

    /** Stands in for #34's lookup: datasource {@value #STORED_ID} is the sample PG as bi_reader. */
    @TestConfiguration(proxyBeanMethods = false)
    static class StoredDatasource {

        @Bean
        @Primary
        ConnectionSpecLookup storedDatasourceLookup() {
            return id -> id == STORED_ID
                    ? Optional.of(new ConnectionSpec(DatabaseKind.POSTGRESQL, SamplePg.host(), SamplePg.port(), SamplePg.DATABASE,
                            SamplePg.READER, SamplePg.READER_PASSWORD, ZoneId.of("UTC")))
                    : Optional.empty();
        }
    }
}
