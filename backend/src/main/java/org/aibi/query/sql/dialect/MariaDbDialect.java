package org.aibi.query.sql.dialect;

import org.aibi.datasource.api.DatabaseKind;

public final class MariaDbDialect extends MysqlFamilyDialect {

    public static final MariaDbDialect INSTANCE = new MariaDbDialect();

    private MariaDbDialect() {
    }

    @Override
    public DatabaseKind kind() {
        return DatabaseKind.MARIADB;
    }
}
