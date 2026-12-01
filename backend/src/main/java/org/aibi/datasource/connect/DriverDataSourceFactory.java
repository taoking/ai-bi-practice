package org.aibi.datasource.connect;

import java.time.Duration;

import javax.sql.DataSource;

import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.stereotype.Component;

/**
 * Builds the driver's {@link DataSource} field by field, never from a JDBC URL string, so no user input
 * can add connection parameters (ADR-006 §2 rules 1-2, 架构 §2.7.1).
 *
 * <p>Do not set {@code currentSchema} here: it rewrites {@code search_path} when the connection opens and
 * would undo {@code search_path = pg_catalog} (ADR-006 §2 rule 3).
 */
@Component
public class DriverDataSourceFactory {

    static final String APPLICATION_NAME = "bi";

    /**
     * @param connectTimeout socket connect and login timeout, rounded up to whole seconds (at least 1)
     * @param socketTimeout  read timeout of the socket; {@link Duration#ZERO} means none. Pooled
     *                       connections use none and rely on statement timeouts (架构 §2.7.1)
     */
    public DataSource create(ConnectionSpec spec, Duration connectTimeout, Duration socketTimeout) {
        return switch (spec.kind()) {
            case POSTGRESQL -> postgres(spec, connectTimeout, socketTimeout);
            case MYSQL -> throw new UnsupportedOperationException("MySQL datasources arrive with US-15 (Sprint 2)");
        };
    }

    private static PGSimpleDataSource postgres(ConnectionSpec spec, Duration connectTimeout, Duration socketTimeout) {
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setServerNames(new String[] {spec.host()});
        ds.setPortNumbers(new int[] {spec.port()});
        ds.setDatabaseName(spec.database());
        ds.setUser(spec.username());
        ds.setPassword(spec.password());
        ds.setReadOnly(true);
        ds.setReadOnlyMode("always");
        int connectSeconds = seconds(connectTimeout);
        ds.setConnectTimeout(connectSeconds);
        ds.setLoginTimeout(connectSeconds);
        ds.setSocketTimeout(socketTimeout.isZero() ? 0 : seconds(socketTimeout));
        ds.setApplicationName(APPLICATION_NAME);
        return ds;
    }

    private static int seconds(Duration duration) {
        long millis = duration.toMillis();
        return (int) Math.max(1, Math.min(Integer.MAX_VALUE, (millis + 999) / 1000));
    }
}
