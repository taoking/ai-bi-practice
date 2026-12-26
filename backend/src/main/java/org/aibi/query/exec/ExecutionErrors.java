package org.aibi.query.exec;

import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.CauseChain;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.security.Role;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.api.DatasourceHandle;
import org.aibi.datasource.session.ConnectionErrors;
import org.aibi.query.ir.PivotLevels;
import org.aibi.query.ir.Source;
import org.aibi.query.result.QueryRowsLimitDetails;
import org.aibi.query.result.ReportKeyDetails;
import org.aibi.query.result.ValueNotUniqueDetails;
import org.aibi.query.sql.dialect.Dialect;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;

/**
 * A database error during execution as the client sees it (架构 §2.6.3, ADR-006 §3, PRD §2.4): the code from
 * {@link Dialect#mapError}, then message and details by code, role and source.
 * <ul>
 *   <li>{@code QUERY_FAILED}: VIEWER gets {@value #VIEWER_MESSAGE} and no details. ADMIN, and EDITOR on a table, get
 *       the database's text through {@link ConnectionErrors#sanitize} (no JDBC URL, host, port, user name) and
 *       {@code details.dbCode} (plus {@code line} / {@code position} when available for SQL dry-run / inference);
 *       a write rejected by the read-only transaction (PG {@code 25006}, MySQL {@code 1792}) gets
 *       {@value #READ_ONLY_MESSAGE} instead of the text. EDITOR on anything else gets a fixed message with the code
 *       and only {@code details.dbCode}: the text may quote the SQL dataset's SQL, which an EDITOR must not see
 *       (PRD US-33, #355).</li>
 *   <li>{@code QUERY_TIMEOUT}: the configured timeout in the message and in {@code details.timeoutSeconds}.</li>
 *   <li>{@code QUERY_BUSY}, {@code DATASOURCE_UNAVAILABLE}: the default message; the driver's text may name the
 *       host or hold the password and is not shown to anyone.</li>
 * </ul>
 * What a pivot table adds ({@link #pivotMismatch}, {@link #pivotLongText}, {@link #pivotSameValue},
 * {@link #pivotTooManyColumns}) is the same for every role and source.
 *
 * <p>The exception keeps the {@code SQLException} as its cause for the log, which {@code LogSafeExceptions} redacts.
 */
final class ExecutionErrors {

    static final String VIEWER_MESSAGE = "图表取数失败，请联系图表所有者";
    static final String SQL_DATASET_MESSAGE = "SQL 数据集查询失败（数据库错误码 %s），请联系管理员处理";
    static final String SQL_DATASET_MESSAGE_WITHOUT_CODE = "SQL 数据集查询失败，请联系管理员处理";
    static final String READ_ONLY_MESSAGE = "只读模式下不允许写操作";
    static final String TIMEOUT_MESSAGE = "查询超时（%d 秒），请缩小范围";
    static final String REPORT_VIEWER_MESSAGE = "报表取数失败，请联系报表所有者";
    static final String REPORT_LONG_TEXT_MESSAGE = "分组字段里有超过 256 个字符的长文本，数据库无法可靠地区分和排序，不能出报表。请换用较短的字段分组，或把这类值筛选掉";
    static final String PIVOT_MISMATCH_MESSAGE = "查询期间数据发生了变化，小计对不上，请重试";
    static final String PIVOT_LONG_TEXT_MESSAGE = "维度里有超过 256 个字符的长文本，数据库无法可靠地区分和排序，不能画成透视表。请换用较短的字段做维度，或把这类值筛选掉";
    static final String PIVOT_SAME_VALUE_MESSAGE = "维度里有多个分组显示为同一个值，不能画成透视表。请换一个字段做维度；日期时间字段可以加上时间粒度";

    private static final String PG_READ_ONLY_TRANSACTION = "25006";
    private static final int MYSQL_READ_ONLY_TRANSACTION = 1792;
    /** Collation mismatch and indeterminate collation. */
    private static final Set<String> PG_COLLATION_CONFLICTS = Set.of("42P21", "42P22");
    /** Illegal mix of two, three or more collations. */
    private static final Set<String> MYSQL_COLLATION_CONFLICTS = Set.of("1267", "1270", "1271");
    private static final Pattern MYSQL_AT_LINE = Pattern.compile("\\bat line (\\d+)\\b", Pattern.CASE_INSENSITIVE);

    private ExecutionErrors() {
    }

    /**
     * @param source   what the query reads; anything but a {@link Source.Table}, {@code null} included, counts as a
     *                 SQL dataset
     * @param location maps error positions to the SQL the user wrote, or {@code null}
     */
    static ApiException of(SQLException e, DatasourceHandle datasource, Source source, Role role, Duration timeout,
            SqlLocationContext location) {
        return of(e, datasource, source, role, timeout, location, VIEWER_MESSAGE);
    }

    /** {@link #of} for a report: the message for a VIEWER is {@value #REPORT_VIEWER_MESSAGE}. */
    static ApiException ofReport(SQLException e, DatasourceHandle datasource, Source source, Role role,
            Duration timeout) {
        return of(e, datasource, source, role, timeout, null, REPORT_VIEWER_MESSAGE);
    }

    private static ApiException of(SQLException e, DatasourceHandle datasource, Source source, Role role,
            Duration timeout, SqlLocationContext location, String viewerMessage) {
        Dialect dialect = Dialect.forKind(datasource.kind());
        ErrorCode code = dialect.mapError(e);
        return switch (code) {
            case QUERY_FAILED -> queryFailed(e, datasource, source, role, location, viewerMessage);
            case QUERY_TIMEOUT -> timedOut(timeout, e);
            default -> new ApiException(code, null, null, Map.of(), e);
        };
    }

    /**
     * 504 {@code QUERY_TIMEOUT}.
     *
     * @param timeout the configured timeout, even if a statement had less time left
     * @param cause   the database's error; {@code null} when the time was up before a statement started
     */
    static ApiException timedOut(Duration timeout, SQLException cause) {
        int seconds = timeoutSeconds(timeout);
        return new ApiException(ErrorCode.QUERY_TIMEOUT, TIMEOUT_MESSAGE.formatted(seconds),
                new QueryTimeoutDetails(seconds), Map.of(), cause);
    }

    /**
     * The levels of a pivot table or report do not fit together (架构 §2.6.5, §2.6.7). Not a database error and without anything of the SQL,
     * so everyone gets the same message, and no details.
     */
    static ApiException pivotMismatch() {
        return new ApiException(ErrorCode.QUERY_FAILED, PIVOT_MISMATCH_MESSAGE);
    }

    /** Like {@link #pivotMismatch}, but caused by long text that has no reliable rank: trying again would not help. */
    static ApiException pivotLongText() {
        return new ApiException(ErrorCode.QUERY_FAILED, PIVOT_LONG_TEXT_MESSAGE);
    }

    /** Like {@link #pivotMismatch}, but caused by groups the client could not tell apart: trying again would not help. */
    static ApiException pivotSameValue() {
        return new ApiException(ErrorCode.QUERY_FAILED, PIVOT_SAME_VALUE_MESSAGE);
    }

    /** 422: the pivot table has more columns than {@link PivotLevels#MAX_COLUMNS}. */
    static ApiException pivotTooManyColumns() {
        return new ApiException(ErrorCode.PIVOT_TOO_MANY_COLUMNS, null,
                new PivotTooManyColumnsDetails(PivotLevels.MAX_COLUMNS));
    }

    /** {@link #pivotLongText} for a report. */
    static ApiException reportLongText() {
        return new ApiException(ErrorCode.QUERY_FAILED, REPORT_LONG_TEXT_MESSAGE);
    }

    /**
     * 422: a {@code ReportQuery.UniqueValue} has more than one value for some combination of groups. This and
     * {@link #reportTooLarge} have the default message, which tells nothing; the {@code report} module writes a better one
     * for those who may see it (架构 §2.15.6).
     *
     * @param key of the unique value
     */
    static ApiException valueNotUnique(String key) {
        return new ApiException(ErrorCode.REPORT_DATA_INVALID, null, new ValueNotUniqueDetails(key));
    }

    /**
     * 422: a level of a report has more than {@code maxRows} rows.
     *
     * @param sourceKey {@code null} when there is only one source, which is not named
     */
    static ApiException reportTooLarge(int maxRows, String sourceKey) {
        return new ApiException(ErrorCode.REPORT_TOO_LARGE, null,
                new QueryRowsLimitDetails(QueryRowsLimitDetails.LIMIT, maxRows, sourceKey));
    }

    /**
     * 422: the database compares the fields of two sources by different rules, so their groups cannot be matched.
     *
     * @param sourceKey a linked source, never the owner of the group
     * @param cause     the database's error, or {@code null}
     */
    static ApiException keyCollationMismatch(String groupKey, String sourceKey, SQLException cause) {
        return new ApiException(ErrorCode.REPORT_DATA_INVALID, null,
                new ReportKeyDetails(ReportKeyDetails.KEY_COLLATION_MISMATCH, groupKey, sourceKey), Map.of(), cause);
    }

    /** Whether the database refused to compare two texts because it did not know which collation to use. */
    static boolean isCollationConflict(SQLException e, DatabaseKind kind) {
        String code = dbCode(e, kind);
        return code != null && (kind.isMysqlFamily() ? MYSQL_COLLATION_CONFLICTS : PG_COLLATION_CONFLICTS).contains(code);
    }

    private static ApiException queryFailed(SQLException e, DatasourceHandle datasource, Source source, Role role,
            SqlLocationContext location, String viewerMessage) {
        if (role == Role.VIEWER) {
            return new ApiException(ErrorCode.QUERY_FAILED, viewerMessage, null, Map.of(), e);
        }
        String dbCode = dbCode(e, datasource.kind());
        if (!maySeeDatabaseText(role, source)) {
            return dbCode == null
                    ? new ApiException(ErrorCode.QUERY_FAILED, SQL_DATASET_MESSAGE_WITHOUT_CODE, null, Map.of(), e)
                    : new ApiException(ErrorCode.QUERY_FAILED, SQL_DATASET_MESSAGE.formatted(dbCode),
                            new QueryFailedDetails(dbCode), Map.of(), e);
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
            } else if (datasource.kind().isMysqlFamily()) {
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

    /** Denies by default (架构 §2.6.3): only ADMIN, or EDITOR on what is known to be a table. */
    private static boolean maySeeDatabaseText(Role role, Source source) {
        return role == Role.ADMIN || (role == Role.EDITOR && source instanceof Source.Table);
    }

    /** Whole seconds, rounded up, at least 1 (openapi.yaml {@code QueryTimeoutDetails}). */
    static int timeoutSeconds(Duration timeout) {
        long seconds = (Math.max(1, timeout.toMillis()) + 999) / 1000;
        return (int) Math.min(Integer.MAX_VALUE, seconds);
    }

    private static boolean isReadOnlyViolation(SQLException e, DatabaseKind kind) {
        return switch (kind) {
            case POSTGRESQL -> PG_READ_ONLY_TRANSACTION.equals(firstSqlState(e));
            case MYSQL, MARIADB -> firstErrorCode(e) == MYSQL_READ_ONLY_TRANSACTION;
        };
    }

    /** PG: the SQLSTATE; MySQL: the error number, or the SQLSTATE when there is none (driver-side errors). */
    static String dbCode(SQLException e, DatabaseKind kind) {
        if (kind.isMysqlFamily()) {
            int number = firstErrorCode(e);
            if (number != 0) {
                return Integer.toString(number);
            }
        }
        return firstSqlState(e);
    }

    private static int pgErrorPosition(Throwable e) {
        return CauseChain.first(e, t -> {
            ServerErrorMessage server = t instanceof PSQLException pg ? pg.getServerErrorMessage() : null;
            return server != null && server.getPosition() > 0 ? server.getPosition() : null;
        }).orElse(0);
    }

    private static Integer mysqlErrorLine(Throwable e) {
        return CauseChain.first(e, t -> t instanceof SQLException sql && sql.getMessage() != null
                ? parseMysqlErrorLine(sql.getMessage()) : null).orElse(null);
    }

    private static Integer parseMysqlErrorLine(String message) {
        Matcher matcher = MYSQL_AT_LINE.matcher(message);
        if (!matcher.find()) {
            return null;
        }
        try {
            int line = Integer.parseInt(matcher.group(1));
            return line >= 1 ? line : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static String firstSqlState(Throwable e) {
        return CauseChain.first(e, t -> t instanceof SQLException sql ? sql.getSQLState() : null).orElse(null);
    }

    private static int firstErrorCode(Throwable e) {
        return CauseChain.first(e, t -> t instanceof SQLException sql && sql.getErrorCode() != 0
                ? sql.getErrorCode() : null).orElse(0);
    }
}
