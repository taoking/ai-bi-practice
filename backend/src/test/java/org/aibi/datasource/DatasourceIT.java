package org.aibi.datasource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;
import java.util.stream.Stream;

import org.aibi.TestcontainersConfig;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.datasource.metadata.MetadataSyncExecutor;
import org.aibi.datasource.pool.DatasourcePoolRegistry;
import org.aibi.datasource.test.ConnectionTester;
import org.aibi.support.ApiClient;
import org.aibi.support.SamplePg;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.postgresql.PostgreSQLContainer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code /api/datasources*} over real HTTP with real logins, against postgres:18.7 as the metadata database and the
 * sample PG of US-18 as the datasource (PRD US-10, US-12, US-13, US-14, US-05 delete rule, §2.3, §2.5-§2.8;
 * 架构 §2.7.5, §2.7.6, §2.9; openapi tag {@code datasources}).
 *
 * <p>{@link ConnectionTester} and {@link CredentialCipher} are Mockito spies around the real beans, so a test can
 * prove that nothing connected and nothing was decrypted (架构 §2.7.6 必测). The background metadata sync after a
 * create is held back ({@link MetadataSyncExecutor} is a mock; metadata sync is tested in {@code MetadataSyncIT}).
 * {@link SaveHooks} wraps the real Spring Data JDBC repository so two updates reach {@code save} together.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "bi.datasource.connection-test-timeout-seconds=3")
@Import({TestcontainersConfig.class, DatasourceIT.SaveHooks.class})
@ExtendWith(OutputCaptureExtension.class)
class DatasourceIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String USER_PASSWORD = "Pass-word-1";
    private static final String OTHER_KEY = "ZmVkY2JhOTg3NjU0MzIxMGZlZGNiYTk4NzY1NDMyMTA=";

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    PasswordEncoder passwords;

    @Autowired
    PostgreSQLContainer metadb;

    @Autowired
    DatasourcePoolRegistry pools;

    @Autowired
    SaveHooks hooks;

    @MockitoSpyBean
    ConnectionTester tester;

    @MockitoSpyBean
    CredentialCipher cipher;

    /** Holds back the background sync after a create (US-16): it would connect and decrypt behind the tests' back. */
    @MockitoBean
    MetadataSyncExecutor syncExecutor;

    ApiClient admin;

    @BeforeEach
    void admin() throws Exception {
        admin = login(TestcontainersConfig.ADMIN_USERNAME, TestcontainersConfig.ADMIN_PASSWORD);
        clearInvocations(tester, cipher);
        when(syncExecutor.submit(any())).thenReturn(true);
    }

    @AfterEach
    void disarm() {
        hooks.disarm();
    }

    // ---- reads: 401 / 403 / EDITOR may read (PRD §1, §2.3) ---------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"/api/datasources", "/api/datasources/1", "/api/datasources/1/access"})
    void readsNeedASession(String path) throws Exception {
        assertError(new ApiClient(port).send(get(path)), 401, "UNAUTHENTICATED");
    }

    @Test
    void viewerCannotRead() throws Exception {
        long id = createReader();
        ApiClient viewer = loginAs(createUser("VIEWER"));

        assertError(viewer.send(get("/api/datasources")), 403, "FORBIDDEN");
        assertError(viewer.send(get("/api/datasources/" + id)), 403, "FORBIDDEN");
    }

    @Test
    void editorReadsListAndDetailWithoutSecrets() throws Exception {
        long id = createReader();
        ApiClient editor = loginAs(createUser("EDITOR"));

        HttpResponse<String> list = editor.send(get("/api/datasources?size=100"));
        HttpResponse<String> detail = editor.send(get("/api/datasources/" + id));

        assertThat(list.statusCode()).as(list.body()).isEqualTo(200);
        assertThat(detail.statusCode()).as(detail.body()).isEqualTo(200);
        for (String body : List.of(list.body(), detail.body())) {
            assertThat(body).doesNotContain(SamplePg.READER_PASSWORD, "v1:", "passwordCiphertext", "\"password\"");
        }
    }

    // ---- writes: 401 / 403 / CSRF and nothing changed (PRD §2.3 cases 1, 2, 5) -------------------

    enum WriteOp {
        CREATE, UPDATE, UPDATE_ACCESS, DELETE;

        HttpRequest.Builder request(DatasourceIT test, long target, long version) {
            return switch (this) {
                case CREATE -> test.post("/api/datasources", readerBody(uniqueName()));
                case UPDATE -> test.put("/api/datasources/" + target, test.updateBody(target, Map.of("name", uniqueName())));
                case UPDATE_ACCESS -> test.put("/api/datasources/" + target + "/access", accessBody("GRANTED", version));
                case DELETE -> test.builder("/api/datasources/" + target).DELETE();
            };
        }
    }

    static Stream<Arguments> writesAndNonAdminRoles() {
        return Stream.of(WriteOp.values()).flatMap(op -> Stream.of(Arguments.of(op, "EDITOR"), Arguments.of(op, "VIEWER")));
    }

    @ParameterizedTest
    @MethodSource("writesAndNonAdminRoles")
    void writesAreAdminOnlyAndChangeNothing(WriteOp op, String role) throws Exception {
        long target = createReader();
        Map<String, Object> before = row(target);
        long count = datasourceCount();
        ApiClient client = loginAs(createUser(role));

        assertError(client.send(op.request(this, target, version(target))), 403, "FORBIDDEN");

        assertThat(row(target)).isEqualTo(before);
        assertThat(datasourceCount()).isEqualTo(count);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CREATE", "UPDATE", "UPDATE_ACCESS", "DELETE"})
    void writesNeedASessionAndChangeNothing(WriteOp op) throws Exception {
        long target = createReader();
        Map<String, Object> before = row(target);
        long count = datasourceCount();

        assertError(new ApiClient(port).withCsrf().send(op.request(this, target, version(target))), 401, "UNAUTHENTICATED");

        assertThat(row(target)).isEqualTo(before);
        assertThat(datasourceCount()).isEqualTo(count);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CREATE", "UPDATE", "UPDATE_ACCESS", "DELETE"})
    void writesWithoutCsrfTokenAre403(WriteOp op) throws Exception {
        long target = createReader();
        Map<String, Object> before = row(target);

        assertError(admin.send(op.request(this, target, version(target)).header(ApiClient.CSRF_HEADER, "wrong")),
                403, "CSRF_INVALID");
        assertError(new ApiClient(port).sendRaw(op.request(this, target, version(target))), 403, "CSRF_INVALID");

        assertThat(row(target)).isEqualTo(before);
    }

    /** PRD §2.5: field errors come before the role check. */
    @Test
    void invalidBodyIs400EvenForAViewer() throws Exception {
        ApiClient viewer = loginAs(createUser("VIEWER"));
        Map<String, Object> body = readerBody(uniqueName());
        body.put("host", "db/x");

        assertFieldError(viewer.send(post("/api/datasources", body)), "host", "PATTERN");
    }

    // ---- create (US-10, US-12, US-13) ------------------------------------------------------------

    @Test
    void createReadOnlyAccountReturnsTheContractShape() throws Exception {
        String name = uniqueName();
        Map<String, Object> body = readerBody("  " + name + "  ");
        body.put("description", "示例库");
        body.put("timezone", "Asia/Shanghai");

        HttpResponse<String> response = admin.send(post("/api/datasources", body));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        JsonNode ds = JSON.readTree(response.body());
        assertThat(fieldNames(ds)).containsExactlyInAnyOrder("id", "name", "type", "host", "port", "database", "username",
                "passwordSet", "timezone", "description", "serverVersion", "privilege", "writeRiskAcknowledgement", "sync",
                "accessMode", "ownerId", "ownerName", "version", "createdAt", "updatedAt");
        assertThat(ds.get("name").asString()).isEqualTo(name);
        assertThat(ds.get("type").asString()).isEqualTo("POSTGRESQL");
        assertThat(ds.get("host").asString()).isEqualTo(SamplePg.host());
        assertThat(ds.get("port").asInt()).isEqualTo(SamplePg.port());
        assertThat(ds.get("database").asString()).isEqualTo(SamplePg.DATABASE);
        assertThat(ds.get("username").asString()).isEqualTo(SamplePg.READER);
        assertThat(ds.get("passwordSet").asBoolean()).isTrue();
        assertThat(ds.get("timezone").asString()).isEqualTo("Asia/Shanghai");
        assertThat(ds.get("description").asString()).isEqualTo("示例库");
        assertThat(ds.get("serverVersion").asString()).startsWith("PostgreSQL 18.7");
        assertThat(ds.at("/privilege/level").asString()).isEqualTo("READ_ONLY");
        assertThat(ds.at("/privilege/findings").size()).isZero();
        assertThat(ds.at("/privilege/checkedAt").asString()).endsWith("Z");
        assertThat(ds.get("writeRiskAcknowledgement").isNull()).isTrue();
        assertThat(ds.at("/sync/status").asString()).isEqualTo("NEVER");
        assertThat(ds.at("/sync/truncated").asBoolean()).isFalse();
        // optional DatasourceSync fields are null before the first sync and left out, not sent as null (#107)
        assertThat(fieldNames(ds.get("sync"))).containsExactlyInAnyOrder("status", "truncated");
        // Open as before until every module enforces grants (CR-007, #492).
        assertThat(ds.get("accessMode").asString()).isEqualTo("ALL_EDITORS");
        assertThat(ds.get("ownerId").asLong()).isEqualTo(adminId());
        assertThat(ds.get("ownerName").asString()).isEqualTo(displayName(adminId()));
        assertThat(ds.get("version").asLong()).isZero();
        assertThat(ds.get("createdAt").asString()).endsWith("Z");
        assertThat(response.body()).doesNotContain(SamplePg.READER_PASSWORD, "v1:");
        // The backend checked the account itself (US-12), not trusting an earlier test.
        verify(tester).test(any());
    }

    @Test
    void omittedTimezoneIsUtcAndDescriptionNull() throws Exception {
        Map<String, Object> body = readerBody(uniqueName());
        body.remove("timezone");

        JsonNode ds = JSON.readTree(created(body).body());

        assertThat(ds.get("timezone").asString()).isEqualTo("UTC");
        assertThat(ds.get("description").isNull()).isTrue();
    }

    /** US-13: the column holds a v1 AES-GCM ciphertext, never the password. */
    @Test
    void passwordIsStoredEncrypted() throws Exception {
        long id = createReader();

        String stored = jdbc.sql("SELECT password_ciphertext FROM datasource WHERE id = ?").param(id).query(String.class).single();

        assertThat(stored).startsWith("v1:").doesNotContain(SamplePg.READER_PASSWORD);
        assertThat(CredentialCipher.fromBase64Key(TestcontainersConfig.ENCRYPTION_KEY).decrypt(stored))
                .isEqualTo(SamplePg.READER_PASSWORD);
        assertThat(jdbc.sql("SELECT count(*) FROM datasource WHERE password_ciphertext LIKE ?")
                .param("%" + SamplePg.READER_PASSWORD + "%").query(Long.class).single()).isZero();
    }

    @Test
    void readOnlyFieldsInTheBodyAreIgnored() throws Exception {
        Map<String, Object> body = readerBody(uniqueName());
        body.put("id", 999999);
        body.put("ownerId", 999999);
        body.put("version", 42);
        body.put("createdAt", "2000-01-01T00:00:00Z");
        body.put("privilege", Map.of("level", "READ_ONLY"));
        body.put("passwordSet", false);
        body.put("accessMode", "GRANTED");
        body.put("somethingUnknown", "x");

        JsonNode ds = JSON.readTree(created(body).body());

        assertThat(ds.get("id").asLong()).isNotEqualTo(999999);
        assertThat(ds.get("ownerId").asLong()).isEqualTo(adminId());
        assertThat(ds.get("version").asLong()).isZero();
        assertThat(ds.get("createdAt").asString()).doesNotStartWith("2000");
        // The answer shows what was stored, not what was sent.
        assertThat(ds.get("accessMode").asString()).isEqualTo("ALL_EDITORS");
        assertThat(row(ds.get("id").asLong())).containsEntry("access_mode", "ALL_EDITORS");
    }

    @Test
    void writableAccountNeedsTheAcknowledgement(CapturedOutput output) throws Exception {
        String name = uniqueName();
        long count = datasourceCount();

        HttpResponse<String> refused = admin.send(post("/api/datasources", writerBody(name, false)));

        assertError(refused, 422, "DATASOURCE_WRITE_RISK_UNACKNOWLEDGED");
        JsonNode details = JSON.readTree(refused.body()).get("details");
        assertThat(details.get("level").asString()).isEqualTo("WRITABLE");
        assertThat(details.at("/findings/0/code").asString()).isEqualTo("TABLE_WRITE");
        assertThat(details.at("/findings/0/message").asString()).isEqualTo("对 sample.feedback 有 INSERT 权限");
        assertThat(datasourceCount()).isEqualTo(count);

        HttpResponse<String> saved = admin.send(post("/api/datasources", writerBody(name, true)));

        assertThat(saved.statusCode()).as(saved.body()).isEqualTo(201);
        JsonNode ds = JSON.readTree(saved.body());
        long id = ds.get("id").asLong();
        assertThat(ds.at("/privilege/level").asString()).isEqualTo("WRITABLE");
        assertThat(ds.at("/privilege/findings/0/code").asString()).isEqualTo("TABLE_WRITE");
        assertThat(ds.at("/writeRiskAcknowledgement/userId").asLong()).isEqualTo(adminId());
        assertThat(ds.at("/writeRiskAcknowledgement/userName").asString()).isEqualTo(displayName(adminId()));
        assertThat(ds.at("/writeRiskAcknowledgement/acknowledgedAt").asString()).endsWith("Z");
        assertThat(row(id)).containsEntry("write_risk_ack_by", adminId()).containsEntry("privilege_level", "WRITABLE");
        assertThat(row(id).get("write_risk_ack_at")).isNotNull();
        assertThat(output.getAll()).contains("datasource.write_risk_acknowledged datasourceId=" + id
                + " acknowledgedBy=" + adminId());
        assertThat(output.getAll()).doesNotContain(SamplePg.WRITER_PASSWORD);
    }

    @Test
    void superuserIsRefusedEvenWhenAcknowledged() throws Exception {
        Map<String, Object> body = readerBody(uniqueName());
        body.put("username", SamplePg.SUPERUSER);
        body.put("password", SamplePg.SUPERUSER_PASSWORD);
        body.put("acknowledgeWriteRisk", true);
        long count = datasourceCount();

        HttpResponse<String> response = admin.send(post("/api/datasources", body));

        assertError(response, 422, "DATASOURCE_SUPERUSER_FORBIDDEN");
        assertThat(JSON.readTree(response.body()).at("/details/level").asString()).isEqualTo("SUPERUSER");
        assertThat(JSON.readTree(response.body()).get("message").asString()).contains("只读账号");
        assertThat(datasourceCount()).isEqualTo(count);
    }

    @Test
    void wrongPasswordIsConnectionFailedWithTheReason() throws Exception {
        Map<String, Object> body = readerBody(uniqueName());
        body.put("password", "Wrong-Pass-987");

        HttpResponse<String> response = admin.send(post("/api/datasources", body));

        assertError(response, 422, "DATASOURCE_CONNECTION_FAILED");
        assertThat(JSON.readTree(response.body()).at("/details/reason").asString()).isEqualTo("AUTH_FAILED");
        assertThat(response.body()).doesNotContain("Wrong-Pass-987");
    }

    @Test
    void theMetadataDatabaseIsRefusedWithoutConnecting() throws Exception {
        Map<String, Object> byName = readerBody(uniqueName());
        byName.put("host", "metadb");
        Map<String, Object> byCoordinates = readerBody(uniqueName());
        byCoordinates.put("host", metadb.getHost());
        byCoordinates.put("port", metadb.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT));
        byCoordinates.put("database", metadb.getDatabaseName());

        assertError(admin.send(post("/api/datasources", byName)), 422, "DATASOURCE_TARGET_FORBIDDEN");
        assertError(admin.send(post("/api/datasources", byCoordinates)), 422, "DATASOURCE_TARGET_FORBIDDEN");
        verify(tester, never()).test(any());
    }

    @Test
    void namesAreUniqueIgnoringCase() throws Exception {
        String name = uniqueName();
        createReader(name);
        clearInvocations(tester);

        HttpResponse<String> response = admin.send(post("/api/datasources", readerBody(" " + name.toUpperCase() + " ")));

        assertError(response, 409, "DUPLICATE_NAME");
        assertThat(JSON.readTree(response.body()).at("/details/field").asString()).isEqualTo("name");
        // Checked before connecting (openapi createDatasource step 2).
        verify(tester, never()).test(any());
    }

    static Stream<Arguments> invalidCreateBodies() {
        return Stream.of(
                Arguments.of("name", "", "SIZE"),
                Arguments.of("name", "   ", "SIZE"),
                Arguments.of("name", "x".repeat(65), "SIZE"),
                Arguments.of("name", null, "REQUIRED"),
                Arguments.of("type", "ORACLE", "INVALID_VALUE"),
                Arguments.of("type", null, "REQUIRED"),
                Arguments.of("host", "db/x?ssl=false", "PATTERN"),
                Arguments.of("host", "", "PATTERN"),
                Arguments.of("host", "::1", "PATTERN"),
                Arguments.of("port", 0, "RANGE"),
                Arguments.of("port", 65536, "RANGE"),
                Arguments.of("database", "sample;drop", "PATTERN"),
                Arguments.of("database", "x".repeat(65), "PATTERN"),
                Arguments.of("username", "a b", "PATTERN"),
                Arguments.of("password", "", "REQUIRED"),
                Arguments.of("password", null, "REQUIRED"),
                Arguments.of("password", "x".repeat(257), "SIZE"),
                Arguments.of("timezone", "Mars/Olympus", "INVALID_VALUE"),
                Arguments.of("description", "x".repeat(501), "SIZE"));
    }

    @ParameterizedTest(name = "{0}={1}")
    @MethodSource("invalidCreateBodies")
    void invalidCreateBodiesAre400WithTheField(String field, Object value, String code) throws Exception {
        Map<String, Object> body = readerBody(uniqueName());
        body.put(field, value);

        assertFieldError(admin.send(post("/api/datasources", body)), field, code);
    }

    @Test
    void namesCountEmojiAsOneCharacter() throws Exception {
        String name = "😀".repeat(64);
        Map<String, Object> body = readerBody(name);

        JsonNode ds = JSON.readTree(created(body).body());

        assertThat(ds.get("name").asString()).isEqualTo(name);
        assertThat(jdbc.sql("DELETE FROM datasource WHERE id = ?").param(ds.get("id").asLong()).update()).isOne();
    }

    // ---- get and list (PRD §2.6) ---------------------------------------------------------------

    @Test
    void unknownDatasourceIs404WithResourceType() throws Exception {
        HttpResponse<String> response = admin.send(get("/api/datasources/999999999"));

        assertError(response, 404, "NOT_FOUND");
        assertThat(JSON.readTree(response.body()).at("/details/resourceType").asString()).isEqualTo("DATASOURCE");
    }

    @Test
    void listSearchesSortsAndPages() throws Exception {
        String token = "lst" + SEQUENCE.incrementAndGet();
        long b = createReader(token + "-B");
        long a = createReader(token + "-a");
        long c = createReader(token + "-c 50%");
        createReader("other-" + uniqueName());

        JsonNode byName = JSON.readTree(admin.send(get("/api/datasources?q=%20" + token.toUpperCase() + "%20&sort=name,asc")).body());
        JsonNode percent = JSON.readTree(admin.send(get("/api/datasources?q=" + token + "-c%2050%25")).body());
        JsonNode page2 = JSON.readTree(admin.send(get("/api/datasources?q=" + token + "&sort=name,asc&page=2&size=2")).body());

        assertThat(fieldNames(byName)).containsExactlyInAnyOrder("items", "page", "size", "total");
        assertThat(byName.get("total").asLong()).isEqualTo(3);
        assertThat(ids(byName)).containsExactly(a, b, c);
        assertThat(byName.at("/items/0/ownerName").asString()).isEqualTo(displayName(adminId()));
        assertThat(byName.at("/items/0/passwordSet").asBoolean()).isTrue();
        assertThat(ids(percent)).containsExactly(c);
        assertThat(ids(page2)).containsExactly(c);
        assertThat(page2.get("total").asLong()).isEqualTo(3);
    }

    @Test
    void sortsByEveryWhitelistedFieldAndRejectsOthers() throws Exception {
        for (String field : List.of("name", "type", "createdAt", "updatedAt")) {
            assertThat(admin.send(get("/api/datasources?sort=" + field + ",desc")).statusCode()).as(field).isEqualTo(200);
        }
        assertFieldError(admin.send(get("/api/datasources?sort=host,asc")), "sort", null);
        assertFieldError(admin.send(get("/api/datasources?size=101")), "size", null);
    }

    // ---- update (US-10, US-12, PRD §2.7) -------------------------------------------------------

    /**
     * Name, description, time zone only: saved without connecting or decrypting, even when the stored password could
     * not be decrypted any more; the earlier check result stays.
     */
    @Test
    void renamingNeitherConnectsNorDecrypts() throws Exception {
        long id = createReader();
        Map<String, Object> before = row(id);
        breakStoredPassword(id);
        clearInvocations(tester, cipher);

        HttpResponse<String> response = admin.send(put("/api/datasources/" + id,
                updateBody(id, Map.of("name", "renamed-" + uniqueName(), "description", "新描述", "timezone", "Asia/Tokyo"))));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        JsonNode ds = JSON.readTree(response.body());
        assertThat(ds.get("version").asLong()).isEqualTo((long) before.get("version") + 1);
        assertThat(ds.get("timezone").asString()).isEqualTo("Asia/Tokyo");
        assertThat(ds.get("description").asString()).isEqualTo("新描述");
        assertThat(row(id).get("privilege_checked_at")).isEqualTo(before.get("privilege_checked_at"));
        verify(tester, never()).test(any());
        verify(cipher, never()).decrypt(anyString());
    }

    @Test
    void descriptionLeftOutIsCleared() throws Exception {
        Map<String, Object> body = readerBody(uniqueName());
        body.put("description", "old");
        long id = JSON.readTree(created(body).body()).get("id").asLong();
        Map<String, Object> update = updateBody(id, Map.of());
        update.remove("description");

        JsonNode ds = JSON.readTree(admin.send(put("/api/datasources/" + id, update)).body());

        assertThat(ds.get("description").isNull()).isTrue();
    }

    /** 架构 §2.7.6 必测 for the update: each part of the target on its own, plus case; nothing connects or decrypts. */
    static Stream<Arguments> changedTargets() {
        return Stream.of(
                Arguments.of("host", "host", "127.0.0.2"),
                Arguments.of("host case", "host", "UPPER"),
                Arguments.of("port", "port", -1),
                Arguments.of("database", "database", "postgres"),
                Arguments.of("username", "username", SamplePg.WRITER));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("changedTargets")
    void changedTargetWithEmptyPasswordIsReentryRequired(String change, String field, Object value) throws Exception {
        long id = createReader();
        Map<String, Object> before = row(id);
        try (ServerSocket trap = new ServerSocket(0)) {
            trap.setSoTimeout(300);
            Object changed = switch (change) {
                case "host case" -> SamplePg.host().toUpperCase().equals(SamplePg.host())
                        ? SamplePg.host().toLowerCase() : SamplePg.host().toUpperCase();
                case "port" -> trap.getLocalPort();
                default -> value;
            };
            for (Object password : new Object[] {null, ""}) {
                Map<String, Object> body = updateBody(id, Map.of(field, changed));
                body.put("password", password);
                clearInvocations(tester, cipher);

                assertReentryRequired(admin.send(put("/api/datasources/" + id, body)));

                verify(tester, never()).test(any());
                verify(cipher, never()).decrypt(anyString());
                assertThat(row(id)).isEqualTo(before);
            }
            assertNothingConnected(trap);
        }
    }

    @Test
    void changingBackOrEnteringThePasswordProceeds() throws Exception {
        long id = createReader();
        assertReentryRequired(admin.send(put("/api/datasources/" + id, updateBody(id, Map.of("database", "postgres")))));

        HttpResponse<String> back = admin.send(put("/api/datasources/" + id, updateBody(id, Map.of("database", SamplePg.DATABASE))));
        assertThat(back.statusCode()).as(back.body()).isEqualTo(200);

        clearInvocations(tester);
        Map<String, Object> withPassword = updateBody(id, Map.of("database", "no_such_db"));
        withPassword.put("password", SamplePg.READER_PASSWORD);
        HttpResponse<String> entered = admin.send(put("/api/datasources/" + id, withPassword));
        // With the password it goes on to the real connection check (here: the database does not exist).
        assertError(entered, 422, "DATASOURCE_CONNECTION_FAILED");
        assertThat(JSON.readTree(entered.body()).at("/details/reason").asString()).isEqualTo("DATABASE_NOT_FOUND");
        verify(tester).test(any());
    }

    /** A new password re-checks the account; the stored ciphertext changes and the old pool closes after commit. */
    @Test
    void newPasswordReconnectsReencryptsAndEvictsThePool() throws Exception {
        long id = createReader();
        String oldCiphertext = ciphertext(id);
        Connection pooled = pools.borrow(id);
        clearInvocations(tester);
        try {
            Map<String, Object> body = updateBody(id, Map.of());
            body.put("password", SamplePg.READER_PASSWORD);

            HttpResponse<String> response = admin.send(put("/api/datasources/" + id, body));

            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            verify(tester).test(any());
            assertThat(ciphertext(id)).isNotEqualTo(oldCiphertext).startsWith("v1:");
            assertThat(pooled.isValid(2)).as("old pool closed after commit (US-14)").isFalse();
        } finally {
            pooled.close();
        }
        try (Connection fresh = pools.borrow(id)) {
            assertThat(fresh.isValid(2)).isTrue();
        }
    }

    @Test
    void renamingKeepsThePool() throws Exception {
        long id = createReader();
        try (Connection pooled = pools.borrow(id)) {
            HttpResponse<String> response = admin.send(put("/api/datasources/" + id,
                    updateBody(id, Map.of("name", uniqueName()))));

            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            assertThat(pooled.isValid(2)).isTrue();
        }
    }

    /** US-12: a change of connection settings is checked again; an earlier acknowledgement does not carry over. */
    @Test
    void earlierAcknowledgementIsNotReused() throws Exception {
        long id = JSON.readTree(created(writerBody(uniqueName(), true)).body()).get("id").asLong();
        Map<String, Object> before = row(id);
        Map<String, Object> body = updateBody(id, Map.of());
        body.put("password", SamplePg.WRITER_PASSWORD);

        assertError(admin.send(put("/api/datasources/" + id, body)), 422, "DATASOURCE_WRITE_RISK_UNACKNOWLEDGED");
        assertThat(row(id)).isEqualTo(before);

        body.put("acknowledgeWriteRisk", true);
        HttpResponse<String> acknowledged = admin.send(put("/api/datasources/" + id, body));
        assertThat(acknowledged.statusCode()).as(acknowledged.body()).isEqualTo(200);
        assertThat(JSON.readTree(acknowledged.body()).at("/writeRiskAcknowledgement/userId").asLong()).isEqualTo(adminId());
    }

    @Test
    void switchingToAReadOnlyAccountClearsTheAcknowledgement() throws Exception {
        long id = JSON.readTree(created(writerBody(uniqueName(), true)).body()).get("id").asLong();
        Map<String, Object> body = updateBody(id, Map.of("username", SamplePg.READER));
        body.put("password", SamplePg.READER_PASSWORD);

        JsonNode ds = JSON.readTree(admin.send(put("/api/datasources/" + id, body)).body());

        assertThat(ds.at("/privilege/level").asString()).isEqualTo("READ_ONLY");
        assertThat(ds.get("writeRiskAcknowledgement").isNull()).isTrue();
        assertThat(row(id).get("write_risk_ack_at")).isNull();
    }

    @Test
    void typeCannotChange() throws Exception {
        long id = createReader();

        assertFieldError(admin.send(put("/api/datasources/" + id, updateBody(id, Map.of("type", "MYSQL")))), "type",
                "IMMUTABLE");
    }

    @Test
    void updateNeedsVersionPortAndTimezone() throws Exception {
        long id = createReader();
        for (String field : List.of("version", "port", "timezone")) {
            Map<String, Object> body = updateBody(id, Map.of());
            body.remove(field);

            assertFieldError(admin.send(put("/api/datasources/" + id, body)), field, "REQUIRED");
        }
    }

    @Test
    void staleVersionIs409BeforeTheReentryRule() throws Exception {
        long id = createReader();
        long version = version(id);
        admin.send(put("/api/datasources/" + id, updateBody(id, Map.of("name", uniqueName()))));
        Map<String, Object> before = row(id);
        Map<String, Object> body = updateBody(id, Map.of("host", "elsewhere"));
        body.put("version", version);

        HttpResponse<String> response = admin.send(put("/api/datasources/" + id, body));

        assertError(response, 409, "VERSION_CONFLICT");
        assertThat(JSON.readTree(response.body()).at("/details/currentVersion").asLong()).isEqualTo(version + 1);
        assertThat(row(id)).isEqualTo(before);
    }

    @Test
    void updateToAnExistingNameIs409() throws Exception {
        String taken = uniqueName();
        createReader(taken);
        long id = createReader();

        HttpResponse<String> response = admin.send(put("/api/datasources/" + id,
                updateBody(id, Map.of("name", taken.toUpperCase()))));

        assertError(response, 409, "DUPLICATE_NAME");
        // Keeping the own name (any case) is fine.
        String own = (String) row(id).get("name");
        assertThat(admin.send(put("/api/datasources/" + id, updateBody(id, Map.of("name", own.toUpperCase())))).statusCode())
                .isEqualTo(200);
    }

    @Test
    void updateOfUnknownDatasourceIs404() throws Exception {
        Map<String, Object> body = readerBody(uniqueName());
        body.put("version", 0);

        assertError(admin.send(put("/api/datasources/999999999", body)), 404, "NOT_FOUND");
    }

    /** PRD §2.7: two updates with the same version reach the real {@code repository.save} together; one wins. */
    @Test
    void concurrentUpdatesWithTheSameVersionExactlyOneWins() throws Exception {
        long id = createReader();
        long version = version(id);
        ApiClient second = login(TestcontainersConfig.ADMIN_USERNAME, TestcontainersConfig.ADMIN_PASSWORD);
        AtomicInteger saved = hooks.barrier("save", 2);

        List<HttpResponse<String>> responses = parallel(
                () -> admin.send(put("/api/datasources/" + id, updateBody(id, Map.of("name", "one-" + uniqueName())))),
                () -> second.send(put("/api/datasources/" + id, updateBody(id, Map.of("name", "two-" + uniqueName())))));

        assertThat(saved).hasValue(2);
        assertThat(responses).extracting(HttpResponse::statusCode).containsExactlyInAnyOrder(200, 409);
        HttpResponse<String> winner = responses.stream().filter(r -> r.statusCode() == 200).findFirst().orElseThrow();
        HttpResponse<String> loser = responses.stream().filter(r -> r.statusCode() == 409).findFirst().orElseThrow();
        assertError(loser, 409, "VERSION_CONFLICT");
        assertThat(JSON.readTree(loser.body()).at("/details/currentVersion").asLong()).isEqualTo(version + 1);
        assertThat(row(id)).containsEntry("version", version + 1)
                .containsEntry("name", JSON.readTree(winner.body()).get("name").asString());
    }

    // ---- connection test with the stored password (US-11, #73) ----------------------------------

    static Stream<Arguments> changedConnectionTestTargets() {
        return Stream.of(Arguments.of("host"), Arguments.of("port"), Arguments.of("port left out"),
                Arguments.of("database"), Arguments.of("username"), Arguments.of("host case"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("changedConnectionTestTargets")
    void connectionTestWithAChangedTargetNeedsThePassword(String change) throws Exception {
        long id = createReader();
        try (ServerSocket trap = new ServerSocket(0)) {
            trap.setSoTimeout(300);
            Map<String, Object> form = testForm(id);
            switch (change) {
                case "host" -> form.put("host", "127.0.0.2");
                case "host case" -> form.put("host", SamplePg.host().toUpperCase().equals(SamplePg.host())
                        ? SamplePg.host().toLowerCase() : SamplePg.host().toUpperCase());
                case "port" -> form.put("port", trap.getLocalPort());
                case "port left out" -> form.remove("port");
                case "database" -> form.put("database", "postgres");
                default -> form.put("username", SamplePg.WRITER);
            }
            clearInvocations(tester, cipher);

            assertReentryRequired(admin.send(post("/api/datasources/connection-test", form)));

            verify(tester, never()).test(any());
            verify(cipher, never()).decrypt(anyString());
            assertNothingConnected(trap);
        }
    }

    @Test
    void connectionTestWithTheUnchangedTargetUsesTheStoredPassword() throws Exception {
        long id = createReader();

        HttpResponse<String> response = admin.send(post("/api/datasources/connection-test", testForm(id)));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(JSON.readTree(response.body()).at("/privilege/level").asString()).isEqualTo("READ_ONLY");
        verify(cipher).decrypt(anyString());
    }

    /**
     * US-13: after a key change the stored password cannot be decrypted: 500 {@code CREDENTIAL_DECRYPT_FAILED}, the
     * backend keeps running, and entering the password again recovers.
     */
    @Test
    void anotherKeyGivesCredentialDecryptFailedUntilThePasswordIsEnteredAgain() throws Exception {
        long id = createReader();
        breakStoredPassword(id);

        HttpResponse<String> failed = admin.send(post("/api/datasources/connection-test", testForm(id)));
        assertError(failed, 500, "CREDENTIAL_DECRYPT_FAILED");
        assertThat(JSON.readTree(failed.body()).get("message").asString()).contains("加密密钥").contains("重新填写");
        assertThat(admin.send(get("/api/health")).statusCode()).isEqualTo(200);

        Map<String, Object> reentered = updateBody(id, Map.of());
        reentered.put("password", SamplePg.READER_PASSWORD);
        HttpResponse<String> fixed = admin.send(put("/api/datasources/" + id, reentered));
        assertThat(fixed.statusCode()).as(fixed.body()).isEqualTo(200);

        HttpResponse<String> works = admin.send(post("/api/datasources/connection-test", testForm(id)));
        assertThat(works.statusCode()).as(works.body()).isEqualTo(200);
        assertThat(JSON.readTree(works.body()).get("success").asBoolean()).isTrue();
    }

    // ---- access (US-95): in the contract, refused until #485 ---------------------------------------

    /** Refused loudly and without a trace: a datasource must never look restricted while grants are not enforced. */
    @ParameterizedTest
    @ValueSource(strings = {"GRANTED", "ALL_EDITORS"})
    void accessUpdateIsRefusedAndChangesNothing(String accessMode) throws Exception {
        long id = createReader();
        long editorId = createUser("EDITOR");
        Map<String, Object> before = row(id);
        long auditRows = auditRows(id);

        HttpResponse<String> response = admin.send(put("/api/datasources/" + id + "/access",
                Map.of("accessMode", accessMode, "userIds", List.of(editorId), "version", version(id))));

        assertFieldError(response, "accessMode", "INVALID_VALUE");
        assertThat(JSON.readTree(response.body()).at("/fieldErrors/0/message").asString()).contains("暂不支持");
        assertThat(row(id)).isEqualTo(before);
        assertThat(jdbc.sql("SELECT count(*) FROM datasource_grant").query(Long.class).single()).isZero();
        assertThat(auditRows(id)).isEqualTo(auditRows);
    }

    @Test
    void accessUpdateChecksTheBodyLikeTheContract() throws Exception {
        String path = "/api/datasources/" + createReader() + "/access";

        HttpResponse<String> empty = admin.send(put(path, Map.of()));
        for (String field : List.of("accessMode", "userIds", "version")) {
            assertFieldError(empty, field, "REQUIRED");
        }
        assertFieldError(admin.send(put(path, Map.of("accessMode", "GRANTED", "version", 0,
                "userIds", LongStream.rangeClosed(1, 501).boxed().toList()))), "userIds", "SIZE");
        assertFieldError(admin.send(put(path, Map.of("accessMode", "GRANTED", "version", 0, "userIds", List.of(0)))),
                "userIds[0]", null);
    }

    @Test
    void accessReadIsRefusedAndAdminOnly() throws Exception {
        String path = "/api/datasources/" + createReader() + "/access";

        HttpResponse<String> response = admin.send(get(path));

        assertError(response, 400, "BAD_REQUEST");
        assertThat(JSON.readTree(response.body()).get("message").asString()).contains("暂不支持");
        assertError(loginAs(createUser("EDITOR")).send(get(path)), 403, "FORBIDDEN");
        assertError(loginAs(createUser("VIEWER")).send(get(path)), 403, "FORBIDDEN");
    }

    /** An ignored filter would answer the total of all datasources. */
    @Test
    void listRefusesTheAccessModeFilter() throws Exception {
        assertFieldError(admin.send(get("/api/datasources?accessMode=ALL_EDITORS")), "accessMode", "INVALID_VALUE");
        assertError(admin.send(get("/api/datasources?accessMode=NOPE")), 400, "BAD_REQUEST");
    }

    /** No endpoint stores GRANTED yet, so the row is changed directly. */
    @Test
    void storedAccessModeIsShownAndKeptByOtherUpdates() throws Exception {
        String name = uniqueName();
        long id = createReader(name);
        jdbc.sql("UPDATE datasource SET access_mode = 'GRANTED' WHERE id = ?").param(id).update();

        assertThat(JSON.readTree(admin.send(get("/api/datasources/" + id)).body()).get("accessMode").asString())
                .isEqualTo("GRANTED");
        assertThat(JSON.readTree(admin.send(get("/api/datasources?q=" + name)).body()).at("/items/0/accessMode")
                .asString()).isEqualTo("GRANTED");

        // Without and with new connection settings, which are saved on different paths; accessMode in the body is ignored.
        for (Map<String, Object> change : List.<Map<String, Object>>of(
                Map.of("description", "改描述", "accessMode", "ALL_EDITORS"),
                Map.of("password", SamplePg.READER_PASSWORD))) {
            HttpResponse<String> updated = admin.send(put("/api/datasources/" + id, updateBody(id, change)));

            assertThat(updated.statusCode()).as(updated.body()).isEqualTo(200);
            assertThat(JSON.readTree(updated.body()).get("accessMode").asString()).isEqualTo("GRANTED");
            assertThat(row(id)).containsEntry("access_mode", "GRANTED");
        }
    }

    // ---- delete (US-10, US-14) -----------------------------------------------------------------

    @Test
    void deleteRemovesTheDatasourceAndClosesItsPool() throws Exception {
        long id = createReader();
        Connection pooled = pools.borrow(id);
        try {
            HttpResponse<String> response = admin.send(builder("/api/datasources/" + id).DELETE());

            assertThat(response.statusCode()).as(response.body()).isEqualTo(204);
            assertThat(jdbc.sql("SELECT count(*) FROM datasource WHERE id = ?").param(id).query(Long.class).single()).isZero();
            assertThat(pooled.isValid(2)).as("pool closed after commit (US-14)").isFalse();
        } finally {
            pooled.close();
        }
        assertError(admin.send(get("/api/datasources/" + id)), 404, "NOT_FOUND");
        assertError(admin.send(builder("/api/datasources/" + id).DELETE()), 404, "NOT_FOUND");
    }

    // ---- users with datasources (US-05, moved here from #31) -------------------------------------

    @Test
    void deletingAUserWhoOwnsDatasourcesIs409WithTheReferences() throws Exception {
        long owner = createUser("ADMIN");
        ApiClient ownerClient = loginAs(owner);
        String name = uniqueName();
        HttpResponse<String> created = ownerClient.send(post("/api/datasources", readerBody(name)));
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        long datasource = JSON.readTree(created.body()).get("id").asLong();

        HttpResponse<String> response = admin.send(builder("/api/users/" + owner).DELETE());

        assertError(response, 409, "RESOURCE_IN_USE");
        JsonNode body = JSON.readTree(response.body());
        assertThat(body.get("message").asString()).contains("禁用");
        assertThat(body.at("/details/total").asLong()).isEqualTo(1);
        JsonNode ref = body.at("/details/references/0");
        assertThat(fieldNames(ref)).containsExactlyInAnyOrder("type", "id", "name", "ownerId", "ownerName");
        assertThat(ref.get("type").asString()).isEqualTo("DATASOURCE");
        assertThat(ref.get("id").asLong()).isEqualTo(datasource);
        assertThat(ref.get("name").asString()).isEqualTo(name);
        assertThat(ref.get("ownerId").asLong()).isEqualTo(owner);
        assertThat(ref.get("ownerName").asString()).isEqualTo(displayName(owner));
        assertThat(jdbc.sql("SELECT count(*) FROM app_user WHERE id = ?").param(owner).query(Long.class).single()).isOne();

        assertThat(admin.send(builder("/api/datasources/" + datasource).DELETE()).statusCode()).isEqualTo(204);
        assertThat(admin.send(builder("/api/users/" + owner).DELETE()).statusCode()).isEqualTo(204);
    }

    /** 数据模型 §3.2: the acknowledging user may be deleted; the ID becomes null, the name snapshot stays. */
    @Test
    void acknowledgementSurvivesTheDeletionOfTheAcknowledgingUser() throws Exception {
        long id = createReader();
        long otherAdmin = createUser("ADMIN");
        String otherName = displayName(otherAdmin);
        Map<String, Object> body = updateBody(id, Map.of("username", SamplePg.WRITER));
        body.put("password", SamplePg.WRITER_PASSWORD);
        body.put("acknowledgeWriteRisk", true);
        HttpResponse<String> updated = loginAs(otherAdmin).send(put("/api/datasources/" + id, body));
        assertThat(updated.statusCode()).as(updated.body()).isEqualTo(200);

        assertThat(admin.send(builder("/api/users/" + otherAdmin).DELETE()).statusCode()).isEqualTo(204);

        JsonNode ds = JSON.readTree(admin.send(get("/api/datasources/" + id)).body());
        assertThat(ds.at("/writeRiskAcknowledgement/userId").isNull()).isTrue();
        assertThat(ds.at("/writeRiskAcknowledgement/userName").asString()).isEqualTo(otherName);
        assertThat(ds.get("ownerId").asLong()).isEqualTo(adminId());
    }

    // ---- helpers ---------------------------------------------------------------------------------

    private static String uniqueName() {
        return "ds-" + SEQUENCE.incrementAndGet() + "-" + System.nanoTime() % 100000;
    }

    static Map<String, Object> readerBody(String name) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("type", "POSTGRESQL");
        body.put("host", SamplePg.host());
        body.put("port", SamplePg.port());
        body.put("database", SamplePg.DATABASE);
        body.put("username", SamplePg.READER);
        body.put("password", SamplePg.READER_PASSWORD);
        body.put("timezone", "UTC");
        return body;
    }

    private static Map<String, Object> writerBody(String name, boolean acknowledge) {
        Map<String, Object> body = readerBody(name);
        body.put("username", SamplePg.WRITER);
        body.put("password", SamplePg.WRITER_PASSWORD);
        body.put("acknowledgeWriteRisk", acknowledge);
        return body;
    }

    /** The detail as a PUT body (password left empty), with {@code changes} applied. */
    Map<String, Object> updateBody(long id, Map<String, Object> changes) {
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

    private Map<String, Object> testForm(long id) {
        Map<String, Object> row = row(id);
        Map<String, Object> form = new LinkedHashMap<>();
        form.put("datasourceId", id);
        form.put("type", row.get("type"));
        form.put("host", row.get("host"));
        form.put("port", row.get("port"));
        form.put("database", row.get("database_name"));
        form.put("username", row.get("username"));
        form.put("password", "");
        return form;
    }

    private HttpResponse<String> created(Map<String, Object> body) throws Exception {
        HttpResponse<String> response = admin.send(post("/api/datasources", body));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return response;
    }

    private long createReader() throws Exception {
        return createReader(uniqueName());
    }

    private long createReader(String name) throws Exception {
        return JSON.readTree(created(readerBody(name)).body()).get("id").asLong();
    }

    /** Re-encrypts the stored password with another key, as if BI_ENCRYPTION_KEY had been changed. */
    private void breakStoredPassword(long id) {
        String foreign = CredentialCipher.fromBase64Key(OTHER_KEY).encrypt(SamplePg.READER_PASSWORD);
        jdbc.sql("UPDATE datasource SET password_ciphertext = ? WHERE id = ?").params(foreign, id).update();
    }

    private String ciphertext(long id) {
        return jdbc.sql("SELECT password_ciphertext FROM datasource WHERE id = ?").param(id).query(String.class).single();
    }

    private Map<String, Object> row(long id) {
        return jdbc.sql("SELECT * FROM datasource WHERE id = ?").param(id).query().singleRow();
    }

    private long version(long id) {
        return jdbc.sql("SELECT version FROM datasource WHERE id = ?").param(id).query(Long.class).single();
    }

    private static Map<String, Object> accessBody(String accessMode, long version) {
        return Map.of("accessMode", accessMode, "userIds", List.of(), "version", version);
    }

    private long auditRows(long datasourceId) {
        return jdbc.sql("SELECT count(*) FROM audit_log WHERE target_type = 'DATASOURCE' AND target_id = ?")
                .param(datasourceId).query(Long.class).single();
    }

    private long datasourceCount() {
        return jdbc.sql("SELECT count(*) FROM datasource").query(Long.class).single();
    }

    private long adminId() {
        return jdbc.sql("SELECT id FROM app_user WHERE username = ?").param(TestcontainersConfig.ADMIN_USERNAME)
                .query(Long.class).single();
    }

    private String displayName(long userId) {
        return jdbc.sql("SELECT display_name FROM app_user WHERE id = ?").param(userId).query(String.class).single();
    }

    private long createUser(String role) {
        String username = "dsuser" + SEQUENCE.incrementAndGet();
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
                .header("X-Forwarded-For", "198.19." + (n / 250 % 250) + "." + (n % 250 + 1)));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        client.withCsrf();
        return client;
    }

    HttpRequest.Builder builder(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
    }

    private HttpRequest.Builder get(String path) {
        return builder(path).GET();
    }

    HttpRequest.Builder post(String path, Map<String, ?> body) {
        return builder(path).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }

    HttpRequest.Builder put(String path, Map<String, ?> body) {
        return builder(path).header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }

    private static List<Long> ids(JsonNode page) {
        List<Long> ids = new ArrayList<>();
        page.get("items").forEach(item -> ids.add(item.get("id").asLong()));
        return ids;
    }

    private static List<String> fieldNames(JsonNode node) {
        return node.propertyNames().stream().toList();
    }

    private static void assertNothingConnected(ServerSocket trap) throws Exception {
        try {
            trap.accept().close();
            throw new AssertionError("something connected to the changed target");
        } catch (SocketTimeoutException expected) {
            // nobody connected
        }
    }

    private static void assertReentryRequired(HttpResponse<String> response) {
        assertError(response, 400, "VALIDATION_FAILED");
        JsonNode errors = JSON.readTree(response.body()).get("fieldErrors");
        assertThat(errors).hasSize(1);
        assertThat(errors.at("/0/field").asString()).isEqualTo("password");
        assertThat(errors.at("/0/code").asString()).isEqualTo("REENTRY_REQUIRED");
        assertThat(errors.at("/0/message").asString()).contains("类型").contains("请重新输入密码");
    }

    private static void assertFieldError(HttpResponse<String> response, String field, String code) {
        assertError(response, 400, "VALIDATION_FAILED");
        List<String> matches = new ArrayList<>();
        JSON.readTree(response.body()).get("fieldErrors").forEach(e -> {
            if (e.get("field").asString().equals(field)) {
                matches.add(e.get("code").asString());
            }
        });
        assertThat(matches).as(response.body()).isNotEmpty();
        if (code != null) {
            assertThat(matches).as(response.body()).contains(code);
        }
        assertThat(response.body()).doesNotContain(SamplePg.READER_PASSWORD);
    }

    static void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        JsonNode json = JSON.readTree(response.body());
        assertThat(json.get("code").asString()).as(response.body()).isEqualTo(code);
        assertThat(json.get("message").asString()).isNotBlank();
        assertThat(json.get("requestId").asString()).isEqualTo(response.headers().firstValue("X-Request-Id").orElseThrow());
    }

    private interface Call<T> {
        T call() throws Exception;
    }

    @SafeVarargs
    private static <T> List<T> parallel(Call<T>... calls) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newFixedThreadPool(calls.length)) {
            List<Future<T>> futures = new ArrayList<>();
            for (Call<T> call : calls) {
                futures.add(executor.submit(() -> {
                    start.await();
                    return call.call();
                }));
            }
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
            return results;
        }
    }

    /** Wraps the real {@code DatasourceRepository} so a test can hold calls of a method and release them together. */
    static class SaveHooks implements BeanPostProcessor {

        private final Map<String, Runnable> hooks = new ConcurrentHashMap<>();

        AtomicInteger barrier(String method, int parties) {
            CyclicBarrier barrier = new CyclicBarrier(parties);
            AtomicInteger remaining = new AtomicInteger(parties);
            AtomicInteger passed = new AtomicInteger();
            hooks.put(method, () -> {
                if (remaining.getAndDecrement() > 0) {
                    try {
                        barrier.await(20, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                    passed.incrementAndGet();
                }
            });
            return passed;
        }

        void disarm() {
            hooks.clear();
        }

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) {
            if (bean instanceof DatasourceRepository repository) {
                return Proxy.newProxyInstance(DatasourceRepository.class.getClassLoader(),
                        new Class<?>[] {DatasourceRepository.class}, (proxy, method, args) -> {
                            Runnable hook = hooks.get(method.getName());
                            if (hook != null) {
                                hook.run();
                            }
                            try {
                                return method.invoke(repository, args);
                            } catch (InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
            }
            return bean;
        }
    }
}
