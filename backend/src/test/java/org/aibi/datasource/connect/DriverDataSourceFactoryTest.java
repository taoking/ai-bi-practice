package org.aibi.datasource.connect;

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

    @Test
    void mysqlArrivesInSprint2() {
        ConnectionSpec mysql = new ConnectionSpec(DatabaseKind.MYSQL, "db", 3306, "sales", "u", "p", ZoneId.of("UTC"));

        assertThatThrownBy(() -> new DriverDataSourceFactory().create(mysql, Duration.ofSeconds(1), Duration.ZERO))
                .isInstanceOf(UnsupportedOperationException.class);
    }
}
