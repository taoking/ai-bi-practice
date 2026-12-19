package org.aibi.datasource.pool;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.ServerSocket;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDateTime;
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
import org.aibi.support.SampleMysql;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/**
 * The execution layer against the sample MySQL (US-14, US-15, ADR-006 §2-3, ADR-007 T1): a pooled connection from
 * {@link DatasourcePoolRegistry#borrow} plus {@link ReadOnlySession}, the path every query will take.
 */
class MysqlExecutionGuardIT {

    private static final DatabaseKind MY = DatabaseKind.MYSQL;
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final ZoneId UTC = ZoneId.of("UTC");
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final long READER = 1;
    private static final long WRITER = 2;
    private static final long UNREACHABLE = 3;

    static final Map<Long, StoredTarget> stored = new ConcurrentHashMap<>();
    static final CredentialCipher CIPHER = CredentialCipher.fromBase64Key(TestcontainersConfig.ENCRYPTION_KEY);
    DatasourcePoolRegistry registry;

    @BeforeAll
    static void setUp() {
        stored.put(READER, stored(READER, SampleMysql.spec(SampleMysql.READER, SampleMysql.READER_PASSWORD)));
        stored.put(WRITER, stored(WRITER, SampleMysql.spec(SampleMysql.WRITER, SampleMysql.WRITER_PASSWORD)));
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
            rejected = catchSql(() -> ReadOnlySession.withReadOnly(connection, MY, TIMEOUT, UTC, c -> {
                try (Statement s = c.createStatement()) {
                    return s.executeUpdate("INSERT INTO sample.feedback (id, created_at, content) VALUES (9001, now(), 'x')");
                }
            }));
        }

        // ER_CANT_EXECUTE_IN_READ_ONLY_TRANSACTION (ADR-006 §3)
        assertThat(rejected.getErrorCode()).isEqualTo(1792);
        assertThat(ConnectionErrors.classifyExecution(rejected, MY)).isEmpty();
        assertThat(feedbackRows()).isEqualTo(before);
    }

    /** Control: the same INSERT works on a plain connection, so the rejection above comes from our guard. */
    @Test
    void writerCanInsertWithoutTheGuard() throws SQLException {
        try (Connection connection = SampleMysql.raw(SampleMysql.WRITER, SampleMysql.WRITER_PASSWORD)) {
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
            catchSql(() -> inSession(connection, UTC, "SELECT * FROM sample.no_such_table"));
        }
        try (Connection connection = pools.borrow(READER)) {
            assertThat(inSession(connection, UTC, "SELECT count(*) FROM sample.regions")).isEqualTo("5");
        }
    }

    // ---- ADR-007 T1 / T2: the session setup survives ReadOnlySession's ROLLBACK ------------------

    @Test
    void divPrecisionIncrementIs30OnAPooledConnectionAfterARolledBackQuery() throws SQLException {
        DatasourcePoolRegistry pools = registry(1, 5000);

        try (Connection connection = pools.borrow(READER)) {
            inSession(connection, UTC, "SELECT AVG(quantity) FROM sample.sales_orders");
            assertThat(query(connection, "SELECT @@SESSION.div_precision_increment")).isEqualTo("30");
            assertThat(query(connection, "SELECT @@SESSION.transaction_read_only")).isEqualTo("1");
        }
        // Same physical connection (pool of one), after Hikari's reset on return.
        try (Connection connection = pools.borrow(READER)) {
            assertThat(query(connection, "SELECT @@SESSION.div_precision_increment")).isEqualTo("30");
            assertThat(inSession(connection, UTC, "SELECT 7/2")).isEqualTo("3.500000000000000000000000000000");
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
            SQLException failure = catchSql(() -> statement.execute("SELECT SLEEP(25)"));
            assertThat((Throwable) failure).hasRootCauseInstanceOf(java.net.SocketTimeoutException.class);
            // Connector/J can take two read intervals to report the failure (observed ~12s).
            assertThat(Duration.ofNanos(System.nanoTime() - start))
                    .isBetween(Duration.ofSeconds(5), Duration.ofSeconds(18));
        }
    }

    @Test
    void maxExecutionTimeCancelsTheQuery() throws SQLException {
        DatasourcePoolRegistry pools = registry(1, 5000);

        SQLException timedOut;
        try (Connection connection = pools.borrow(READER)) {
            // The slow view sleeps about 5 seconds (US-26); a bare SELECT SLEEP() would just return 1.
            timedOut = catchSql(() -> ReadOnlySession.withReadOnly(connection, MY, Duration.ofMillis(300), UTC,
                    c -> query(c, "SELECT * FROM sample.slow_view")));
        }

        assertThat(timedOut.getErrorCode()).isEqualTo(3024);
        assertThat(ConnectionErrors.classifyExecution(timedOut, MY)).contains(ErrorCode.QUERY_TIMEOUT);
    }

    @Test
    void noFreeConnectionInTimeIsQueryBusy503() throws SQLException {
        DatasourcePoolRegistry pools = registry(1, 300);

        try (Connection held = pools.borrow(READER)) {
            SQLException busy = catchSql(() -> pools.borrow(READER));

            ErrorCode code = ConnectionErrors.classifyExecution(busy, MY).orElseThrow();
            assertThat(code).isEqualTo(ErrorCode.QUERY_BUSY);
            assertThat(code.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(held.isClosed()).isFalse();
        }
        pools.borrow(READER).close();
    }

    @Test
    void anUnreachableDatasourceIsUnavailableWithoutThePassword() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        stored.put(UNREACHABLE, stored(UNREACHABLE,
                new ConnectionSpec(MY, "localhost", closedPort, "sample", "bi_reader", "secret-x", UTC)));
        DatasourcePoolRegistry pools = registry(1, 1000);

        SQLException failure = catchSql(() -> pools.borrow(UNREACHABLE));

        assertThat(ConnectionErrors.classifyExecution(failure, MY)).contains(ErrorCode.DATASOURCE_UNAVAILABLE);
        assertThat(String.valueOf(failure.getMessage())).doesNotContain("secret-x");
    }

    @Test
    void evictClosesThePool() throws SQLException {
        DatasourcePoolRegistry pools = registry(2, 5000);
        Connection inUse = pools.borrow(READER);
        HikariDataSource old = pools.currentPool(READER);

        pools.evict(READER);

        assertThat(old.isClosed()).isTrue();
        inUse.close();
        try (Connection fresh = pools.borrow(READER)) {
            assertThat(pools.currentPool(READER)).isNotSameAs(old);
            assertThat(inSession(fresh, UTC, "SELECT 'ok'")).isEqualTo("ok");
        }
    }

    // ---- 架构 §2.8.2: session time zone, LocalDateTime read and bound as is -----------------------

    @Test
    void sessionTimeZoneIsTheDatasourceZoneAndUtcIsAnOffset() throws SQLException {
        DatasourcePoolRegistry pools = registry(1, 5000);
        try (Connection connection = pools.borrow(READER)) {
            assertThat(inSession(connection, SHANGHAI, "SELECT @@SESSION.time_zone")).isEqualTo("Asia/Shanghai");
            assertThat(inSession(connection, UTC, "SELECT @@SESSION.time_zone")).isEqualTo("+00:00");
        }
    }

    /**
     * MySQL converts TIMESTAMP values to the session zone; with preserveInstants=false and
     * forceConnectionTimeZoneToSession=false Connector/J hands the wall time over unchanged, both ways, whatever the
     * JVM zone is.
     */
    @Test
    void timestampColumnsAreReadAndBoundAsSessionWallTime() throws SQLException {
        DatasourcePoolRegistry pools = registry(1, 5000);
        String first = "SELECT paid_at, CAST(paid_at AS CHAR) FROM sample.sales_orders WHERE paid_at IS NOT NULL"
                + " ORDER BY order_id LIMIT 1";
        try (Connection connection = pools.borrow(READER)) {
            LocalDateTime[] utc = readPaidAt(connection, UTC, first);
            LocalDateTime[] shanghai = readPaidAt(connection, SHANGHAI, first);

            assertThat(utc[0]).isEqualTo(utc[1]);
            assertThat(shanghai[0]).isEqualTo(shanghai[1]).isEqualTo(utc[0].plusHours(8));
            long matches = ReadOnlySession.withReadOnly(connection, MY, TIMEOUT, SHANGHAI, c -> {
                try (PreparedStatement s = ReadOnlySession.prepare(c,
                        "SELECT count(*) FROM sample.sales_orders WHERE paid_at = ?", TIMEOUT)) {
                    s.setObject(1, shanghai[0]);
                    try (ResultSet rs = s.executeQuery()) {
                        rs.next();
                        return rs.getLong(1);
                    }
                }
            });
            assertThat(matches).isPositive();
        }
    }

    // ---- helpers --------------------------------------------------------------------------------

    /** {@code [getObject(LocalDateTime), server text parsed]}. */
    private static LocalDateTime[] readPaidAt(Connection connection, ZoneId zone, String sql) throws SQLException {
        return ReadOnlySession.withReadOnly(connection, MY, TIMEOUT, zone, c -> {
            try (PreparedStatement s = ReadOnlySession.prepare(c, sql, TIMEOUT); ResultSet rs = s.executeQuery()) {
                rs.next();
                return new LocalDateTime[] {rs.getObject(1, LocalDateTime.class),
                        LocalDateTime.parse(rs.getString(2).replace(' ', 'T'))};
            }
        });
    }

    private static String query(Connection connection, String sql) throws SQLException {
        try (PreparedStatement statement = ReadOnlySession.prepare(connection, sql, TIMEOUT);
                ResultSet rs = statement.executeQuery()) {
            rs.next();
            return rs.getString(1);
        }
    }

    private static String inSession(Connection connection, ZoneId zone, String sql) throws SQLException {
        return ReadOnlySession.<String>withReadOnly(connection, MY, TIMEOUT, zone, c -> query(c, sql));
    }

    private static long feedbackRows() throws SQLException {
        try (Connection c = SampleMysql.raw(SampleMysql.SUPERUSER, SampleMysql.SUPERUSER_PASSWORD)) {
            return Long.parseLong(query(c, "SELECT count(*) FROM sample.feedback"));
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
