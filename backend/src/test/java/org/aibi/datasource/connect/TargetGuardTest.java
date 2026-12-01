package org.aibi.datasource.connect;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.ZoneId;
import java.util.List;

import org.aibi.common.config.MetadbProperties;
import org.aibi.datasource.api.DatabaseKind;
import org.junit.jupiter.api.Test;

/** ADR-006 §2 rule 4: a datasource must not point at the metadata database. */
class TargetGuardTest {

    private static final DatasourceProperties PROPERTIES = new DatasourceProperties(10, List.of("metadb", " bi-metadb "),
            new DatasourceProperties.Pool(5, 5000, 600000));

    private static TargetGuard guard(String url) {
        return new TargetGuard(new MetadbProperties(url, "bi", "pw"), PROPERTIES);
    }

    private static ConnectionSpec spec(String host, int port, String database) {
        return new ConnectionSpec(DatabaseKind.POSTGRESQL, host, port, database, "bi_reader", "pw", ZoneId.of("UTC"));
    }

    @Test
    void refusesTheComposeServiceNamesWhateverTheCase() {
        TargetGuard guard = guard("jdbc:postgresql://10.0.0.5:5432/bi");

        assertThat(guard.forbids(spec("metadb", 5432, "sample"))).isTrue();
        assertThat(guard.forbids(spec("MetaDB", 6000, "other"))).isTrue();
        assertThat(guard.forbids(spec("bi-metadb", 5432, "x"))).isTrue();
    }

    @Test
    void refusesTheSameHostPortAndDatabase() {
        TargetGuard guard = guard("jdbc:postgresql://DB.example:6543/bi?sslmode=require");

        assertThat(guard.forbids(spec("db.example", 6543, "bi"))).isTrue();
        assertThat(guard.forbids(spec("db.example", 6543, "sample"))).isFalse();
        assertThat(guard.forbids(spec("db.example", 5432, "bi"))).isFalse();
        assertThat(guard.forbids(spec("other.example", 6543, "bi"))).isFalse();
    }

    @Test
    void defaultPortAndEveryHostOfAMultiHostUrl() {
        assertThat(guard("jdbc:postgresql://localhost/bi").forbids(spec("localhost", 5432, "bi"))).isTrue();

        TargetGuard multi = guard("jdbc:postgresql://a.example:5432,b.example:5433/bi");
        assertThat(multi.forbids(spec("a.example", 5432, "bi"))).isTrue();
        assertThat(multi.forbids(spec("b.example", 5433, "bi"))).isTrue();
    }

    /** PR #71 review: a trailing dot (FQDN form) resolves to the same host and must not get through. */
    @Test
    void trailingDotsAndCaseDoNotBypassTheServiceNames() {
        TargetGuard guard = guard("jdbc:postgresql://10.0.0.5:5432/bi");

        assertThat(guard.forbids(spec("metadb.", 5432, "sample"))).isTrue();
        assertThat(guard.forbids(spec("METADB..", 5432, "sample"))).isTrue();
        assertThat(guard.forbids(spec("bi-metadb.", 5432, "sample"))).isTrue();
        assertThat(guard.forbids(spec("metadb2", 5432, "sample"))).isFalse();
        assertThat(guard.forbids(spec("metadb.example", 5432, "sample"))).isFalse();
    }

    @Test
    void otherSpellingsOfTheSameIpv4AddressAreTheSameHost() {
        TargetGuard guard = guard("jdbc:postgresql://10.0.0.5:5432/bi");

        for (String host : new String[] {"10.0.0.5", "10.0.0.5.", "10.0.5", "10.5", "167772165", "010.0.0.005",
                "0xa.0.0.5", "0xa000005", "012.0.0.5"}) {
            assertThat(guard.forbids(spec(host, 5432, "bi"))).as(host).isTrue();
        }
        assertThat(guard.forbids(spec("10.0.0.6", 5432, "bi"))).isFalse();
        assertThat(guard.forbids(spec("10.0.0.5", 5432, "sample"))).isFalse();
    }

    @Test
    void loopbackNamesAndAddressesAreTheSameHost() {
        TargetGuard byName = guard("jdbc:postgresql://localhost:5432/bi");
        for (String host : new String[] {"localhost", "LOCALHOST.", "127.0.0.1", "127.1", "127.0.0.2", "2130706433",
                "0x7f.1", "0177.0.0.1", "0.0.0.0", "0", "db.localhost"}) {
            assertThat(byName.forbids(spec(host, 5432, "bi"))).as(host).isTrue();
        }
        assertThat(byName.forbids(spec("128.0.0.1", 5432, "bi"))).isFalse();
        assertThat(byName.forbids(spec("localhost", 5433, "bi"))).isFalse();

        TargetGuard byAddress = guard("jdbc:postgresql://127.0.0.1:5432/bi");
        assertThat(byAddress.forbids(spec("localhost", 5432, "bi"))).isTrue();
    }

    @Test
    void numbersOutOfRangeAreNotAddresses() {
        assertThat(TargetGuard.aliases("256.0.0.1")).containsExactly("256.0.0.1");
        assertThat(TargetGuard.aliases("1.2.3.4.5")).containsExactly("1.2.3.4.5");
        assertThat(TargetGuard.aliases("0x")).containsExactly("0x");
        assertThat(TargetGuard.aliases("09.0.0.1")).containsExactly("09.0.0.1", "9.0.0.1");
    }

    @Test
    void anUnparsableUrlLeavesOnlyTheHostList() {
        TargetGuard guard = guard("not a jdbc url");

        assertThat(guard.forbids(spec("localhost", 5432, "bi"))).isFalse();
        assertThat(guard.forbids(spec("metadb", 5432, "bi"))).isTrue();
    }
}
