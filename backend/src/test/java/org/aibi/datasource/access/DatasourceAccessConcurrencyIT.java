package org.aibi.datasource.access;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.aibi.TestcontainersConfig;
import org.aibi.common.security.Role;
import org.aibi.datasource.metadata.MetadataSyncExecutor;
import org.aibi.support.ApiClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Saving grants against concurrent deletes and saves (架构 §2.14.5, CR-007 §6.3). Both sides are real requests. The test
 * holds a lock that stops the first one at a chosen point of its transaction, starts the second one, and lets go once
 * both wait. Whoever is deleted has acknowledged the datasource's write risk, so the delete updates the datasource
 * through {@code fk_datasource_write_risk_ack_by}: that is what deadlocks a save that writes the datasource before it
 * locks the users (a deadlock ends as a 500 of one of the two).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfig.class)
class DatasourceAccessConcurrencyIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String PASSWORD = "Pass-word-1";
    private static final long WAIT_SECONDS = 30;

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    PasswordEncoder passwords;

    @Autowired
    TransactionTemplate transactions;

    /** Same field name as in {@code DatasourceAuditIT}, so that both share one application context. */
    @MockitoBean
    MetadataSyncExecutor syncExecutor;

    /** Not the common pool: a blocked request must not hold up anything else, nor the other way round (#411). */
    private final ExecutorService threads = Executors.newFixedThreadPool(3);

    private long rootId;
    /** Sends the deletes. */
    private ApiClient root;
    private long operatorId;
    /** Sends the saves. */
    private ApiClient operator;
    private long formerGranter;
    private long added;
    private long kept;
    private long removed;
    private long datasource;

    /** Who is deleted while the grants are saved: the list changes from (kept, removed) to (added, kept). */
    enum Deleted {
        OPERATOR, FORMER_GRANTER, ADDED, KEPT, REMOVED;

        long id(DatasourceAccessConcurrencyIT test) {
            return switch (this) {
                case OPERATOR -> test.operatorId;
                case FORMER_GRANTER -> test.formerGranter;
                case ADDED -> test.added;
                case KEPT -> test.kept;
                case REMOVED -> test.removed;
            };
        }
    }

    /** How far the first request is when the second one starts. */
    enum Timing {
        /** The delete has done all its writes but not committed. */
        DELETE_FIRST,
        /** The save has locked the users and waits for the datasource. */
        SAVE_FIRST_HALFWAY,
        /** The save has done all its writes but not committed. */
        SAVE_FIRST_WRITTEN
    }

    static Stream<Arguments> deletesAndTimings() {
        return Arrays.stream(Deleted.values())
                .flatMap(deleted -> Arrays.stream(Timing.values()).map(timing -> Arguments.of(deleted, timing)));
    }

    @BeforeEach
    void setUp() throws Exception {
        rootId = jdbc.sql("SELECT id FROM app_user WHERE username = ?").param(TestcontainersConfig.ADMIN_USERNAME)
                .query(Long.class).single();
        root = login(TestcontainersConfig.ADMIN_USERNAME, TestcontainersConfig.ADMIN_PASSWORD);
        operatorId = insertUser(Role.ADMIN);
        operator = login(username(operatorId), PASSWORD);
        formerGranter = insertUser(Role.ADMIN);
        added = insertUser(Role.EDITOR);
        kept = insertUser(Role.EDITOR);
        removed = insertUser(Role.EDITOR);
        datasource = insertDatasource();
        insertGrant(datasource, kept);
        insertGrant(datasource, removed);
        // More rows of the same granter: with a foreign key on them his deletion would lock them in some order.
        insertGrant(insertDatasource(), kept);
    }

    @AfterEach
    void tearDown() throws Exception {
        threads.shutdownNow();
        assertThat(threads.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
    }

    @ParameterizedTest
    @MethodSource("deletesAndTimings")
    void saveAndDeleteOfAUserBothEnd(Deleted who, Timing timing) throws Exception {
        long deletedId = who.id(this);
        acknowledgeWriteRisk(deletedId);
        String operatorName = username(operatorId);
        HttpRequest.Builder save = save("GRANTED", List.of(added, kept), 0);
        HttpRequest.Builder delete = request("/api/users/" + deletedId).DELETE();

        HttpResponse<String> saved;
        HttpResponse<String> deleted;
        if (timing == Timing.DELETE_FIRST) {
            List<HttpResponse<String>> responses = overlap("LOCK TABLE audit_log IN SHARE MODE",
                    new Call(root, delete), new Call(operator, save));
            deleted = responses.get(0);
            saved = responses.get(1);
        } else {
            List<HttpResponse<String>> responses = overlap(timing == Timing.SAVE_FIRST_HALFWAY
                    ? "SELECT id FROM datasource WHERE id = " + datasource + " FOR UPDATE"
                    : "LOCK TABLE audit_log IN SHARE MODE", new Call(operator, save), new Call(root, delete));
            saved = responses.get(0);
            deleted = responses.get(1);
        }

        assertThat(deleted.statusCode()).as(deleted.body()).isEqualTo(204);
        assertThat(jdbc.sql("SELECT count(*) FROM app_user WHERE id = ?").param(deletedId).query(Long.class).single())
                .isZero();
        assertThat(jdbc.sql("SELECT write_risk_ack_by FROM datasource WHERE id = ?").param(datasource).query()
                .singleRow()).containsEntry("write_risk_ack_by", null);

        if (timing == Timing.DELETE_FIRST && (who == Deleted.ADDED || who == Deleted.KEPT)) {
            // The only case that cannot be saved: a user of the new list is gone. Nothing of it was written.
            assertThat(saved.statusCode()).as(saved.body()).isEqualTo(400);
            JsonNode error = JSON.readTree(saved.body());
            assertThat(error.at("/fieldErrors").size()).isOne();
            assertThat(error.at("/fieldErrors/0/field").asString())
                    .isEqualTo(who == Deleted.ADDED ? "userIds[0]" : "userIds[1]");
            assertThat(error.at("/fieldErrors/0/code").asString()).isEqualTo("NOT_FOUND");
            assertThat(modeAndVersion()).isEqualTo(Map.of("access_mode", "ALL_EDITORS", "version", 0L));
            assertThat(granters()).isEqualTo(who == Deleted.ADDED
                    ? Map.of(kept, formerGranter, removed, formerGranter) : Map.of(removed, formerGranter));
            assertThat(savedDetails()).isEmpty();
            return;
        }

        assertThat(saved.statusCode()).as(saved.body()).isEqualTo(200);
        assertThat(JSON.readTree(saved.body()).get("grants").size()).isEqualTo(2);
        assertThat(modeAndVersion()).isEqualTo(Map.of("access_mode", "GRANTED", "version", 1L));
        // Grants outlive whoever gave them and go with whoever has them.
        assertThat(granters()).isEqualTo(switch (who) {
            case ADDED -> Map.of(kept, formerGranter);
            case KEPT -> Map.of(added, operatorId);
            default -> Map.of(added, operatorId, kept, formerGranter);
        });
        assertThat(savedDetails()).singleElement().satisfies(row -> {
            assertThat(row).containsEntry("actor_id", operatorId).containsEntry("actor_username", operatorName);
            JsonNode details = JSON.readTree(row.get("details").toString());
            assertThat(details.get("addedCount").asInt()).isOne();
            // Deleted before the lock: the delete took his grant, the save removed none.
            int removals = who == Deleted.REMOVED && timing == Timing.DELETE_FIRST ? 0 : 1;
            assertThat(details.get("removedCount").asInt()).isEqualTo(removals);
            assertThat(details.get("removedUsers").size()).isEqualTo(removals);
        });
    }

    /** Overlapping lists in opposite orders: one save wins, the other gets the new version and leaves nothing. */
    @Test
    void ofTwoSavesWithTheSameVersionOneWins() throws Exception {
        List<HttpResponse<String>> responses = overlap("SELECT id FROM datasource WHERE id = " + datasource + " FOR UPDATE",
                new Call(operator, save("GRANTED", List.of(added, kept), 0)),
                new Call(root, save("GRANTED", List.of(kept, removed, added), 0)));

        assertThat(responses).extracting(HttpResponse::statusCode).containsExactlyInAnyOrder(200, 409);
        boolean operatorWon = responses.getFirst().statusCode() == 200;
        JsonNode conflict = JSON.readTree(responses.get(operatorWon ? 1 : 0).body());
        assertThat(conflict.get("code").asString()).isEqualTo("VERSION_CONFLICT");
        assertThat(conflict.at("/details/currentVersion").asLong()).isOne();
        assertThat(modeAndVersion()).isEqualTo(Map.of("access_mode", "GRANTED", "version", 1L));
        assertThat(granters()).isEqualTo(operatorWon ? Map.of(added, operatorId, kept, formerGranter)
                : Map.of(added, rootId, kept, formerGranter, removed, formerGranter));
        assertThat(savedDetails()).hasSize(1);
    }

    @ParameterizedTest
    @EnumSource(Timing.class)
    void saveAndDeleteOfTheDatasourceBothEnd(Timing timing) throws Exception {
        Call save = new Call(operator, save("GRANTED", List.of(added, kept), 0));
        Call delete = new Call(root, request("/api/datasources/" + datasource).DELETE());
        List<HttpResponse<String>> responses = switch (timing) {
            case DELETE_FIRST -> overlap("LOCK TABLE audit_log IN SHARE MODE", delete, save).reversed();
            case SAVE_FIRST_HALFWAY -> overlap("SELECT id FROM datasource WHERE id = " + datasource + " FOR UPDATE",
                    save, delete);
            case SAVE_FIRST_WRITTEN -> overlap("LOCK TABLE audit_log IN SHARE MODE", save, delete);
        };

        assertThat(responses).extracting(HttpResponse::statusCode)
                .containsExactly(timing == Timing.DELETE_FIRST ? 404 : 200, 204);
        assertThat(granters()).isEmpty();
        assertThat(savedDetails()).hasSize(timing == Timing.DELETE_FIRST ? 0 : 1);
    }

    // ---- helpers -----------------------------------------------------------------------------------

    private record Call(ApiClient client, HttpRequest.Builder request) {
    }

    /** Sends {@code first} until it waits for the lock of {@code blocker}, then {@code second}, then lets go. */
    private List<HttpResponse<String>> overlap(String blocker, Call first, Call second) throws Exception {
        List<Future<HttpResponse<String>>> started = new ArrayList<>();
        transactions.executeWithoutResult(status -> {
            jdbc.sql("SET LOCAL lock_timeout = '10s'").update();
            if (blocker.startsWith("SELECT")) {
                jdbc.sql(blocker).query(Long.class).single();
            } else {
                jdbc.sql(blocker).update();
            }
            started.add(threads.submit(() -> first.client().send(first.request())));
            awaitWaitingSessions(1);
            started.add(threads.submit(() -> second.client().send(second.request())));
            awaitWaitingSessions(2);
        });
        List<HttpResponse<String>> responses = new ArrayList<>();
        for (Future<HttpResponse<String>> future : started) {
            responses.add(future.get(WAIT_SECONDS, TimeUnit.SECONDS));
        }
        return responses;
    }

    /** Waits until that many sessions of the metadata database wait for a lock. */
    private void awaitWaitingSessions(int count) {
        long deadline = System.nanoTime() + Duration.ofSeconds(WAIT_SECONDS).toNanos();
        while (System.nanoTime() < deadline) {
            try {
                // Statistics are cached per transaction, so this runs on a connection of its own.
                int waiting = threads.submit(() -> jdbc.sql("""
                        SELECT count(*) FROM pg_stat_activity
                         WHERE datname = current_database() AND wait_event_type = 'Lock'""")
                        .query(Integer.class).single()).get(WAIT_SECONDS, TimeUnit.SECONDS);
                if (waiting >= count) {
                    return;
                }
                Thread.sleep(20);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError(count + " requests should wait for a lock");
    }

    private Map<String, Object> modeAndVersion() {
        return jdbc.sql("SELECT access_mode, version FROM datasource WHERE id = ?").param(datasource).query().singleRow();
    }

    /** Who gave the grant, by who has it. */
    private Map<Long, Long> granters() {
        Map<Long, Long> granters = new HashMap<>();
        jdbc.sql("SELECT user_id, granted_by_id FROM datasource_grant WHERE datasource_id = ?").param(datasource)
                .query(rs -> {
                    granters.put(rs.getLong("user_id"), rs.getLong("granted_by_id"));
                });
        return granters;
    }

    private List<Map<String, Object>> savedDetails() {
        return jdbc.sql("SELECT * FROM audit_log WHERE action = 'DATASOURCE_ACCESS_CHANGED' AND target_id = ?")
                .param(datasource).query().listOfRows();
    }

    private long insertUser(Role role) {
        String username = "race-" + SEQUENCE.incrementAndGet();
        return jdbc.sql("""
                INSERT INTO app_user (username, display_name, role, enabled, password_hash, password_changed_at,
                                      created_at, updated_at)
                VALUES (?, 'Race', ?, true, ?, now(), now(), now()) RETURNING id""")
                .params(username, role.name(), passwords.encode(PASSWORD)).query(Long.class).single();
    }

    private String username(long id) {
        return jdbc.sql("SELECT username FROM app_user WHERE id = ?").param(id).query(String.class).single();
    }

    private long insertDatasource() {
        return jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext,
                                        privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                VALUES (?, 'POSTGRESQL', 'db', 5432, 'shop', 'writer', 'v1:x', 'READ_ONLY', now(), ?, now(), now())
                RETURNING id""").params("race-" + SEQUENCE.incrementAndGet(), rootId).query(Long.class).single();
    }

    private void acknowledgeWriteRisk(long userId) {
        jdbc.sql("""
                UPDATE datasource SET privilege_level = 'WRITABLE', write_risk_ack_by = ?, write_risk_ack_by_name = 'Race',
                       write_risk_ack_at = now() WHERE id = ?""").params(userId, datasource).update();
    }

    private void insertGrant(long datasourceId, long userId) {
        jdbc.sql("INSERT INTO datasource_grant VALUES (?, ?, ?, 'former-granter', now())")
                .params(datasourceId, userId, formerGranter).update();
    }

    /** Each login comes from its own client IP (rate limit). */
    private ApiClient login(String username, String password) throws Exception {
        ApiClient client = new ApiClient(port).withCsrf();
        int n = SEQUENCE.incrementAndGet();
        HttpResponse<String> response = client.send(request("/api/auth/login")
                .header("X-Forwarded-For", "198.17." + n / 250 + "." + (n % 250 + 1))
                .POST(body(Map.of("username", username, "password", password))));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return client.withCsrf();
    }

    private HttpRequest.Builder request(String path) {
        return new ApiClient(port).request(path).header("Content-Type", "application/json");
    }

    private static HttpRequest.BodyPublisher body(Map<String, ?> body) {
        return HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body));
    }

    private HttpRequest.Builder save(String accessMode, List<Long> userIds, long version) {
        return request("/api/datasources/" + datasource + "/access")
                .PUT(body(Map.of("accessMode", accessMode, "userIds", userIds, "version", version)));
    }
}
