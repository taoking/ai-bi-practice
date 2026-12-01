package org.aibi.datasource.api;

/**
 * Database type of a datasource, same values as {@code DatasourceType} in openapi.yaml.
 * {@code MYSQL} is accepted from Sprint 2 (US-15); until then requests with it fail validation.
 */
public enum DatabaseKind {
    POSTGRESQL(5432),
    MYSQL(3306);

    private final int defaultPort;

    DatabaseKind(int defaultPort) {
        this.defaultPort = defaultPort;
    }

    /** Port used when a request leaves it out (US-10). */
    public int defaultPort() {
        return defaultPort;
    }
}
