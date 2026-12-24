package org.aibi.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.aibi.TestcontainersConfig;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.aibi.user.api.LockedUser;
import org.aibi.user.api.UserDirectory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * {@link UserDirectory} against the real {@code app_user}: {@code findDisplayNames} (PRD §2.8, PR #80 review) and
 * {@code lockForGrant} (架构 §2.14.5, CR-007 §6.3), whose locks only a second session can show.
 */
@SpringBootTest
@Import(TestcontainersConfig.class)
@Timeout(value = 2, unit = TimeUnit.MINUTES)
class UserDirectoryIT {

    private static final long LOCK_TIMEOUT_SECONDS = 10;
    private static final long WAIT_SECONDS = 30;
    /** Not one of the users in these tests, so none of them is a self operation. */
    private static final CurrentUser ACTOR = new CurrentUser(-1, Role.ADMIN);

    @Autowired
    UserDirectory directory;

    @Autowired
    UserService service;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    TransactionTemplate transactions;

    /** The other sessions. Never the common pool: blocked tasks could take all of its threads (#411). */
    private final ExecutorService threads = Executors.newCachedThreadPool();

    @AfterEach
    void stopThreads() throws InterruptedException {
        threads.shutdownNow();
        assertThat(threads.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void displayNamesByIdWithoutMissingIds() {
        long first = insertUser("显示名 一");
        long second = insertUser("Second");
        long missing = -1;

        Map<Long, String> names = directory.findDisplayNames(List.of(first, second, missing, first));

        assertThat(names).containsOnly(Map.entry(first, "显示名 一"), Map.entry(second, "Second"));
    }

    @Test
    void onlyMissingIdsGiveAnEmptyMap() {
        assertThat(directory.findDisplayNames(List.of(-1L, -2L))).isEmpty();
        assertThat(directory.findDisplayNames(List.of())).isEmpty();
    }

    @Test
    void lockForGrantReturnsUsersAsStoredInIdOrder() {
        long editor = insertUser("编辑者", Role.EDITOR, true);
        long viewer = insertUser("Viewer", Role.VIEWER, true);
        long disabledAdmin = insertUser("Disabled", Role.ADMIN, false);

        Map<Long, LockedUser> locked = transactions.execute(status -> directory.lockForGrant(
                List.of(disabledAdmin, editor, -1L, viewer, editor, disabledAdmin)));

        // Not found: missing from the map. Listed twice: one entry.
        assertThat(locked).containsExactly(
                Map.entry(editor, new LockedUser(editor, username(editor), "编辑者", Role.EDITOR, true)),
                Map.entry(viewer, new LockedUser(viewer, username(viewer), "Viewer", Role.VIEWER, true)),
                Map.entry(disabledAdmin,
                        new LockedUser(disabledAdmin, username(disabledAdmin), "Disabled", Role.ADMIN, false)));
    }

    @Test
    void lockForGrantWithoutAnyUserIsEmpty() {
        transactions.executeWithoutResult(status -> {
            assertThat(directory.lockForGrant(List.of())).isEmpty();
            assertThat(directory.lockForGrant(List.of(-1L, -2L))).isEmpty();
        });
    }

    /** Without the caller's transaction the locks would be released at once, so it fails instead. */
    @Test
    void lockForGrantNeedsTheCallersTransaction() {
        long id = insertUser("No transaction");

        assertThatThrownBy(() -> directory.lockForGrant(List.of(id)))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> directory.lockForGrant(List.of()))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void deletingALockedUserWaitsForTheEndOfTheTransaction() throws Exception {
        long id = insertUser("Locked", Role.EDITOR, true);

        Future<?> delete = transactions.execute(status -> {
            assertThat(directory.lockForGrant(List.of(id))).containsOnlyKeys(id);
            Future<?> started = inOtherTransaction(() -> service.delete(id, ACTOR));
            awaitBlockedBy(backendPid());
            assertThat(started).isNotDone();
            return started;
        });

        delete.get(WAIT_SECONDS, TimeUnit.SECONDS);
        assertThat(exists(id)).isFalse();
    }

    /** {@code FOR KEY SHARE}, not {@code FOR SHARE}: the changes commit while the lock is still held. */
    @Test
    void changingALockedUserDoesNotWait() {
        long id = insertUser("Locked", Role.EDITOR, true);

        transactions.executeWithoutResult(status -> {
            directory.lockForGrant(List.of(id));

            get(inOtherTransaction(() -> service.update(id, new UserRequests.Update("Renamed", Role.VIEWER, 0L),
                    ACTOR)));
            get(inOtherTransaction(() -> service.disable(id, ACTOR)));

            assertThat(lockableForDelete(id)).as("still locked").isEmpty();
            // The next call reads the committed changes.
            assertThat(directory.lockForGrant(List.of(id))).containsExactly(
                    Map.entry(id, new LockedUser(id, username(id), "Renamed", Role.VIEWER, false)));
        });

        assertThat(lockableForDelete(id)).as("released").containsExactly(id);
    }

    /** The delete came first: the call waits for its outcome instead of returning a user that is about to go. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void lockForGrantWaitsForAnEarlierDelete(boolean committed) {
        long kept = insertUser("Kept", Role.EDITOR, true);
        long deleted = insertUser("Deleted", Role.EDITOR, true);

        Future<Map<Long, LockedUser>> lock = transactions.execute(status -> {
            service.delete(deleted, ACTOR);
            Future<Map<Long, LockedUser>> started = lockInOtherTransaction(List.of(deleted, kept));
            awaitBlockedBy(backendPid());
            if (!committed) {
                status.setRollbackOnly();
            }
            return started;
        });

        assertThat(get(lock).keySet()).containsExactlyElementsOf(committed ? List.of(kept) : List.of(kept, deleted));
    }

    /** Stopped at the middle user, the call holds the lower ID and has not touched the higher one. */
    @Test
    void lockForGrantLocksInIdOrder() {
        long low = insertUser("Low");
        long middle = insertUser("Middle");
        long high = insertUser("High");
        // Moves the row behind the others in the table, so a scan without ORDER BY meets it last.
        jdbc.sql("UPDATE app_user SET display_name = 'Low, moved' WHERE id = ?").param(low).update();

        Future<Map<Long, LockedUser>> lock = transactions.execute(status -> {
            service.delete(middle, ACTOR);
            Future<Map<Long, LockedUser>> started = lockInOtherTransaction(List.of(high, middle, low));
            awaitBlockedBy(backendPid());
            assertThat(lockableForDelete(low, high)).containsExactly(high);
            return started;
        });

        assertThat(get(lock).keySet()).containsExactly(low, high);
    }

    private Future<Map<Long, LockedUser>> lockInOtherTransaction(List<Long> ids) {
        return threads.submit(() -> transactions.execute(status -> {
            limitLockWaits();
            return directory.lockForGrant(ids);
        }));
    }

    private Future<?> inOtherTransaction(Runnable work) {
        return threads.submit(() -> transactions.executeWithoutResult(status -> {
            limitLockWaits();
            work.run();
        }));
    }

    /** A regression must fail the statement, not hang: the server gives up before the test does. */
    private void limitLockWaits() {
        jdbc.sql("SET LOCAL lock_timeout = '" + LOCK_TIMEOUT_SECONDS + "s'").update();
    }

    private static <T> T get(Future<T> future) {
        try {
            return future.get(WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (ExecutionException | TimeoutException e) {
            throw new AssertionError(e);
        }
    }

    private int backendPid() {
        return jdbc.sql("SELECT pg_backend_pid()").query(Integer.class).single();
    }

    /** Returns once another session waits for a lock that the session {@code pid} holds. */
    private void awaitBlockedBy(int pid) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LOCK_TIMEOUT_SECONDS);
        while (System.nanoTime() < deadline) {
            // Statistics are cached per transaction, so this runs on a connection of its own.
            boolean blocked = get(threads.submit(() -> jdbc.sql("""
                    SELECT EXISTS (SELECT 1 FROM pg_stat_activity
                                    WHERE datname = current_database() AND ? = ANY (pg_blocking_pids(pid)))""")
                    .param(pid).query(Boolean.class).single()));
            if (blocked) {
                return;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError("no session waits for " + pid);
    }

    /** The users among {@code ids} that a delete could lock right now, seen from another session. */
    private List<Long> lockableForDelete(Long... ids) {
        return get(threads.submit(() -> jdbc.sql(
                "SELECT id FROM app_user WHERE id IN (:ids) ORDER BY id FOR UPDATE SKIP LOCKED")
                .param("ids", List.of(ids)).query(Long.class).list()));
    }

    private boolean exists(long id) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM app_user WHERE id = ?)").param(id).query(Boolean.class).single();
    }

    private String username(long id) {
        return jdbc.sql("SELECT username FROM app_user WHERE id = ?").param(id).query(String.class).single();
    }

    private long insertUser(String displayName) {
        return insertUser(displayName, Role.VIEWER, true);
    }

    private long insertUser(String displayName, Role role, boolean enabled) {
        String username = "dir" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        return jdbc.sql("""
                INSERT INTO app_user (username, display_name, role, enabled, password_hash, password_changed_at,
                                      created_at, updated_at)
                VALUES (?, ?, ?, ?, '{noop}x', now(), now(), now()) RETURNING id""")
                .params(username, displayName, role.name(), enabled).query(Long.class).single();
    }
}
