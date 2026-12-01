package org.aibi.datasource.pool;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import javax.sql.DataSource;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.datasource.connect.ConnectionSpec;
import org.aibi.datasource.connect.ConnectionSpecLookup;
import org.aibi.datasource.connect.DatasourceProperties;
import org.aibi.datasource.connect.DriverDataSourceFactory;
import org.aibi.datasource.connect.SessionInitializingDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * One HikariCP pool per datasource (US-14, 架构 §2.7.1).
 *
 * <p>Callers are restricted by ArchUnit (架构 §2.4 rule 2): {@link #borrow} only from the query module
 * and metadata sync, {@link #evict} only from {@code DatasourceService} after a change is committed.
 *
 * <p>Pools are created on the first borrow and never connect before that. Each pool remembers a
 * fingerprint of its connection settings; when the stored settings no longer match, {@link #borrow}
 * closes the old pool and builds a new one, so a missed {@link #evict} cannot keep using stale settings.
 */
@Component
public class DatasourcePoolRegistry implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(DatasourcePoolRegistry.class);
    static final String POOL_NAME_PREFIX = "ds-";

    private final ConnectionSpecLookup lookup;
    private final DatasourceProperties.Pool settings;
    private final Function<ConnectionSpec, DataSource> driverDataSources;
    private final Map<Long, PoolEntry> pools = new ConcurrentHashMap<>();

    @Autowired
    public DatasourcePoolRegistry(ConnectionSpecLookup lookup, DatasourceProperties properties,
            DriverDataSourceFactory factory) {
        this(lookup, properties.pool(), spec -> factory.create(spec,
                Duration.ofMillis(properties.pool().connectionTimeoutMs()), Duration.ZERO));
    }

    /** @param driverDataSources builds the driver's data source for a spec; tests pass a fake */
    DatasourcePoolRegistry(ConnectionSpecLookup lookup, DatasourceProperties.Pool settings,
            Function<ConnectionSpec, DataSource> driverDataSources) {
        this.lookup = lookup;
        this.settings = settings;
        this.driverDataSources = driverDataSources;
    }

    /**
     * Takes a connection from the datasource's pool: auto-commit off, read-only, session already set up
     * ({@code search_path = pg_catalog}). Run statements through {@code ReadOnlySession} and close the
     * connection to return it.
     *
     * @throws ApiException 404 {@code NOT_FOUND} when the datasource does not exist
     * @throws SQLException when no connection was available in time; map it with
     *                      {@code ConnectionErrors.classifyExecution}: all connections busy →
     *                      {@code QUERY_BUSY}, datasource not reachable → {@code DATASOURCE_UNAVAILABLE}
     */
    public Connection borrow(long datasourceId) throws SQLException {
        ConnectionSpec spec = lookup.find(datasourceId).orElseThrow(() -> new ApiException(
                ErrorCode.NOT_FOUND, null, new NotFoundDetails(NotFoundDetails.ResourceType.DATASOURCE)));
        String fingerprint = fingerprint(spec);
        // Two tries: an evict() racing between lookup and getConnection closes the pool we just got.
        for (int attempt = 1; ; attempt++) {
            HikariDataSource pool = poolFor(datasourceId, spec, fingerprint);
            try {
                return pool.getConnection();
            } catch (SQLException e) {
                if (!pool.isClosed() || attempt >= 2) {
                    throw e;
                }
            }
        }
    }

    /**
     * Closes the datasource's pool, if there is one. Connections in use are aborted, so running queries
     * fail; the next {@link #borrow} builds a new pool. Call after a change of the connection settings or
     * a delete has been committed (US-14).
     */
    public void evict(long datasourceId) {
        PoolEntry removed = pools.remove(datasourceId);
        if (removed != null) {
            close(datasourceId, removed);
        }
    }

    /** Closes all pools on shutdown. */
    @Override
    public void destroy() {
        for (Long id : pools.keySet()) {
            evict(id);
        }
    }

    /** The current pool of a datasource, or {@code null}; for tests. */
    HikariDataSource currentPool(long datasourceId) {
        PoolEntry entry = pools.get(datasourceId);
        return entry == null ? null : entry.pool();
    }

    private HikariDataSource poolFor(long datasourceId, ConnectionSpec spec, String fingerprint) {
        PoolEntry[] replaced = new PoolEntry[1];
        PoolEntry entry = pools.compute(datasourceId, (id, current) -> {
            if (current != null && current.fingerprint().equals(fingerprint) && !current.pool().isClosed()) {
                return current;
            }
            replaced[0] = current;
            return new PoolEntry(fingerprint, newPool(id, spec));
        });
        if (replaced[0] != null) {
            // Closed outside compute(): closing aborts connections and must not block the map.
            close(datasourceId, replaced[0]);
        }
        return entry.pool();
    }

    private HikariDataSource newPool(long datasourceId, ConnectionSpec spec) {
        HikariConfig config = new HikariConfig();
        config.setPoolName(POOL_NAME_PREFIX + datasourceId);
        // Only setDataSource: a JDBC URL or driver class would let Hikari bypass the session setup.
        // Never setSchema(): Hikari would reset it on return and undo search_path (架构 §2.7.1).
        config.setDataSource(new SessionInitializingDataSource(driverDataSources.apply(spec), spec.kind()));
        config.setAutoCommit(false);
        config.setReadOnly(true);
        config.setMaximumPoolSize(settings.maxSize());
        config.setMinimumIdle(0);
        config.setConnectionTimeout(settings.connectionTimeoutMs());
        config.setIdleTimeout(settings.idleTimeoutMs());
        config.setInitializationFailTimeout(-1);
        log.info("datasource.pool_created datasourceId={} maxSize={}", datasourceId, settings.maxSize());
        return new HikariDataSource(config);
    }

    private static void close(long datasourceId, PoolEntry entry) {
        entry.pool().close();
        log.info("datasource.pool_closed datasourceId={}", datasourceId);
    }

    /** Hash of the settings a pool depends on. The password is only kept hashed. */
    static String fingerprint(ConnectionSpec spec) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String part : new String[] {spec.kind().name(), spec.host(), Integer.toString(spec.port()),
                    spec.database(), spec.username(), spec.password()}) {
                byte[] bytes = part.getBytes(StandardCharsets.UTF_8);
                digest.update(Integer.toString(bytes.length).getBytes(StandardCharsets.US_ASCII));
                digest.update((byte) ':');
                digest.update(bytes);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available", e);
        }
    }

    private record PoolEntry(String fingerprint, HikariDataSource pool) {
    }
}
