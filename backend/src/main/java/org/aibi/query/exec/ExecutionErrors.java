package org.aibi.query.exec;

import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.security.Role;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.api.DatasourceHandle;
import org.aibi.datasource.session.ConnectionErrors;
import org.aibi.query.sql.dialect.Dialect;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;

/**
 * A database error during execution as the client sees it (架构 §2.6.3, ADR-006 §3, PRD §2.4): the code from
 * {@link Dialect#mapError}, then message and details by code and role.
 * <ul>
 *   <li>{@code QUERY_FAILED}: VIEWER gets {@value #VIEWER_MESSAGE} and no details. Others get the database's text
 *       through {@link ConnectionErrors#sanitize} (no JDBC URL, host, port, user name) and
 *       {@code details.dbCode} (plus {@code line} / {@code position} when available for SQL dry-run / inference);
 *       a write rejected by the read-only transaction (PG {@code 25006}, MySQL {@code 1792}) gets
 *       {@value #READ_ONLY_MESSAGE} instead of the text.</li>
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
    private static final Pattern MYSQL_AT_LINE = Pattern.compile("\\bat line (\\d+)\\b", Pattern.CASE_INSENSITIVE);

    private ExecutionErrors() {
    }

    static ApiException of(SQLException e, DatasourceHandle datasource, Role role, Duration timeout) {
        return of(e, datasource, role, timeout, null);
    }

    static ApiException of(SQLException e, DatasourceHandle datasource, Role role, Duration timeout,
            SqlLocationContext location) {
        Dialect dialect = Dialect.forKind(datasource.kind());
        ErrorCode code = dialect.mapError(e);
        return switch (code) {
            case QUERY_FAILED -> queryFailed(e, datasource, role, location);
            case QUERY_TIMEOUT -> {
                int seconds = timeoutSeconds(timeout);
                yield new ApiException(code, TIMEOUT_MESSAGE.formatted(seconds), new QueryTimeoutDetails(seconds),
                        Map.of(), e);
            }
            default -> new ApiException(code, null, null, Map.of(), e);
        };
    }

    private static ApiException queryFailed(SQLException e, DatasourceHandle datasource, Role role,
            SqlLocationContext location) {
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
        Integer line = null;
        Integer position = null;
        if (location != null) {
            if (datasource.kind() == DatabaseKind.POSTGRESQL) {
                int pgPos = pgErrorPosition(e);
                int[] mapped = location.mapPgPosition(pgPos);
                if (mapped != null) {
                    line = mapped[0];
                    position = mapped[1];
                }
            } else if (datasource.kind() == DatabaseKind.MYSQL) {
                Integer rawLine = mysqlErrorLine(e);
                if (rawLine != null) {
                    line = location.mapMysqlLine(rawLine);
                }
            }
        }
        QueryFailedDetails details = (dbCode == null && line == null && position == null)
                ? null
                : new QueryFailedDetails(dbCode, line, position);
        return new ApiException(ErrorCode.QUERY_FAILED, message, details, Map.of(), e);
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

    private static int pgErrorPosition(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof PSQLException pg) {
                ServerErrorMessage server = pg.getServerErrorMessage();
                if (server != null && server.getPosition() > 0) {
                    return server.getPosition();
                }
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return 0;
    }

    private static Integer mysqlErrorLine(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && sql.getMessage() != null) {
                Matcher matcher = MYSQL_AT_LINE.matcher(sql.getMessage());
                if (matcher.find()) {
                    try {
                        int line = Integer.parseInt(matcher.group(1));
                        if (line >= 1) {
                            return line;
                        }
                    } catch (NumberFormatException ignored) {
                        // fall through
                    }
                }
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return null;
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
