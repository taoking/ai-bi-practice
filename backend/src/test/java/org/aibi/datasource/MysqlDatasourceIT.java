package org.aibi.datasource;

import static org.aibi.datasource.DatasourceIT.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.TestcontainersConfig;
import org.aibi.datasource.connect.ConnectionSpec;
import org.aibi.datasource.test.ConnectionTester;
import org.aibi.support.ApiClient;
import org.aibi.support.SampleMysql;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.mysql.MySQLContainer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code /api/datasources*} with {@code type = MYSQL} over real HTTP (US-10～US-15, US-24 time zone tables; 架构
 * §2.7.5, §2.8.3; openapi {@code createDatasource}, {@code updateDatasource}, {@code testDatasourceConnection}),
 * against the sample MySQL and a MySQL without time zone tables. {@link ConnectionTester} is a spy so a test can
 * prove what connected.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "bi.datasource.connection-test-timeout-seconds=3")
@Import(TestcontainersConfig.class)
class MysqlDatasourceIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String USER_PASSWORD = "Pass-word-1";

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    PasswordEncoder passwords;

    @MockitoSpyBean
    ConnectionTester tester;

    ApiClient admin;

    @BeforeEach
    void admin() throws Exception {
        admin = login(TestcontainersConfig.ADMIN_USERNAME, TestcontainersConfig.ADMIN_PASSWORD);
        clearInvocations(tester);
    }

    // ---- create (US-12 account matrix, US-15) -------------------------------------------------------

    @Test
    void readOnlyAccountIsSaved() throws Exception {
        HttpResponse<String> response = admin.send(post("/api/datasources", body(SampleMysql.READER, SampleMysql.READER_PASSWORD)));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        JsonNode ds = JSON.readTree(response.body());
        assertThat(ds.get("type").asString()).isEqualTo("MYSQL");
        assertThat(ds.get("port").asInt()).isEqualTo(SampleMysql.port());
        assertThat(ds.get("serverVersion").asString()).isEqualTo("MySQL 8.4.13");
        assertThat(ds.at("/privilege/level").asString()).isEqualTo("READ_ONLY");
        assertThat(ds.at("/privilege/findings").size()).isZero();
        assertThat(ds.get("writeRiskAcknowledgement").isNull()).isTrue();
        assertThat(response.body()).doesNotContain(SampleMysql.READER_PASSWORD);
    }

    @Test
    void writableAccountNeedsTheAcknowledgement() throws Exception {
        Map<String, Object> body = body(SampleMysql.WRITER, SampleMysql.WRITER_PASSWORD);
        long count = datasourceCount();

        HttpResponse<String> refused = admin.send(post("/api/datasources", body));

        assertError(refused, 422, "DATASOURCE_WRITE_RISK_UNACKNOWLEDGED");
        JsonNode details = JSON.readTree(refused.body()).get("details");
        assertThat(details.get("level").asString()).isEqualTo("WRITABLE");
        assertThat(details.get("findings").size()).isEqualTo(1);
        assertThat(details.at("/findings/0/code").asString()).isEqualTo("TABLE_PRIVILEGE");
        assertThat(details.at("/findings/0/message").asString()).isEqualTo("对 sample.feedback 有 INSERT 权限");
        assertThat(datasourceCount()).isEqualTo(count);

        body.put("acknowledgeWriteRisk", true);
        HttpResponse<String> saved = admin.send(post("/api/datasources", body));

        assertThat(saved.statusCode()).as(saved.body()).isEqualTo(201);
        JsonNode ds = JSON.readTree(saved.body());
        assertThat(ds.at("/privilege/level").asString()).isEqualTo("WRITABLE");
        assertThat(ds.at("/writeRiskAcknowledgement/acknowledgedAt").asString()).endsWith("Z");
    }

    @Test
    void rootIsRefusedEvenWhenAcknowledged() throws Exception {
        Map<String, Object> body = body(SampleMysql.SUPERUSER, SampleMysql.SUPERUSER_PASSWORD);
        body.put("acknowledgeWriteRisk", true);
        long count = datasourceCount();

        HttpResponse<String> response = admin.send(post("/api/datasources", body));

        assertError(response, 422, "DATASOURCE_SUPERUSER_FORBIDDEN");
        assertThat(JSON.readTree(response.body()).at("/details/level").asString()).isEqualTo("SUPERUSER");
        assertThat(response.body()).doesNotContain(SampleMysql.SUPERUSER_PASSWORD);
        assertThat(datasourceCount()).isEqualTo(count);
    }

    @Test
    void wrongPasswordIsConnectionFailedWithoutThePassword() throws Exception {
        HttpResponse<String> response = admin.send(post("/api/datasources", body(SampleMysql.READER, "Wrong-Pass-987")));

        assertError(response, 422, "DATASOURCE_CONNECTION_FAILED");
        assertThat(JSON.readTree(response.body()).at("/details/reason").asString()).isEqualTo("AUTH_FAILED");
        assertThat(response.body()).doesNotContain("Wrong-Pass-987");
    }

    // ---- time zone tables (US-24, 架构 §2.7.5, §2.8.3) ----------------------------------------------------

    @Test
    void nonUtcZoneIsSavedWhereTheTablesAreLoaded() throws Exception {
        Map<String, Object> body = body(SampleMysql.READER, SampleMysql.READER_PASSWORD);
        body.put("timezone", "Asia/Shanghai");

        HttpResponse<String> response = admin.send(post("/api/datasources", body));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        assertThat(JSON.readTree(response.body()).get("timezone").asString()).isEqualTo("Asia/Shanghai");
    }

    @Test
    void nonUtcZoneWithoutTheTablesIsRefused() throws Exception {
        Map<String, Object> body = noTablesBody();
        body.put("timezone", "Asia/Shanghai");
        long count = datasourceCount();

        HttpResponse<String> response = admin.send(post("/api/datasources", body));

        assertError(response, 422, "DATASOURCE_CONNECTION_FAILED");
        JsonNode json = JSON.readTree(response.body());
        assertThat(json.at("/details/reason").asString()).isEqualTo("TIMEZONE_UNSUPPORTED");
        assertThat(json.get("message").asString()).contains("时区表");
        assertThat(datasourceCount()).isEqualTo(count);
    }

    @Test
    void utcWithoutTheTablesIsSaved() throws Exception {
        HttpResponse<String> response = admin.send(post("/api/datasources", noTablesBody()));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
    }

    /** The US-10 exception (PR #105 review): changing only the time zone of a MySQL datasource to non-UTC connects. */
    @Test
    void changingOnlyTheZoneToNonUtcChecksTheTables() throws Exception {
        long id = created(noTablesBody());
        Map<String, Object> before = row(id);
        clearInvocations(tester);

        HttpResponse<String> refused = admin.send(put("/api/datasources/" + id, updateBody(id, Map.of("timezone", "Asia/Shanghai"))));

        assertError(refused, 422, "DATASOURCE_CONNECTION_FAILED");
        assertThat(JSON.readTree(refused.body()).at("/details/reason").asString()).isEqualTo("TIMEZONE_UNSUPPORTED");
        assertThat(row(id)).isEqualTo(before);
        // The stored password was used; no new read-only check.
        ArgumentCaptor<ConnectionSpec> spec = ArgumentCaptor.forClass(ConnectionSpec.class);
        verify(tester).checkTimeZone(spec.capture());
        assertThat(spec.getValue().password()).isEqualTo(SampleMysql.READER_PASSWORD);
        assertThat(spec.getValue().timezone()).isEqualTo(ZoneId.of("Asia/Shanghai"));
        verify(tester, never()).test(any());
    }

    @Test
    void changingOnlyTheZoneWhereTheTablesAreLoadedIsSavedWithoutANewCheck() throws Exception {
        long id = created(body(SampleMysql.WRITER, SampleMysql.WRITER_PASSWORD, true));
        Map<String, Object> before = row(id);
        clearInvocations(tester);

        HttpResponse<String> updated = admin.send(put("/api/datasources/" + id, updateBody(id, Map.of("timezone", "Asia/Shanghai"))));

        assertThat(updated.statusCode()).as(updated.body()).isEqualTo(200);
        assertThat(row(id).get("timezone")).isEqualTo("Asia/Shanghai");
        // The earlier check and acknowledgement stay (US-10).
        assertThat(row(id).get("write_risk_ack_at")).isEqualTo(before.get("write_risk_ack_at"));
        assertThat(row(id).get("privilege_checked_at")).isEqualTo(before.get("privilege_checked_at"));
        verify(tester).checkTimeZone(any());
        verify(tester, never()).test(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"rename", "toUtc"})
    void otherChangesWithoutConnectionChangesDoNotConnect(String change) throws Exception {
        Map<String, Object> create = noTablesBody();
        long id = created(create);
        // A non-UTC zone stored earlier stays untouched by a rename; switching back to UTC needs no tables.
        jdbc.sql("UPDATE datasource SET timezone = 'Asia/Shanghai' WHERE id = ?").param(id).update();
        clearInvocations(tester);
        Map<String, Object> changes = change.equals("rename") ? Map.of("name", uniqueName()) : Map.of("timezone", "UTC");

        HttpResponse<String> updated = admin.send(put("/api/datasources/" + id, updateBody(id, changes)));

        assertThat(updated.statusCode()).as(updated.body()).isEqualTo(200);
        verify(tester, never()).checkTimeZone(any());
        verify(tester, never()).test(any());
    }

    // ---- connection test (US-11) -----------------------------------------------------------------------

    @Test
    void connectionTestReportsLevelAndTimeZoneProblems() throws Exception {
        Map<String, Object> form = body(SampleMysql.WRITER, SampleMysql.WRITER_PASSWORD);
        form.remove("name");
        JsonNode writer = JSON.readTree(ok(admin.send(post("/api/datasources/connection-test", form))));
        Map<String, Object> noTables = noTablesBody();
        noTables.remove("name");
        noTables.put("timezone", "Asia/Shanghai");
        JsonNode unsupported = JSON.readTree(ok(admin.send(post("/api/datasources/connection-test", noTables))));

        assertThat(writer.get("success").asBoolean()).isTrue();
        assertThat(writer.get("serverVersion").asString()).isEqualTo("MySQL 8.4.13");
        assertThat(writer.at("/privilege/level").asString()).isEqualTo("WRITABLE");
        assertThat(unsupported.get("success").asBoolean()).isFalse();
        assertThat(unsupported.at("/failure/reason").asString()).isEqualTo("TIMEZONE_UNSUPPORTED");
    }

    // ---- roles (PRD §2.3, DoD 4): MYSQL bodies too -------------------------------------------------------

    @Test
    void writesWithMysqlBodiesAreAdminOnlyAndChangeNothing() throws Exception {
        long id = created(body(SampleMysql.READER, SampleMysql.READER_PASSWORD));
        Map<String, Object> before = row(id);
        clearInvocations(tester);
        for (String role : List.of("EDITOR", "VIEWER")) {
            ApiClient client = loginAs(createUser(role));
            long count = datasourceCount();

            assertError(client.send(post("/api/datasources", body(SampleMysql.READER, SampleMysql.READER_PASSWORD))),
                    403, "FORBIDDEN");
            assertError(client.send(put("/api/datasources/" + id, updateBody(id, Map.of("timezone", "Asia/Shanghai")))),
                    403, "FORBIDDEN");
            assertError(client.send(builder("/api/datasources/" + id).DELETE()), 403, "FORBIDDEN");
            Map<String, Object> form = body(SampleMysql.READER, SampleMysql.READER_PASSWORD);
            form.remove("name");
            assertError(client.send(post("/api/datasources/connection-test", form)), 403, "FORBIDDEN");

            assertThat(datasourceCount()).isEqualTo(count);
            assertThat(row(id)).isEqualTo(before);
        }
        verify(tester, never()).test(any());
        verify(tester, never()).checkTimeZone(any());
    }

    @Test
    void writesWithMysqlBodiesNeedASession() throws Exception {
        long id = created(body(SampleMysql.READER, SampleMysql.READER_PASSWORD));
        Map<String, Object> before = row(id);
        ApiClient anonymous = new ApiClient(port).withCsrf();
        long count = datasourceCount();

        assertError(anonymous.send(post("/api/datasources", body(SampleMysql.READER, SampleMysql.READER_PASSWORD))),
                401, "UNAUTHENTICATED");
        assertError(anonymous.send(put("/api/datasources/" + id, updateBody(id, Map.of("timezone", "Asia/Shanghai")))),
                401, "UNAUTHENTICATED");

        assertThat(datasourceCount()).isEqualTo(count);
        assertThat(row(id)).isEqualTo(before);
    }

    // ---- helpers ---------------------------------------------------------------------------------

    private static String uniqueName() {
        return "my-" + SEQUENCE.incrementAndGet() + "-" + System.nanoTime() % 100000;
    }

    private static Map<String, Object> body(String username, String password) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", uniqueName());
        body.put("type", "MYSQL");
        body.put("host", SampleMysql.host());
        body.put("port", SampleMysql.port());
        body.put("database", SampleMysql.DATABASE);
        body.put("username", username);
        body.put("password", password);
        body.put("timezone", "UTC");
        return body;
    }

    private static Map<String, Object> body(String username, String password, boolean acknowledge) {
        Map<String, Object> body = body(username, password);
        body.put("acknowledgeWriteRisk", acknowledge);
        return body;
    }

    /** bi_reader on the MySQL without time zone tables, time zone UTC. */
    private static Map<String, Object> noTablesBody() {
        MySQLContainer mysql = SampleMysql.withoutTimeZones();
        Map<String, Object> body = body(SampleMysql.READER, SampleMysql.READER_PASSWORD);
        body.put("host", mysql.getHost());
        body.put("port", mysql.getMappedPort(MySQLContainer.MYSQL_PORT));
        return body;
    }

    /** The stored datasource as a PUT body (password left empty), with {@code changes} applied. */
    private Map<String, Object> updateBody(long id, Map<String, Object> changes) {
        Map<String, Object> row = row(id);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", row.get("name"));
        body.put("type", row.get("type"));
        body.put("host", row.get("host"));
        body.put("port", row.get("port"));
        body.put("database", row.get("database_name"));
        body.put("username", row.get("username"));
        body.put("timezone", row.get("timezone"));
        body.put("description", row.get("description"));
        body.put("version", row.get("version"));
        body.putAll(changes);
        return body;
    }

    private long created(Map<String, Object> body) throws Exception {
        HttpResponse<String> response = admin.send(post("/api/datasources", body));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return JSON.readTree(response.body()).get("id").asLong();
    }

    private static String ok(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return response.body();
    }

    private Map<String, Object> row(long id) {
        return jdbc.sql("SELECT * FROM datasource WHERE id = ?").param(id).query().singleRow();
    }

    private long datasourceCount() {
        return jdbc.sql("SELECT count(*) FROM datasource").query(Long.class).single();
    }

    private long createUser(String role) {
        String username = "myuser" + SEQUENCE.incrementAndGet();
        return jdbc.sql("""
                INSERT INTO app_user (username, display_name, role, enabled, password_hash, password_changed_at,
                                      created_at, updated_at)
                VALUES (?, ?, ?, true, ?, now(), now(), now()) RETURNING id""")
                .params(username, "名字 " + username, role, passwords.encode(USER_PASSWORD))
                .query(Long.class).single();
    }

    private ApiClient loginAs(long userId) throws Exception {
        String username = jdbc.sql("SELECT username FROM app_user WHERE id = ?").param(userId).query(String.class).single();
        return login(username, USER_PASSWORD);
    }

    /** Signs in and fetches the rotated CSRF token; each login comes from its own client IP (rate limit). */
    private ApiClient login(String username, String password) throws Exception {
        ApiClient client = new ApiClient(port).withCsrf();
        int n = SEQUENCE.incrementAndGet();
        HttpResponse<String> response = client.send(post("/api/auth/login", Map.of("username", username, "password", password))
                .header("X-Forwarded-For", "198.20." + (n / 250 % 250) + "." + (n % 250 + 1)));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        client.withCsrf();
        return client;
    }

    private HttpRequest.Builder builder(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
    }

    private HttpRequest.Builder post(String path, Map<String, ?> body) {
        return builder(path).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }

    private HttpRequest.Builder put(String path, Map<String, ?> body) {
        return builder(path).header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }
}
