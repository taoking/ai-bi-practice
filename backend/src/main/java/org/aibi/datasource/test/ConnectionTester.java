package org.aibi.datasource.test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import javax.sql.DataSource;

import org.aibi.common.error.ErrorCode;
import org.aibi.datasource.api.ConnectionFailureReason;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.connect.ConnectionSpec;
import org.aibi.datasource.connect.DatasourceProperties;
import org.aibi.datasource.connect.DriverDataSourceFactory;
import org.aibi.datasource.connect.SessionInitializingDataSource;
import org.aibi.datasource.privilege.PrivilegeInspector;
import org.aibi.datasource.privilege.PrivilegeReport;
import org.aibi.datasource.session.ConnectionErrors;
import org.aibi.datasource.session.ReadOnlySession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Tests a connection on a temporary connection that never enters a pool (US-11, 架构 §2.7.1): connect with
 * the session setup, then read the server version and run the read-only check inside
 * {@link ReadOnlySession}, then close.
 */
@Component
public class ConnectionTester {

    private static final Logger log = LoggerFactory.getLogger(ConnectionTester.class);
    /** A failure this close to the deadline counts as a timeout (the login timeout fires on time). */
    private static final Duration DEADLINE_SLACK = Duration.ofMillis(250);
    /** Read timeout of the temporary socket: the statement timeout plus a margin, so nothing hangs forever. */
    private static final Duration SOCKET_TIMEOUT_MARGIN = Duration.ofSeconds(5);

    private final DriverDataSourceFactory factory;
    private final Map<DatabaseKind, PrivilegeInspector> inspectors = new EnumMap<>(DatabaseKind.class);
    private final Duration timeout;

    public ConnectionTester(DriverDataSourceFactory factory, List<PrivilegeInspector> inspectors,
            DatasourceProperties properties) {
        this.factory = factory;
        inspectors.forEach(i -> this.inspectors.put(i.kind(), i));
        this.timeout = properties.connectionTestTimeout();
    }

    public ConnectionTestResult test(ConnectionSpec spec) {
        ConnectionTestResult result = run(spec);
        if (result.success()) {
            log.info("datasource.connection_test success=true host={} port={} database={} username={} level={}",
                    spec.host(), spec.port(), spec.database(), spec.username(), result.privilege().level());
        } else {
            log.info("datasource.connection_test success=false host={} port={} database={} username={} reason={}",
                    spec.host(), spec.port(), spec.database(), spec.username(), result.failure().reason());
        }
        return result;
    }

    private ConnectionTestResult run(ConnectionSpec spec) {
        DataSource dataSource = new SessionInitializingDataSource(
                factory.create(spec, timeout, timeout.plus(SOCKET_TIMEOUT_MARGIN)), spec.kind());
        long started = System.nanoTime();
        Connection connection;
        try {
            connection = dataSource.getConnection();
        } catch (SQLException e) {
            boolean deadlineReached = Duration.ofNanos(System.nanoTime() - started).compareTo(timeout.minus(DEADLINE_SLACK)) >= 0;
            ConnectionFailureReason reason = ConnectionErrors.classifyConnect(e, spec.kind(), deadlineReached);
            return failed(reason, e, spec);
        }
        try (connection) {
            // Same state as a pooled connection (架构 §2.7.1).
            connection.setAutoCommit(false);
            connection.setReadOnly(true);
            return ReadOnlySession.withReadOnly(connection, spec.kind(), timeout, spec.timezone(), c -> {
                ServerVersion version = serverVersion(c);
                PrivilegeReport privilege = inspector(spec.kind()).inspect(c, version.number());
                return ConnectionTestResult.succeeded(version.display(), privilege);
            });
        } catch (SQLException e) {
            Optional<ErrorCode> code = ConnectionErrors.classifyExecution(e, spec.kind());
            ConnectionFailureReason reason = code.filter(c -> c == ErrorCode.QUERY_TIMEOUT).isPresent()
                    ? ConnectionFailureReason.TIMEOUT : ConnectionFailureReason.OTHER;
            return failed(reason, e, spec);
        }
    }

    private PrivilegeInspector inspector(DatabaseKind kind) {
        PrivilegeInspector inspector = inspectors.get(kind);
        if (inspector == null) {
            throw new IllegalStateException("no privilege inspector for " + kind);
        }
        return inspector;
    }

    private static ServerVersion serverVersion(Connection connection) throws SQLException {
        String sql = "SELECT current_setting('server_version'), current_setting('server_version_num')::int";
        try (PreparedStatement statement = connection.prepareStatement(sql);
                ResultSet rs = statement.executeQuery()) {
            rs.next();
            return new ServerVersion("PostgreSQL " + rs.getString(1), rs.getInt(2));
        }
    }

    private ConnectionTestResult failed(ConnectionFailureReason reason, SQLException e, ConnectionSpec spec) {
        log.debug("connection test failed: reason={} SQLSTATE={}", reason, e.getSQLState());
        return ConnectionTestResult.failed(reason, message(reason, e, spec));
    }

    /** Chinese message of US-11. Only {@code OTHER} adds the driver's message, cleaned and checked for the password. */
    String message(ConnectionFailureReason reason, SQLException e, ConnectionSpec spec) {
        return switch (reason) {
            case HOST_UNREACHABLE -> "无法连接到主机或端口被拒绝，请检查主机名、端口和网络";
            case AUTH_FAILED -> "认证失败，请检查用户名和密码";
            case DATABASE_NOT_FOUND -> "数据库不存在，请检查数据库名";
            case TIMEOUT -> "连接超时（" + timeout.toSeconds() + " 秒），请检查主机、端口和防火墙";
            case TARGET_FORBIDDEN -> targetForbiddenMessage();
            case TIMEZONE_UNSUPPORTED -> "数据库未安装时区表，不支持所选时区";
            case OTHER -> otherMessage(e, spec);
        };
    }

    public static String targetForbiddenMessage() {
        return "数据源不能指向系统元数据库";
    }

    private static String otherMessage(SQLException e, ConnectionSpec spec) {
        String detail = ConnectionErrors.sanitize(e.getMessage(), spec.identity());
        boolean leaksPassword = !spec.password().isEmpty() && detail.contains(spec.password());
        String state = e.getSQLState() == null ? "" : "（SQLSTATE " + e.getSQLState() + "）";
        if (detail.isEmpty() || leaksPassword) {
            return "连接失败" + state;
        }
        return "连接失败" + state + "：" + detail;
    }

    private record ServerVersion(String display, int number) {
    }
}
