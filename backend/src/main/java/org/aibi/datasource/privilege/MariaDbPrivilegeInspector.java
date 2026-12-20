package org.aibi.datasource.privilege;

import java.sql.Connection;
import java.util.List;

import org.aibi.datasource.api.DatabaseKind;
import org.springframework.stereotype.Component;

@Component
public class MariaDbPrivilegeInspector implements PrivilegeInspector {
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
        // Fail closed until the grant and role checks land in #329.
        return new PrivilegeReport(PrivilegeLevel.UNKNOWN, List.of(new PrivilegeFinding(
                PrivilegeFinding.Code.CHECK_FAILED, "暂时无法判定 MariaDB 账号权限")));
    }
}
