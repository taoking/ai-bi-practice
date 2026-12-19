package org.aibi.datasource.pool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import com.zaxxer.hikari.HikariDataSource;

import org.aibi.common.crypto.CredentialCipher;
import org.aibi.common.crypto.CredentialDecryptException;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.datasource.api.ConnectionFailureReason;
import org.aibi.datasource.api.ConnectionIdentity;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.connect.ConnectionSpec;
import org.aibi.datasource.connect.ConnectionSpecLookup;
import org.aibi.datasource.connect.DatasourceProperties;
import org.aibi.datasource.connect.StoredPasswords;
import org.aibi.datasource.connect.StoredTarget;
import org.aibi.datasource.connect.TargetGuard;
import org.aibi.datasource.session.ConnectionErrors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * borrow / evict of {@link DatasourcePoolRegistry} against a fake driver (US-14). The real database, the
 * session setup and the read-only transaction are covered by {@code ExecutionGuardIT}.
 */
class DatasourcePoolRegistryTest {

    private static final DatasourceProperties.Pool SETTINGS = new DatasourceProperties.Pool(2, 300, 600000);

    static final CredentialCipher CIPHER = CredentialCipher.fromBase64Key("MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=");

    final Map<Long, StoredTarget> stored = new HashMap<>();
    final ConnectionSpecLookup lookup = id -> Optional.ofNullable(stored.get(id));
    final List<ConnectionSpec> driversBuilt = new ArrayList<>();
    final StoredPasswords passwords = new StoredPasswords(CIPHER);
    final TargetGuard guard = mock(TargetGuard.class);
    final AtomicInteger attempts = new AtomicInteger();
    final AtomicInteger decryptions = new AtomicInteger();
    final DatasourcePoolRegistry registry = new DatasourcePoolRegistry(lookup, target -> {
        decryptions.incrementAndGet();
        return passwords.specOf(target);
    }, SETTINGS, guard, this::fakeDriver);
    SQLException connectFailure;

    @AfterEach
    void closePools() {
        registry.destroy();
    }

    @Test
    void socketOutlastsBothStatementBudgetsEvenAtConfigurationLimits() {
        assertThat(DatasourcePoolRegistry.socketTimeout(1, 1)).isEqualTo(Duration.ofSeconds(6));
        assertThat(DatasourcePoolRegistry.socketTimeout(30, 120)).isEqualTo(Duration.ofSeconds(125));
        assertThat(DatasourcePoolRegistry.socketTimeout(300, 1)).isEqualTo(Duration.ofSeconds(305));
        assertThat(DatasourcePoolRegistry.socketTimeout(300, 600)).isEqualTo(Duration.ofSeconds(605));
    }

    @Test
    void createsThePoolLazilyWithTheUs14Settings() throws SQLException {
        stored.put(7L, spec("pw"));
        assertThat(registry.currentPool(7)).isNull();

        try (Connection connection = registry.borrow(7)) {
            assertThat(connection).isNotNull();
        }

        HikariDataSource pool = registry.currentPool(7);
        assertThat(pool.getPoolName()).isEqualTo("ds-7");
        assertThat(pool.getMaximumPoolSize()).isEqualTo(2);
        assertThat(pool.getMinimumIdle()).isZero();
        assertThat(pool.getConnectionTimeout()).isEqualTo(300);
        assertThat(pool.getIdleTimeout()).isEqualTo(600000);
        assertThat(pool.isAutoCommit()).isFalse();
        assertThat(pool.isReadOnly()).isTrue();
        assertThat(pool.getInitializationFailTimeout()).isEqualTo(-1);
        // No URL, driver class or schema: Hikari only sees the session-initializing wrapper.
        assertThat(pool.getJdbcUrl()).isNull();
        assertThat(pool.getDriverClassName()).isNull();
        assertThat(pool.getSchema()).isNull();
    }

    @Test
    void reusesThePoolWhileTheSettingsAreUnchanged() throws SQLException {
        stored.put(1L, spec("pw"));
        registry.borrow(1).close();
        HikariDataSource first = registry.currentPool(1);

        registry.borrow(1).close();

        assertThat(registry.currentPool(1)).isSameAs(first);
        assertThat(driversBuilt).hasSize(1);
        // The stored password is decrypted to build the pool only, not on every borrow.
        assertThat(decryptions).hasValue(1);
    }

    @Test
    void aPasswordThatCannotBeDecryptedBuildsNoPool() {
        StoredTarget good = spec("pw");
        stored.put(1L, new StoredTarget(1, good.kind(), good.identity(),
                CredentialCipher.fromBase64Key("ZmVkY2JhOTg3NjU0MzIxMGZlZGNiYTk4NzY1NDMyMTA=").encrypt("pw"), good.timezone()));

        assertThatThrownBy(() -> registry.borrow(1)).isInstanceOf(CredentialDecryptException.class);
        assertThat(registry.currentPool(1)).isNull();
        assertThat(driversBuilt).isEmpty();
    }

    @Test
    void rebuildsThePoolWhenTheStoredSettingsChanged() throws SQLException {
        stored.put(1L, spec("old-password"));
        registry.borrow(1).close();
        HikariDataSource old = registry.currentPool(1);

        stored.put(1L, spec("new-password"));
        registry.borrow(1).close();

        assertThat(old.isClosed()).isTrue();
        assertThat(registry.currentPool(1)).isNotSameAs(old);
        assertThat(driversBuilt).extracting(ConnectionSpec::password).containsExactly("old-password", "new-password");
    }

    @Test
    void evictClosesThePoolAndTheNextBorrowBuildsANewOne() throws SQLException {
        stored.put(1L, spec("pw"));
        stored.put(2L, spec("pw"));
        registry.borrow(1).close();
        registry.borrow(2).close();
        HikariDataSource old = registry.currentPool(1);

        registry.evict(1);

        assertThat(old.isClosed()).isTrue();
        assertThat(registry.currentPool(1)).isNull();
        assertThat(registry.currentPool(2).isClosed()).isFalse();
        registry.borrow(1).close();
        assertThat(registry.currentPool(1)).isNotSameAs(old);
    }

    @Test
    void evictOfAnUnknownOrNeverUsedDatasourceDoesNothing() {
        registry.evict(42);

        assertThat(registry.currentPool(42)).isNull();
    }

    @Test
    void unknownDatasourceIsNotFound() {
        assertThatThrownBy(() -> registry.borrow(99)).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND);
            assertThat(e.details()).isEqualTo(new NotFoundDetails(NotFoundDetails.ResourceType.DATASOURCE));
        });
    }

    @Test
    void waitingLongerThanTheTimeoutForAFreeConnectionIsQueryBusy() throws SQLException {
        stored.put(1L, spec("pw"));
        Connection a = registry.borrow(1);
        Connection b = registry.borrow(1);

        long started = System.nanoTime();
        SQLException busy = catchSql(() -> registry.borrow(1));

        assertThat((System.nanoTime() - started) / 1_000_000).isGreaterThanOrEqualTo(250);
        assertThat(ConnectionErrors.classifyExecution(busy, DatabaseKind.POSTGRESQL)).contains(ErrorCode.QUERY_BUSY);
        a.close();
        b.close();
        registry.borrow(1).close();
    }

    @Test
    void rejectedPoolTargetNeverReachesDriver() {
        StoredTarget target = spec("pw");
        stored.put(1L, target);
        when(guard.failure(target.identity())).thenReturn(Optional.of(ConnectionFailureReason.TARGET_FORBIDDEN));

        SQLException failure = catchSql(() -> registry.borrow(1));

        assertThat(attempts.get()).isZero();
        assertThat(ConnectionErrors.classifyExecution(failure, DatabaseKind.POSTGRESQL)).contains(ErrorCode.DATASOURCE_UNAVAILABLE);
    }

    @Test
    void aDatasourceThatCannotBeReachedIsUnavailable() {
        stored.put(1L, spec("pw"));
        connectFailure = new SQLException("Connection refused", "08001");

        SQLException failure = catchSql(() -> registry.borrow(1));

        assertThat(ConnectionErrors.classifyExecution(failure, DatabaseKind.POSTGRESQL)).contains(ErrorCode.DATASOURCE_UNAVAILABLE);
    }

    @Test
    void destroyClosesEveryPool() throws SQLException {
        stored.put(1L, spec("pw"));
        stored.put(2L, spec("pw"));
        registry.borrow(1).close();
        registry.borrow(2).close();
        HikariDataSource one = registry.currentPool(1);
        HikariDataSource two = registry.currentPool(2);

        registry.destroy();

        assertThat(one.isClosed()).isTrue();
        assertThat(two.isClosed()).isTrue();
    }

    /** 架构 §2.7.1 (PR #71 handover): the fingerprint hashes the ciphertext, never the plain password. */
    @Test
    void fingerprintCoversEveryConnectionFieldAndTheCiphertextButNotTheTimezone() {
        StoredTarget base = spec("pw");
        String fingerprint = DatasourcePoolRegistry.fingerprint(base);

        // Same password, new ciphertext (fresh nonce): a re-entered password rebuilds the pool.
        assertThat(DatasourcePoolRegistry.fingerprint(spec("pw"))).isNotEqualTo(fingerprint);
        assertThat(DatasourcePoolRegistry.fingerprint(target("other", 5432, "sample", "bi_reader", base.passwordCiphertext(), "UTC")))
                .isNotEqualTo(fingerprint);
        assertThat(DatasourcePoolRegistry.fingerprint(target("db", 5433, "sample", "bi_reader", base.passwordCiphertext(), "UTC")))
                .isNotEqualTo(fingerprint);
        assertThat(DatasourcePoolRegistry.fingerprint(target("db", 5432, "other", "bi_reader", base.passwordCiphertext(), "UTC")))
                .isNotEqualTo(fingerprint);
        assertThat(DatasourcePoolRegistry.fingerprint(target("db", 5432, "sample", "bi_writer", base.passwordCiphertext(), "UTC")))
                .isNotEqualTo(fingerprint);
        assertThat(DatasourcePoolRegistry.fingerprint(target("db", 5432, "sample", "bi_reader", base.passwordCiphertext(),
                "Asia/Shanghai"))).isEqualTo(fingerprint);
        assertThat(fingerprint).doesNotContain("pw").doesNotContain(base.passwordCiphertext().substring(3));
    }

    @Test
    void fingerprintNeedsNoDecryption() {
        StoredTarget undecryptable = target("db", 5432, "sample", "bi_reader", "v1:garbage", "UTC");

        assertThat(DatasourcePoolRegistry.fingerprint(undecryptable)).hasSize(64);
    }

    private static StoredTarget spec(String password) {
        return target("db", 5432, "sample", "bi_reader", CIPHER.encrypt(password), "UTC");
    }

    private static StoredTarget target(String host, int port, String database, String username, String ciphertext,
            String timezone) {
        return new StoredTarget(1, DatabaseKind.POSTGRESQL, new ConnectionIdentity(host, port, database, username),
                ciphertext, ZoneId.of(timezone));
    }

    /** A driver data source whose connections pass Hikari's checks and the session setup. */
    private DataSource fakeDriver(ConnectionSpec spec) {
        driversBuilt.add(spec);
        DataSource driver = mock(DataSource.class);
        try {
            when(driver.getConnection()).thenAnswer(invocation -> {
                attempts.incrementAndGet();
                if (connectFailure != null) {
                    throw connectFailure;
                }
                Connection connection = mock(Connection.class);
                when(connection.isValid(anyInt())).thenReturn(true);
                when(connection.getAutoCommit()).thenReturn(true);
                when(connection.createStatement()).thenReturn(mock(Statement.class));
                return connection;
            });
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        return driver;
    }

    private static SQLException catchSql(SqlCall call) {
        try {
            call.run();
        } catch (SQLException e) {
            return e;
        }
        throw new AssertionError("expected an SQLException");
    }

    @FunctionalInterface
    private interface SqlCall {
        void run() throws SQLException;
    }
}
