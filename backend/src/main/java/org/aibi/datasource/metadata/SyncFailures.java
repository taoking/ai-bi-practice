package org.aibi.datasource.metadata;

import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.Optional;

import org.aibi.common.error.ErrorCode;
import org.aibi.datasource.api.ConnectionFailureReason;
import org.aibi.datasource.api.DatasourceHandle;
import org.aibi.datasource.session.ConnectionErrors;

/**
 * The Chinese {@code errorMessage} of a failed sync (PRD US-16: "失败（原因）"). Driver text only after
 * {@link ConnectionErrors#sanitize} (架构 §2.7.3), so no JDBC URL, host, port or user name; the whole message is
 * at most {@value ConnectionErrors#MAX_MESSAGE_LENGTH} characters ({@code datasource_sync.error_message}).
 */
final class SyncFailures {

    static final String DECRYPT_FAILED = "数据源密码无法解密，请检查加密密钥配置，或重新填写该数据源的密码";
    static final String INTERNAL = "同步失败：服务器内部错误";
    /** A {@code RUNNING} row older than the stale limit (数据模型 §3.3). */
    static final String ABANDONED = "同步中断";

    private SyncFailures() {
    }

    static String timeout(Duration budget) {
        return "同步超时（" + budget.toSeconds() + " 秒），请稍后重试";
    }

    static String of(SQLException e, DatasourceHandle datasource, Duration budget) {
        if (e instanceof SQLTimeoutException) {
            return timeout(budget);
        }
        if (e instanceof SQLTransientConnectionException) {
            SQLException driver = driverCause(e);
            if (driver == null) {
                return "数据源连接繁忙，请稍后重试";
            }
            return connectFailed(ConnectionErrors.classifyConnect(driver, datasource.kind()), driver, datasource);
        }
        Optional<ErrorCode> code = ConnectionErrors.classifyExecution(e, datasource.kind());
        if (code.isPresent()) {
            return switch (code.get()) {
                case QUERY_TIMEOUT -> timeout(budget);
                case QUERY_BUSY -> "数据源连接繁忙，请稍后重试";
                default -> limit("与数据源的连接中断" + detail(e, datasource));
            };
        }
        return limit("读取元数据失败" + detail(e, datasource));
    }

    private static String connectFailed(ConnectionFailureReason reason, SQLException e, DatasourceHandle datasource) {
        return switch (reason) {
            case HOST_UNREACHABLE -> "无法连接到数据源：主机不可达或端口被拒绝";
            case AUTH_FAILED -> "无法连接到数据源：认证失败，请检查用户名和密码";
            case DATABASE_NOT_FOUND -> "无法连接到数据源：数据库不存在";
            case VENDOR_MISMATCH -> "无法连接到数据源：数据库类型与实际服务不匹配";
            case TIMEOUT -> "无法连接到数据源：连接超时";
            default -> limit("无法连接到数据源" + detail(e, datasource));
        };
    }

    /** {@code （SQLSTATE x）：<sanitized driver text>}, or less when there is nothing safe to show. */
    private static String detail(SQLException e, DatasourceHandle datasource) {
        String state = e.getSQLState() == null ? "" : "（SQLSTATE " + e.getSQLState() + "）";
        String text = ConnectionErrors.sanitize(e.getMessage(), datasource.identity());
        return text.isEmpty() ? state : state + "：" + text;
    }

    private static SQLException driverCause(SQLException e) {
        for (Throwable t = e.getCause(); t != null && t != t.getCause(); t = t.getCause()) {
            if (t instanceof SQLException sql) {
                return sql;
            }
        }
        return null;
    }

    private static String limit(String message) {
        return message.length() <= ConnectionErrors.MAX_MESSAGE_LENGTH
                ? message : message.substring(0, ConnectionErrors.MAX_MESSAGE_LENGTH);
    }
}
