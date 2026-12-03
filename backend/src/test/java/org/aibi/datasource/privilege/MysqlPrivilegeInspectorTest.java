package org.aibi.datasource.privilege;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import org.aibi.datasource.privilege.MysqlGrant.Account;
import org.aibi.datasource.privilege.MysqlGrant.Privilege;
import org.aibi.datasource.privilege.MysqlGrant.Privileges;
import org.aibi.datasource.privilege.MysqlGrant.Roles;
import org.aibi.datasource.privilege.MysqlGrant.Scope;
import org.aibi.datasource.privilege.MysqlGrant.ScopeKind;
import org.aibi.datasource.privilege.PrivilegeFinding.Code;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * {@link MysqlGrant} and {@link MysqlPrivilegeInspector} on {@code SHOW GRANTS} rows as mysql:8.4.13 prints them
 * (copied from a real server, PR for #93). The sample accounts are covered against a real server by
 * {@code MysqlPrivilegeMatrixIT}.
 */
class MysqlPrivilegeInspectorTest {

    private static final int MYSQL84 = 80413;
    private static final String ROOT_STATIC = "GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, DROP, RELOAD, SHUTDOWN, "
            + "PROCESS, FILE, REFERENCES, INDEX, ALTER, SHOW DATABASES, SUPER, CREATE TEMPORARY TABLES, LOCK TABLES, "
            + "EXECUTE, REPLICATION SLAVE, REPLICATION CLIENT, CREATE VIEW, SHOW VIEW, CREATE ROUTINE, ALTER ROUTINE, "
            + "CREATE USER, EVENT, TRIGGER, CREATE TABLESPACE, CREATE ROLE, DROP ROLE ON *.* TO `root`@`%` WITH GRANT OPTION";
    private static final String ROOT_DYNAMIC = "GRANT ALLOW_NONEXISTENT_DEFINER,APPLICATION_PASSWORD_ADMIN,AUDIT_ADMIN,"
            + "BACKUP_ADMIN,FLUSH_TABLES,SHOW_ROUTINE,SYSTEM_USER,SYSTEM_VARIABLES_ADMIN ON *.* TO `root`@`%` WITH GRANT OPTION";

    private final Map<String, Object> answers = new HashMap<>();

    // ---- parser ------------------------------------------------------------------------------------

    @Test
    void parsesPrivilegesScopesAndGrantOption() {
        assertThat(MysqlGrant.parse("GRANT USAGE ON *.* TO `bi_reader`@`%`")).isEqualTo(new Privileges(
                List.of(new Privilege("USAGE", false)), new Scope(ScopeKind.GLOBAL, null, null), false));
        assertThat(MysqlGrant.parse("GRANT SELECT, EXECUTE ON `sample`.* TO `u`@`%` WITH GRANT OPTION")).isEqualTo(
                new Privileges(List.of(new Privilege("SELECT", false), new Privilege("EXECUTE", false)),
                        new Scope(ScopeKind.DATABASE, "sample", null), true));
        assertThat(MysqlGrant.parse("GRANT SELECT (`manager`, `region_code`), UPDATE (`manager`) ON `sample`.`regions` TO `u`@`%`"))
                .isEqualTo(new Privileges(List.of(new Privilege("SELECT", true), new Privilege("UPDATE", true)),
                        new Scope(ScopeKind.TABLE, "sample", "regions"), false));
        assertThat(MysqlGrant.parse("GRANT EXECUTE ON PROCEDURE `sample`.`p93` TO `u`@`%`")).isEqualTo(new Privileges(
                List.of(new Privilege("EXECUTE", false)), new Scope(ScopeKind.PROCEDURE, "sample", "p93"), false));
        assertThat(MysqlGrant.parse("GRANT PROXY ON ``@`` TO `root`@`localhost` WITH GRANT OPTION")).isEqualTo(
                new Privileges(List.of(new Privilege("PROXY", false)), new Scope(ScopeKind.ACCOUNT, "", ""), true));
        assertThat(MysqlGrant.parse("GRANT CREATE TEMPORARY TABLES, LOCK TABLES ON `sample`.* TO `u`@`%`"))
                .extracting(g -> ((Privileges) g).privileges())
                .isEqualTo(List.of(new Privilege("CREATE TEMPORARY TABLES", false), new Privilege("LOCK TABLES", false)));
    }

    /** Names may contain back quotes, commas, spaces and the words ON / TO. */
    @Test
    void readsQuotedNamesCharacterByCharacter() {
        assertThat(MysqlGrant.parse("GRANT SELECT, INSERT ON `sa``mp le`.`t,a ON b TO x` TO `t93_q`@`%`")).isEqualTo(
                new Privileges(List.of(new Privilege("SELECT", false), new Privilege("INSERT", false)),
                        new Scope(ScopeKind.TABLE, "sa`mp le", "t,a ON b TO x"), false));
    }

    @Test
    void parsesRoleGrantsAndRevokes() {
        assertThat(MysqlGrant.parse("GRANT `t93_w`@`%`,`r``2`@`localhost` TO `t93_u`@`%` WITH ADMIN OPTION"))
                .isEqualTo(new Roles(List.of(new Account("t93_w", "%"), new Account("r`2", "localhost"))));
        assertThat(new Account("r`2", "localhost").quoted()).isEqualTo("`r``2`@`localhost`");
        assertThat(MysqlGrant.parse("REVOKE INSERT ON `mysql`.* FROM `t93_p`@`%`")).isInstanceOf(MysqlGrant.Revoke.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "GRANT",
            "GRANT SELECT ON sample.* TO `u`@`%`",
            "GRANT SELECT ON `sample` TO `u`@`%`",
            "GRANT SELECT ON *.`t` TO `u`@`%`",
            "GRANT SELECT ON `s`.* TO `u`@`%` WITH ADMIN OPTION",
            "GRANT SELECT ON `s`.* TO `u`@`%` AS `x`@`%`",
            "GRANT SELECT ON `s`.`t TO `u`@`%`",
            "GRANT SELECT (`a` ON `s`.`t` TO `u`@`%`",
            "GRANT `r`@`%` TO `u`",
            "GRANT EXECUTE ON PROCEDURE `s`.* TO `u`@`%`",
            "SET DEFAULT ROLE ALL TO `u`@`%`"})
    void rejectsAnythingElse(String line) {
        assertThatThrownBy(() -> MysqlGrant.parse(line)).isInstanceOf(IllegalArgumentException.class);
    }

    // ---- classification (ADR-006 §1, MySQL rule 3) ----------------------------------------------------

    @Test
    void readerIsReadOnly() {
        grants("GRANT USAGE ON *.* TO `bi_reader`@`%`", "GRANT SELECT ON `sample`.* TO `bi_reader`@`%`");

        PrivilegeReport report = inspect();

        assertThat(report.level()).isEqualTo(PrivilegeLevel.READ_ONLY);
        assertThat(report.findings()).isEmpty();
    }

    @Test
    void showViewAndShowDatabasesAreReadOnly() {
        grants("GRANT SHOW DATABASES ON *.* TO `u`@`%`", "GRANT SELECT, SHOW VIEW ON `sample`.* TO `u`@`%`");

        assertThat(inspect().level()).isEqualTo(PrivilegeLevel.READ_ONLY);
    }

    @Test
    void writerIsWritableWithOneFinding() {
        grants("GRANT USAGE ON *.* TO `bi_writer`@`%`", "GRANT SELECT ON `sample`.* TO `bi_writer`@`%`",
                "GRANT INSERT ON `sample`.`feedback` TO `bi_writer`@`%`");

        PrivilegeReport report = inspect();

        assertThat(report.level()).isEqualTo(PrivilegeLevel.WRITABLE);
        assertThat(report.findings()).containsExactly(
                new PrivilegeFinding(Code.TABLE_PRIVILEGE, "对 sample.feedback 有 INSERT 权限"));
    }

    @Test
    void rootIsSuperuserAndOnlyTheSuperuserReasonsAreListed() {
        grants(ROOT_STATIC, ROOT_DYNAMIC);

        PrivilegeReport report = inspect();

        assertThat(report.level()).isEqualTo(PrivilegeLevel.SUPERUSER);
        assertThat(report.findings()).containsExactly(
                new PrivilegeFinding(Code.GLOBAL_PRIVILEGE, "账号有全局 RELOAD、SHUTDOWN、FILE、SUPER、CREATE USER、GRANT OPTION 权限"),
                new PrivilegeFinding(Code.GLOBAL_PRIVILEGE,
                        "账号有全局 APPLICATION_PASSWORD_ADMIN、AUDIT_ADMIN、BACKUP_ADMIN、SYSTEM_VARIABLES_ADMIN、GRANT OPTION 权限"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "GRANT ALL PRIVILEGES ON *.* TO `u`@`%`",
            "GRANT FILE ON *.* TO `u`@`%`",
            "GRANT SELECT ON *.* TO `u`@`%` WITH GRANT OPTION",
            "GRANT CONNECTION_ADMIN ON *.* TO `u`@`%`",
            "GRANT RELOAD ON *.* TO `u`@`%`"})
    void superuserRules(String line) {
        grants(line);

        assertThat(inspect().level()).isEqualTo(PrivilegeLevel.SUPERUSER);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "GRANT ALL PRIVILEGES ON `sample`.* TO `u`@`%`",
            "GRANT SELECT ON `sample`.* TO `u`@`%` WITH GRANT OPTION",
            "GRANT EXECUTE ON `sample`.* TO `u`@`%`",
            "GRANT PROCESS ON *.* TO `u`@`%`",
            "GRANT LOCK TABLES ON `sample`.* TO `u`@`%`",
            "GRANT CREATE TEMPORARY TABLES ON `sample`.* TO `u`@`%`",
            "GRANT SHOW_ROUTINE ON *.* TO `u`@`%`",
            "GRANT SOME_FUTURE_PRIVILEGE ON *.* TO `u`@`%`",
            "GRANT EXECUTE ON FUNCTION `sample`.`f` TO `u`@`%`",
            "GRANT PROXY ON `bi_reader`@`%` TO `u`@`%`"})
    void everythingOutsideTheWhitelistIsWritable(String line) {
        grants(line);

        assertThat(inspect().level()).isEqualTo(PrivilegeLevel.WRITABLE);
    }

    @Test
    void findingMessagesNameTheScope() {
        grants("GRANT SELECT, EXECUTE ON `sample`.* TO `u`@`%` WITH GRANT OPTION",
                "GRANT SELECT (`manager`), UPDATE (`manager`) ON `sample`.`regions` TO `u`@`%`",
                "GRANT EXECUTE ON PROCEDURE `sample`.`p93` TO `u`@`%`",
                "GRANT PROXY ON `bi_reader`@`%` TO `u`@`%`");

        assertThat(inspect().findings()).containsExactly(
                new PrivilegeFinding(Code.DATABASE_PRIVILEGE, "对库 sample 有 EXECUTE、GRANT OPTION 权限"),
                new PrivilegeFinding(Code.TABLE_PRIVILEGE, "对 sample.regions 有 UPDATE（部分列） 权限"),
                new PrivilegeFinding(Code.TABLE_PRIVILEGE, "对存储过程 sample.p93 有 EXECUTE 权限"),
                new PrivilegeFinding(Code.GLOBAL_PRIVILEGE, "账号可以代理账号 'bi_reader'@'%'（PROXY 权限）"));
    }

    /** #115: root's default {@code PROXY ON ''@''} covers every account; it stays WRITABLE (#113 review). */
    @Test
    void proxyOnTheAnonymousAccountReadsAsAnyAccount() {
        grants("GRANT PROXY ON ``@`` TO `root`@`localhost` WITH GRANT OPTION", "GRANT PROXY ON ``@`%` TO `u`@`%`");

        PrivilegeReport report = inspect();

        assertThat(report.level()).isEqualTo(PrivilegeLevel.WRITABLE);
        assertThat(report.findings()).containsExactly(
                new PrivilegeFinding(Code.GLOBAL_PRIVILEGE, "账号可以代理任意账号（PROXY、GRANT OPTION 权限）"),
                new PrivilegeFinding(Code.GLOBAL_PRIVILEGE, "账号可以代理账号 ''@'%'（PROXY 权限）"));
    }

    @Test
    void aPartialRevokeIsIgnored() {
        grants("GRANT SELECT ON *.* TO `u`@`%`", "REVOKE INSERT ON `mysql`.* FROM `u`@`%`");

        assertThat(inspect().level()).isEqualTo(PrivilegeLevel.READ_ONLY);
    }

    @Test
    void longPrivilegeListsAreShortened() {
        grants("GRANT INSERT, UPDATE, DELETE, CREATE, DROP, INDEX, ALTER, EVENT, TRIGGER, REFERENCES ON `s`.* TO `u`@`%`");

        assertThat(inspect().findings()).containsExactly(new PrivilegeFinding(Code.DATABASE_PRIVILEGE,
                "对库 s 有 INSERT、UPDATE、DELETE、CREATE、DROP、INDEX、ALTER、EVENT 等 10 项 权限"));
    }

    // ---- roles -------------------------------------------------------------------------------------

    @Test
    void grantedRolesAreExpandedWithUsing() {
        grants("GRANT USAGE ON *.* TO `t93_u`@`%`", "GRANT SELECT ON `sample`.* TO `t93_u`@`%`",
                "GRANT `t93_w`@`%`,`t93_mand`@`%` TO `t93_u`@`%` WITH ADMIN OPTION");
        answers.put("SHOW GRANTS FOR CURRENT_USER() USING `t93_w`@`%`, `t93_mand`@`%`", List.of(
                "GRANT USAGE ON *.* TO `t93_u`@`%`",
                "GRANT SELECT, EXECUTE ON `sample`.* TO `t93_u`@`%` WITH GRANT OPTION",
                "GRANT INSERT ON `sample`.`feedback` TO `t93_u`@`%`",
                "GRANT `t93_w`@`%`,`t93_mand`@`%` TO `t93_u`@`%` WITH ADMIN OPTION"));

        PrivilegeReport report = inspect();

        assertThat(report.level()).isEqualTo(PrivilegeLevel.WRITABLE);
        assertThat(report.findings()).containsExactly(
                new PrivilegeFinding(Code.DATABASE_PRIVILEGE, "对库 sample 有 EXECUTE、GRANT OPTION 权限"),
                new PrivilegeFinding(Code.TABLE_PRIVILEGE, "对 sample.feedback 有 INSERT 权限"));
    }

    @Test
    void aReadOnlyRoleKeepsTheAccountReadOnly() {
        grants("GRANT USAGE ON *.* TO `u`@`%`", "GRANT `reader_role`@`%` TO `u`@`%`");
        answers.put("SHOW GRANTS FOR CURRENT_USER() USING `reader_role`@`%`", List.of(
                "GRANT USAGE ON *.* TO `u`@`%`", "GRANT SELECT ON `sample`.* TO `u`@`%`",
                "GRANT `reader_role`@`%` TO `u`@`%`"));

        assertThat(inspect().level()).isEqualTo(PrivilegeLevel.READ_ONLY);
    }

    @Test
    void failedRoleExpansionIsUnknownButOwnPrivilegesStillCount() {
        grants("GRANT INSERT ON `s`.`t` TO `u`@`%`", "GRANT `r`@`%` TO `u`@`%`");
        answers.put("SHOW GRANTS FOR CURRENT_USER() USING `r`@`%`", new SQLException("not granted", "HY000", 3530));

        PrivilegeReport report = inspect();

        assertThat(report.level()).isEqualTo(PrivilegeLevel.UNKNOWN);
        assertThat(report.findings()).containsExactly(
                new PrivilegeFinding(Code.ROLE_EXPANSION_FAILED, "无法展开账号被授予的角色 r@%（错误 3530），无法判定账号权限"),
                new PrivilegeFinding(Code.TABLE_PRIVILEGE, "对 s.t 有 INSERT 权限"));
    }

    @Test
    void failedRoleExpansionKeepsSuperuser() {
        grants("GRANT FILE ON *.* TO `u`@`%`", "GRANT `r`@`%` TO `u`@`%`");
        answers.put("SHOW GRANTS FOR CURRENT_USER() USING `r`@`%`", new SQLException("not granted", "HY000", 3530));

        PrivilegeReport report = inspect();

        assertThat(report.level()).isEqualTo(PrivilegeLevel.SUPERUSER);
        assertThat(report.findings()).extracting(PrivilegeFinding::code).containsExactly(Code.GLOBAL_PRIVILEGE);
    }

    // ---- fail-closed --------------------------------------------------------------------------------

    @Test
    void anUnparseableRowIsUnknown() {
        grants("GRANT SELECT ON `sample`.* TO `u`@`%`", "GRANT SELECT ON `s`.* TO `u`@`%` AS `x`@`%`");

        PrivilegeReport report = inspect();

        assertThat(report.level()).isEqualTo(PrivilegeLevel.UNKNOWN);
        assertThat(report.findings()).containsExactly(
                new PrivilegeFinding(Code.GRANT_UNPARSEABLE, "无法解析 SHOW GRANTS 的第 2 行，无法判定账号权限"));
    }

    /**
     * #115: a row MySQL 8 never prints but MariaDB (or an older server) does carries a password hash; the finding,
     * stored in the metadata database and returned in the 422 details, must not quote it.
     */
    @Test
    void anUnparseableRowIsNotQuoted() {
        String hash = "*6BB4837EB74329105EE4568DDA7DC67ED2CA2AD9";
        grants("GRANT USAGE ON *.* TO `u`@`%` IDENTIFIED BY PASSWORD '" + hash + "'",
                "GRANT SELECT ON `sample`.* TO `u`@`%`");

        PrivilegeReport report = inspect();

        assertThat(report.level()).isEqualTo(PrivilegeLevel.UNKNOWN);
        assertThat(report.findings()).extracting(PrivilegeFinding::message)
                .containsExactly("无法解析 SHOW GRANTS 的第 1 行，无法判定账号权限")
                .noneMatch(m -> m.contains(hash) || m.contains("IDENTIFIED") || m.contains("`u`"));
    }

    /** #115: MariaDB 10.x / 11.x pass the 8.0 number check; it is recognized by its version text instead. */
    @ParameterizedTest
    @CsvSource({"11.4.2-MariaDB-ubu2404, 110402", "10.11.6-MariaDB, 101106", "10.6.18-mariadb-log, 100618"})
    void mariaDbIsUnsupportedWithoutRunningAnything(String version, int number) {
        Connection connection = mock(Connection.class);

        PrivilegeReport report = new MysqlPrivilegeInspector().inspect(connection, version, number);

        assertThat(report.level()).isEqualTo(PrivilegeLevel.UNKNOWN);
        assertThat(report.findings()).containsExactly(new PrivilegeFinding(Code.VERSION_UNSUPPORTED,
                "数据库是 MariaDB，只支持 MySQL 8.0 及以上，无法判定账号权限"));
        verifyNoInteractions(connection);
    }

    @Test
    void mysqlVersionTextsAreNotMariaDb() {
        assertThat(MysqlPrivilegeInspector.isMariaDb("8.4.13")).isFalse();
        assertThat(MysqlPrivilegeInspector.isMariaDb("8.0.46-log")).isFalse();
        assertThat(MysqlPrivilegeInspector.isMariaDb(null)).isFalse();
    }

    @Test
    void aFailingShowGrantsIsUnknown() {
        answers.put("SHOW GRANTS", new SQLException("denied", "42000", 1142));

        PrivilegeReport report = inspect();

        assertThat(report.level()).isEqualTo(PrivilegeLevel.UNKNOWN);
        assertThat(report.findings()).containsExactly(
                new PrivilegeFinding(Code.CHECK_FAILED, "权限检查语句执行失败（错误 1142），无法判定账号权限"));
    }

    @Test
    void versionsBelow80AreUnknownWithoutRunningAnything() {
        PrivilegeReport report = new MysqlPrivilegeInspector().inspect(mock(Connection.class), "5.7.44", 50744);

        assertThat(report.level()).isEqualTo(PrivilegeLevel.UNKNOWN);
        assertThat(report.findings()).extracting(PrivilegeFinding::code).containsExactly(Code.VERSION_UNSUPPORTED);
    }

    // ---- helpers ------------------------------------------------------------------------------------

    private void grants(String... lines) {
        answers.put("SHOW GRANTS", List.of(lines));
    }

    private PrivilegeReport inspect() {
        try {
            Connection connection = mock(Connection.class);
            when(connection.createStatement()).thenAnswer(invocation -> {
                Statement statement = mock(Statement.class);
                when(statement.executeQuery(anyString())).thenAnswer(call -> resultSet(call.getArgument(0)));
                return statement;
            });
            return new MysqlPrivilegeInspector().inspect(connection, "8.4.13", MYSQL84);
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    @SuppressWarnings("unchecked")
    private ResultSet resultSet(String sql) throws SQLException {
        Object answer = answers.get(sql);
        if (answer == null) {
            throw new AssertionError("unexpected statement: " + sql);
        }
        if (answer instanceof SQLException e) {
            throw e;
        }
        Iterator<String> rows = new ArrayList<>((List<String>) answer).iterator();
        String[] current = new String[1];
        ResultSet rs = mock(ResultSet.class);
        when(rs.next()).thenAnswer(i -> {
            if (rows.hasNext()) {
                current[0] = rows.next();
                return true;
            }
            return false;
        });
        when(rs.getString(1)).thenAnswer(i -> current[0]);
        return rs;
    }
}
