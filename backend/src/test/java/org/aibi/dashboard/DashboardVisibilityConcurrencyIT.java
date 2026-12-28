package org.aibi.dashboard;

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
import java.util.stream.Stream;

import org.aibi.common.security.Role;
import org.aibi.support.ApiClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.JsonNode;

/**
 * Saving the visibility against concurrent deletes and saves (按人可见范围设计 §3.3). Both sides are real requests. The test
 * holds a lock that stops the first one at a chosen point of its transaction, starts the second one, and lets go once
 * that waits too or has got through. A deadlock ends as a 500 of one of the two.
 */
class DashboardVisibilityConcurrencyIT extends DashboardVisibilityFixtures {

    private static final long WAIT_SECONDS = 30;

    @Autowired
    TransactionTemplate transactions;

    /** Not the common pool: a blocked request must not hold up anything else, nor the other way round (#411). */
    private final ExecutorService threads = Executors.newFixedThreadPool(3);

    private long operatorId;
    /** Sends the saves of the visibility; {@link #admin} sends everything else. */
    private ApiClient operator;
    private long formerGranter;
    private long added;
    private long kept;
    private long removed;
    private String name;
    private long dashboard;

    /** Who is deleted while the list changes from (kept, removed) to (added, kept). */
    enum Deleted {
        OPERATOR, FORMER_GRANTER, ADDED, KEPT, REMOVED;

        long id(DashboardVisibilityConcurrencyIT test) {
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
        /** The other request has done all its writes but not committed. */
        OTHER_FIRST,
        /** The save has locked the users and waits for the dashboard. */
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
        operatorId = insertUser(Role.ADMIN);
        operator = login(operatorId);
        formerGranter = insertUser(Role.ADMIN);
        added = insertUser(Role.VIEWER);
        kept = insertUser(Role.VIEWER);
        removed = insertUser(Role.VIEWER);
        name = uniqueName();
        dashboard = insertDashboard(name, adminId, "ALL_USERS", List.of(), List.of());
        insertMember(dashboard, kept);
        insertMember(dashboard, removed);
        // Another list with the same users.
        insertMember(insertDashboard(uniqueName(), adminId, "SPECIFIC_USERS", List.of(), List.of()), kept);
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
        String operatorName = username(operatorId);
        List<HttpResponse<String>> responses = overlap(timing, request("/api/users/" + deletedId).DELETE());
        HttpResponse<String> saved = responses.get(0);

        assertThat(responses.get(1).statusCode()).as(responses.get(1).body()).isEqualTo(204);
        assertThat(jdbc.sql("SELECT count(*) FROM app_user WHERE id = ?").param(deletedId).query(Long.class).single())
                .isZero();

        if (timing == Timing.OTHER_FIRST && (who == Deleted.ADDED || who == Deleted.KEPT)) {
            // The only case that cannot be saved: a user of the new list is gone. Nothing of it was written.
            assertFieldErrors(saved, (who == Deleted.ADDED ? "userIds[0]" : "userIds[1]") + " NOT_FOUND");
            assertThat(row(dashboard)).containsEntry("visibility", "ALL_USERS").containsEntry("version", 0L);
            assertThat(granters()).isEqualTo(who == Deleted.ADDED
                    ? Map.of(kept, formerGranter, removed, formerGranter) : Map.of(removed, formerGranter));
            assertThat(audits()).isEmpty();
            return;
        }

        assertThat(json(saved, 200).get("users")).hasSize(2);
        assertThat(row(dashboard)).containsEntry("visibility", "SPECIFIC_USERS").containsEntry("version", 1L);
        // Entries outlive whoever made them and go with whoever is on the list.
        assertThat(granters()).isEqualTo(switch (who) {
            case ADDED -> Map.of(kept, formerGranter);
            case KEPT -> Map.of(added, operatorId);
            default -> Map.of(added, operatorId, kept, formerGranter);
        });
        assertThat(audits()).singleElement().satisfies(row -> {
            assertThat(row).containsEntry("actor_id", operatorId).containsEntry("actor_username", operatorName);
            JsonNode details = JSON.readTree(row.get("details").toString());
            assertThat(details.get("addedCount").asInt()).isOne();
            // Deleted before the lock: the delete took the entry, the save removed none.
            int removals = who == Deleted.REMOVED && timing == Timing.OTHER_FIRST ? 0 : 1;
            assertThat(details.get("removedCount").asInt()).isEqualTo(removals);
            assertThat(details.get("removedUsers")).hasSize(removals);
        });
    }

    /** Content and visibility have one version: whoever comes second is told so and changes nothing. */
    @ParameterizedTest
    @EnumSource(Timing.class)
    void ofASaveOfTheContentAndOneOfTheVisibilityOneWins(Timing timing) throws Exception {
        List<HttpResponse<String>> responses = overlap(timing, update(dashboard, List.of(), List.of(), 0));

        boolean visibilityWon = responses.get(0).statusCode() == 200;
        // Halfway, neither holds the dashboard: either may get it first.
        if (timing != Timing.SAVE_FIRST_HALFWAY) {
            assertThat(visibilityWon).isEqualTo(timing == Timing.SAVE_FIRST_WRITTEN);
        }
        json(responses.get(visibilityWon ? 0 : 1), 200);
        assertConflict(responses.get(visibilityWon ? 1 : 0));
        assertThat(row(dashboard)).containsEntry("version", 1L)
                .containsEntry("visibility", visibilityWon ? "SPECIFIC_USERS" : "ALL_USERS");
        assertThat(row(dashboard).get("name").equals(name)).isEqualTo(visibilityWon);
        assertThat(granters().keySet()).containsExactlyInAnyOrder(kept, visibilityWon ? added : removed);
        assertThat(audits()).hasSize(visibilityWon ? 1 : 0);
    }

    /** Overlapping lists in opposite orders: one save wins, the other gets the new version and leaves nothing. */
    @Test
    void ofTwoSavesOfTheVisibilityOneWins() throws Exception {
        List<HttpResponse<String>> responses = overlap(Timing.SAVE_FIRST_HALFWAY,
                saveVisibility(dashboard, "SPECIFIC_USERS", List.of(kept, removed, added), 0));

        boolean operatorWon = responses.get(0).statusCode() == 200;
        json(responses.get(operatorWon ? 0 : 1), 200);
        assertConflict(responses.get(operatorWon ? 1 : 0));
        assertThat(granters()).isEqualTo(operatorWon ? Map.of(added, operatorId, kept, formerGranter)
                : Map.of(added, adminId, kept, formerGranter, removed, formerGranter));
        assertThat(audits()).hasSize(1);
    }

    @ParameterizedTest
    @EnumSource(Timing.class)
    void saveAndDeleteOfTheDashboardBothEnd(Timing timing) throws Exception {
        List<HttpResponse<String>> responses = overlap(timing, request("/api/dashboards/" + dashboard).DELETE());

        assertThat(responses.get(1).statusCode()).as(responses.get(1).body()).isEqualTo(204);
        assertThat(responses.get(0).statusCode()).as(responses.get(0).body()).isIn(
                timing == Timing.OTHER_FIRST ? List.of(404) : timing == Timing.SAVE_FIRST_WRITTEN ? List.of(200)
                        : List.of(200, 404));
        assertThat(members(dashboard)).isEmpty();
        assertThat(audits()).hasSize(responses.get(0).statusCode() == 200 ? 1 : 0);
    }

    /** One after the other, as two people with the same page open would. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aPageOpenedBeforeTheOtherSaveIsToldTheCurrentVersion(boolean visibilityFirst) throws Exception {
        HttpRequest.Builder visibility = saveVisibility(dashboard, "SPECIFIC_USERS", List.of(added), 0);
        HttpRequest.Builder content = update(dashboard, List.of(), List.of(), 0);

        json(admin.send(visibilityFirst ? visibility : content), 200);
        assertConflict(admin.send(visibilityFirst ? content : visibility));
    }

    // ---- helpers -----------------------------------------------------------------------------------------

    private static void assertConflict(HttpResponse<String> response) {
        assertError(response, 409, "VERSION_CONFLICT");
        assertThat(JSON.readTree(response.body()).at("/details/currentVersion").asLong()).isOne();
    }

    /** The operator's save of (added, kept) and {@code other} by the administrator; answers in this order. */
    private List<HttpResponse<String>> overlap(Timing timing, HttpRequest.Builder other) throws Exception {
        Call save = new Call(operator, saveVisibility(dashboard, "SPECIFIC_USERS", List.of(added, kept), 0));
        Call second = new Call(admin, other);
        return switch (timing) {
            case OTHER_FIRST -> overlap("LOCK TABLE audit_log IN SHARE MODE", second, save).reversed();
            case SAVE_FIRST_HALFWAY -> overlap("SELECT id FROM dashboard WHERE id = " + dashboard + " FOR UPDATE", save,
                    second);
            case SAVE_FIRST_WRITTEN -> overlap("LOCK TABLE audit_log IN SHARE MODE", save, second);
        };
    }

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
            awaitWaiting(1, null);
            started.add(threads.submit(() -> second.client().send(second.request())));
            awaitWaiting(2, started.getLast());
        });
        List<HttpResponse<String>> responses = new ArrayList<>();
        for (Future<HttpResponse<String>> future : started) {
            responses.add(future.get(WAIT_SECONDS, TimeUnit.SECONDS));
        }
        return responses;
    }

    /**
     * Until that many sessions of the metadata database wait for a lock, or the second request is over: a save locks
     * neither the operator nor whoever made the entries, so their deletion does not have to wait for it.
     */
    private void awaitWaiting(int count, Future<?> second) {
        long deadline = System.nanoTime() + Duration.ofSeconds(WAIT_SECONDS).toNanos();
        while (System.nanoTime() < deadline) {
            try {
                // Statistics are cached per transaction, so this runs on a connection of its own.
                int waiting = threads.submit(() -> jdbc.sql("""
                        SELECT count(*) FROM pg_stat_activity
                         WHERE datname = current_database() AND wait_event_type = 'Lock'""")
                        .query(Integer.class).single()).get(WAIT_SECONDS, TimeUnit.SECONDS);
                if (waiting >= count || (second != null && second.isDone())) {
                    return;
                }
                Thread.sleep(20);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError(count + " requests should wait for a lock");
    }

    private void insertMember(long id, long user) {
        jdbc.sql("INSERT INTO dashboard_visibility_user VALUES (?, ?, ?, 'former-granter', now())")
                .params(id, user, formerGranter).update();
    }

    /** Who made the entry, by who is on the list. */
    private Map<Long, Long> granters() {
        Map<Long, Long> granters = new HashMap<>();
        members(dashboard).forEach(m -> granters.put((Long) m.get("user_id"), (Long) m.get("granted_by_id")));
        return granters;
    }

    private List<Map<String, Object>> audits() {
        return jdbc.sql("SELECT * FROM audit_log WHERE action = 'DASHBOARD_VISIBILITY_CHANGED' AND target_id = ?")
                .param(dashboard).query().listOfRows();
    }
}
