package org.aibi.datasource.privilege;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.privilege.MysqlPrivilegeInspector.Finding;
import org.aibi.datasource.privilege.PrivilegeFinding.Code;
import org.springframework.stereotype.Component;

@Component
public class MariaDbPrivilegeInspector implements PrivilegeInspector {
    private static final int MAX_ROLES = 20;

    @Override
    public DatabaseKind kind() {
        return DatabaseKind.MARIADB;
    }

    @Override
    public PrivilegeReport inspect(Connection connection, String serverVersion, int serverVersionNum) {
        if (!MysqlPrivilegeInspector.isMariaDb(serverVersion) || serverVersionNum < 100600) {
            return new PrivilegeReport(PrivilegeLevel.UNKNOWN, List.of(new PrivilegeFinding(
                    PrivilegeFinding.Code.VERSION_UNSUPPORTED, "仅支持 MariaDB 10.6 及以上，无法判定账号权限")));
        }
        Set<Finding> findings = new LinkedHashSet<>();
        try (Statement statement = connection.createStatement()) {
            Set<String> roles = showGrants(statement, findings);
            if (roles.size() > MAX_ROLES) {
                findings.add(new Finding(PrivilegeLevel.UNKNOWN, Code.CHECK_FAILED,
                        "账号被直接授予的角色超过 20 个，无法判定全部权限"));
            }
            try {
                for (String role : roles.stream().limit(MAX_ROLES).toList()) {
                    try {
                        statement.execute(setRole(role));
                        showGrants(statement, findings);
                    } catch (SQLException | IllegalArgumentException e) {
                        findings.add(new Finding(PrivilegeLevel.UNKNOWN, Code.ROLE_EXPANSION_FAILED,
                                "无法展开账号被授予的角色，无法判定账号权限"));
                    }
                }
            } finally {
                if (!roles.isEmpty()) {
                    statement.execute("SET ROLE NONE");
                }
            }
        } catch (SQLException e) {
            findings.add(new Finding(PrivilegeLevel.UNKNOWN, Code.CHECK_FAILED,
                    "权限检查语句执行失败，无法判定账号权限"));
        }
        PrivilegeReport.Builder report = new PrivilegeReport.Builder();
        boolean superuser = findings.stream().anyMatch(f -> f.level() == PrivilegeLevel.SUPERUSER);
        for (Finding finding : findings) {
            if (!superuser || finding.level() == PrivilegeLevel.SUPERUSER) {
                report.add(finding.level(), finding.code(), finding.message());
            }
        }
        return report.build();
    }

    static String setRole(String role) {
        if (role.isEmpty() || role.indexOf('\0') >= 0) {
            throw new IllegalArgumentException();
        }
        return "SET ROLE `" + role.replace("`", "``") + "`";
    }

    private static Set<String> showGrants(Statement statement, Set<Finding> findings) throws SQLException {
        Set<String> roles = new LinkedHashSet<>();
        try (ResultSet rows = statement.executeQuery("SHOW GRANTS")) {
            int row = 0;
            while (rows.next()) {
                row++;
                MariaDbGrant grant;
                try {
                    grant = MariaDbGrant.parse(rows.getString(1));
                } catch (IllegalArgumentException e) {
                    findings.add(new Finding(PrivilegeLevel.UNKNOWN, Code.GRANT_UNPARSEABLE,
                            "无法解析 SHOW GRANTS 的第 " + row + " 行，无法判定账号权限"));
                    continue;
                }
                if (grant instanceof MariaDbGrant.Roles granted) {
                    if (granted.direct()) {
                        roles.addAll(granted.names());
                    }
                    if (granted.admin()) {
                        findings.add(new Finding(PrivilegeLevel.WRITABLE, Code.GLOBAL_PRIVILEGE,
                                "账号拥有 WITH ADMIN OPTION 角色授权管理权限"));
                    }
                } else if (grant instanceof MariaDbGrant.Permissions permissions) {
                    List<Finding> classified = new ArrayList<>();
                    MysqlPrivilegeInspector.classify(permissions.grant(), classified, DatabaseKind.MARIADB);
                    findings.addAll(classified);
                }
            }
            if (row == 0) {
                throw new SQLException();
            }
        }
        return roles;
    }
}
