package org.aibi.datasource.api;

/**
 * Database type of a datasource, same values as {@code DatasourceType} in openapi.yaml.
 * {@code MYSQL} is accepted from Sprint 2 (US-15).
 */
public enum DatabaseKind {
    POSTGRESQL(5432),
    MYSQL(3306),
    MARIADB(3306);

    private final int defaultPort;

    DatabaseKind(int defaultPort) {
        this.defaultPort = defaultPort;
    }

    public boolean isMysqlFamily() {
        return this == MYSQL || this == MARIADB;
    }

    /** Port used when a request leaves it out (US-10). */
    public int defaultPort() {
        return defaultPort;
    }
}
