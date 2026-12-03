package org.aibi.query.exec;

import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.security.Role;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.api.DatasourceHandle;
import org.aibi.datasource.session.ConnectionErrors;
import org.aibi.query.sql.dialect.Dialect;

/**
 * A database error during execution as the client sees it (架构 §2.6.3, ADR-006 §3, PRD §2.4): the code from
 * {@link Dialect#mapError}, then message and details by code and role.
 * <ul>
 *   <li>{@code QUERY_FAILED}: VIEWER gets {@value #VIEWER_MESSAGE} and no details. Others get the database's text
 *       through {@link ConnectionErrors#sanitize} (no JDBC URL, host, port, user name) and
 *       {@code details.dbCode}; a write rejected by the read-only transaction (PG {@code 25006}, MySQL
 *       {@code 1792}) gets {@value #READ_ONLY_MESSAGE} instead of the text.</li>
 *   <li>{@code QUERY_TIMEOUT}: the configured timeout in the message and in {@code details.timeoutSeconds}.</li>
 *   <li>{@code QUERY_BUSY}, {@code DATASOURCE_UNAVAILABLE}: the default message; the driver's text may name the
 *       host or hold the password and is not shown to anyone.</li>
 * </ul>
 * The exception keeps the {@code SQLException} as its cause for the log, which {@code LogSafeExceptions} redacts.
 */
final class ExecutionErrors {

    static final String VIEWER_MESSAGE = "图表取数失败，请联系图表所有者";
    static final String READ_ONLY_MESSAGE = "只读模式下不允许写操作";
    static final String TIMEOUT_MESSAGE = "查询超时（%d 秒），请缩小范围";

    private static final String PG_READ_ONLY_TRANSACTION = "25006";
    private static final int MYSQL_READ_ONLY_TRANSACTION = 1792;

    private ExecutionErrors() {
    }

    static ApiException of(SQLException e, DatasourceHandle datasource, Role role, Duration timeout) {
        Dialect dialect = Dialect.forKind(datasource.kind());
        ErrorCode code = dialect.mapError(e);
        return switch (code) {
            case QUERY_FAILED -> queryFailed(e, datasource, role);
            case QUERY_TIMEOUT -> {
                int seconds = timeoutSeconds(timeout);
                yield new ApiException(code, TIMEOUT_MESSAGE.formatted(seconds), new QueryTimeoutDetails(seconds),
                        Map.of(), e);
            }
            default -> new ApiException(code, null, null, Map.of(), e);
        };
    }

    private static ApiException queryFailed(SQLException e, DatasourceHandle datasource, Role role) {
        if (role == Role.VIEWER) {
            return new ApiException(ErrorCode.QUERY_FAILED, VIEWER_MESSAGE, null, Map.of(), e);
        }
        String message;
        if (isReadOnlyViolation(e, datasource.kind())) {
            message = READ_ONLY_MESSAGE;
        } else {
            message = ConnectionErrors.sanitize(e.getMessage(), datasource.identity());
            if (message.isBlank()) {
                message = null;
            }
        }
        String dbCode = dbCode(e, datasource.kind());
        return new ApiException(ErrorCode.QUERY_FAILED, message, dbCode == null ? null : new QueryFailedDetails(dbCode),
                Map.of(), e);
    }

    /** Whole seconds, rounded up, at least 1 (openapi.yaml {@code QueryTimeoutDetails}). */
    static int timeoutSeconds(Duration timeout) {
        long seconds = (Math.max(1, timeout.toMillis()) + 999) / 1000;
        return (int) Math.min(Integer.MAX_VALUE, seconds);
    }

    private static boolean isReadOnlyViolation(SQLException e, DatabaseKind kind) {
        return switch (kind) {
            case POSTGRESQL -> PG_READ_ONLY_TRANSACTION.equals(firstSqlState(e));
            case MYSQL -> firstErrorCode(e) == MYSQL_READ_ONLY_TRANSACTION;
        };
    }

    /** PG: the SQLSTATE; MySQL: the error number, or the SQLSTATE when there is none (driver-side errors). */
    static String dbCode(SQLException e, DatabaseKind kind) {
        if (kind == DatabaseKind.MYSQL) {
            int number = firstErrorCode(e);
            if (number != 0) {
                return Integer.toString(number);
            }
        }
        return firstSqlState(e);
    }

    private static String firstSqlState(Throwable e) {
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

    private static int firstErrorCode(Throwable e) {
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
