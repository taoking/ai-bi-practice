package org.aibi.datasource.session;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.ZoneId;
import java.time.ZoneOffset;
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
    /** MySQL's {@code time_zone} for UTC: an offset, which needs no time zone tables (架构 §2.8.3). */
    static final String MYSQL_UTC = "+00:00";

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
     * @param zone       session time zone of the datasource (US-24). MySQL needs time zone tables for anything
     *                   but {@code UTC}; that is checked when the datasource is saved (架构 §2.8.3)
     * @throws IllegalStateException if the connection is in auto-commit mode: PG would ignore
     *                               {@code SET TRANSACTION} and {@code SET LOCAL} with just a warning and
     *                               the guard would silently be gone
     */
    public static <T> T withReadOnly(Connection connection, DatabaseKind kind, Duration timeout, ZoneId zone,
            SqlWork<T> work) throws SQLException {
        return run(connection, kind, timeout, zone, false, work);
    }

    /**
     * Like {@link #withReadOnly}, with every statement of {@code work} reading the same snapshot: always
     * {@code REPEATABLE READ}, whatever the datasource's default isolation level is (架构 §2.7.2). Tables of a
     * non-transactional engine such as MyISAM have no snapshot.
     */
    public static <T> T withMetadataSnapshot(Connection connection, DatabaseKind kind, Duration timeout, ZoneId zone,
            SqlWork<T> work) throws SQLException {
        return run(connection, kind, timeout, zone, true, work);
    }

    private static <T> T run(Connection connection, DatabaseKind kind, Duration timeout, ZoneId zone,
            boolean snapshot, SqlWork<T> work) throws SQLException {
        Objects.requireNonNull(work, "work");
        Objects.requireNonNull(kind, "kind");
        if (connection.getAutoCommit()) {
            throw new IllegalStateException("read-only session needs a connection with auto-commit off");
        }
        long timeoutMillis = Math.max(1, timeout.toMillis());
        try {
            if (kind.isMysqlFamily()) {
                beginMysql(connection, kind, timeoutMillis, zone, snapshot);
            } else {
                beginPostgres(connection, timeoutMillis, zone, snapshot);
            }
            return work.run(connection);
        } finally {
            rollbackQuietly(connection);
        }
    }

    /**
     * The value for MySQL's {@code SET time_zone = ?} (架构 §2.7.2, §2.8.3): {@code UTC} is written as
     * {@code '+00:00'}, every other zone by its IANA name.
     */
    public static String mysqlTimeZone(ZoneId zone) {
        return isUtc(zone) ? MYSQL_UTC : zone.getId();
    }

    /** Whether {@code zone} is UTC, which MySQL can use without time zone tables (架构 §2.8.3). */
    public static boolean isUtc(ZoneId zone) {
        return zone.equals(ZoneOffset.UTC) || "UTC".equals(zone.getId());
    }

    private static void beginPostgres(Connection connection, long timeoutMillis, ZoneId zone, boolean snapshot)
            throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(snapshot ? "SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY"
                    : "SET TRANSACTION READ ONLY");
            // A number from configuration: SET does not take bind parameters.
            statement.execute("SET LOCAL statement_timeout = " + timeoutMillis);
            statement.execute("SET LOCAL lock_timeout = '5s'");
            statement.execute("SET LOCAL search_path = pg_catalog");
        }
        try (PreparedStatement statement = connection.prepareStatement("SELECT set_config('TimeZone', ?, true)")) {
            statement.setString(1, zone.getId());
            statement.execute();
        }
    }

    /**
     * 架构 §2.7.2 step 1 for MySQL. {@code max_execution_time} and {@code time_zone} are session settings, not
     * part of the transaction, so they are set again before every transaction; then the read-only transaction
     * starts. {@code max_execution_time} only limits {@code SELECT}, which is all a read-only transaction runs.
     */
    private static void beginMysql(Connection connection, DatabaseKind kind, long timeoutMillis, ZoneId zone,
            boolean snapshot) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            // A number from configuration: SET does not take bind parameters.
            statement.execute(kind == DatabaseKind.MARIADB
                    ? "SET SESSION max_statement_time = " + BigDecimal.valueOf(timeoutMillis, 3).toPlainString()
                    : "SET SESSION max_execution_time = " + timeoutMillis);
        }
        try (PreparedStatement statement = connection.prepareStatement("SET time_zone = ?")) {
            statement.setString(1, mysqlTimeZone(zone));
            statement.execute();
        }
        try (Statement statement = connection.createStatement()) {
            if (snapshot) {
                // Without SESSION it applies to the next transaction only, so nothing stays on the pooled
                // connection; once the transaction has started it would be an error.
                statement.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ");
            }
            statement.execute("START TRANSACTION READ ONLY");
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
