package org.aibi.datasource.connect;

import com.mysql.cj.jdbc.MysqlDataSource;
import com.mysql.cj.conf.PropertyKey;
import java.util.Arrays;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.ZoneId;

import org.aibi.datasource.api.DatabaseKind;
import org.junit.jupiter.api.Test;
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
}
