package org.aibi.datasource.test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.sql.DataSource;

import jakarta.annotation.PreDestroy;

import org.aibi.common.error.ErrorCode;
import org.aibi.datasource.api.ConnectionFailureReason;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.connect.BoundedCalls;
import org.aibi.datasource.connect.ConnectionSpec;
import org.aibi.datasource.connect.DatasourceProperties;
import org.aibi.datasource.connect.DriverDataSourceFactory;
import org.aibi.datasource.connect.SessionInitializingDataSource;
import org.aibi.datasource.privilege.MysqlPrivilegeInspector;
import org.aibi.datasource.privilege.PrivilegeInspector;
import org.aibi.datasource.privilege.PrivilegeLevel;
import org.aibi.datasource.privilege.PrivilegeReport;
import org.aibi.datasource.session.ConnectionErrors;
import org.aibi.datasource.session.ReadOnlySession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Tests a connection on a temporary connection that never enters a pool (US-11, 架构 §2.7.1): probe the
 * MySQL vendor before session setup, then run the privilege queries inside {@link ReadOnlySession}.
 */
@Component
public class ConnectionTester {

    private static final Logger log = LoggerFactory.getLogger(ConnectionTester.class);
    /** A failure this close to the deadline counts as a timeout (the login timeout fires on time). */
    private static final Duration DEADLINE_SLACK = Duration.ofMillis(250);
    /** Read timeout of the temporary socket: the statement timeout plus a margin, so nothing hangs forever. */
    private static final Duration SOCKET_TIMEOUT_MARGIN = Duration.ofSeconds(5);
    /** 架构 §2.8.3. */
    static final String TIMEZONE_UNSUPPORTED_MESSAGE = "该数据库实例未安装时区表，请安装或改用 UTC";
    /** MySQL 1044 stays {@code OTHER} (架构 §2.7.3); this says what it means (#115). */
    static final String DATABASE_ACCESS_DENIED_HINT = "库不存在或账号无权访问，请检查数据库名和账号授权";
    private static final Pattern MYSQL_VERSION = Pattern.compile("(\\d{1,4})\\.(\\d{1,3})\\.(\\d{1,3})");
    /** Result of {@link #checkTimeZone}'s run when everything passed; never returned to callers. */
    private static final ConnectionTestResult CHECKED = ConnectionTestResult.succeeded("", new PrivilegeReport(
            PrivilegeLevel.READ_ONLY, List.of()));

    private final DriverDataSourceFactory factory;
    private final Map<DatabaseKind, PrivilegeInspector> inspectors = new EnumMap<>(DatabaseKind.class);
    private final Duration timeout;
    private final BoundedCalls tests = new BoundedCalls("datasource-test-", 16);

    @PreDestroy
    void shutdown() {
        tests.shutdown();
    }

    public ConnectionTester(DriverDataSourceFactory factory, List<PrivilegeInspector> inspectors,
            DatasourceProperties properties) {
        this.factory = factory;
        inspectors.forEach(i -> this.inspectors.put(i.kind(), i));
        this.timeout = properties.connectionTestTimeout();
    }

    public ConnectionTestResult test(ConnectionSpec spec) {
        return logResult(spec, connectAndRun(spec, true, timeout));
    }

    /** US-11: guard, decryption, driver login and inspection share one caller deadline. */
    public ConnectionTestResult test(ConnectionSpec spec, long startedNanos) {
        long deadline = startedNanos + timeout.toNanos();
        ConnectionTestResult expired = ConnectionTestResult.failed(ConnectionFailureReason.TIMEOUT, timeoutMessage());
        ConnectionTestResult result = tests.call(deadline, () -> {
            long remaining = deadline - System.nanoTime();
            return remaining <= 0 ? expired : runProbe(spec, true, Duration.ofNanos(remaining));
        }, expired);
        return logResult(spec, result);
    }

    private ConnectionTestResult logResult(ConnectionSpec spec, ConnectionTestResult result) {
        if (result.success()) {
            log.info("datasource.connection_test success=true host={} port={} database={} username={} level={}",
                    spec.host(), spec.port(), spec.database(), spec.username(), result.privilege().level());
        } else {
            log.info("datasource.connection_test success=false host={} port={} database={} username={} reason={}",
                    spec.host(), spec.port(), spec.database(), spec.username(), result.failure().reason());
        }
        return result;
    }

    /**
     * Only the time zone check of 架构 §2.7.5, for an update that changes nothing but the time zone (PRD US-10
     * exception): connect, check, close. No read-only check.
     *
     * @return the failure (connection or {@code TIMEZONE_UNSUPPORTED}); empty if the zone can be used
     */
    public Optional<ConnectionTestResult.Failure> checkTimeZone(ConnectionSpec spec) {
        ConnectionTestResult result = connectAndRun(spec, false, timeout);
        log.info("datasource.timezone_check success={} host={} port={} database={} username={} timezone={}{}",
                result.success(), spec.host(), spec.port(), spec.database(), spec.username(), spec.timezone().getId(),
                result.success() ? "" : " reason=" + result.failure().reason());
        return Optional.ofNullable(result.failure());
    }

    /** MySQL with any zone but UTC needs the server's time zone tables (架构 §2.8.3). */
    public static boolean needsTimeZoneTables(DatabaseKind kind, ZoneId zone) {
        return kind.isMysqlFamily() && !ReadOnlySession.isUtc(zone);
    }

    /**
     * Connect → time zone check (MySQL, not UTC) → [read-only check] (架构 §2.7.5). With {@code inspect = false} a
     * success carries no version or report; only {@link #checkTimeZone} uses that.
     */
    private ConnectionTestResult connectAndRun(ConnectionSpec spec, boolean inspect, Duration loginBudget) {
        long deadline = System.nanoTime() + loginBudget.toNanos();
        return tests.call(deadline, () -> runProbe(spec, inspect, loginBudget),
                ConnectionTestResult.failed(ConnectionFailureReason.TIMEOUT, timeoutMessage()));
    }

    private ConnectionTestResult runProbe(ConnectionSpec spec, boolean inspect, Duration loginBudget) {
        DataSource driver = factory.create(spec, loginBudget, loginBudget.plus(SOCKET_TIMEOUT_MARGIN));
        var dataSource = new SessionInitializingDataSource(driver, spec.kind());
        boolean probeMysql = spec.kind().isMysqlFamily();
        long started = System.nanoTime();
        Connection connection;
        try {
            connection = probeMysql ? driver.getConnection() : dataSource.getConnection();
        } catch (SQLException e) {
            boolean deadlineReached = Duration.ofNanos(System.nanoTime() - started).compareTo(loginBudget.minus(DEADLINE_SLACK)) >= 0;
            ConnectionFailureReason reason = ConnectionErrors.classifyConnect(e, spec.kind(), deadlineReached);
            return failed(reason, e, spec);
        }
        try (connection) {
            ServerVersion mysql = probeMysql ? probeMysqlVersion(connection) : null;
            if (probeMysql) {
                if (MysqlPrivilegeInspector.isMariaDb(mysql.text()) != (spec.kind() == DatabaseKind.MARIADB)) {
                    return failed(ConnectionFailureReason.VENDOR_MISMATCH, null, spec);
                }
                dataSource.initialize(connection);
            }
            // Same state as a pooled connection (架构 §2.7.1).
            connection.setAutoCommit(false);
            connection.setReadOnly(true);
            if (needsTimeZoneTables(spec.kind(), spec.timezone())) {
                // In UTC, because SET time_zone = '<IANA name>' itself fails without the tables.
                boolean supported = ReadOnlySession.withReadOnly(connection, spec.kind(), timeout, ZoneOffset.UTC,
                        c -> timeZoneSupported(c, spec.timezone()));
                if (!supported) {
                    return failed(ConnectionFailureReason.TIMEZONE_UNSUPPORTED, null, spec);
                }
            }
            if (!inspect) {
                return CHECKED;
            }
            return ReadOnlySession.withReadOnly(connection, spec.kind(), timeout, spec.timezone(),
                    c -> inspectVersion(c, spec.kind(), mysql != null ? mysql : postgresVersion(c)));
        } catch (SQLException e) {
            Optional<ErrorCode> code = ConnectionErrors.classifyExecution(e, spec.kind());
            ConnectionFailureReason reason = code.filter(c -> c == ErrorCode.QUERY_TIMEOUT).isPresent()
                    ? ConnectionFailureReason.TIMEOUT : ConnectionFailureReason.OTHER;
            return failed(reason, e, spec);
        }
    }

    /**
     * 架构 §2.7.5: {@code CONVERT_TZ} returns {@code NULL} when the server has no time zone tables or does not know
     * the name.
     */
    private static boolean timeZoneSupported(Connection connection, ZoneId zone) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT CONVERT_TZ('2000-01-01 00:00:00', '+00:00', ?)")) {
            statement.setString(1, ReadOnlySession.mysqlTimeZone(zone));
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() && rs.getString(1) != null;
            }
        }
    }

    private PrivilegeInspector inspector(DatabaseKind kind) {
        PrivilegeInspector inspector = inspectors.get(kind);
        if (inspector == null) {
            throw new IllegalStateException("no privilege inspector for " + kind);
        }
        return inspector;
    }

    private ConnectionTestResult inspectVersion(Connection connection, DatabaseKind kind, ServerVersion version) {
        PrivilegeReport privilege = inspector(kind).inspect(connection, version.text(), version.number());
        return ConnectionTestResult.succeeded(version.display(), privilege);
    }

    /** MariaDB may reject MySQL session variables. Probe both vendors with portable SQL. */
    private ServerVersion probeMysqlVersion(Connection connection) throws SQLException {
        connection.setAutoCommit(false);
        try {
            try (Statement start = connection.createStatement()) {
                start.setQueryTimeout(Math.toIntExact(timeout.toSeconds()));
                start.execute("START TRANSACTION READ ONLY");
            }
            String sql = "SELECT VERSION(), @@version_comment";
            try (PreparedStatement statement = ReadOnlySession.prepare(connection, sql, timeout);
                    ResultSet rs = statement.executeQuery()) {
                rs.next();
                return mysqlVersion(rs.getString(1), rs.getString(2));
            }
        } finally {
            connection.rollback();
        }
    }

    private static ServerVersion postgresVersion(Connection connection) throws SQLException {
        String sql = "SELECT current_setting('server_version'), current_setting('server_version_num')::int";
        try (PreparedStatement statement = connection.prepareStatement(sql);
                ResultSet rs = statement.executeQuery()) {
            rs.next();
            return new ServerVersion("PostgreSQL " + rs.getString(1), rs.getString(1), rs.getInt(2));
        }
    }

    /**
     * {@code "8.4.13"} → {@code 80413} ({@code major * 10000 + minor * 100 + patch}); 0 if the text does not start
     * with a version number, which the inspector reports as unsupported (fail-closed).
     */
    static int mysqlVersionNumber(String version) {
        Matcher m = version == null ? null : MYSQL_VERSION.matcher(version);
        if (m == null || !m.lookingAt()) {
            return 0;
        }
        try {
            int minor = Integer.parseInt(m.group(2));
            int patch = Integer.parseInt(m.group(3));
            if (minor > 99 || patch > 99) {
                return 0;
            }
            return Math.multiplyExact(Integer.parseInt(m.group(1)), 10000) + minor * 100 + patch;
        } catch (NumberFormatException | ArithmeticException e) {
            return 0;
        }
    }

    private ConnectionTestResult failed(ConnectionFailureReason reason, SQLException e, ConnectionSpec spec) {
        log.debug("connection test failed: reason={} SQLSTATE={}", reason, e == null ? null : e.getSQLState());
        return ConnectionTestResult.failed(reason, message(reason, e, spec));
    }

    /**
     * Chinese message of US-11. Only {@code OTHER} adds the driver's message, cleaned and checked for the password;
     * for MySQL 1044 it also says that the database is missing or not accessible.
     */
    String message(ConnectionFailureReason reason, SQLException e, ConnectionSpec spec) {
        return switch (reason) {
            case HOST_UNREACHABLE -> HOST_UNREACHABLE_MESSAGE;
            case AUTH_FAILED -> "认证失败，请检查用户名和密码";
            case DATABASE_NOT_FOUND -> "数据库不存在，请检查数据库名";
            case TIMEOUT -> timeoutMessage();
            case TARGET_FORBIDDEN -> targetForbiddenMessage();
            case TIMEZONE_UNSUPPORTED -> TIMEZONE_UNSUPPORTED_MESSAGE;
            case VENDOR_MISMATCH -> spec.kind() == DatabaseKind.MYSQL
                    ? "检测到目标数据库为 MariaDB，请改选 MariaDB 类型"
                    : "检测到目标数据库为 MySQL，请改选 MySQL 类型";
            case OTHER -> otherMessage(e, spec);
        };
    }

    public static final String HOST_UNREACHABLE_MESSAGE = "无法连接到主机或端口被拒绝，请检查主机名、端口和网络";

    public String timeoutMessage() {
        return "连接超时（" + timeout.toSeconds() + " 秒），请检查主机、端口和防火墙";
    }

    public static String targetForbiddenMessage() {
        return "不允许连接此数据源目标";
    }

    private static String otherMessage(SQLException e, ConnectionSpec spec) {
        if (e == null) {
            return "连接失败";
        }
        String detail = ConnectionErrors.sanitize(e.getMessage(), spec.identity());
        boolean leaksPassword = !spec.password().isEmpty() && detail.contains(spec.password());
        String state = e.getSQLState() == null ? "" : "（SQLSTATE " + e.getSQLState() + "）";
        if (ConnectionErrors.isDatabaseAccessDenied(e, spec.kind())) {
            String hint = "连接失败" + state + "：" + DATABASE_ACCESS_DENIED_HINT;
            return detail.isEmpty() || leaksPassword ? hint : hint + "（" + detail + "）";
        }
        if (detail.isEmpty() || leaksPassword) {
            return "连接失败" + state;
        }
        return "连接失败" + state + "：" + detail;
    }

    static ServerVersion mysqlVersion(String version, String comment) {
        boolean maria = MysqlPrivilegeInspector.isMariaDb(version) || MysqlPrivilegeInspector.isMariaDb(comment);
        String display = (maria ? "MariaDB " : "MySQL ") + version;
        // Pass the vendor marker to the inspector without exposing the raw server comment.
        return new ServerVersion(display, maria ? display : version, mysqlVersionNumber(version));
    }

    /** @param text version passed to the inspector, prefixed with MariaDB when detected by either field */
    record ServerVersion(String display, String text, int number) {
    }
}
