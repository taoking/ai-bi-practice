package org.aibi.datasource.metadata;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.aibi.TestcontainersConfig;
import org.aibi.common.audit.AuditAction;
import org.aibi.common.audit.AuditRecorder;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.support.ApiClient;
import org.aibi.support.SamplePg;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Audit rows of a metadata sync over real HTTP (PRD US-93, CR-005 §3.5, 架构 §2.13.3; openapi
 * {@code AuditLog.details}): one row for the start and one for the end, joined by {@code runId}; what happens when
 * each of them cannot be written; and a delete arriving at any point of a sync.
 *
 * <p>The background sync after a create runs on a thread of its own, without the MDC copy of the real
 * {@link MetadataSyncExecutor}, and the create waits for it: who and which request must come from the origin handed
 * over, not from the thread.
 *
 * <p>A regression here can mean waiting for a lock that is never released. The lock timeout ends that on the server, so
 * it does not hold up the next tests either; the JUnit timeout covers every other wait.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.datasource.hikari.connection-init-sql=SET lock_timeout = '20s'")
@Timeout(value = 2, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
@ExtendWith(OutputCaptureExtension.class)
@Import(TestcontainersConfig.class)
class MetadataSyncAuditIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final String CLIENT_IP = "203.0.113.69";
    private static final long WAIT_SECONDS = 30;
    private static final String STARTED = "DATASOURCE_SYNC_STARTED";
    private static final String FINISHED = "DATASOURCE_SYNC_FINISHED";

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    CredentialCipher cipher;

    @Autowired
    TransactionTemplate transactions;

    @Autowired
    MetadataSyncService service;

    @Autowired
    MetadataSyncProperties properties;

    @MockitoSpyBean
    SourceMetadataReader reader;

    @MockitoSpyBean
    AuditRecorder recorder;

    @MockitoBean
    MetadataSyncExecutor executor;

    /**
     * A thread for every task that may block. Never the common pool: with few CPUs the blocked tasks take all of its
     * threads, and the request that would release them is not sent any more.
     */
    private final ExecutorService threads = Executors.newCachedThreadPool();

    private ApiClient admin;
    private long adminId;

    @BeforeEach
    @Timeout(value = 2, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void signIn() throws Exception {
        when(executor.submit(any())).thenAnswer(invocation -> {
            CompletableFuture.runAsync(invocation.getArgument(0), threads).get(WAIT_SECONDS, TimeUnit.SECONDS);
            return true;
        });
        admin = login();
        adminId = jdbc.sql("SELECT id FROM app_user WHERE username = ?").param(TestcontainersConfig.ADMIN_USERNAME)
                .query(Long.class).single();
    }

    @AfterEach
    @Timeout(value = 2, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void cleanUp() throws Exception {
        threads.shutdownNow();
        boolean ended = threads.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS);
        acceptAuditRows();
        assertThat(ended).as("every task of the test has ended").isTrue();
    }

    private void acceptAuditRows() {
        jdbc.sql("ALTER TABLE audit_log DROP CONSTRAINT IF EXISTS ck_test_reject").update();
    }

    // ---- the two rows ------------------------------------------------------------------------------

    @Test
    void manualSyncLeavesItsStartAndItsEnd() throws Exception {
        long id = savePg();

        HttpResponse<String> response = sync(id);

        assertThat(status(response)).isEqualTo("SUCCEEDED");
        List<Map<String, Object>> rows = rows(id);
        assertThat(rows).hasSize(2).allSatisfy(row -> assertByAdmin(row, id, name(id), response));
        assertThat(rows).extracting(row -> row.get("action")).containsExactly(STARTED, FINISHED);
        assertThat(details(rows.get(0))).isEqualTo(json(Map.of("trigger", "MANUAL", "runId", 1)));
        assertThat(details(rows.get(1))).isEqualTo(json(Map.of("trigger", "MANUAL", "runId", 1, "result", "SUCCEEDED",
                "tableCount", 5, "columnCount", SampleScripts.expectedColumnCount(), "truncated", false)));

        // The next round has its own number.
        sync(id);
        assertThat(rows(id)).extracting(row -> details(row).get("runId").asLong()).containsExactly(1L, 1L, 2L, 2L);
        assertThat(runId(id)).isEqualTo(2);
    }

    /** US-10: the first sync belongs to whoever created the datasource, in the request that created it. */
    @Test
    void firstSyncAfterACreateIsRecordedForTheCreator() throws Exception {
        HttpResponse<String> created = create(uniqueName());

        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        assertThat(JSON.readTree(created.body()).at("/sync/status").asString()).isEqualTo("NEVER");
        long id = JSON.readTree(created.body()).get("id").asLong();
        List<Map<String, Object>> rows = rows(id);
        assertThat(rows).extracting(row -> row.get("action")).containsExactly("DATASOURCE_CREATED", STARTED, FINISHED);
        assertThat(rows).allSatisfy(row -> assertByAdmin(row, id, name(id), created));
        assertThat(details(rows.get(1))).isEqualTo(json(Map.of("trigger", "AUTO", "runId", 1)));
        assertThat(details(rows.get(2)).get("trigger").asString()).isEqualTo("AUTO");
        assertThat(details(rows.get(2)).get("result").asString()).isEqualTo("SUCCEEDED");
    }

    /** {@code truncated} and the counts are those of what was kept. */
    @Test
    void truncatedSyncSaysSo() throws Exception {
        long id = savePg();
        doAnswer(invocation -> reader.read(invocation.getArgument(0), 2, invocation.getArgument(2)))
                .doCallRealMethod().when(reader).read(any(), anyInt(), any());

        assertThat(status(sync(id))).isEqualTo("SUCCEEDED");

        JsonNode finished = details(rows(id).getLast());
        assertThat(finished.get("truncated").asBoolean()).isTrue();
        assertThat(finished.get("tableCount").asInt()).isEqualTo(2);
    }

    /** Called without a signed-in user, e.g. by a future schedule: recorded as SYSTEM, not skipped and no error. */
    @Test
    void syncWithoutASignedInUserIsRecordedAsSystem() {
        long id = savePg();

        assertThat(service.sync(id).status()).isEqualTo(SyncStatus.SUCCEEDED);

        assertThat(rows(id)).hasSize(2).allSatisfy(row -> assertThat(row)
                .containsEntry("actor_type", "SYSTEM").containsEntry("actor_id", null)
                .containsEntry("actor_username", null).containsEntry("actor_role", null)
                .containsEntry("client_ip", null).containsEntry("request_id", null)
                .containsEntry("target_name", name(id)));
    }

    /**
     * While the datasource is read (up to minutes) no transaction of the metadata database is open: the start row is
     * committed, and a rename does not wait. Both rows keep the name the sync started with.
     */
    @Test
    void readingHoldsNoTransactionAndARenameMeanwhileDoesNotChangeTheRows() throws Exception {
        long id = savePg();
        String name = name(id);
        AtomicReference<List<Object>> seen = new AtomicReference<>();
        doAnswer(invocation -> {
            boolean inTransaction = TransactionSynchronizationManager.isActualTransactionActive();
            // Another thread has another connection: it only sees what is committed.
            seen.set(CompletableFuture.supplyAsync(() -> List.<Object>of(inTransaction, openTransactions(),
                    actions(id), jdbc.sql("UPDATE datasource SET name = ? WHERE id = ?").params(uniqueName(), id).update()),
                    threads)
                    .get(WAIT_SECONDS, TimeUnit.SECONDS));
            return invocation.callRealMethod();
        }).when(reader).read(any(), anyInt(), any());

        assertThat(status(sync(id))).isEqualTo("SUCCEEDED");

        assertThat(seen.get()).containsExactly(false, 0, List.of(STARTED), 1);
        assertThat(name(id)).isNotEqualTo(name);
        assertThat(rows(id)).hasSize(2).extracting(row -> row.get("target_name")).containsOnly(name);
    }

    // ---- failures ----------------------------------------------------------------------------------

    enum ReadFailure {
        DATABASE_ERROR(200, null, "SQLSTATE 42501") {
            @Override
            Throwable thrown() {
                return new SQLException("permission denied for host db1 password=hunter2", "42501");
            }
        },
        BUDGET_USED_UP(200, null, "SQLSTATE null") {
            @Override
            Throwable thrown() {
                return new SQLTimeoutException("hunter2");
            }
        },
        INTERNAL_ERROR(500, "INTERNAL_ERROR", "IllegalStateException") {
            @Override
            Throwable thrown() {
                return new IllegalStateException("internal detail");
            }
        },
        /** Nothing thrown by the spy: the stored password really cannot be decrypted. */
        UNDECRYPTABLE_PASSWORD(500, "CREDENTIAL_DECRYPT_FAILED", "credential") {
            @Override
            Throwable thrown() {
                return null;
            }
        };

        final int httpStatus;
        final String errorCode;
        final String cause;

        ReadFailure(int httpStatus, String errorCode, String cause) {
            this.httpStatus = httpStatus;
            this.errorCode = errorCode;
            this.cause = cause;
        }

        abstract Throwable thrown();
    }

    @ParameterizedTest
    @EnumSource(ReadFailure.class)
    void failedSyncRecordsTheCauseOfTheLogAndNoDatabaseText(ReadFailure failure, CapturedOutput output) throws Exception {
        long id = arrange(failure);

        HttpResponse<String> response = sync(id);

        assertOutcome(failure, response);
        assertThat(state(id)).isEqualTo("FAILED");
        List<Map<String, Object>> rows = rows(id);
        assertThat(rows).hasSize(2).allSatisfy(row -> assertByAdmin(row, id, name(id), response));
        assertThat(rows).extracting(row -> row.get("action")).containsExactly(STARTED, FINISHED);
        assertThat(details(rows.get(1))).isEqualTo(json(Map.of("trigger", "MANUAL", "runId", 1, "result", "FAILED",
                "cause", failure.cause)));
        assertThat(rows.toString()).doesNotContain("hunter2", "permission denied", "internal detail");
        assertThat(output.getAll()).contains("metadata.sync failed datasourceId=" + id + " runId=1 cause=" + failure.cause
                + "\"");
    }

    /** The end row of a failure cannot be written: state, response and original error stay what they were. */
    @ParameterizedTest
    @EnumSource(ReadFailure.class)
    void failedSyncWithoutItsEndRowIsStillFailed(ReadFailure failure, CapturedOutput output) throws Exception {
        long id = arrange(failure);
        rejectAuditRows("action <> '" + FINISHED + "'");

        HttpResponse<String> response = sync(id);

        assertOutcome(failure, response);
        assertThat(state(id)).isEqualTo("FAILED");
        assertThat(actions(id)).containsExactly(STARTED);
        assertThat(output.getAll()).contains("audit.write_failed action=" + FINISHED + " actorId=" + adminId
                + " targetId=" + id + " error=DataIntegrityViolationException").doesNotContain("hunter2");
    }

    // ---- a row that cannot be written --------------------------------------------------------------

    /** No start row, no sync: nothing claimed, the state is what it was, the datasource is not even read. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void withoutItsStartRowAManualSyncDoesNotStart(boolean syncedBefore) throws Exception {
        long id = savePg();
        if (syncedBefore) {
            assertThat(status(sync(id))).isEqualTo("SUCCEEDED");
        }
        List<Map<String, Object>> before = syncRows(id);
        assertThat(before).hasSize(syncedBefore ? 1 : 0);
        List<String> actionsBefore = actions(id);
        clearInvocations(reader);
        rejectAuditRows("action <> '" + STARTED + "'");

        assertError(sync(id), 500, "INTERNAL_ERROR");

        assertThat(syncRows(id)).isEqualTo(before);
        assertThat(actions(id)).isEqualTo(actionsBefore);
        verify(reader, never()).read(any(), anyInt(), any());
    }

    @Test
    void withoutItsStartRowTheFirstSyncDoesNotStartAndTheCreateSucceeds(CapturedOutput output) throws Exception {
        rejectAuditRows("action <> '" + STARTED + "'");

        HttpResponse<String> created = create(uniqueName());

        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        long id = JSON.readTree(created.body()).get("id").asLong();
        assertThat(syncRows(id)).isEmpty();
        assertThat(actions(id)).containsExactly("DATASOURCE_CREATED");
        verify(reader, never()).read(any(), anyInt(), any());
        assertThat(output.getAll()).contains("metadata.sync background run failed datasourceId=" + id
                + " error=DataIntegrityViolationException");
    }

    /** The tables are not replaced without the row that says so; the round ends as failed instead. */
    @Test
    void withoutItsEndRowASuccessIsRolledBackAndRecordedAsFailed() throws Exception {
        long id = savePg();
        assertThat(status(sync(id))).isEqualTo("SUCCEEDED");
        List<Map<String, Object>> tablesBefore = tables(id);
        rejectAuditRows("details->>'result' IS DISTINCT FROM 'SUCCEEDED'");

        assertError(sync(id), 500, "INTERNAL_ERROR");

        assertThat(state(id)).isEqualTo("FAILED");
        // The IDs too: the old rows, not equal new ones.
        assertThat(tables(id)).isEqualTo(tablesBefore).hasSize(5);
        assertThat(actions(id)).containsExactly(STARTED, FINISHED, STARTED, FINISHED);
        assertThat(details(rows(id).getLast())).isEqualTo(json(Map.of("trigger", "MANUAL", "runId", 2,
                "result", "FAILED", "cause", "DataIntegrityViolationException")));
    }

    /** Neither end row can be written: still not stuck in RUNNING, so the next sync can start. */
    @Test
    void withoutAnyEndRowASuccessStillEndsAsFailed(CapturedOutput output) throws Exception {
        long id = savePg();
        rejectAuditRows("action <> '" + FINISHED + "'");

        assertError(sync(id), 500, "INTERNAL_ERROR");

        assertThat(state(id)).isEqualTo("FAILED");
        assertThat(tables(id)).isEmpty();
        assertThat(actions(id)).containsExactly(STARTED);
        assertThat(output.getAll()).containsOnlyOnce("audit.write_failed action=" + FINISHED);
        acceptAuditRows();
        assertThat(status(sync(id))).isEqualTo("SUCCEEDED");
    }

    /** The datasource is saved already, so a failing user lookup only costs the first sync. */
    @Test
    void failedOriginLookupDoesNotAffectTheCreate(CapturedOutput output) throws Exception {
        // First for DATASOURCE_CREATED, then for the sync.
        doCallRealMethod().doThrow(new DataAccessResourceFailureException("lookup failed")).when(recorder).captureOrigin();

        HttpResponse<String> created = create(uniqueName());

        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        long id = JSON.readTree(created.body()).get("id").asLong();
        assertThat(syncRows(id)).isEmpty();
        assertThat(actions(id)).containsExactly("DATASOURCE_CREATED");
        verify(executor, never()).submit(any());
        assertThat(output.getAll()).contains("metadata.sync not submitted, no audit origin datasourceId=" + id
                + " error=DataAccessResourceFailureException");
    }

    // ---- syncs that leave fewer rows ---------------------------------------------------------------

    @Test
    void syncOfAMissingDatasourceLeavesNoRow() throws Exception {
        long missing = 999_999_999L;

        assertError(sync(missing), 404, "NOT_FOUND");

        assertThat(rows(missing)).isEmpty();
    }

    @Test
    void syncWhileOneIsRunningLeavesNoRow() throws Exception {
        long id = savePg();
        AtomicReference<HttpResponse<String>> second = new AtomicReference<>();
        doAnswer(invocation -> {
            second.set(sync(id));
            return invocation.callRealMethod();
        }).when(reader).read(any(), anyInt(), any());

        HttpResponse<String> first = sync(id);

        assertThat(status(second.get())).isEqualTo("RUNNING");
        assertThat(status(first)).isEqualTo("SUCCEEDED");
        assertThat(rows(id)).hasSize(2).extracting(row -> row.get("request_id")).containsOnly(requestId(first));
    }

    /** Taken over as stale: the old round has a start only, whether it comes back with tables or with an error. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void roundTakenOverLeavesNoEndRow(boolean lateSuccess) throws Exception {
        long id = savePg();
        doAnswer(invocation -> {
            jdbc.sql("UPDATE datasource_sync SET started_at = started_at - make_interval(secs => ?) WHERE datasource_id = ?")
                    .params((double) properties.staleSeconds() + 1, id).update();
            assertThat(status(sync(id))).isEqualTo("SUCCEEDED");
            if (lateSuccess) {
                return new MetadataSnapshot(List.of(), false);
            }
            throw new SQLException("late", "XX000");
        }).doCallRealMethod().when(reader).read(any(), anyInt(), any());

        assertThat(status(sync(id))).isEqualTo("SUCCEEDED");

        List<Map<String, Object>> rows = rows(id);
        assertThat(rows).extracting(row -> row.get("action")).containsExactly(STARTED, STARTED, FINISHED);
        assertThat(rows).extracting(row -> details(row).get("runId").asLong()).containsExactly(1L, 2L, 2L);
        assertThat(tables(id)).hasSize(5);
    }

    enum AfterTheDelete { READ_FOR_REAL, SNAPSHOT, DATABASE_ERROR }

    /**
     * Deleted while the datasource is read: the sync row is gone, so there is no end row, however the read ends. That
     * includes the pool's own {@code NOT_FOUND}, which therefore never becomes a {@code cause}.
     */
    @ParameterizedTest
    @EnumSource(AfterTheDelete.class)
    void datasourceDeletedDuringTheReadLeavesNoEndRow(AfterTheDelete then, CapturedOutput output) throws Exception {
        long id = savePg();
        doAnswer(invocation -> {
            assertThat(delete(id).statusCode()).isEqualTo(204);
            return switch (then) {
                case READ_FOR_REAL -> invocation.callRealMethod();
                case SNAPSHOT -> new MetadataSnapshot(List.of(), false);
                case DATABASE_ERROR -> throw new SQLException("gone", "08006");
            };
        }).when(reader).read(any(), anyInt(), any());

        assertError(sync(id), 404, "NOT_FOUND");

        assertThat(actions(id)).containsExactly(STARTED, "DATASOURCE_DELETED");
        assertThat(output.getAll()).contains("sync run superseded datasourceId=" + id + " runId=1")
                .doesNotContain("metadata.sync failed", "audit.write_failed");
        if (then == AfterTheDelete.READ_FOR_REAL) {
            assertThat(output.getAll()).contains("sync run superseded datasourceId=" + id + " runId=1 cause=NOT_FOUND");
        }
    }

    // ---- a delete and a sync at the same time (架构 §2.7.4: sync row first, datasource second) ----------

    /**
     * The delete arrives while the claim and its start row are not committed yet. A first claim holds the datasource
     * through the foreign key of its new sync row, a later one its sync row; either way the delete waits and wins
     * afterwards, and the sync finds its round gone.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void deleteDuringTheClaimWaitsForItsCommit(boolean syncedBefore) throws Exception {
        long id = savePg();
        if (syncedBefore) {
            assertThat(status(sync(id))).isEqualTo("SUCCEEDED");
        }
        int rowsBefore = rows(id).size();
        AtomicReference<CompletableFuture<HttpResponse<String>>> delete = new AtomicReference<>();
        doAnswer(invocation -> {
            invocation.callRealMethod();
            delete.set(CompletableFuture.supplyAsync(() -> delete(id), threads));
            awaitBlockedSessions(1);
            return null;
        }).when(recorder).record(argThat(event -> event != null && event.action() == AuditAction.DATASOURCE_SYNC_STARTED));
        doAnswer(invocation -> {
            assertThat(delete.get().get(WAIT_SECONDS, TimeUnit.SECONDS).statusCode()).isEqualTo(204);
            return invocation.callRealMethod();
        }).when(reader).read(any(), anyInt(), any());

        assertError(sync(id), 404, "NOT_FOUND");

        assertThat(actions(id).subList(rowsBefore, actions(id).size())).containsExactly(STARTED, "DATASOURCE_DELETED");
        assertThat(syncRows(id)).isEmpty();
    }

    /**
     * The delete arrives in the middle of a write-back, which holds the sync row and has yet to take the datasource
     * (the foreign key of the new {@code source_table} rows): both succeed, one after the other. Had either side
     * locked the datasource before the sync row, PostgreSQL would have to abort one of them (40P01, #404).
     */
    @Test
    void deleteDuringTheWriteBackDoesNotDeadlock() throws Exception {
        long id = savePg();
        assertThat(status(sync(id))).isEqualTo("SUCCEEDED");
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        // Stops the write-back at its DELETE FROM source_table, right after it locked the sync row.
        CompletableFuture<Void> blocker = CompletableFuture.runAsync(() -> transactions.executeWithoutResult(status -> {
            jdbc.sql("SELECT id FROM source_table WHERE datasource_id = ? FOR UPDATE").param(id).query(Long.class).list();
            locked.countDown();
            await(release);
        }), threads);
        CompletableFuture<HttpResponse<String>> sync;
        CompletableFuture<HttpResponse<String>> delete;
        try {
            await(locked);
            sync = CompletableFuture.supplyAsync(() -> sync(id), threads);
            awaitBlockedSessions(1);
            delete = CompletableFuture.supplyAsync(() -> delete(id), threads);
            awaitBlockedSessions(2);
        } finally {
            release.countDown();
        }
        blocker.get(WAIT_SECONDS, TimeUnit.SECONDS);

        HttpResponse<String> deleted = delete.get(WAIT_SECONDS, TimeUnit.SECONDS);
        assertThat(deleted.statusCode()).as(deleted.body()).isEqualTo(204);
        // The state is read after the commit, by when the delete may be done.
        assertThat(sync.get(WAIT_SECONDS, TimeUnit.SECONDS).statusCode()).isIn(200, 404);
        assertThat(actions(id)).containsExactly(STARTED, FINISHED, STARTED, FINISHED, "DATASOURCE_DELETED");
        assertThat(details(rows(id).get(3)).get("result").asString()).isEqualTo("SUCCEEDED");
        assertThat(tables(id)).isEmpty();
    }

    // ---- helpers -----------------------------------------------------------------------------------

    /** A datasource whose next sync fails that way. */
    private long arrange(ReadFailure failure) throws Exception {
        if (failure == ReadFailure.UNDECRYPTABLE_PASSWORD) {
            return insertDatasource(CredentialCipher.fromBase64Key("ZmVkY2JhOTg3NjU0MzIxMGZlZGNiYTk4NzY1NDMyMTA=")
                    .encrypt(SamplePg.READER_PASSWORD));
        }
        doThrow(failure.thrown()).when(reader).read(any(), anyInt(), any());
        return savePg();
    }

    private static void assertOutcome(ReadFailure failure, HttpResponse<String> response) {
        if (failure.errorCode == null) {
            assertThat(status(response)).isEqualTo("FAILED");
        } else {
            assertError(response, failure.httpStatus, failure.errorCode);
        }
    }

    private void assertByAdmin(Map<String, Object> row, long id, String name, HttpResponse<String> response) {
        assertThat(row).containsEntry("actor_type", "USER").containsEntry("actor_id", adminId)
                .containsEntry("actor_username", TestcontainersConfig.ADMIN_USERNAME).containsEntry("actor_role", "ADMIN")
                .containsEntry("target_type", "DATASOURCE").containsEntry("target_id", id).containsEntry("target_name", name)
                .containsEntry("client_ip", CLIENT_IP).containsEntry("request_id", requestId(response));
    }

    /** NOT VALID: rows of earlier tests stay. */
    private void rejectAuditRows(String accepted) {
        jdbc.sql("ALTER TABLE audit_log ADD CONSTRAINT ck_test_reject CHECK (" + accepted + ") NOT VALID").update();
    }

    private ApiClient login() throws Exception {
        ApiClient client = new ApiClient(port).withCsrf();
        HttpResponse<String> login = client.send(client.request("/api/auth/login").header("Content-Type", "application/json")
                .POST(body(Map.of("username", TestcontainersConfig.ADMIN_USERNAME, "password",
                        TestcontainersConfig.ADMIN_PASSWORD))));
        assertThat(login.statusCode()).as(login.body()).isEqualTo(200);
        return client.withCsrf();
    }

    private HttpResponse<String> send(HttpRequest.Builder request) {
        try {
            return admin.send(request.header("X-Forwarded-For", CLIENT_IP));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private HttpResponse<String> sync(long id) {
        return send(admin.request("/api/datasources/" + id + "/sync").POST(HttpRequest.BodyPublishers.noBody()));
    }

    private HttpResponse<String> delete(long id) {
        return send(admin.request("/api/datasources/" + id).DELETE());
    }

    private HttpResponse<String> create(String name) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("type", "POSTGRESQL");
        body.put("host", SamplePg.host());
        body.put("port", SamplePg.port());
        body.put("database", SamplePg.DATABASE);
        body.put("username", SamplePg.READER);
        body.put("password", SamplePg.READER_PASSWORD);
        body.put("timezone", "UTC");
        return send(admin.request("/api/datasources").header("Content-Type", "application/json").POST(body(body)));
    }

    private static HttpRequest.BodyPublisher body(Map<String, ?> body) {
        return HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body));
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Waits until that many sessions of the metadata database wait for a lock. */
    private void awaitBlockedSessions(int count) {
        long deadline = System.nanoTime() + Duration.ofSeconds(WAIT_SECONDS).toNanos();
        while (System.nanoTime() < deadline) {
            // Statistics are cached per transaction, so this runs on a connection of its own.
            int blocked = CompletableFuture.supplyAsync(() -> jdbc.sql("""
                    SELECT count(*) FROM pg_stat_activity
                     WHERE datname = current_database() AND wait_event_type = 'Lock'""").query(Integer.class).single(),
                    threads).join();
            if (blocked >= count) {
                return;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError("no " + count + " sessions wait for a lock");
    }

    /** Sessions of the application that hold a transaction open without running a statement. */
    private int openTransactions() {
        return jdbc.sql("""
                SELECT count(*) FROM pg_stat_activity
                 WHERE datname = current_database() AND state LIKE 'idle in transaction%'""").query(Integer.class).single();
    }

    private static void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(JSON.readTree(response.body()).get("code").asString()).isEqualTo(code);
    }

    /** {@code status} of a successful sync response. */
    private static String status(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body()).get("status").asString();
    }

    private static String requestId(HttpResponse<String> response) {
        return response.headers().firstValue("X-Request-Id").orElseThrow();
    }

    private List<Map<String, Object>> rows(long id) {
        return jdbc.sql("SELECT * FROM audit_log WHERE target_type = 'DATASOURCE' AND target_id = ? ORDER BY id").param(id)
                .query().listOfRows();
    }

    private List<String> actions(long id) {
        return rows(id).stream().map(row -> (String) row.get("action")).toList();
    }

    private static JsonNode details(Map<String, Object> row) {
        return JSON.readTree(row.get("details").toString());
    }

    /** Through text, so numbers have the same node types as in {@link #details}. */
    private static JsonNode json(Map<String, Object> value) {
        return JSON.readTree(JSON.writeValueAsString(value));
    }

    private List<Map<String, Object>> syncRows(long id) {
        return jdbc.sql("SELECT * FROM datasource_sync WHERE datasource_id = ?").param(id).query().listOfRows();
    }

    /** As stored, not as shown: a stale RUNNING would be shown as FAILED. */
    private String state(long id) {
        return (String) syncRows(id).getFirst().get("status");
    }

    private long runId(long id) {
        return (Long) syncRows(id).getFirst().get("run_id");
    }

    private List<Map<String, Object>> tables(long id) {
        return jdbc.sql("SELECT * FROM source_table WHERE datasource_id = ? ORDER BY id").param(id).query().listOfRows();
    }

    private String name(long id) {
        return jdbc.sql("SELECT name FROM datasource WHERE id = ?").param(id).query(String.class).single();
    }

    private static String uniqueName() {
        return "sync-audited-" + SEQUENCE.incrementAndGet();
    }

    private long savePg() {
        return insertDatasource(cipher.encrypt(SamplePg.READER_PASSWORD));
    }

    /** Written past the service, so it leaves no audit row and starts no background sync. */
    private long insertDatasource(String ciphertext) {
        return jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                VALUES (?, 'POSTGRESQL', ?, ?, ?, ?, ?, 'UTC', 'READ_ONLY', now(), ?, now(), now())
                RETURNING id""")
                .params(uniqueName(), SamplePg.host(), SamplePg.port(), SamplePg.DATABASE, SamplePg.READER, ciphertext,
                        adminId)
                .query(Long.class).single();
    }
}
