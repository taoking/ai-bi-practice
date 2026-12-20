package org.aibi.datasource.test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.ZoneId;
import java.util.List;

import javax.sql.DataSource;

import org.aibi.datasource.api.ConnectionFailureReason;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.connect.ConnectionSpec;
import org.aibi.datasource.connect.DatasourceProperties;
import org.aibi.datasource.connect.DriverDataSourceFactory;
import org.aibi.datasource.privilege.MariaDbPrivilegeInspector;
import org.aibi.datasource.privilege.MysqlPrivilegeInspector;
import org.aibi.datasource.privilege.PrivilegeFinding;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;

/** The MySQL helpers of {@link ConnectionTester}; the real connections are covered by MysqlConnectionIT. */
class ConnectionTesterTest {

    private static final ConnectionTester TESTER = new ConnectionTester(mock(DriverDataSourceFactory.class), List.of(),
            new DatasourceProperties(5, List.of(), new DatasourceProperties.Pool(5, 5000, 600000)));

    private static ConnectionSpec spec(DatabaseKind kind, String password) {
        return new ConnectionSpec(kind, "db.example", 3306, "no_such_db", "bi_reader", password, ZoneId.of("UTC"));
    }

    @ParameterizedTest
    @CsvSource({"UTC,11.4.2-MariaDB,Server", "Asia/Shanghai,11.4.2,mArIaDb Server"})
    void detectsMariaDbBeforeMysqlSetup(String zone, String version, String comment) throws SQLException {
        var spec = new ConnectionSpec(DatabaseKind.MYSQL, "db.example", 3306, "db", "reader", "pw", ZoneId.of(zone));
        var factory = mock(DriverDataSourceFactory.class);
        var driver = mock(DataSource.class);
        var connection = mock(Connection.class);
        var setup = mock(Statement.class);
        var query = mock(PreparedStatement.class);
        var rows = mock(ResultSet.class);
        when(factory.create(eq(spec), any(), any(), any())).thenReturn(driver);
        when(driver.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(setup);
        when(setup.execute(startsWith("SET SESSION"))).thenThrow(new SQLException("Unknown system variable"));
        when(connection.prepareStatement("SELECT VERSION(), @@version_comment"))
                .thenReturn(query);
        when(query.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(true);
        when(rows.getString(1)).thenReturn(version);
        when(rows.getString(2)).thenReturn(comment);
        var tester = new ConnectionTester(factory, List.of(new MysqlPrivilegeInspector()),
                new DatasourceProperties(5, List.of(), new DatasourceProperties.Pool(5, 5000, 600000)));

        var result = tester.test(spec);

        assertThat(result.success()).isFalse();
        assertThat(result.failure().reason()).isEqualTo(ConnectionFailureReason.VENDOR_MISMATCH);
        verify(setup).execute("START TRANSACTION READ ONLY");
        verify(query).setQueryTimeout(7);
        verify(connection).rollback();
        verify(connection).close();
        verify(setup, never()).execute(startsWith("SET SESSION"));
        verify(connection, never()).prepareStatement(startsWith("SELECT CONVERT_TZ"));
    }

    @Test
    void earlierGuardWorkReducesLoginBudgetAndExpiredTestsSkipTheDriver() throws SQLException {
        var spec = spec(DatabaseKind.POSTGRESQL, "pw");
        var factory = mock(DriverDataSourceFactory.class);
        var driver = mock(DataSource.class);
        when(factory.create(eq(spec), any(), any(), any())).thenReturn(driver);
        when(driver.getConnection()).thenThrow(new SQLException("unavailable"));
        var tester = new ConnectionTester(factory, List.of(),
                new DatasourceProperties(5, List.of(), new DatasourceProperties.Pool(5, 5000, 600000)));
        try {
            var expired = tester.test(spec, System.nanoTime() - Duration.ofSeconds(6).toNanos());
            assertThat(expired.failure().reason()).isEqualTo(ConnectionFailureReason.TIMEOUT);
            verify(factory, never()).create(any(), any(), any(), any());

            tester.test(spec, System.nanoTime() - Duration.ofSeconds(2).toNanos());
            var budget = ArgumentCaptor.forClass(Duration.class);
            verify(factory).create(eq(spec), budget.capture(), any(), any());
            assertThat(budget.getValue()).isPositive().isLessThanOrEqualTo(Duration.ofSeconds(3));
        } finally {
            tester.shutdown();
        }
    }

    @Test
    void recognizesMariaDbByEitherVersionOrComment() {
        var maria = ConnectionTester.mysqlVersion("11.4.2", "mArIaDb Server");
        assertThat(maria.display()).isEqualTo("MariaDB 11.4.2");
        assertThat(maria.text()).contains("MariaDB");
        assertThat(ConnectionTester.mysqlVersion("11.4.2-MariaDB", null).display()).startsWith("MariaDB ");
        assertThat(ConnectionTester.mysqlVersion("8.4.13", "MySQL Community Server").display())
                .isEqualTo("MySQL 8.4.13");
    }

    @Test
    void mysqlVersionNumbers() {
        assertThat(ConnectionTester.mysqlVersionNumber("8.4.13")).isEqualTo(80413);
        assertThat(ConnectionTester.mysqlVersionNumber("8.0.46-log")).isEqualTo(80046);
        assertThat(ConnectionTester.mysqlVersionNumber("9.7.4")).isEqualTo(90704);
        assertThat(ConnectionTester.mysqlVersionNumber("5.7.44")).isEqualTo(50744);
        // Unreadable → 0, which the inspector reports as unsupported (fail-closed).
        assertThat(ConnectionTester.mysqlVersionNumber("8.4")).isZero();
        assertThat(ConnectionTester.mysqlVersionNumber("v8.4.13")).isZero();
        assertThat(ConnectionTester.mysqlVersionNumber("8.100.1")).isZero();
        assertThat(ConnectionTester.mysqlVersionNumber(null)).isZero();
    }

    /** #115: MySQL 1044 stays OTHER but says that the database is missing or not accessible. */
    @Test
    void mysql1044SaysTheDatabaseIsMissingOrNotAccessible() {
        SQLException denied = new SQLException("Access denied for user 'bi_reader'@'%' to database 'no_such_db'",
                "42000", 1044);

        String message = TESTER.message(ConnectionFailureReason.OTHER, denied, spec(DatabaseKind.MYSQL, "pw"));

        assertThat(message).startsWith("连接失败（SQLSTATE 42000）：库不存在或账号无权访问，请检查数据库名和账号授权（Access denied")
                .endsWith("to database 'no_such_db'）")
                .doesNotContain("bi_reader");
    }

    @Test
    void mysql1044KeepsTheHintWhenTheDetailIsDropped() {
        SQLException denied = new SQLException("Access denied, echoing Secret-1", "42000", 1044);

        assertThat(TESTER.message(ConnectionFailureReason.OTHER, denied, spec(DatabaseKind.MYSQL, "Secret-1")))
                .isEqualTo("连接失败（SQLSTATE 42000）：库不存在或账号无权访问，请检查数据库名和账号授权");
    }

    @Test
    void otherErrorsAndPostgresGetNoHint() {
        SQLException other = new SQLException("Something else", "HY000", 1105);
        SQLException pg1044 = new SQLException("Something else", "XX000", 1044);

        assertThat(TESTER.message(ConnectionFailureReason.OTHER, other, spec(DatabaseKind.MYSQL, "pw")))
                .isEqualTo("连接失败（SQLSTATE HY000）：Something else");
        assertThat(TESTER.message(ConnectionFailureReason.OTHER, pg1044, spec(DatabaseKind.POSTGRESQL, "pw")))
                .isEqualTo("连接失败（SQLSTATE XX000）：Something else");
    }

    @Test
    void onlyMysqlWithANonUtcZoneNeedsTimeZoneTables() {
        assertThat(ConnectionTester.needsTimeZoneTables(DatabaseKind.MYSQL, ZoneId.of("Asia/Shanghai"))).isTrue();
        assertThat(ConnectionTester.needsTimeZoneTables(DatabaseKind.MYSQL, ZoneId.of("Etc/UTC"))).isTrue();
        assertThat(ConnectionTester.needsTimeZoneTables(DatabaseKind.MYSQL, ZoneId.of("UTC"))).isFalse();
        assertThat(ConnectionTester.needsTimeZoneTables(DatabaseKind.POSTGRESQL, ZoneId.of("Asia/Shanghai"))).isFalse();
    }

    @Test
    void mariaDbRequiresVersionAndVendorMarker() throws SQLException {
        var inspector = new MariaDbPrivilegeInspector();
        assertThat(inspector.inspect(null, "10.5.99-MariaDB", 100599).findings().getFirst().code())
                .isEqualTo(PrivilegeFinding.Code.VERSION_UNSUPPORTED);
        assertThat(inspector.inspect(null, "10.6.0", 100600).findings().getFirst().code())
                .isEqualTo(PrivilegeFinding.Code.VERSION_UNSUPPORTED);
        var connection = mock(Connection.class);
        when(connection.createStatement()).thenThrow(new SQLException());
        assertThat(inspector.inspect(connection, "10.6.0-MariaDB", 100600).findings().getFirst().code())
                .isEqualTo(PrivilegeFinding.Code.CHECK_FAILED);
    }
}
