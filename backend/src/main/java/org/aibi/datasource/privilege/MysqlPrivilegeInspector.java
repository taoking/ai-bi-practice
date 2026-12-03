package org.aibi.datasource.privilege;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.privilege.MysqlGrant.Account;
import org.aibi.datasource.privilege.MysqlGrant.Privilege;
import org.aibi.datasource.privilege.MysqlGrant.Privileges;
import org.aibi.datasource.privilege.MysqlGrant.Roles;
import org.aibi.datasource.privilege.MysqlGrant.Scope;
import org.aibi.datasource.privilege.MysqlGrant.ScopeKind;
import org.aibi.datasource.privilege.PrivilegeFinding.Code;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The MySQL read-only check of ADR-006 §1 (US-15): parse {@code SHOW GRANTS} of the current account and classify
 * every privilege against a whitelist. Only {@code USAGE}, {@code SELECT}, {@code SHOW VIEW} and
 * {@code SHOW DATABASES} are read-only; every other privilege, including ones added by future MySQL versions,
 * counts as write access.
 *
 * <p>Roles: if the account has been granted roles (also mandatory roles, which {@code SHOW GRANTS} lists for the
 * current user), the check runs {@code SHOW GRANTS FOR CURRENT_USER() USING <those roles>}. MySQL 8.4 lets an
 * ordinary account do that for its own roles and expands nested roles too; the output merges the account's own
 * privileges with those of the roles (checked on mysql:8.4.13). Expansion failing → {@code UNKNOWN}.
 */
@Component
public class MysqlPrivilegeInspector implements PrivilegeInspector {

    private static final Logger log = LoggerFactory.getLogger(MysqlPrivilegeInspector.class);

    /** MySQL 8.0 (ADR-006 §1), as {@code major * 10000 + minor * 100 + patch}. */
    static final int MIN_VERSION_NUM = 80000;
    static final Set<String> READ_ONLY_PRIVILEGES = Set.of("USAGE", "SELECT", "SHOW VIEW", "SHOW DATABASES");
    /** At any scope; plus every dynamic privilege ending in {@code _ADMIN}. */
    static final Set<String> SUPERUSER_PRIVILEGES = Set.of("SUPER", "FILE", "CREATE USER", "SHUTDOWN", "RELOAD");
    static final Set<String> ALL_PRIVILEGES = Set.of("ALL", "ALL PRIVILEGES");
    static final String GRANT_OPTION = "GRANT OPTION";
    /** Privilege names listed in one finding; the rest are counted. */
    static final int MAX_NAMES = 8;
    /** Longest grant text quoted in a {@code GRANT_UNPARSEABLE} finding. */
    static final int MAX_QUOTED_GRANT = 200;

    @Override
    public DatabaseKind kind() {
        return DatabaseKind.MYSQL;
    }

    @Override
    public PrivilegeReport inspect(Connection connection, int serverVersionNum) {
        PrivilegeReport.Builder report = new PrivilegeReport.Builder();
        if (serverVersionNum < MIN_VERSION_NUM) {
            report.add(PrivilegeLevel.UNKNOWN, Code.VERSION_UNSUPPORTED,
                    "数据库版本低于支持的最低版本 MySQL 8.0，无法判定账号权限");
            return report.build();
        }
        List<Finding> findings = new ArrayList<>();
        try {
            List<String> lines = showGrants(connection, "SHOW GRANTS");
            List<Account> roles = roles(lines);
            if (!roles.isEmpty()) {
                String using = roles.stream().map(Account::quoted).collect(Collectors.joining(", "));
                try {
                    lines = showGrants(connection, "SHOW GRANTS FOR CURRENT_USER() USING " + using);
                } catch (SQLException e) {
                    log.info("role expansion failed (SQLSTATE {}, error {})", e.getSQLState(), e.getErrorCode());
                    findings.add(new Finding(PrivilegeLevel.UNKNOWN, Code.ROLE_EXPANSION_FAILED, "无法展开账号被授予的角色 "
                            + roles.stream().map(Account::toString).collect(Collectors.joining("、"))
                            + "（错误 " + e.getErrorCode() + "），无法判定账号权限"));
                }
            }
            for (String line : lines) {
                classify(line, findings);
            }
        } catch (SQLException e) {
            log.info("privilege check failed (SQLSTATE {}, error {})", e.getSQLState(), e.getErrorCode());
            findings.add(new Finding(PrivilegeLevel.UNKNOWN, Code.CHECK_FAILED,
                    "权限检查语句执行失败（错误 " + e.getErrorCode() + "），无法判定账号权限"));
        }
        // A superuser passes every check; listing its other privileges would only bury the cause (as for PG).
        boolean superuser = findings.stream().anyMatch(f -> f.level() == PrivilegeLevel.SUPERUSER);
        for (Finding finding : findings) {
            if (!superuser || finding.level() == PrivilegeLevel.SUPERUSER) {
                report.add(finding.level(), finding.code(), finding.message());
            }
        }
        return report.build();
    }

    private static List<String> showGrants(Connection connection, String sql) throws SQLException {
        List<String> lines = new ArrayList<>();
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) {
                lines.add(rs.getString(1));
            }
        }
        return lines;
    }

    /** Roles granted to the account; unparseable lines are reported later, in {@link #classify}. */
    private static List<Account> roles(List<String> lines) {
        Set<Account> roles = new LinkedHashSet<>();
        for (String line : lines) {
            try {
                if (MysqlGrant.parse(line) instanceof Roles granted) {
                    roles.addAll(granted.roles());
                }
            } catch (IllegalArgumentException e) {
                // reported by classify
            }
        }
        return List.copyOf(roles);
    }

    static void classify(String line, List<Finding> findings) {
        MysqlGrant grant;
        try {
            grant = MysqlGrant.parse(line);
        } catch (IllegalArgumentException e) {
            String quoted = line.length() > MAX_QUOTED_GRANT ? line.substring(0, MAX_QUOTED_GRANT) + "…" : line;
            findings.add(new Finding(PrivilegeLevel.UNKNOWN, Code.GRANT_UNPARSEABLE,
                    "无法解析授权语句，无法判定账号权限：" + quoted));
            return;
        }
        if (grant instanceof Privileges privileges) {
            classify(privileges, findings);
        }
        // Roles are expanded with USING; a partial REVOKE only removes privileges.
    }

    /** ADR-006 §1, MySQL rule 3. One finding per level and grant row. */
    private static void classify(Privileges grant, List<Finding> findings) {
        Scope scope = grant.scope();
        boolean global = scope.kind() == ScopeKind.GLOBAL;
        List<String> superuser = new ArrayList<>();
        List<String> writable = new ArrayList<>();
        for (Privilege privilege : grant.privileges()) {
            String name = privilege.name();
            String shown = privilege.columns() ? name + "（部分列）" : name;
            if (SUPERUSER_PRIVILEGES.contains(name) || name.endsWith("_ADMIN") || (global && ALL_PRIVILEGES.contains(name))) {
                superuser.add(shown);
            } else if (!READ_ONLY_PRIVILEGES.contains(name)) {
                writable.add(shown);
            }
        }
        if (grant.grantOption()) {
            (global ? superuser : writable).add(GRANT_OPTION);
        }
        if (!superuser.isEmpty()) {
            findings.add(finding(PrivilegeLevel.SUPERUSER, scope, superuser));
        }
        if (!writable.isEmpty()) {
            findings.add(finding(PrivilegeLevel.WRITABLE, scope, writable));
        }
    }

    private static Finding finding(PrivilegeLevel level, Scope scope, List<String> names) {
        String list = names.size() <= MAX_NAMES ? String.join("、", names)
                : String.join("、", names.subList(0, MAX_NAMES)) + " 等 " + names.size() + " 项";
        return switch (scope.kind()) {
            case GLOBAL -> new Finding(level, Code.GLOBAL_PRIVILEGE, "账号有全局 " + list + " 权限");
            case ACCOUNT -> new Finding(level, Code.GLOBAL_PRIVILEGE,
                    "账号可以代理 " + scope.database() + "@" + scope.object() + " 登录（" + list + " 权限）");
            case DATABASE -> new Finding(level, Code.DATABASE_PRIVILEGE, "对库 " + scope.database() + " 有 " + list + " 权限");
            case TABLE -> new Finding(level, Code.TABLE_PRIVILEGE,
                    "对 " + scope.database() + "." + scope.object() + " 有 " + list + " 权限");
            case PROCEDURE -> new Finding(level, Code.TABLE_PRIVILEGE,
                    "对存储过程 " + scope.database() + "." + scope.object() + " 有 " + list + " 权限");
            case FUNCTION -> new Finding(level, Code.TABLE_PRIVILEGE,
                    "对存储函数 " + scope.database() + "." + scope.object() + " 有 " + list + " 权限");
        };
    }

    record Finding(PrivilegeLevel level, Code code, String message) {
    }
}
