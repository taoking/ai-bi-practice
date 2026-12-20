package org.aibi.datasource.test;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

import org.aibi.datasource.SampleMariaDb;
import org.aibi.datasource.api.ConnectionFailureReason;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.connect.ConnectionSpec;
import org.aibi.datasource.connect.DatasourceProperties;
import org.aibi.datasource.connect.DriverDataSourceFactory;
import org.aibi.datasource.privilege.MariaDbPrivilegeInspector;
import org.aibi.datasource.privilege.PrivilegeLevel;
import org.aibi.support.SampleMysql;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.mariadb.MariaDBContainer;

class MariaDbConnectionIT {
    private static final ConnectionTester TESTER = new ConnectionTester(new DriverDataSourceFactory(),
            List.of(new MariaDbPrivilegeInspector()),
            new DatasourceProperties(10, List.of(), new DatasourceProperties.Pool(5, 5000, 600000)));

    @AfterAll
    static void shutdown() {
        TESTER.shutdown();
    }

    @Test
    void authenticatesSpecialPasswordOverTlsAndChecksNamedZone() throws SQLException {
        var reader = SampleMariaDb.reader();
        try (Connection c = SampleMariaDb.open(reader)) {
            assertThat(cipher(c)).isNotEmpty();
        }
        var result = TESTER.test(reader);
        assertThat(result.failure()).isNull();
        assertThat(result.serverVersion()).startsWith("MariaDB 11.4.14");
        assertThat(result.privilege().level()).isEqualTo(PrivilegeLevel.READ_ONLY);
        assertThat(TESTER.checkTimeZone(reader)).isEmpty();
        assertThat(TESTER.test(SampleMariaDb.spec("bi_reader", "wrong")).failure().reason())
                .isEqualTo(ConnectionFailureReason.AUTH_FAILED);
    }

    @Test
    void missingSslCapabilityAllowsPlaintextButNamedZoneNeedsTables() throws SQLException {
        try (var db = new MariaDBContainer(SampleMariaDb.IMAGE).withCommand("--skip-ssl")
                .withEnv("MARIADB_INITDB_SKIP_TZINFO", "1")) {
            db.start();
            var utc = new ConnectionSpec(DatabaseKind.MARIADB, db.getHost(), db.getMappedPort(3306),
                    db.getDatabaseName(), db.getUsername(), db.getPassword(), ZoneOffset.UTC);
            try (Connection c = SampleMariaDb.open(utc)) {
                assertThat(cipher(c)).isEmpty();
            }
            assertThat(TESTER.test(utc).success()).isTrue();
            var named = new ConnectionSpec(utc.kind(), utc.host(), utc.port(), utc.database(), utc.username(),
                    utc.password(), ZoneId.of("Asia/Shanghai"));
            assertThat(TESTER.test(named).failure().reason()).isEqualTo(ConnectionFailureReason.TIMEZONE_UNSUPPORTED);
            assertThat(TESTER.checkTimeZone(named).orElseThrow().reason())
                    .isEqualTo(ConnectionFailureReason.TIMEZONE_UNSUPPORTED);
        }
    }

    private static String cipher(Connection c) throws SQLException {
        try (var s = c.createStatement(); ResultSet rs = s.executeQuery("SHOW SESSION STATUS LIKE 'Ssl_cipher'")) {
            rs.next();
            return rs.getString(2);
        }
    }

    @Test
    void mismatchesFailBothProbesBeforeVendorSetup() {
        var maria = SampleMariaDb.reader();
        var mysql = SampleMysql.spec(SampleMysql.READER, SampleMysql.READER_PASSWORD, maria.timezone());
        for (var target : List.of(maria, mysql)) {
            var wrong = new ConnectionSpec(target == maria ? DatabaseKind.MYSQL : DatabaseKind.MARIADB,
                    target.host(), target.port(), target.database(), target.username(), target.password(), target.timezone());
            assertThat(TESTER.test(wrong).failure().reason()).isEqualTo(ConnectionFailureReason.VENDOR_MISMATCH);
            assertThat(TESTER.checkTimeZone(wrong).orElseThrow().reason())
                    .isEqualTo(ConnectionFailureReason.VENDOR_MISMATCH);
        }
    }
}
