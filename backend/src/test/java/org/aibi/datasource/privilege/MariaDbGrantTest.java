package org.aibi.datasource.privilege;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import org.aibi.datasource.privilege.PrivilegeFinding.Code;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MariaDbGrantTest {
    private final Connection connection = mock(Connection.class);
    private final Statement statement = mock(Statement.class);

    @BeforeEach
    void setup() throws SQLException {
        when(connection.createStatement()).thenReturn(statement);
    }

    private ResultSet rows(String... lines) throws SQLException {
        ResultSet result = mock(ResultSet.class);
        var next = when(result.next());
        for (String line : lines) {
            next = next.thenReturn(true);
        }
        next.thenReturn(false);
        if (lines.length > 0) {
            when(result.getString(1)).thenReturn(lines[0], java.util.Arrays.copyOfRange(lines, 1, lines.length));
        }
        return result;
    }

    private PrivilegeReport inspect() {
        return new MariaDbPrivilegeInspector().inspect(connection, "10.6.27-MariaDB", 100627);
    }

    private PrivilegeReport check(String line) throws SQLException {
        var data = rows(line);
        when(statement.executeQuery("SHOW GRANTS")).thenReturn(data);
        return inspect();
    }

    @ParameterizedTest
    @ValueSource(strings = {"IDENTIFIED BY PASSWORD '*secret' REQUIRE SSL WITH MAX_USER_CONNECTIONS 4",
            "IDENTIFIED VIA unix_socket OR mysql_native_password USING '*secret' OR pam USING 'a''secret' "
                    + "REQUIRE CIPHER 'secret' AND ISSUER 'secret' SUBJECT 'secret' "
                    + "WITH MAX_QUERIES_PER_HOUR 1 MAX_CONNECTIONS_PER_HOUR 2 MAX_UPDATES_PER_HOUR 3 MAX_STATEMENT_TIME 0.2"})
    void discardsAuthenticationAndLimits(String suffix) throws SQLException {
        String line = "GRANT USAGE ON *.* TO 'u'@'%' " + suffix;
        assertThat(MariaDbGrant.parse(line).toString()).doesNotContain("secret", "pam");
        assertThat(check(line).level()).isEqualTo(PrivilegeLevel.READ_ONLY);
    }

    @ParameterizedTest
    @ValueSource(strings = {"IDENTIFIED VIA pam USING 'secret' OR", "IDENTIFIED BY PASSWORD 'secret' EXTRA",
            "REQUIRE UNKNOWN 'secret'", "REQUIRE SUBJECT 'secret' AND", "WITH MAX_SECRET 2", "WITH MAX_USER_CONNECTIONS 1\0secret"})
    void reportsOnlyRowNumber(String suffix) throws SQLException {
        var report = check("GRANT SELECT ON *.* TO `u`@`%` " + suffix);
        assertThat(report.level()).isEqualTo(PrivilegeLevel.UNKNOWN);
        assertThat(report.findings()).containsExactly(new PrivilegeFinding(Code.GRANT_UNPARSEABLE,
                "无法解析 SHOW GRANTS 的第 1 行，无法判定账号权限"));
    }

    // SHOW PRIVILEGES on 10.6.27 and 11.4.14, including all six granular ADMIN names.
    @ParameterizedTest
    @ValueSource(strings = {"SUPER", "FILE", "CREATE USER", "SHUTDOWN", "RELOAD", "SET USER", "BINLOG ADMIN",
            "Connection admin", "FEDERATED ADMIN", "READ_ONLY ADMIN", "REPLICATION MASTER ADMIN",
            "REPLICATION SLAVE ADMIN", "NEW_ADMIN", "ALL", "ALL PRIVILEGES"})
    void globalSuperuser(String name) throws SQLException {
        assertThat(check("GRANT " + name + " ON *.* TO `r`").level()).isEqualTo(PrivilegeLevel.SUPERUSER);
    }

    @Test
    void globalGrantOptionWithLimits() throws SQLException {
        assertThat(check("GRANT SELECT ON *.* TO `u`@`%` WITH GRANT OPTION MAX_USER_CONNECTIONS 4").level())
                .isEqualTo(PrivilegeLevel.SUPERUSER);
    }

    @ParameterizedTest
    @ValueSource(strings = {"PROXY ON ''@'%' TO 'root'@'%' WITH GRANT OPTION", "ALL ON `db`.* TO PUBLIC",
            "SELECT ON `db`.* TO `u`@`%` WITH GRANT OPTION", "UPDATE (`id`) ON `db`.`t` TO `role`",
            "BINLOG MONITOR ON *.* TO PUBLIC", "SHOW CREATE ROUTINE ON *.* TO PUBLIC", "NEW ON *.* TO PUBLIC",
            "`child` TO `parent` WITH ADMIN OPTION"})
    void writable(String grant) throws SQLException {
        assertThat(check("GRANT " + grant).level()).isEqualTo(PrivilegeLevel.WRITABLE);
    }

    @Test
    void whitelist() throws SQLException {
        assertThat(check("GRANT USAGE, SELECT, SHOW VIEW, SHOW DATABASES ON *.* TO PUBLIC").level())
                .isEqualTo(PrivilegeLevel.READ_ONLY);
    }

    @Test
    void quotesUntrustedRoleAndStillExpandsAdminGrant() throws SQLException {
        var direct = rows("GRANT `a`` b;'c` TO `u`@`%` WITH ADMIN OPTION");
        var expanded = rows("GRANT FILE ON *.* TO `child`");
        when(statement.executeQuery("SHOW GRANTS")).thenReturn(direct, expanded);
        assertThat(inspect().level()).isEqualTo(PrivilegeLevel.SUPERUSER);
        verify(statement).execute("SET ROLE `a`` b;'c`");
        verify(statement).execute("SET ROLE NONE");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "evil\0name"})
    void refusesInvalidRoles(String name) throws SQLException {
        var report = check("GRANT `" + name + "` TO `u`@`%`");
        assertThat(report.level()).isEqualTo(PrivilegeLevel.UNKNOWN);
        assertThat(report.findings().getFirst().code()).isEqualTo(Code.ROLE_EXPANSION_FAILED);
        verify(statement, never()).execute("SET ROLE `" + name + "`");
    }

    @Test
    void failedSetRoleDoesNotHideLaterSuperuser() throws SQLException {
        var direct = rows("GRANT `a`, `b` TO `u`@`%`");
        var expanded = rows("GRANT SUPER ON *.* TO `b`");
        when(statement.executeQuery("SHOW GRANTS")).thenReturn(direct, expanded);
        when(statement.execute("SET ROLE `a`")).thenThrow(new SQLException("secret"));
        var report = inspect();
        assertThat(report.level()).isEqualTo(PrivilegeLevel.SUPERUSER);
        assertThat(report.findings()).extracting(PrivilegeFinding::code).containsExactly(Code.GLOBAL_PRIVILEGE);
        verify(statement).execute("SET ROLE `b`");
        verify(statement).execute("SET ROLE NONE");
    }

    @Test
    void resetsAfterFailedExpansion() throws SQLException {
        var direct = rows("GRANT `r` TO `u`@`%`");
        when(statement.executeQuery("SHOW GRANTS")).thenReturn(direct).thenThrow(new SQLException("secret"));
        var report = inspect();
        assertThat(report.level()).isEqualTo(PrivilegeLevel.UNKNOWN);
        assertThat(report.findings().getFirst().code()).isEqualTo(Code.ROLE_EXPANSION_FAILED);
        assertThat(report.toString()).doesNotContain("secret");
        verify(statement).execute("SET ROLE NONE");
    }
}
