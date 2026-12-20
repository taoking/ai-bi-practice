package org.aibi.datasource.test;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.util.List;

import org.aibi.datasource.SampleMariaDb;
import org.aibi.datasource.connect.ConnectionSpec;
import org.aibi.datasource.connect.DatasourceProperties;
import org.aibi.datasource.connect.DriverDataSourceFactory;
import org.aibi.datasource.privilege.MariaDbPrivilegeInspector;
import org.aibi.datasource.privilege.PrivilegeFinding;
import org.aibi.datasource.privilege.PrivilegeLevel;
import org.aibi.datasource.privilege.PrivilegeReport;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

class MariaDbPrivilegeMatrixIT {
    private static final ConnectionTester TESTER = new ConnectionTester(new DriverDataSourceFactory(),
            List.of(new MariaDbPrivilegeInspector()),
            new DatasourceProperties(10, List.of(), new DatasourceProperties.Pool(5, 5000, 600000)));

    @AfterAll
    static void shutdown() {
        TESTER.shutdown();
    }

    private PrivilegeReport check(ConnectionSpec spec, PrivilegeLevel expected) {
        var result = TESTER.test(spec);
        assertThat(result.failure()).isNull();
        assertThat(result.privilege().level()).as(result.privilege().toString()).isEqualTo(expected);
        return result.privilege();
    }

    @Test
    void sampleAccounts() {
        check(SampleMariaDb.reader(), PrivilegeLevel.READ_ONLY);
        check(SampleMariaDb.spec("bi_writer", "writer-pw"), PrivilegeLevel.WRITABLE);
        check(SampleMariaDb.spec("root", "root-pw"), PrivilegeLevel.SUPERUSER);
    }

    @Test
    void expandsDirectAndNestedRolesEvenWithAdminOptionAndDefaultRole() throws SQLException {
        try (var c = SampleMariaDb.admin(); var s = c.createStatement()) {
            var user = SampleMariaDb.spec("matrix_user", "matrix-pw");
            s.execute("CREATE USER matrix_user IDENTIFIED VIA mysql_native_password USING PASSWORD('matrix-pw') OR unix_socket");
            s.execute("GRANT SELECT ON sample.* TO matrix_user REQUIRE SSL WITH MAX_USER_CONNECTIONS 5");
            s.execute("CREATE ROLE matrix_inner, matrix_outer");
            s.execute("GRANT matrix_inner TO matrix_outer");
            s.execute("GRANT matrix_outer TO matrix_user");
            s.execute("SET DEFAULT ROLE matrix_outer FOR matrix_user");
            check(user, PrivilegeLevel.READ_ONLY);
            s.execute("SET DEFAULT ROLE NONE FOR matrix_user");
            s.execute("GRANT INSERT ON sample.* TO matrix_inner");
            check(user, PrivilegeLevel.WRITABLE);
            s.execute("REVOKE INSERT ON sample.* FROM matrix_inner");
            s.execute("GRANT matrix_outer TO matrix_user WITH ADMIN OPTION");
            assertThat(check(user, PrivilegeLevel.WRITABLE).findings().toString()).contains("WITH ADMIN OPTION");
            s.execute("GRANT SET USER ON *.* TO matrix_inner");
            assertThat(check(user, PrivilegeLevel.SUPERUSER).findings().toString())
                    .contains("SET USER").doesNotContain("WITH ADMIN OPTION");
        }
    }

    @Test
    void publicPrivilegesAreIncludedInShowGrants() throws SQLException {
        try (var c = SampleMariaDb.admin(); var s = c.createStatement()) {
            s.execute("GRANT INSERT ON matrix_public.* TO PUBLIC");
            try {
                assertThat(check(SampleMariaDb.reader(), PrivilegeLevel.WRITABLE).findings().toString())
                        .contains("matrix_public");
            } finally {
                s.execute("REVOKE INSERT ON matrix_public.* FROM PUBLIC");
            }
        }
    }

    @Test
    void limitsDirectRoleExpansion() throws SQLException {
        try (var c = SampleMariaDb.admin(); var s = c.createStatement()) {
            s.execute("CREATE USER matrix_many IDENTIFIED BY 'matrix-pw'");
            s.execute("GRANT SELECT ON sample.* TO matrix_many");
            for (int i = 0; i < 21; i++) {
                s.execute("CREATE ROLE matrix_r" + i);
                s.execute("GRANT matrix_r" + i + " TO matrix_many");
            }
            var report = check(SampleMariaDb.spec("matrix_many", "matrix-pw"), PrivilegeLevel.UNKNOWN);
            assertThat(report.findings()).extracting(PrivilegeFinding::code)
                    .containsExactly(PrivilegeFinding.Code.CHECK_FAILED);
        }
    }
}
