package org.aibi.query.exec;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Optional;

import org.aibi.datasource.session.ReadOnlySession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The collation of a MySQL or MariaDB session, which texts take that are computed without a text column: constants,
 * {@code CASE}, {@code DATE_FORMAT}, {@code CAST(... AS CHAR)}. Only for reports whose sources cannot be aligned with the
 * one that connections have (架构 §2.6.7, #600). It is a session setting, so changing it neither ends the transaction nor
 * its snapshot, and a rollback does not undo it.
 */
final class SessionCollation {

    private static final Logger log = LoggerFactory.getLogger(SessionCollation.class);

    /**
     * The collation of the connection if that of the database could take its place. Setting it also sets
     * {@code character_set_connection}: texts would lose characters with a database that is not {@code utf8mb4}. And only one
     * that ignores case, as that of the connection does: {@code _bin} and {@code _cs} would silently drop rows that a filter or
     * the SQL of a dataset selects by comparing constants.
     */
    static final String REPLACEABLE = "SELECT IF(@@character_set_database = 'utf8mb4'"
            + " AND RIGHT(@@collation_database, 3) = '_ci'"
            + " AND @@collation_database <> @@collation_connection, @@collation_connection, NULL)";
    static final String USE_DATABASE_DEFAULT = "SET SESSION collation_connection = @@collation_database";
    static final String RESTORE = "SET SESSION collation_connection = ?";
    private static final Duration RESTORE_TIMEOUT = Duration.ofSeconds(1);

    private SessionCollation() {
    }

    /** To be given to {@link #restore}; empty when there is nothing to gain from {@link #useDatabaseDefault}, or it is unknown. */
    static Optional<String> replaceable(Connection connection, Duration timeout) {
        try (PreparedStatement statement = ReadOnlySession.prepare(connection, REPLACEABLE, timeout);
                ResultSet rs = statement.executeQuery()) {
            return rs.next() ? Optional.ofNullable(rs.getString(1)) : Optional.empty();
        } catch (SQLException e) {
            log.warn("query.database_collation_unknown errorCode={} SQLSTATE={}", e.getErrorCode(), e.getSQLState());
            return Optional.empty();
        }
    }

    /** @return whether it worked; {@link #restore} is needed in any case */
    static boolean useDatabaseDefault(Connection connection, Duration timeout) {
        try (PreparedStatement statement = ReadOnlySession.prepare(connection, USE_DATABASE_DEFAULT, timeout)) {
            statement.execute();
            return true;
        } catch (SQLException e) {
            log.warn("query.database_collation_refused errorCode={} SQLSTATE={}", e.getErrorCode(), e.getSQLState());
            return false;
        }
    }

    /**
     * The next user of the connection must find it as it was. If that cannot be done, it is aborted: the rollback of
     * {@link ReadOnlySession} then fails, upon which the pool drops it.
     */
    static void restore(Connection connection, String collation) {
        try (PreparedStatement statement = ReadOnlySession.prepare(connection, RESTORE, RESTORE_TIMEOUT)) {
            statement.setString(1, collation);
            statement.execute();
        } catch (SQLException | RuntimeException e) {
            log.warn("query.collation_not_restored error={} SQLSTATE={}", e.getClass().getSimpleName(),
                    e instanceof SQLException sql ? sql.getSQLState() : null);
            abort(connection);
        }
    }

    private static void abort(Connection connection) {
        try {
            connection.abort(Runnable::run);
        } catch (SQLException e) {
            throw new IllegalStateException("connection with a changed collation cannot be dropped", e);
        }
    }
}
