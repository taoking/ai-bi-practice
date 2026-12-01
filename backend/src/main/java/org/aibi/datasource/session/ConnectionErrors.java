package org.aibi.datasource.session;

import java.net.SocketTimeoutException;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.aibi.common.error.ErrorCode;
import org.aibi.datasource.api.ConnectionFailureReason;
import org.aibi.datasource.api.ConnectionIdentity;
import org.aibi.datasource.api.DatabaseKind;

/**
 * Connection-related error handling shared by the connection test, the privilege check, metadata sync and
 * the query module (架构 §2.7.3). The query module's {@code Dialect.mapError} calls
 * {@link #classifyExecution} first and handles query errors itself.
 */
public final class ConnectionErrors {

    /** Longest message kept after {@link #sanitize}. */
    public static final int MAX_MESSAGE_LENGTH = 1000;
    static final String REDACTED = "***";

    private static final Set<String> PG_AUTH_STATES = Set.of("28P01", "28000");
    private static final String PG_DATABASE_NOT_FOUND = "3D000";
    private static final String PG_QUERY_CANCELED = "57014";
    /** admin_shutdown, crash_shutdown, cannot_connect_now: the server went away. */
    private static final Set<String> PG_SERVER_GONE_STATES = Set.of("57P01", "57P02", "57P03");

    private static final Pattern JDBC_URL = Pattern.compile("jdbc:[^\\s'\"]+", Pattern.CASE_INSENSITIVE);
    private static final Pattern SECRET_PAIR = Pattern.compile(
            "\\b(password|passwd|pwd|secret)(\\s*[=:]\\s*)(\"[^\"]*\"|'[^']*'|[^\\s,;&)]+)", Pattern.CASE_INSENSITIVE);

    private ConnectionErrors() {
    }

    /** Failure class of a connection attempt that did not reach its deadline (US-11). */
    public static ConnectionFailureReason classifyConnect(SQLException e, DatabaseKind kind) {
        return classifyConnect(e, kind, false);
    }

    /**
     * Failure class of a connection attempt (US-11).
     *
     * @param deadlineReached the attempt ran for the whole connect timeout. The driver's login timeout
     *                        carries no cause and a localized message, so the caller's clock decides
     */
    public static ConnectionFailureReason classifyConnect(SQLException e, DatabaseKind kind, boolean deadlineReached) {
        requirePostgres(kind);
        if (deadlineReached || hasCause(e, SocketTimeoutException.class)) {
            return ConnectionFailureReason.TIMEOUT;
        }
        String state = sqlState(e);
        if (state == null) {
            return ConnectionFailureReason.OTHER;
        }
        if (PG_AUTH_STATES.contains(state)) {
            return ConnectionFailureReason.AUTH_FAILED;
        }
        if (PG_DATABASE_NOT_FOUND.equals(state)) {
            return ConnectionFailureReason.DATABASE_NOT_FOUND;
        }
        if (state.startsWith("08")) {
            return ConnectionFailureReason.HOST_UNREACHABLE;
        }
        return ConnectionFailureReason.OTHER;
    }

    /**
     * The connection-related part of execution errors (ADR-006 §3): the pool had no free connection in
     * time → {@code QUERY_BUSY}; statement canceled by a timeout → {@code QUERY_TIMEOUT}; connection
     * failed or broke → {@code DATASOURCE_UNAVAILABLE}. Anything else is a query error for the caller.
     */
    public static Optional<ErrorCode> classifyExecution(SQLException e, DatabaseKind kind) {
        requirePostgres(kind);
        if (e instanceof SQLTransientConnectionException) {
            // Hikari's "Connection is not available": with a driver error as cause the pool could not
            // connect at all; without one every connection was busy for the whole wait.
            return Optional.of(driverCause(e) != null ? ErrorCode.DATASOURCE_UNAVAILABLE : ErrorCode.QUERY_BUSY);
        }
        String state = sqlState(e);
        if (state == null) {
            return Optional.empty();
        }
        if (PG_QUERY_CANCELED.equals(state)) {
            return Optional.of(ErrorCode.QUERY_TIMEOUT);
        }
        if (state.startsWith("08") || PG_SERVER_GONE_STATES.contains(state)) {
            return Optional.of(ErrorCode.DATASOURCE_UNAVAILABLE);
        }
        return Optional.empty();
    }

    /**
     * Removes what must not reach the user or the metadata database (架构 §2.7.3): JDBC URLs,
     * {@code password=...}-style pairs, and the host, port and user name of {@code identity}. The result is
     * at most {@value #MAX_MESSAGE_LENGTH} characters. The password itself is not known here; callers that
     * hold it must also check for it.
     */
    public static String sanitize(String message, ConnectionIdentity identity) {
        if (message == null || message.isBlank()) {
            return "";
        }
        String result = JDBC_URL.matcher(message).replaceAll(REDACTED);
        result = SECRET_PAIR.matcher(result).replaceAll(m -> Matcher.quoteReplacement(m.group(1) + m.group(2) + REDACTED));
        if (identity != null) {
            result = replaceToken(result, identity.host(), true);
            result = replaceToken(result, Integer.toString(identity.port()), false);
            result = replaceToken(result, identity.username(), false);
        }
        if (result.length() > MAX_MESSAGE_LENGTH) {
            result = result.substring(0, MAX_MESSAGE_LENGTH);
        }
        return result;
    }

    /** Replaces {@code token} where it is not part of a longer identifier or number. */
    private static String replaceToken(String text, String token, boolean ignoreCase) {
        if (token == null || token.isEmpty()) {
            return text;
        }
        int flags = ignoreCase ? Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE : 0;
        Pattern pattern = Pattern.compile("(?<![A-Za-z0-9_$.-])" + Pattern.quote(token) + "(?![A-Za-z0-9_$-])", flags);
        return pattern.matcher(text).replaceAll(REDACTED);
    }

    private static String sqlState(SQLException e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && sql.getSQLState() != null) {
                return sql.getSQLState();
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return null;
    }

    private static SQLException driverCause(SQLException e) {
        if (e.getCause() instanceof SQLException cause) {
            return cause;
        }
        return e.getNextException();
    }

    private static boolean hasCause(Throwable e, Class<? extends Throwable> type) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (type.isInstance(t)) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    private static void requirePostgres(DatabaseKind kind) {
        if (kind != DatabaseKind.POSTGRESQL) {
            throw new UnsupportedOperationException("MySQL datasources arrive with US-15 (Sprint 2)");
        }
    }
}
