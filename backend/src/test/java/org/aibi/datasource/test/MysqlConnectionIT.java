package org.aibi.datasource.test;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.ServerSocket;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.ZoneId;
import java.util.List;

import org.aibi.datasource.api.ConnectionFailureReason;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.connect.ConnectionSpec;
import org.aibi.datasource.connect.DatasourceProperties;
import org.aibi.datasource.connect.DriverDataSourceFactory;
import org.aibi.datasource.connect.SessionInitializingDataSource;
import org.aibi.datasource.privilege.MysqlPrivilegeInspector;
import org.aibi.datasource.privilege.PostgresPrivilegeInspector;
import org.aibi.datasource.privilege.PrivilegeFinding;
import org.aibi.datasource.privilege.PrivilegeFinding.Code;
import org.aibi.datasource.privilege.PrivilegeLevel;
import org.aibi.support.SampleMysql;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The connection test against the sample MySQL (US-11, US-12, US-15, ADR-006 §1, §5): the account matrix, the
 * connection-time failures, the time zone table check (架构 §2.7.5, §2.8.3) and the session setup on the
 * temporary connection (ADR-007 T1, T2). Runs through {@link ConnectionTester}, exactly like the endpoint.
 */
class MysqlConnectionIT {

    private static final String PW = "matrix-pw";
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    /** Temporary accounts and roles of this test, dropped afterwards. */
    private static final List<String> USERS = List.of("'t93_role_user'@'%'", "'t93_read_role_user'@'%'", "'t93_file'@'%'");
    private static final List<String> ROLES = List.of("'t93_writer_role'", "'t93_inner_role'", "'t93_read_role'");

    static ConnectionTester tester;

    @BeforeAll
    static void setUp() throws SQLException {
        tester = new ConnectionTester(new DriverDataSourceFactory(),
                List.of(new PostgresPrivilegeInspector(), new MysqlPrivilegeInspector()),
                new DatasourceProperties(5, List.of(), new DatasourceProperties.Pool(5, 5000, 600000)));
        SampleMysql.asSuperuser(
                "CREATE ROLE " + String.join(", ", ROLES),
                "GRANT INSERT ON sample.feedback TO 't93_inner_role'",
                "GRANT 't93_inner_role' TO 't93_writer_role'",
                "GRANT SELECT ON sample.* TO 't93_read_role'",
                "CREATE USER 't93_role_user'@'%' IDENTIFIED BY '" + PW + "'",
                "GRANT SELECT ON sample.* TO 't93_role_user'@'%'",
                "GRANT 't93_writer_role' TO 't93_role_user'@'%'",
                "CREATE USER 't93_read_role_user'@'%' IDENTIFIED BY '" + PW + "'",
                "GRANT 't93_read_role' TO 't93_read_role_user'@'%'",
                // Its only access to sample comes through the role, so it must be active to connect at all.
                "SET DEFAULT ROLE 't93_read_role' TO 't93_read_role_user'@'%'",
                "CREATE USER 't93_file'@'%' IDENTIFIED BY '" + PW + "'",
                "GRANT SELECT ON sample.* TO 't93_file'@'%'",
                "GRANT FILE ON *.* TO 't93_file'@'%'");
    }

    @AfterAll
    static void tearDown() throws SQLException {
        SampleMysql.asSuperuser("DROP USER IF EXISTS " + String.join(", ", USERS),
                "DROP ROLE IF EXISTS " + String.join(", ", ROLES));
    }

    // ---- account matrix (ADR-006 §5, sample-data/expected/expected.json accounts.mysql) -------------

    @Test
    void readerIsReadOnlyWithoutFindings() {
        ConnectionTestResult result = tester.test(SampleMysql.spec(SampleMysql.READER, SampleMysql.READER_PASSWORD));

        assertThat(result.success()).as(String.valueOf(result.failure())).isTrue();
        assertThat(result.serverVersion()).isEqualTo("MySQL 8.4.13");
        assertThat(result.privilege().level()).isEqualTo(PrivilegeLevel.READ_ONLY);
        assertThat(result.privilege().findings()).isEmpty();
    }

    @Test
    void writerIsWritableWithTheFeedbackTable() {
        ConnectionTestResult result = tester.test(SampleMysql.spec(SampleMysql.WRITER, SampleMysql.WRITER_PASSWORD));

        assertThat(result.privilege().level()).isEqualTo(PrivilegeLevel.WRITABLE);
        assertThat(result.privilege().findings()).containsExactly(
                new PrivilegeFinding(Code.TABLE_PRIVILEGE, "对 sample.feedback 有 INSERT 权限"));
    }

    @Test
    void rootIsSuperuser() {
        ConnectionTestResult result = tester.test(SampleMysql.spec(SampleMysql.SUPERUSER, SampleMysql.SUPERUSER_PASSWORD));

        assertThat(result.privilege().level()).isEqualTo(PrivilegeLevel.SUPERUSER);
        assertThat(result.privilege().findings()).isNotEmpty()
                .allSatisfy(f -> assertThat(f.code()).isEqualTo(Code.GLOBAL_PRIVILEGE));
    }

    @Test
    void fileOnTheServerIsSuperuser() {
        ConnectionTestResult result = tester.test(SampleMysql.spec("t93_file", PW));

        assertThat(result.privilege().level()).isEqualTo(PrivilegeLevel.SUPERUSER);
        assertThat(result.privilege().findings()).containsExactly(
                new PrivilegeFinding(Code.GLOBAL_PRIVILEGE, "账号有全局 FILE 权限"));
    }

    /** ADR-006 待核实: an ordinary account can expand its own roles with USING, nested roles included. */
    @Test
    void privilegesOfNestedRolesCount() {
        ConnectionTestResult result = tester.test(SampleMysql.spec("t93_role_user", PW));

        assertThat(result.privilege().level()).isEqualTo(PrivilegeLevel.WRITABLE);
        assertThat(result.privilege().findings()).containsExactly(
                new PrivilegeFinding(Code.TABLE_PRIVILEGE, "对 sample.feedback 有 INSERT 权限"));
    }

    @Test
    void aReadOnlyRoleKeepsTheAccountReadOnly() {
        ConnectionTestResult result = tester.test(SampleMysql.spec("t93_read_role_user", PW));

        assertThat(result.privilege().level()).isEqualTo(PrivilegeLevel.READ_ONLY);
    }

    // ---- connection-time failures (US-11, 架构 §2.7.3) ---------------------------------------------------

    @Test
    void wrongPasswordIsAuthFailedWithoutThePassword() {
        ConnectionTestResult result = tester.test(SampleMysql.spec(SampleMysql.READER, "Wrong-Pass-987"));

        assertThat(result.success()).isFalse();
        assertThat(result.failure().reason()).isEqualTo(ConnectionFailureReason.AUTH_FAILED);
        assertThat(result.failure().message()).doesNotContain("Wrong-Pass-987");
    }

    @Test
    void unknownDatabaseIsDatabaseNotFound() {
        // root sees 1049; an account without global privileges gets 1044 instead, which stays OTHER.
        ConnectionTestResult root = tester.test(new ConnectionSpec(DatabaseKind.MYSQL, SampleMysql.host(),
                SampleMysql.port(), "no_such_db", SampleMysql.SUPERUSER, SampleMysql.SUPERUSER_PASSWORD, ZoneId.of("UTC")));
        ConnectionTestResult reader = tester.test(new ConnectionSpec(DatabaseKind.MYSQL, SampleMysql.host(),
                SampleMysql.port(), "no_such_db", SampleMysql.READER, SampleMysql.READER_PASSWORD, ZoneId.of("UTC")));

        assertThat(root.failure().reason()).isEqualTo(ConnectionFailureReason.DATABASE_NOT_FOUND);
        assertThat(reader.failure().reason()).isEqualTo(ConnectionFailureReason.OTHER);
        assertThat(reader.failure().message()).contains("库不存在或账号无权访问"); // #115
        assertThat(reader.failure().message()).doesNotContain(SampleMysql.READER_PASSWORD, SampleMysql.READER + "'@");
    }

    @Test
    void closedPortIsHostUnreachable() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        ConnectionTestResult result = tester.test(new ConnectionSpec(DatabaseKind.MYSQL, "localhost", closedPort,
                "sample", SampleMysql.READER, SampleMysql.READER_PASSWORD, ZoneId.of("UTC")));

        assertThat(result.failure().reason()).isEqualTo(ConnectionFailureReason.HOST_UNREACHABLE);
        assertThat(result.failure().message()).doesNotContain(SampleMysql.READER_PASSWORD);
    }

    // ---- time zone tables (架构 §2.7.5, §2.8.3) -----------------------------------------------------------

    @Test
    void nonUtcZoneWorksWhereTheTablesAreLoaded() {
        ConnectionTestResult result = tester.test(SampleMysql.spec(SampleMysql.READER, SampleMysql.READER_PASSWORD, SHANGHAI));

        assertThat(result.success()).as(String.valueOf(result.failure())).isTrue();
        assertThat(tester.checkTimeZone(SampleMysql.spec(SampleMysql.READER, SampleMysql.READER_PASSWORD, SHANGHAI))).isEmpty();
    }

    @Test
    void nonUtcZoneWithoutTheTablesIsTimezoneUnsupported() {
        ConnectionTestResult result = tester.test(SampleMysql.specWithoutTimeZones(SHANGHAI));

        assertThat(result.success()).isFalse();
        assertThat(result.failure().reason()).isEqualTo(ConnectionFailureReason.TIMEZONE_UNSUPPORTED);
        assertThat(result.failure().message()).contains("时区表");
        assertThat(tester.checkTimeZone(SampleMysql.specWithoutTimeZones(SHANGHAI)))
                .hasValueSatisfying(f -> assertThat(f.reason()).isEqualTo(ConnectionFailureReason.TIMEZONE_UNSUPPORTED));
    }

    @Test
    void utcNeedsNoTables() {
        ConnectionTestResult result = tester.test(SampleMysql.specWithoutTimeZones(ZoneId.of("UTC")));

        assertThat(result.success()).as(String.valueOf(result.failure())).isTrue();
        assertThat(result.privilege().level()).isEqualTo(PrivilegeLevel.READ_ONLY);
    }

    @Test
    void timeZoneCheckReportsConnectionFailures() {
        assertThat(tester.checkTimeZone(SampleMysql.spec(SampleMysql.READER, "Wrong-Pass-987", SHANGHAI)))
                .hasValueSatisfying(f -> assertThat(f.reason()).isEqualTo(ConnectionFailureReason.AUTH_FAILED));
    }

    // ---- session setup on the temporary connection (ADR-007 T1 second half, T2) -------------------------

    @Test
    void temporaryConnectionOfTheReaderHasTheSessionSetup() throws SQLException {
        ConnectionSpec spec = SampleMysql.spec(SampleMysql.READER, SampleMysql.READER_PASSWORD);
        try (Connection connection = new SessionInitializingDataSource(
                new DriverDataSourceFactory().create(spec, Duration.ofSeconds(5), Duration.ofSeconds(10)), spec.kind())
                .getConnection();
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery("SELECT @@SESSION.div_precision_increment, "
                        + "@@SESSION.transaction_read_only, @@SESSION.sql_mode, @@SESSION.time_zone")) {
            rs.next();
            assertThat(rs.getInt(1)).isEqualTo(30);
            assertThat(rs.getInt(2)).isEqualTo(1);
            assertThat(rs.getString(3)).isEqualTo("ONLY_FULL_GROUP_BY,STRICT_TRANS_TABLES,NO_ZERO_IN_DATE,NO_ZERO_DATE,"
                    + "ERROR_FOR_DIVISION_BY_ZERO,NO_ENGINE_SUBSTITUTION");
            // forceConnectionTimeZoneToSession=false: the driver leaves the session zone alone.
            assertThat(rs.getString(4)).isEqualTo("SYSTEM");
        }
    }
}
