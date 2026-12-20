package org.aibi.datasource.connect;

import java.sql.SQLException;
import java.time.Duration;
import java.util.function.BooleanSupplier;

import javax.sql.DataSource;

import com.mysql.cj.conf.PropertyKey;
import com.mysql.cj.jdbc.MysqlDataSource;

import org.mariadb.jdbc.MariaDbDataSource;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.stereotype.Component;

/**
 * Builds the driver's {@link DataSource} from validated fields and fixed options, so no user input
 * can add connection parameters (ADR-006 §2 rules 1-2, 架构 §2.7.1).
 *
 * <p>Do not set {@code currentSchema} here: it rewrites {@code search_path} when the connection opens and
 * would undo {@code search_path = pg_catalog} (ADR-006 §2 rule 3).
 *
 * <p>MySQL: Connector/J's {@code MysqlDataSource} turns host, port and database into a URL internally, so the field
 * formats checked by {@link ConnectionSpec} (no {@code ?}, {@code &}, {@code =}, {@code /}) are what keeps user input
 * from adding URL parameters. Every security-relevant property is set here explicitly and nothing else is settable.
 */
@Component
public class DriverDataSourceFactory {

    static final String APPLICATION_NAME = "bi";
    /** {@code connectionTimeZone} of MySQL connections (架构 §2.8.2). */
    static final String MYSQL_CONNECTION_TIME_ZONE = "UTC";

    /**
     * @param connectTimeout socket connect and login timeout, rounded up to whole seconds (at least 1)
     * @param socketTimeout  read timeout of the socket; {@link Duration#ZERO} means none. Pooled
     *                       connections allow time for statement cancellation (架构 §2.7.1)
     */
    public DataSource create(ConnectionSpec spec, Duration connectTimeout, Duration socketTimeout) {
        return create(spec, connectTimeout, socketTimeout, () -> true);
    }

    /** Temporary connections also respect the caller's overall deadline and cancellation. */
    public DataSource create(ConnectionSpec spec, Duration connectTimeout, Duration socketTimeout,
            BooleanSupplier mayRetry) {
        return switch (spec.kind()) {
            case POSTGRESQL -> postgres(spec, connectTimeout, socketTimeout);
            case MYSQL -> mysql(spec, connectTimeout, socketTimeout);
            case MARIADB -> {
                String url = mariaDbUrl(spec, connectTimeout, socketTimeout);
                yield new MariaDbTlsDataSource(mariaDb(spec, url + "&sslMode=trust"),
                        mariaDb(spec, url + "&sslMode=disable"), connectTimeout, mayRetry, System::nanoTime);
            }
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

    /**
     * ADR-006 §2 rule 2 and 架构 §2.8.2. {@code autoDeserialize} from ADR-006's list does not exist any more in
     * Connector/J 26.10 (no such {@link PropertyKey}), so there is nothing to turn off; DriverDataSourceFactoryTest
     * fails if it ever comes back.
     *
     * <p>Time zones: the session time zone is set by {@code ReadOnlySession} before every query, and results are read
     * and bound only as {@code LocalDate} / {@code LocalDateTime}, which Connector/J never converts. The three time
     * zone properties are fixed so the driver neither changes the session time zone at connect
     * ({@code forceConnectionTimeZoneToSession=false}) nor shifts {@code Timestamp} / {@code OffsetDateTime} values
     * between a connection zone and the JVM zone ({@code preserveInstants=false}); {@code connectionTimeZone=UTC}
     * only takes effect if one of the other two is switched on (measured on mysql:8.4.13, PR for #93).
     */
    private static MysqlDataSource mysql(ConnectionSpec spec, Duration connectTimeout, Duration socketTimeout) {
        MysqlDataSource ds = new MysqlDataSource();
        ds.setServerName(spec.host());
        ds.setPortNumber(spec.port());
        ds.setDatabaseName(spec.database());
        ds.setUser(spec.username());
        ds.setPassword(spec.password());
        try {
            ds.setAllowLoadLocalInfile(false);
            ds.setAllowUrlInLocalInfile(false);
            ds.setAllowMultiQueries(false);
            // allowLoadLocalInfileInPath stays unset (null): no directory is allowed.
            // PREFERRED (the default) is enough for caching_sha2_password: the full authentication goes over TLS,
            // so the server's RSA key is never fetched (measured on mysql:8.4.13).
            ds.setSslMode("PREFERRED");
            ds.setAllowPublicKeyRetrieval(false);
            // ADR-007 rule 2: a reconnect would skip the session setup.
            ds.setAutoReconnect(false);
            ds.setAutoReconnectForPools(false);
            ds.getStringProperty(PropertyKey.connectionTimeZone).setValue(MYSQL_CONNECTION_TIME_ZONE);
            ds.setPreserveInstants(false);
            ds.setForceConnectionTimeZoneToSession(false);
            ds.setConnectTimeout(millis(connectTimeout));
            ds.setSocketTimeout(socketTimeout.isZero() ? 0 : millis(socketTimeout));
            ds.setConnectionAttributes("program_name:" + APPLICATION_NAME);
        } catch (SQLException e) {
            // The setters only throw for unknown properties, i.e. a driver that does not match ADR-001.
            throw new IllegalStateException("MySQL driver does not accept a fixed connection property", e);
        }
        return ds;
    }

    // ConnectionSpec whitelists all three address fields. Never put credentials in this URL.
    static String mariaDbUrl(ConnectionSpec spec, Duration connectTimeout, Duration socketTimeout) {
        return "jdbc:mariadb://" + spec.host() + ":" + spec.port() + "/" + spec.database()
                + "?permitRedirect=false&allowLocalInfile=false&allowMultiQueries=false&transactionReplay=false"
                + "&connectTimeout=" + millis(connectTimeout)
                + "&socketTimeout=" + (socketTimeout.isZero() ? 0 : millis(socketTimeout))
                + "&connectionAttributes=program_name:" + APPLICATION_NAME
                + "&connectionTimeZone=SERVER&forceConnectionTimeZoneToSession=false"
                + "&preserveInstants=false&pureLocalDateTime=true"
                // Otherwise 3.5.11 rewrites setQueryTimeout as SET STATEMENT, overriding the shorter session limit.
                + "&canUseServerTimeout=false";
    }

    private static MariaDbDataSource mariaDb(ConnectionSpec spec, String url) {
        try {
            var driver = new MariaDbDataSource(url);
            driver.setUser(spec.username());
            driver.setPassword(spec.password());
            return driver;
        } catch (SQLException e) {
            throw new IllegalStateException("MariaDB driver rejected fixed options", e);
        }
    }

    private static int millis(Duration duration) {
        return (int) Math.max(1, Math.min(Integer.MAX_VALUE, duration.toMillis()));
    }

    private static int seconds(Duration duration) {
        long millis = duration.toMillis();
        return (int) Math.max(1, Math.min(Integer.MAX_VALUE, (millis + 999) / 1000));
    }
}
