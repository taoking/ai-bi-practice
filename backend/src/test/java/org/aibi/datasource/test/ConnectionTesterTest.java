package org.aibi.datasource.test;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.ZoneId;

import org.aibi.datasource.api.DatabaseKind;
import org.junit.jupiter.api.Test;

/** The MySQL helpers of {@link ConnectionTester}; the real connections are covered by MysqlConnectionIT. */
class ConnectionTesterTest {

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

    @Test
    void onlyMysqlWithANonUtcZoneNeedsTimeZoneTables() {
        assertThat(ConnectionTester.needsTimeZoneTables(DatabaseKind.MYSQL, ZoneId.of("Asia/Shanghai"))).isTrue();
        assertThat(ConnectionTester.needsTimeZoneTables(DatabaseKind.MYSQL, ZoneId.of("Etc/UTC"))).isTrue();
        assertThat(ConnectionTester.needsTimeZoneTables(DatabaseKind.MYSQL, ZoneId.of("UTC"))).isFalse();
        assertThat(ConnectionTester.needsTimeZoneTables(DatabaseKind.POSTGRESQL, ZoneId.of("Asia/Shanghai"))).isFalse();
    }
}
