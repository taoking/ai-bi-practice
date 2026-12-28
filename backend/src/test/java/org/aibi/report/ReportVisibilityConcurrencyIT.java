package org.aibi.report;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.JsonNode;

/**
 * Saving who may see a report against concurrent deletes and saves (架构 §2.18.2, 按人可见范围设计 §3.3, §7.2), like {@code
 * DatasourceAccessConcurrencyIT}. Both sides are real requests. The test holds a lock that stops the first one at a
 * chosen point of its transaction, starts the second one, and lets go once both wait. A deadlock would end as a 500 of
 * one of the two.
 */
class ReportVisibilityConcurrencyIT extends ReportHttp {

    private static final long WAIT_SECONDS = 30;

    @Autowired
    TransactionTemplate transactions;

    /** Not the common pool: a blocked request must not hold up anything else, nor the other way round (#411). */
    private final ExecutorService threads = Executors.newFixedThreadPool(2);

    private long operatorId;
    /** Sends the saves; {@link #admin} sends the rest. */
    private ApiClient operator;
    private long formerGranter;
    private long added;
    private long kept;
    private long removed;
    private Dataset dataset;
    private long report;

    /** Who is deleted while the list is saved: it changes from (kept, removed) to (added, kept). */
    enum Deleted {
        OPERATOR, FORMER_GRANTER, ADDED, KEPT, REMOVED;

        long id(ReportVisibilityConcurrencyIT test) {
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
        SAVE_LAST,
        /** The save has locked the users and waits for the report. */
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
        operator = loginAs(operatorId);
        formerGranter = insertUser(Role.ADMIN);
        added = insertUser(Role.VIEWER);
        kept = insertUser(Role.EDITOR);
        removed = insertUser(Role.VIEWER);
        dataset = openDataset();
        long ownerId = insertUser(Role.EDITOR);
        report = createReport(dataset, ownerId);
        // More rows of the same users: with a foreign key to the granter his deletion would lock them in some order.
        for (long id : List.of(report, createReport(dataset, ownerId))) {
            for (long user : List.of(kept, removed)) {
                jdbc.sql("INSERT INTO report_visibility_user VALUES (?, ?, ?, 'former-granter', now())")
                        .params(id, user, formerGranter).update();
            }
        }
    }

    @AfterEach
    void stopThreads() throws Exception {
        threads.shutdownNow();
        assertThat(threads.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
    }

    @ParameterizedTest
    @MethodSource("deletesAndTimings")
    void saveAndDeleteOfAUserBothEnd(Deleted who, Timing timing) throws Exception {
        long deletedId = who.id(this);
        // Nothing refers to whoever adds users to a list, so the save does not hold up their deletion.
        boolean granter = who == Deleted.OPERATOR || who == Deleted.FORMER_GRANTER;
        String operatorName = jdbc.sql("SELECT username FROM app_user WHERE id = ?").param(operatorId)
                .query(String.class).single();

        Responses responses = overlap(timing, request("/api/users/" + deletedId).DELETE(),
                timing != Timing.SAVE_FIRST_HALFWAY || !granter);

        assertThat(responses.other().statusCode()).as(responses.other().body()).isEqualTo(204);
        HttpResponse<String> saved = responses.save();
        if (timing == Timing.SAVE_LAST && (who == Deleted.ADDED || who == Deleted.KEPT)) {
            // The only case that cannot be saved: a user of the new list is gone. Nothing of it was written.
            JsonNode error = assertError(saved, 400, "VALIDATION_FAILED");
            assertThat(error.at("/fieldErrors").size()).isOne();
            assertThat(error.at("/fieldErrors/0/field").asString())
                    .isEqualTo(who == Deleted.ADDED ? "userIds[0]" : "userIds[1]");
            assertThat(error.at("/fieldErrors/0/code").asString()).isEqualTo("NOT_FOUND");
            assertThat(visibilityAndVersion()).isEqualTo("UNPUBLISHED 0");
            assertThat(granters()).isEqualTo(who == Deleted.ADDED
                    ? Map.of(kept, formerGranter, removed, formerGranter) : Map.of(removed, formerGranter));
            assertThat(auditRows()).isEmpty();
            return;
        }

        assertThat(json(saved, 200).get("users").size()).isEqualTo(2);
        assertThat(visibilityAndVersion()).isEqualTo("SPECIFIC_USERS 1");
        // Rows outlive whoever added them and go with whom they are for.
        assertThat(granters()).isEqualTo(switch (who) {
            case ADDED -> Map.of(kept, formerGranter);
            case KEPT -> Map.of(added, operatorId);
            default -> Map.of(added, operatorId, kept, formerGranter);
        });
        assertThat(auditRows()).singleElement().satisfies(row -> {
            assertThat(row).containsEntry("actor_id", operatorId).containsEntry("actor_username", operatorName);
            JsonNode details = JSON.readTree(row.get("details").toString());
            assertThat(details.get("addedCount").asInt()).isOne();
            // Deleted before the lock: the delete took the row, the save removed none.
            int removals = who == Deleted.REMOVED && timing == Timing.SAVE_LAST ? 0 : 1;
            assertThat(details.get("removedCount").asInt()).isEqualTo(removals);
            assertThat(details.get("removedUsers").size()).isEqualTo(removals);
        });
    }

    /** What else changes the version of the report; both requests know version 0. */
    enum Other {
        UPDATE, PUBLISH, SAVE_VISIBILITY;

        HttpRequest.Builder request(ReportVisibilityConcurrencyIT test) {
            return switch (this) {
                case UPDATE -> test.update(test.report, uniqueName(), template(test.dataset), 0);
                case PUBLISH -> test.publishReport(test.report, 0);
                // Overlapping lists in opposite orders.
                case SAVE_VISIBILITY -> test.saveVisibility(test.report, ReportVisibility.ALL_USERS,
                        List.of(test.kept, test.removed, test.added), 0);
            };
        }
    }

    static Stream<Arguments> othersAndTimings() {
        return Arrays.stream(Other.values())
                .flatMap(other -> Arrays.stream(Timing.values()).map(timing -> Arguments.of(other, timing)));
    }

    /** One of the two wins, the other gets the new version and leaves nothing behind. */
    @ParameterizedTest
    @MethodSource("othersAndTimings")
    void ofTwoWritesOfTheSameVersionOneWins(Other other, Timing timing) throws Exception {
        Responses responses = overlap(timing, other.request(this), true);

        boolean saveWon = responses.save().statusCode() == 200;
        if (timing != Timing.SAVE_FIRST_HALFWAY) {
            assertThat(saveWon).isEqualTo(timing == Timing.SAVE_FIRST_WRITTEN);
        }
        json(saveWon ? responses.save() : responses.other(), 200);
        assertThat(assertError(saveWon ? responses.other() : responses.save(), 409, "VERSION_CONFLICT")
                .at("/details/currentVersion").asLong()).isOne();
        ReportVisibility expected = saveWon ? ReportVisibility.SPECIFIC_USERS
                : other == Other.UPDATE ? ReportVisibility.UNPUBLISHED : ReportVisibility.ALL_USERS;
        assertThat(visibilityAndVersion()).isEqualTo(expected + " 1");
        assertThat(granters()).isEqualTo(saveWon ? Map.of(added, operatorId, kept, formerGranter)
                : other == Other.SAVE_VISIBILITY ? Map.of(added, adminId, kept, formerGranter, removed, formerGranter)
                : Map.of(kept, formerGranter, removed, formerGranter));
        assertThat(auditRows()).hasSize(saveWon || other == Other.SAVE_VISIBILITY ? 1 : 0);
    }

    @ParameterizedTest
    @EnumSource(Timing.class)
    void saveAndDeleteOfTheReportBothEnd(Timing timing) throws Exception {
        Responses responses = overlap(timing, delete(report), true);

        assertThat(responses.other().statusCode()).as(responses.other().body()).isEqualTo(204);
        if (timing == Timing.SAVE_LAST) {
            assertThat(assertError(responses.save(), 404, "NOT_FOUND").at("/details/resourceType").asString())
                    .isEqualTo("REPORT");
        } else {
            json(responses.save(), 200);
        }
        assertThat(granters()).isEmpty();
        assertThat(auditRows()).hasSize(timing == Timing.SAVE_LAST ? 0 : 1);
    }

    /** Until the save is committed the reader is served and does not wait for it; the next request after it is refused. */
    @Test
    void aReaderIsOutFromTheRequestAfterTheSave() throws Exception {
        ApiClient reader = loginAs(removed);
        json(admin.send(saveVisibility(report, ReportVisibility.SPECIFIC_USERS, List.of(kept, removed), 0)), 200);

        Future<HttpResponse<String>> save = transactions.execute(status -> {
            jdbc.sql("LOCK TABLE audit_log IN SHARE MODE").update();
            Future<HttpResponse<String>> started = threads.submit(() -> operator.send(
                    saveVisibility(report, ReportVisibility.SPECIFIC_USERS, List.of(kept), 1)));
            awaitLockWaiters(1);
            // Not committed yet, and nobody who reads waits for it.
            json(sendUnchecked(reader, get(report)), 200);
            return started;
        });

        json(save.get(WAIT_SECONDS, TimeUnit.SECONDS), 200);
        assertError(reader.send(get(report)), 403, "RESOURCE_NOT_VISIBLE");
    }

    // ---- helpers -----------------------------------------------------------------------------------

    private record Responses(HttpResponse<String> save, HttpResponse<String> other) {
    }

    /**
     * Saves (added, kept) for specific users as the operator, and sends {@code other} as the administrator: the first
     * one until it waits for a lock of this test, then the second one, then lets go.
     *
     * @param secondWaits whether the second one waits for the first one or for this test; if not, it ends before the
     *                    first one goes on
     */
    private Responses overlap(Timing timing, HttpRequest.Builder other, boolean secondWaits) throws Exception {
        HttpRequest.Builder save = saveVisibility(report, ReportVisibility.SPECIFIC_USERS, List.of(added, kept), 0);
        List<Future<HttpResponse<String>>> started = new ArrayList<>();
        transactions.executeWithoutResult(status -> {
            jdbc.sql("SET LOCAL lock_timeout = '10s'").update();
            if (timing == Timing.SAVE_FIRST_HALFWAY) {
                jdbc.sql("SELECT id FROM report WHERE id = ? FOR UPDATE").param(report).query(Long.class).single();
            } else {
                jdbc.sql("LOCK TABLE audit_log IN SHARE MODE").update();
            }
            Runnable sendSave = () -> started.add(threads.submit(() -> operator.send(save)));
            Runnable sendOther = () -> started.add(threads.submit(() -> admin.send(other)));
            (timing == Timing.SAVE_LAST ? sendOther : sendSave).run();
            awaitLockWaiters(1);
            (timing == Timing.SAVE_LAST ? sendSave : sendOther).run();
            if (secondWaits) {
                awaitLockWaiters(2);
            } else {
                awaitEnd(started.get(1));
            }
        });
        HttpResponse<String> first = started.get(0).get(WAIT_SECONDS, TimeUnit.SECONDS);
        HttpResponse<String> second = started.get(1).get(WAIT_SECONDS, TimeUnit.SECONDS);
        return timing == Timing.SAVE_LAST ? new Responses(second, first) : new Responses(first, second);
    }

    private static void awaitEnd(Future<?> request) {
        try {
            request.get(WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static HttpResponse<String> sendUnchecked(ApiClient client, HttpRequest.Builder request) {
        try {
            return client.send(request);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private String visibilityAndVersion() {
        return jdbc.sql("SELECT visibility || ' ' || version FROM report WHERE id = ?").param(report)
                .query(String.class).single();
    }

    /** Who added them, by who is on the list. */
    private Map<Long, Long> granters() {
        Map<Long, Long> granters = new HashMap<>();
        jdbc.sql("SELECT user_id, granted_by_id FROM report_visibility_user WHERE report_id = ?").param(report)
                .query(rs -> {
                    granters.put(rs.getLong("user_id"), rs.getLong("granted_by_id"));
                });
        return granters;
    }

    private List<Map<String, Object>> auditRows() {
        return jdbc.sql("SELECT * FROM audit_log WHERE action = 'REPORT_VISIBILITY_CHANGED' AND target_id = ?")
                .param(report).query().listOfRows();
    }
}
