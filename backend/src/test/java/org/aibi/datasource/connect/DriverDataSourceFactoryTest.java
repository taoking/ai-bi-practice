package org.aibi.datasource.connect;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.net.SocketTimeoutException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLTimeoutException;
import java.time.Duration;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import javax.sql.DataSource;

import com.mysql.cj.conf.PropertyKey;
import com.mysql.cj.jdbc.MysqlDataSource;

import org.aibi.datasource.api.DatabaseKind;
import org.junit.jupiter.api.Test;
import org.mariadb.jdbc.Configuration;
import org.postgresql.ds.PGSimpleDataSource;

/** ADR-006 §2 rules 1-2: the PG data source is built field by field with fixed read-only settings. */
class DriverDataSourceFactoryTest {

    private static final ConnectionSpec SPEC = new ConnectionSpec(DatabaseKind.POSTGRESQL, "db.example", 6543, "sales",
            "bi_reader", "p@ss;word&x=1", ZoneId.of("UTC"));

    @Test
    void setsEveryFieldSeparatelyAndForcesReadOnly() {
        PGSimpleDataSource ds = (PGSimpleDataSource) new DriverDataSourceFactory()
                .create(SPEC, Duration.ofMillis(1500), Duration.ofSeconds(15));

        assertThat(ds.getServerNames()).containsExactly("db.example");
        assertThat(ds.getPortNumbers()).containsExactly(6543);
        assertThat(ds.getDatabaseName()).isEqualTo("sales");
        assertThat(ds.getUser()).isEqualTo("bi_reader");
        assertThat(ds.getPassword()).isEqualTo("p@ss;word&x=1");
        assertThat(ds.isReadOnly()).isTrue();
        assertThat(ds.getReadOnlyMode()).isEqualTo("always");
        assertThat(ds.getConnectTimeout()).isEqualTo(2);
        assertThat(ds.getLoginTimeout()).isEqualTo(2);
        assertThat(ds.getSocketTimeout()).isEqualTo(15);
        assertThat(ds.getApplicationName()).isEqualTo("bi");
        // currentSchema would rewrite search_path on connect (ADR-006 §2 rule 3).
        assertThat(ds.getCurrentSchema()).isNull();
        // The password is a property, not part of the URL.
        assertThat(ds.getUrl()).doesNotContain("p@ss");
    }

    @Test
    void zeroSocketTimeoutMeansNone() {
        PGSimpleDataSource ds = (PGSimpleDataSource) new DriverDataSourceFactory()
                .create(SPEC, Duration.ofSeconds(5), Duration.ZERO);

        assertThat(ds.getSocketTimeout()).isZero();
    }

    @Test
    void specRejectsFieldsThatCouldInjectParameters() {
        assertThatThrownBy(() -> new ConnectionSpec(DatabaseKind.POSTGRESQL, "db/x?ssl=false", 5432, "sales", "u", "p",
                ZoneId.of("UTC"))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("host");
        assertThatThrownBy(() -> new ConnectionSpec(DatabaseKind.POSTGRESQL, "db", 5432, "sales?options=x", "u", "p",
                ZoneId.of("UTC"))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("database");
        assertThatThrownBy(() -> new ConnectionSpec(DatabaseKind.POSTGRESQL, "db", 5432, "sales", "u&x", "p",
                ZoneId.of("UTC"))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("username");
        assertThatThrownBy(() -> new ConnectionSpec(DatabaseKind.POSTGRESQL, "db", 0, "sales", "u", "p",
                ZoneId.of("UTC"))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("port");
    }

    @Test
    void specNeverPrintsThePassword() {
        assertThat(SPEC.toString()).doesNotContain("p@ss").contains("password=***");
    }

    // ---- MySQL (US-15, ADR-006 §2 rule 2, 架构 §2.8.2) --------------------------------------------

    private static final ConnectionSpec MYSQL = new ConnectionSpec(DatabaseKind.MYSQL, "db.example", 3307, "sales",
            "bi_reader", "p@ss;word&x=1", ZoneId.of("Asia/Shanghai"));

    @Test
    void mysqlSetsEveryFieldSeparatelyWithTheFixedSafetyProperties() throws Exception {
        MysqlDataSource ds = (MysqlDataSource) new DriverDataSourceFactory()
                .create(MYSQL, Duration.ofMillis(1500), Duration.ofSeconds(15));

        assertThat(ds.getServerName()).isEqualTo("db.example");
        assertThat(ds.getPortNumber()).isEqualTo(3307);
        assertThat(ds.getDatabaseName()).isEqualTo("sales");
        assertThat(ds.getUser()).isEqualTo("bi_reader");
        assertThat(ds.getPassword()).isEqualTo("p@ss;word&x=1");
        assertThat(ds.getAllowLoadLocalInfile()).isFalse();
        assertThat(ds.getAllowUrlInLocalInfile()).isFalse();
        assertThat(ds.getAllowLoadLocalInfileInPath()).isNull();
        assertThat(ds.getAllowMultiQueries()).isFalse();
        assertThat(ds.getSslMode()).isEqualTo("PREFERRED");
        assertThat(ds.getAllowPublicKeyRetrieval()).isFalse();
        assertThat(ds.getAutoReconnect()).isFalse();
        assertThat(ds.getAutoReconnectForPools()).isFalse();
        assertThat(ds.getStringProperty(PropertyKey.connectionTimeZone).getValue()).isEqualTo("UTC");
        assertThat(ds.getPreserveInstants()).isFalse();
        assertThat(ds.getForceConnectionTimeZoneToSession()).isFalse();
        assertThat(ds.getConnectTimeout()).isEqualTo(1500);
        assertThat(ds.getSocketTimeout()).isEqualTo(15000);
        // The driver builds a URL from the fields internally: no parameters, no password in it.
        assertThat(ds.getUrl()).isEqualTo("jdbc:mysql://db.example:3307/sales").doesNotContain("p@ss");
    }

    @Test
    void mysqlZeroSocketTimeoutMeansNone() throws Exception {
        MysqlDataSource ds = (MysqlDataSource) new DriverDataSourceFactory().create(MYSQL, Duration.ofSeconds(5), Duration.ZERO);

        assertThat(ds.getSocketTimeout()).isZero();
    }

    /** ADR-006 lists autoDeserialize=false; Connector/J 26.10 removed the property, so nothing can turn it on. */
    @Test
    void mysqlDriverHasNoAutoDeserialize() {
        assertThat(Arrays.stream(PropertyKey.values()).map(PropertyKey::getKeyName))
                .doesNotContain("autoDeserialize")
                .contains("allowLoadLocalInfile", "allowMultiQueries", "preserveInstants");
    }

    @Test
    void mysqlSpecRejectsUrlParameterInjection() {
        assertThatThrownBy(() -> new ConnectionSpec(DatabaseKind.MYSQL, "db", 3306, "sales?allowLoadLocalInfile=true",
                "u", "p", ZoneId.of("UTC"))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("database");
        assertThatThrownBy(() -> new ConnectionSpec(DatabaseKind.MYSQL, "db:1/x", 3306, "sales", "u", "p",
                ZoneId.of("UTC"))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("host");
    }

    @Test
    void mariaDbOptionsCannotBeOverriddenByCredentials() throws SQLException {
        var spec = new ConnectionSpec(DatabaseKind.MARIADB, "db.example", 6543, "sales",
                "bi_reader", "@;?&=/#&permitRedirect=true", ZoneId.of("UTC"));
        String url = DriverDataSourceFactory.mariaDbUrl(spec, Duration.ofMillis(1500), Duration.ofSeconds(15));
        assertThat(url).startsWith("jdbc:mariadb://db.example:6543/sales?")
                .doesNotContain(spec.username(), spec.password(), "user=", "password=")
                .contains("permitRedirect=false", "allowMultiQueries=false", "allowLocalInfile=false",
                        "transactionReplay=false", "canUseServerTimeout=false");
        var config = Configuration.parse(url);
        assertThat(config.permitRedirect()).isFalse();
        assertThat(config.allowLocalInfile()).isFalse();
        assertThat(config.allowMultiQueries()).isFalse();
        assertThat(config.transactionReplay()).isFalse();
        assertThat(config.connectTimeout()).isEqualTo(1500);
        assertThat(config.socketTimeout()).isEqualTo(15000);
        assertThat(config.connectionAttributes()).isEqualTo("program_name:bi");
        assertThat(config.localSocket()).isNull();
        assertThat(config.pipe()).isNull();
        assertThat(config.initSql()).isNull();
        assertThat(config.sessionVariables()).isNull();
        assertThat(config.connectionTimeZone()).isEqualToIgnoringCase("SERVER");
        assertThat(config.forceConnectionTimeZoneToSession()).isFalse();
        assertThat(config.preserveInstants()).isFalse();
        assertThat(config.pureLocalDateTime()).isTrue();
    }

    @Test
    void onlyMissingSslCapabilityCanTriggerOnePlainAttempt() throws SQLException {
        String message = "(conn=3) Trying to connect with ssl, but ssl not enabled in the server";
        var tls = mock(DataSource.class);
        var plain = mock(DataSource.class);
        var retry = new MariaDbTlsDataSource(tls, plain, Duration.ofSeconds(5), () -> true, System::nanoTime);
        var missing = new SQLNonTransientConnectionException(message, "08000", -1);
        var failures = List.of(new SQLNonTransientConnectionException("certificate error", "08000", -1),
                new SQLNonTransientConnectionException(message, "08000", -1, new SocketTimeoutException()),
                new SQLNonTransientConnectionException(message, "28000", 1045),
                new SQLNonTransientConnectionException("Datasource target unavailable", "08001"),
                new SQLNonTransientConnectionException(message, "08000", 1234));
        for (var failure : failures) {
            doThrow(failure).when(tls).getConnection();
            assertThatThrownBy(retry::getConnection).isSameAs(failure);
        }
        verifyNoInteractions(plain);
        doThrow(missing).when(tls).getConnection();
        doThrow(missing).when(plain).getConnection();
        assertThatThrownBy(retry::getConnection).isSameAs(missing);
        verify(plain).getConnection();
    }

    @Test
    void delayedHandshakeCannotRetryButNextPhysicalConnectionGetsFreshBudget() throws SQLException {
        var clock = new AtomicLong();
        var tls = mock(DataSource.class);
        var plain = mock(DataSource.class);
        var retry = new MariaDbTlsDataSource(tls, plain, Duration.ofSeconds(5), () -> true, clock::get);
        var missing = new SQLNonTransientConnectionException(
                "(conn=3) Trying to connect with ssl, but ssl not enabled in the server", "08000", -1);
        doAnswer(call -> {
            clock.addAndGet(Duration.ofSeconds(5).toNanos());
            throw missing;
        }).doThrow(missing).when(tls).getConnection();
        assertThatThrownBy(retry::getConnection).isInstanceOf(SQLTimeoutException.class).hasCause(missing);
        verifyNoInteractions(plain);
        clock.addAndGet(Duration.ofHours(1).toNanos());
        retry.getConnection();
        verify(plain).getConnection();
    }

    @Test
    void cancellationSurvivesDriverClearingTheInterrupt() throws Exception {
        var tls = mock(DataSource.class);
        var plain = mock(DataSource.class);
        var entered = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        var workers = new BoundedCalls("test-login-", 1);
        doAnswer(call -> {
            entered.countDown();
            try {
                new CountDownLatch(1).await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                // Simulate a driver that consumes cancellation before reporting missing SSL.
            }
            throw new SQLNonTransientConnectionException(
                    "(conn=3) Trying to connect with ssl, but ssl not enabled in the server", "08000", -1);
        }).when(tls).getConnection();
        Thread caller = Thread.startVirtualThread(() -> workers.call(System.nanoTime() + TimeUnit.MINUTES.toNanos(1),
                mayRetry -> {
                    var retry = new MariaDbTlsDataSource(tls, plain, Duration.ofMinutes(1), mayRetry, System::nanoTime);
                    try (Connection ignored = retry.getConnection()) {
                        return true;
                    } finally {
                        finished.countDown();
                    }
                }, false));
        try {
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            caller.interrupt();
            assertThat(finished.await(2, TimeUnit.SECONDS)).isTrue();
            verifyNoInteractions(plain);
        } finally {
            workers.shutdown();
            caller.join();
        }
    }
}
