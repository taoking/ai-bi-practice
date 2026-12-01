package org.aibi.datasource.session;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.ZoneId;
import java.util.Objects;

import org.aibi.datasource.api.DatabaseKind;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The fixed execution steps of ADR-006 §3 (架构 §2.7.2). Every statement against a datasource runs inside
 * {@link #withReadOnly}: queries, the connection test, the privilege check and metadata sync. The
 * transaction is always rolled back, so even an account with write privileges cannot change data.
 */
public final class ReadOnlySession {

    private static final Logger log = LoggerFactory.getLogger(ReadOnlySession.class);

    /** JDBC fetch size of every statement (ADR-006 §3 step 3). */
    public static final int FETCH_SIZE = 500;
    /** The client-side timeout is the server-side one plus this margin (ADR-006 §3 step 3). */
    static final int CLIENT_TIMEOUT_MARGIN_SECONDS = 2;

    private ReadOnlySession() {
    }

    /** Work done on the connection inside the read-only transaction. */
    @FunctionalInterface
    public interface SqlWork<T> {
        T run(Connection connection) throws SQLException;
    }

    /**
     * Runs {@code work} in a read-only transaction and rolls it back afterwards, whatever happens.
     *
     * @param connection a connection with auto-commit off (pooled connections and the connection test's
     *                   temporary connection both are); the caller closes it
     * @param timeout    server-side statement timeout, from configuration and never from user input
     * @param zone       session time zone of the datasource (US-24)
     * @throws IllegalStateException if the connection is in auto-commit mode: PG would ignore
     *                               {@code SET TRANSACTION} and {@code SET LOCAL} with just a warning and
     *                               the guard would silently be gone
     */
    public static <T> T withReadOnly(Connection connection, DatabaseKind kind, Duration timeout, ZoneId zone,
            SqlWork<T> work) throws SQLException {
        Objects.requireNonNull(work, "work");
        if (kind != DatabaseKind.POSTGRESQL) {
            throw new UnsupportedOperationException("MySQL datasources arrive with US-15 (Sprint 2)");
        }
        if (connection.getAutoCommit()) {
            throw new IllegalStateException("read-only session needs a connection with auto-commit off");
        }
        long timeoutMillis = Math.max(1, timeout.toMillis());
        try {
            try (Statement statement = connection.createStatement()) {
                statement.execute("SET TRANSACTION READ ONLY");
                // A number from configuration: SET does not take bind parameters.
                statement.execute("SET LOCAL statement_timeout = " + timeoutMillis);
                statement.execute("SET LOCAL lock_timeout = '5s'");
                statement.execute("SET LOCAL search_path = pg_catalog");
            }
            try (PreparedStatement statement = connection.prepareStatement("SELECT set_config('TimeZone', ?, true)")) {
                statement.setString(1, zone.getId());
                statement.execute();
            }
            return work.run(connection);
        } finally {
            rollbackQuietly(connection);
        }
    }

    /**
     * Prepares a statement with the per-statement settings of ADR-006 §3 step 3: client-side timeout of
     * {@code timeout} plus {@value #CLIENT_TIMEOUT_MARGIN_SECONDS} seconds and fetch size
     * {@value #FETCH_SIZE}. The caller sets {@code maxRows} when it reads a limited result.
     */
    public static PreparedStatement prepare(Connection connection, String sql, Duration timeout) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        try {
            statement.setQueryTimeout(queryTimeoutSeconds(timeout));
            statement.setFetchSize(FETCH_SIZE);
            return statement;
        } catch (SQLException | RuntimeException e) {
            statement.close();
            throw e;
        }
    }

    static int queryTimeoutSeconds(Duration timeout) {
        long seconds = (Math.max(1, timeout.toMillis()) + 999) / 1000;
        return (int) Math.min(Integer.MAX_VALUE, seconds + CLIENT_TIMEOUT_MARGIN_SECONDS);
    }

    private static void rollbackQuietly(Connection connection) {
        try {
            connection.rollback();
        } catch (SQLException e) {
            // The work's own exception (if any) matters more; a broken connection is dropped by the pool.
            log.warn("rollback of read-only session failed (SQLSTATE {})", e.getSQLState());
        }
    }
}
