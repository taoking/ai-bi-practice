package org.aibi.datasource.session;

import java.net.SocketTimeoutException;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientConnectionException;
import java.util.Objects;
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
    /** ER_ACCESS_DENIED_ERROR: wrong user name or password. */
    private static final int MYSQL_ACCESS_DENIED = 1045;
    /** ER_BAD_DB_ERROR. */
    private static final int MYSQL_UNKNOWN_DATABASE = 1049;
    /** ER_DBACCESS_DENIED_ERROR: the database is missing or the account may not use it. */
    private static final int MYSQL_DATABASE_ACCESS_DENIED = 1044;
    /** ER_QUERY_TIMEOUT ({@code max_execution_time}), ER_QUERY_INTERRUPTED ({@code KILL QUERY}). */
    private static final Set<Integer> MYSQL_TIMEOUT_CODES = Set.of(3024, 1317);

    // MySQL reports the client address as 'user'@'host', independently of the configured server.
    private static final Pattern MYSQL_ACCOUNT = Pattern.compile("'[^']*'@'[^']*'");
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
        Objects.requireNonNull(kind, "kind");
        if (deadlineReached || hasCause(e, SocketTimeoutException.class)) {
            return ConnectionFailureReason.TIMEOUT;
        }
        if (kind == DatabaseKind.MYSQL) {
            return classifyMysqlConnect(e);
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
        Objects.requireNonNull(kind, "kind");
        if (e instanceof SQLTransientConnectionException) {
            // Hikari's "Connection is not available": with a driver error as cause the pool could not
            // connect at all; without one every connection was busy for the whole wait.
            return Optional.of(driverCause(e) != null ? ErrorCode.DATASOURCE_UNAVAILABLE : ErrorCode.QUERY_BUSY);
        }
        if (kind == DatabaseKind.MYSQL) {
            return classifyMysqlExecution(e);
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
        String result = MYSQL_ACCOUNT.matcher(message).replaceAll("'***'@'***'");
        result = JDBC_URL.matcher(result).replaceAll(REDACTED);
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

    /**
     * MySQL by error number (架构 §2.7.3): 1045 → {@code AUTH_FAILED}, 1049 → {@code DATABASE_NOT_FOUND}, a
     * communications failure (SQLSTATE class 08, also for an unknown host) → {@code HOST_UNREACHABLE}. MySQL answers
     * 1044 ("access denied to database") both for a missing database and for one the account may not use, so 1044
     * stays {@code OTHER} with the driver's message rather than guessing.
     */
    private static ConnectionFailureReason classifyMysqlConnect(SQLException e) {
        int code = errorCode(e);
        if (code == MYSQL_ACCESS_DENIED) {
            return ConnectionFailureReason.AUTH_FAILED;
        }
        if (code == MYSQL_UNKNOWN_DATABASE) {
            return ConnectionFailureReason.DATABASE_NOT_FOUND;
        }
        String state = sqlState(e);
        if (state != null && state.startsWith("08")) {
            return ConnectionFailureReason.HOST_UNREACHABLE;
        }
        return ConnectionFailureReason.OTHER;
    }

    /**
     * MySQL 1044 at connect time: the database does not exist or the account may not use it; MySQL does not say
     * which. Stays {@code OTHER} (see {@link #classifyMysqlConnect}); the caller only adds a hint to the message.
     */
    public static boolean isDatabaseAccessDenied(SQLException e, DatabaseKind kind) {
        return kind == DatabaseKind.MYSQL && errorCode(e) == MYSQL_DATABASE_ACCESS_DENIED;
    }

    /**
     * MySQL part of ADR-006 §3: 3024 ({@code max_execution_time} exceeded), 1317 (query interrupted, e.g. by the
     * driver's {@code KILL QUERY}) and the driver's own statement timeout → {@code QUERY_TIMEOUT}; SQLSTATE class 08
     * (communications failure, server gone) → {@code DATASOURCE_UNAVAILABLE}.
     */
    private static Optional<ErrorCode> classifyMysqlExecution(SQLException e) {
        int code = errorCode(e);
        if (MYSQL_TIMEOUT_CODES.contains(code) || hasCause(e, SQLTimeoutException.class)) {
            return Optional.of(ErrorCode.QUERY_TIMEOUT);
        }
        String state = sqlState(e);
        if (state != null && state.startsWith("08")) {
            return Optional.of(ErrorCode.DATASOURCE_UNAVAILABLE);
        }
        return Optional.empty();
    }

    /** First non-zero vendor error number in the cause chain; 0 if none. */
    private static int errorCode(SQLException e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && sql.getErrorCode() != 0) {
                return sql.getErrorCode();
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return 0;
    }
}
