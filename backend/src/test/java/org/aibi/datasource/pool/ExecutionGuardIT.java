package org.aibi.datasource.pool;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.ServerSocket;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import com.zaxxer.hikari.HikariDataSource;

import org.aibi.TestcontainersConfig;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.common.error.ErrorCode;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.connect.ConnectionSpec;
import org.aibi.datasource.connect.DatasourceProperties;
import org.aibi.datasource.connect.DriverDataSourceFactory;
import org.aibi.datasource.connect.StoredPasswords;
import org.aibi.datasource.connect.StoredTarget;
import org.aibi.datasource.connect.TargetGuard;
import org.aibi.datasource.metadata.MetadataSyncProperties;
import org.aibi.datasource.session.ConnectionErrors;
import org.aibi.datasource.session.ReadOnlySession;
import org.aibi.support.SamplePg;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/**
 * The execution layer against the sample PG (US-14, ADR-006 §2-3, §5): a pooled connection from
 * {@link DatasourcePoolRegistry#borrow} plus {@link ReadOnlySession}, the path every query will take.
 */
class ExecutionGuardIT {

    private static final DatabaseKind PG = DatabaseKind.POSTGRESQL;
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final long READER = 1;
    private static final long WRITER = 2;
    private static final long PATH_PROBE = 3;
    private static final long UNREACHABLE = 4;
    private static final String PROBE_ROLE = "t33_path_probe";
    private static final String PROBE_PASSWORD = "probe-pw";

    /** Stored targets with encrypted passwords, as the datasource table holds them (架构 §2.9). */
    static final Map<Long, StoredTarget> stored = new ConcurrentHashMap<>();
    static final CredentialCipher CIPHER = CredentialCipher.fromBase64Key(TestcontainersConfig.ENCRYPTION_KEY);
    DatasourcePoolRegistry registry;

    @BeforeAll
    static void setUp() throws SQLException {
        stored.put(READER, stored(READER, SamplePg.spec(SamplePg.READER, SamplePg.READER_PASSWORD)));
        stored.put(WRITER, stored(WRITER, SamplePg.spec(SamplePg.WRITER, SamplePg.WRITER_PASSWORD)));
        stored.put(PATH_PROBE, stored(PATH_PROBE, SamplePg.spec(PROBE_ROLE, PROBE_PASSWORD)));
        // An account whose own default puts public first (ADR-006 §5), and the CVE-2018-1058 trap:
        // public.lower(varchar) is a better match for a varchar argument than pg_catalog.lower(text).
        SamplePg.asSuperuser(
                "CREATE ROLE " + PROBE_ROLE + " LOGIN PASSWORD '" + PROBE_PASSWORD + "'",
                "GRANT USAGE ON SCHEMA sample TO " + PROBE_ROLE,
                "GRANT SELECT ON ALL TABLES IN SCHEMA sample TO " + PROBE_ROLE,
                "ALTER ROLE " + PROBE_ROLE + " SET search_path = public, pg_catalog",
                "CREATE FUNCTION public.lower(varchar) RETURNS text LANGUAGE sql AS $$ SELECT 'hijacked'::text $$");
    }

    @AfterAll
    static void tearDown() throws SQLException {
        SamplePg.asSuperuser("DROP FUNCTION IF EXISTS public.lower(varchar)", "DROP OWNED BY " + PROBE_ROLE,
                "DROP ROLE IF EXISTS " + PROBE_ROLE);
    }

    @AfterEach
    void closePools() {
        if (registry != null) {
            registry.destroy();
        }
    }

    private DatasourcePoolRegistry registry(int maxSize, long connectionTimeoutMs) {
        DatasourceProperties properties = new DatasourceProperties(10, List.of(),
                new DatasourceProperties.Pool(maxSize, connectionTimeoutMs, 600000));
        registry = new DatasourcePoolRegistry(id -> Optional.ofNullable(stored.get(id)), new StoredPasswords(CIPHER),
                properties, new DriverDataSourceFactory(), new MetadataSyncProperties(1, 5000),
                org.mockito.Mockito.mock(TargetGuard.class), 1);
        return registry;
    }

    private static StoredTarget stored(long id, ConnectionSpec spec) {
        return new StoredTarget(id, spec.kind(), spec.identity(), CIPHER.encrypt(spec.password()), spec.timezone());
    }

    // ---- US-14: writes are rejected even for an account that may write -------------------------

    @Test
    void writerCannotInsertThroughTheExecutionLayer() throws SQLException {
        DatasourcePoolRegistry pools = registry(5, 5000);
        long before = feedbackRows();

        SQLException rejected;
        try (Connection connection = pools.borrow(WRITER)) {
            rejected = catchSql(() -> ReadOnlySession.withReadOnly(connection, PG, TIMEOUT, ZoneId.of("UTC"), c -> {
                try (Statement s = c.createStatement()) {
                    return s.executeUpdate("INSERT INTO sample.feedback (id, created_at, content) VALUES (9001, now(), 'x')");
                }
            }));
        }

        assertThat(rejected.getSQLState()).isEqualTo("25006");
        // A query error, not a connection error: the query module maps it to QUERY_FAILED (ADR-006 §3).
        assertThat(ConnectionErrors.classifyExecution(rejected, PG)).isEmpty();
        assertThat(feedbackRows()).isEqualTo(before);
    }

    /** Control: the same INSERT works on a plain connection, so the rejection above comes from our guard. */
    @Test
    void writerCanInsertWithoutTheGuard() throws SQLException {
        try (Connection connection = SamplePg.raw(SamplePg.WRITER, SamplePg.WRITER_PASSWORD)) {
            connection.setAutoCommit(false);
            try (Statement s = connection.createStatement()) {
                assertThat(s.executeUpdate("INSERT INTO sample.feedback (id, created_at, content) VALUES (9002, now(), 'x')"))
                        .isEqualTo(1);
            } finally {
                connection.rollback();
            }
        }
    }

    @Test
    void aBorrowedConnectionIsReadOnlyWithoutAutoCommitAndReusableAfterAnError() throws SQLException {
        DatasourcePoolRegistry pools = registry(1, 5000);

        try (Connection connection = pools.borrow(READER)) {
            assertThat(connection.getAutoCommit()).isFalse();
            assertThat(connection.isReadOnly()).isTrue();
            catchSql(() -> inSession(connection, ZoneId.of("UTC"), "SELECT 1/0"));
        }
        // Same single physical connection, the failed transaction was rolled back.
        try (Connection connection = pools.borrow(READER)) {
            assertThat(inSession(connection, ZoneId.of("UTC"), "SELECT count(*)::text FROM sample.regions")).isEqualTo("5");
        }
    }

    // ---- ADR-006 §2 rule 3 and §5: search_path and the same-name function ----------------------

    @Test
    void searchPathIsPgCatalogAfterSetupAndInsideEachTransaction() throws SQLException {
        DatasourcePoolRegistry pools = registry(1, 5000);
        try (Connection raw = SamplePg.raw(PROBE_ROLE, PROBE_PASSWORD)) {
            assertThat(query(raw, "SHOW search_path")).isEqualTo("public, pg_catalog");
        }

        try (Connection connection = pools.borrow(PATH_PROBE)) {
            // Right after the session setup, outside any of our transactions.
            assertThat(query(connection, "SHOW search_path")).isEqualTo("pg_catalog");
            connection.rollback();
            assertThat(inSession(connection, ZoneId.of("UTC"), "SHOW search_path")).isEqualTo("pg_catalog");
        }
        // The pool's reset on return does not bring the account's default back.
        try (Connection connection = pools.borrow(PATH_PROBE)) {
            assertThat(inSession(connection, ZoneId.of("UTC"), "SHOW search_path")).isEqualTo("pg_catalog");
        }
    }

    @Test
    void unqualifiedLowerOnAVarcharColumnStillCallsTheSystemFunction() throws SQLException {
        String sql = "SELECT lower(region) FROM sample.sales_orders ORDER BY order_id LIMIT 1";
        // Control: without the guard the trap fires, even with pg_catalog listed.
        try (Connection raw = SamplePg.raw(PROBE_ROLE, PROBE_PASSWORD)) {
            assertThat(query(raw, sql)).isEqualTo("hijacked");
            try (Statement s = raw.createStatement()) {
                s.execute("SET search_path = pg_catalog, public");
            }
            assertThat(query(raw, sql)).isEqualTo("hijacked");
        }

        DatasourcePoolRegistry pools = registry(1, 5000);
        try (Connection connection = pools.borrow(PATH_PROBE)) {
            String lowered = ReadOnlySession.withReadOnly(connection, PG, TIMEOUT, ZoneId.of("UTC"), c -> query(c, sql));
            String original = inSession(connection, ZoneId.of("UTC"), "SELECT region FROM sample.sales_orders ORDER BY order_id LIMIT 1");
            assertThat(lowered).isNotEqualTo("hijacked").isEqualTo(original.toLowerCase());
        }
    }

    // ---- ADR-006 §3: timeouts and the pool's limits ---------------------------------------------

    @Test
    void pooledSocketStopsWaitingEvenWithoutStatementCancellation() throws SQLException {
        // No statement timer here: the server sends no result until well past the socket deadline.
        try (Connection connection = registry(1, 5000).borrow(READER);
                Statement statement = connection.createStatement()) {
            assertThat(connection.getNetworkTimeout()).isEqualTo(6000);
            long start = System.nanoTime();
            SQLException failure = catchSql(() -> statement.execute("SELECT pg_sleep(15)"));
            assertThat((Throwable) failure).hasRootCauseInstanceOf(java.net.SocketTimeoutException.class);
            assertThat(Duration.ofNanos(System.nanoTime() - start))
                    .isBetween(Duration.ofSeconds(5), Duration.ofSeconds(12));
        }
    }

    @Test
    void statementTimeoutCancelsTheQuery() throws SQLException {
        DatasourcePoolRegistry pools = registry(1, 5000);

        SQLException timedOut;
        try (Connection connection = pools.borrow(READER)) {
            timedOut = catchSql(() -> ReadOnlySession.withReadOnly(connection, PG, Duration.ofMillis(300), ZoneId.of("UTC"),
                    c -> query(c, "SELECT pg_sleep(3)::text")));
        }

        assertThat(ConnectionErrors.classifyExecution(timedOut, PG)).contains(ErrorCode.QUERY_TIMEOUT);
    }

    @Test
    void sessionTimeZoneIsTheDatasourceZone() throws SQLException {
        DatasourcePoolRegistry pools = registry(1, 5000);
        try (Connection connection = pools.borrow(READER)) {
            assertThat(inSession(connection, ZoneId.of("Asia/Shanghai"), "SHOW TimeZone")).isEqualTo("Asia/Shanghai");
            // SET LOCAL: gone with the rollback.
            assertThat(inSession(connection, ZoneId.of("UTC"), "SHOW TimeZone")).isEqualTo("UTC");
        }
    }

    @Test
    void noFreeConnectionInTimeIsQueryBusy503() throws SQLException {
        DatasourcePoolRegistry pools = registry(1, 300);

        try (Connection held = pools.borrow(READER)) {
            SQLException busy = catchSql(() -> pools.borrow(READER));

            ErrorCode code = ConnectionErrors.classifyExecution(busy, PG).orElseThrow();
            assertThat(code).isEqualTo(ErrorCode.QUERY_BUSY);
            assertThat(code.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(held.isClosed()).isFalse();
        }
        pools.borrow(READER).close();
    }

    @Test
    void anUnreachableDatasourceIsUnavailable() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        stored.put(UNREACHABLE, stored(UNREACHABLE,
                new ConnectionSpec(PG, "localhost", closedPort, "sample", "bi_reader", "x", ZoneId.of("UTC"))));
        DatasourcePoolRegistry pools = registry(1, 1000);

        SQLException failure = catchSql(() -> pools.borrow(UNREACHABLE));

        assertThat(ConnectionErrors.classifyExecution(failure, PG)).contains(ErrorCode.DATASOURCE_UNAVAILABLE);
    }

    @Test
    void evictClosesThePoolAndAbortsItsConnections() throws SQLException {
        DatasourcePoolRegistry pools = registry(2, 5000);
        Connection inUse = pools.borrow(READER);
        HikariDataSource old = pools.currentPool(READER);

        pools.evict(READER);

        assertThat(old.isClosed()).isTrue();
        assertThat(inUse.isValid(1)).isFalse();
        inUse.close();
        try (Connection fresh = pools.borrow(READER)) {
            assertThat(pools.currentPool(READER)).isNotSameAs(old);
            assertThat(inSession(fresh, ZoneId.of("UTC"), "SELECT 'ok'"))
                    .isEqualTo("ok");
        }
    }

    // ---- helpers --------------------------------------------------------------------------------

    private static String query(Connection connection, String sql) throws SQLException {
        try (PreparedStatement statement = ReadOnlySession.prepare(connection, sql, TIMEOUT);
                ResultSet rs = statement.executeQuery()) {
            rs.next();
            return rs.getString(1);
        }
    }

    /** One statement in a read-only session, first column of the first row. */
    private static String inSession(Connection connection, ZoneId zone, String sql) throws SQLException {
        return ReadOnlySession.<String>withReadOnly(connection, PG, TIMEOUT, zone, c -> query(c, sql));
    }

    private static long feedbackRows() throws SQLException {
        try (Connection c = SamplePg.raw(SamplePg.SUPERUSER, SamplePg.SUPERUSER_PASSWORD)) {
            return Long.parseLong(query(c, "SELECT count(*)::text FROM sample.feedback"));
        }
    }

    private static SQLException catchSql(SqlCall call) {
        try {
            call.run();
        } catch (SQLException e) {
            return e;
        }
        throw new AssertionError("expected an SQLException");
    }

    @FunctionalInterface
    private interface SqlCall {
        void run() throws SQLException;
    }
}
