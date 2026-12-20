package org.aibi.datasource.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.TimeZone;

import org.aibi.common.error.ErrorCode;
import org.aibi.datasource.SampleMariaDb;
import org.aibi.datasource.api.DatabaseKind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

class MariaDbExecutionGuardIT {
    private static final DatabaseKind MARIA = DatabaseKind.MARIADB;
    private static final ZoneId UTC = ZoneId.of("UTC");

    @Test
    void writerCannotInsertEvenOutsideExplicitTransaction() throws SQLException {
        try (var c = SampleMariaDb.open(SampleMariaDb.spec("bi_writer", "writer-pw")); var s = c.createStatement()) {
            try (var rs = s.executeQuery("SELECT @@div_precision_increment, @@sql_mode")) {
                rs.next();
                assertThat(rs.getInt(1)).isEqualTo(30);
                assertThat(rs.getString(2)).contains("ONLY_FULL_GROUP_BY", "STRICT_TRANS_TABLES")
                        .doesNotContain("ANSI_QUOTES", "NO_BACKSLASH_ESCAPES");
            }
            String insert = "INSERT INTO feedback VALUES (-328, NOW(), 'blocked')";
            assertThat(assertThrows(SQLException.class, () -> s.execute(insert)).getErrorCode()).isEqualTo(1792);
            c.setAutoCommit(false);
            SQLException denied = assertThrows(SQLException.class, () -> ReadOnlySession.withReadOnly(
                    c, MARIA, Duration.ofSeconds(3), UTC, conn -> s.execute(insert)));
            assertThat(denied.getErrorCode()).isEqualTo(1792);
            assertThat(assertThrows(SQLException.class, () -> s.execute(insert)).getErrorCode()).isEqualTo(1792);
        }
    }

    @Test
    void sessionTimeoutBeatsJdbcTimeoutAndLeavesNoRunningQuery() throws SQLException {
        Duration limit = Duration.ofMillis(250);
        try (var c = SampleMariaDb.open(SampleMariaDb.reader()); var admin = SampleMariaDb.admin();
                var monitor = admin.createStatement()) {
            c.setAutoCommit(false);
            SQLException timeout = assertThrows(SQLException.class, () -> ReadOnlySession.withReadOnly(
                    c, MARIA, limit, UTC, conn -> {
                        try (var s = conn.createStatement(); var rs = s.executeQuery("SELECT @@max_statement_time")) {
                            rs.next();
                            assertThat(rs.getDouble(1)).isEqualTo(0.25);
                        }
                        try (var s = ReadOnlySession.prepare(conn, "SELECT * FROM slow_view", limit)) {
                            assertThat(s.getQueryTimeout()).isEqualTo(3);
                            try (var rows = s.executeQuery()) {
                                return rows.next();
                            }
                        }
                    }));
            assertThat(timeout.getErrorCode()).isEqualTo(1969);
            assertThat(ConnectionErrors.classifyExecution(timeout, MARIA)).contains(ErrorCode.QUERY_TIMEOUT);
            try (var rs = monitor.executeQuery("SELECT COUNT(*) FROM information_schema.PROCESSLIST "
                    + "WHERE USER='bi_reader' AND INFO LIKE '%slow_view%'")) {
                rs.next();
                assertThat(rs.getInt(1)).isZero();
            }
        }
    }

    @Test
    @ResourceLock(Resources.TIME_ZONE)
    void localFieldsStayFixedWhileTimestampFollowsSession() throws SQLException {
        TimeZone original = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"));
        try (Connection c = SampleMariaDb.open(SampleMariaDb.reader())) {
            try (var s = c.createStatement(); var rs = s.executeQuery("SELECT @@session.time_zone = @@global.time_zone")) {
                rs.next();
                assertThat(rs.getBoolean(1)).isTrue();
            }
            c.setAutoCommit(false);
            LocalDateTime utc = readTime(c, UTC);
            assertThat(readTime(c, ZoneId.of("Asia/Shanghai"))).isEqualTo(utc.plusHours(8));
            assertThat(readTime(c, UTC)).isEqualTo(utc);
        } finally {
            TimeZone.setDefault(original);
        }
    }

    private LocalDateTime readTime(Connection c, ZoneId zone) throws SQLException {
        LocalDateTime local = LocalDateTime.of(2025, 3, 9, 2, 30);
        return ReadOnlySession.withReadOnly(c, MARIA, Duration.ofSeconds(5), zone, conn -> {
            try (var s = conn.prepareStatement("SELECT CAST(? AS DATE), CAST(? AS DATETIME), paid_at "
                    + "FROM sales_orders WHERE paid_at IS NOT NULL ORDER BY order_id LIMIT 1")) {
                s.setObject(1, local.toLocalDate());
                s.setObject(2, local);
                try (var rows = s.executeQuery()) {
                    rows.next();
                    assertThat(rows.getObject(1, LocalDate.class)).isEqualTo(local.toLocalDate());
                    assertThat(rows.getObject(2, LocalDateTime.class)).isEqualTo(local);
                    return rows.getObject(3, LocalDateTime.class);
                }
            }
        });
    }
}
