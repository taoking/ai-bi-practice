package org.aibi.datasource.connect;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.aibi.common.config.MetadbProperties;
import org.aibi.datasource.api.ConnectionFailureReason;
import org.aibi.datasource.api.ConnectionIdentity;
import org.junit.jupiter.api.Test;

/** ADR-006 §2 rule 4: a datasource must not point at the metadata database. */
class TargetGuardTest {

    private static final DatasourceProperties PROPERTIES = new DatasourceProperties(10, List.of("metadb", " bi-metadb "),
            new DatasourceProperties.Pool(5, 5000, 600000));

    private static TargetGuard guard(String url) {
        var hosts = new HashMap<String, Integer>();
        return guard(url, host -> {
            int id = hosts.computeIfAbsent(host, key -> hosts.size() + 1);
            return new InetAddress[] {InetAddress.getByAddress(new byte[] {(byte) 192, 0, 2, (byte) id})};
        });
    }

    private static TargetGuard guard(String url, TargetGuard.Resolver resolver) {
        return new TargetGuard(new MetadbProperties(url, "bi", "pw"), PROPERTIES, resolver);
    }

    private static ConnectionIdentity spec(String host, int port, String database) {
        return new ConnectionIdentity(host, port, database, "bi_reader");
    }

    @Test
    void refusesTheComposeServiceNamesWhateverTheCase() {
        TargetGuard guard = guard("jdbc:postgresql://10.0.0.5:5432/bi");

        assertThat(guard.failure(spec("metadb", 5432, "sample"))).contains(ConnectionFailureReason.TARGET_FORBIDDEN);
        assertThat(guard.failure(spec("MetaDB", 6000, "other"))).contains(ConnectionFailureReason.TARGET_FORBIDDEN);
        assertThat(guard.failure(spec("bi-metadb", 5432, "x"))).contains(ConnectionFailureReason.TARGET_FORBIDDEN);
    }

    @Test
    void refusesTheSameHostPortAndDatabase() {
        TargetGuard guard = guard("jdbc:postgresql://DB.example:6543/bi?sslmode=require");

        assertThat(guard.failure(spec("db.example", 6543, "bi"))).contains(ConnectionFailureReason.TARGET_FORBIDDEN);
        assertThat(guard.failure(spec("db.example", 6543, "sample"))).isEmpty();
        assertThat(guard.failure(spec("db.example", 5432, "bi"))).isEmpty();
        assertThat(guard.failure(spec("other.example", 6543, "bi"))).isEmpty();
    }

    @Test
    void defaultPortAndEveryHostOfAMultiHostUrl() {
        assertThat(guard("jdbc:postgresql://localhost/bi").failure(spec("localhost", 5432, "bi"))).contains(ConnectionFailureReason.TARGET_FORBIDDEN);

        TargetGuard multi = guard("jdbc:postgresql://a.example:5432,b.example:5433/bi");
        assertThat(multi.failure(spec("a.example", 5432, "bi"))).contains(ConnectionFailureReason.TARGET_FORBIDDEN);
        assertThat(multi.failure(spec("b.example", 5433, "bi"))).contains(ConnectionFailureReason.TARGET_FORBIDDEN);
    }

    /** PR #71 review: a trailing dot (FQDN form) resolves to the same host and must not get through. */
    @Test
    void trailingDotsAndCaseDoNotBypassTheServiceNames() {
        TargetGuard guard = guard("jdbc:postgresql://10.0.0.5:5432/bi");

        assertThat(guard.failure(spec("metadb.", 5432, "sample"))).contains(ConnectionFailureReason.TARGET_FORBIDDEN);
        assertThat(guard.failure(spec("METADB..", 5432, "sample"))).contains(ConnectionFailureReason.TARGET_FORBIDDEN);
        assertThat(guard.failure(spec("bi-metadb.", 5432, "sample"))).contains(ConnectionFailureReason.TARGET_FORBIDDEN);
        assertThat(guard.failure(spec("metadb2", 5432, "sample"))).isEmpty();
        assertThat(guard.failure(spec("metadb.example", 5432, "sample"))).isEmpty();
    }

    @Test
    void otherSpellingsOfTheSameIpv4AddressAreTheSameHost() {
        TargetGuard guard = guard("jdbc:postgresql://10.0.0.5:5432/bi");

        for (String host : new String[] {"10.0.0.5", "10.0.0.5.", "10.0.5", "10.5", "167772165", "010.0.0.005",
                "0xa.0.0.5", "0xa000005", "012.0.0.5"}) {
            assertThat(guard.failure(spec(host, 5432, "bi"))).as(host).contains(ConnectionFailureReason.TARGET_FORBIDDEN);
        }
        assertThat(guard.failure(spec("10.0.0.6", 5432, "bi"))).isEmpty();
        assertThat(guard.failure(spec("10.0.0.5", 5432, "sample"))).isEmpty();
    }

    @Test
    void loopbackNamesAndAddressesAreTheSameHost() {
        TargetGuard byName = guard("jdbc:postgresql://localhost:5432/bi");
        for (String host : new String[] {"localhost", "LOCALHOST.", "127.0.0.1", "127.1", "127.0.0.2", "2130706433",
                "0x7f.1", "0177.0.0.1", "0.0.0.0", "0", "db.localhost"}) {
            assertThat(byName.failure(spec(host, 5432, "bi"))).as(host).contains(ConnectionFailureReason.TARGET_FORBIDDEN);
        }
        assertThat(byName.failure(spec("128.0.0.1", 5432, "bi"))).isEmpty();
        assertThat(byName.failure(spec("localhost", 5433, "bi"))).isEmpty();

        TargetGuard byAddress = guard("jdbc:postgresql://127.0.0.1:5432/bi");
        assertThat(byAddress.failure(spec("localhost", 5432, "bi"))).contains(ConnectionFailureReason.TARGET_FORBIDDEN);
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

        assertThat(guard.failure(spec("localhost", 5432, "bi"))).isEmpty();
        assertThat(guard.failure(spec("metadb", 5432, "bi"))).contains(ConnectionFailureReason.TARGET_FORBIDDEN);
    }

    @Test
    void comparesEveryAnswerOnBothSidesOnlyForMatchingCoordinates() throws UnknownHostException {
        InetAddress shared = InetAddress.getByAddress(new byte[] {(byte) 192, 0, 2, 1});
        InetAddress other = InetAddress.getByAddress(new byte[] {10, 0, 0, 7});
        InetAddress business = InetAddress.getByAddress(new byte[] {10, 0, 0, 8});
        TargetGuard guard = guard("jdbc:postgresql://db.example/bi", host -> switch (host) {
            case "db.example" -> new InetAddress[] {other, shared};
            case "alias.example" -> new InetAddress[] {business, shared};
            default -> new InetAddress[] {business};
        });

        assertThat(guard.failure(spec("alias.example", 5432, "bi"))).contains(ConnectionFailureReason.TARGET_FORBIDDEN);
        assertThat(guard.failure(spec("alias.example", 5433, "bi"))).isEmpty();
        assertThat(guard.failure(spec("alias.example", 5432, "sample"))).isEmpty();
        assertThat(guard.failure(spec("business.example", 5432, "bi"))).isEmpty();
    }

    @Test
    void rechecksAddressesAndRejectsLinkLocalInEitherFamily() throws UnknownHostException {
        InetAddress business = InetAddress.getByAddress(new byte[] {10, 0, 0, 8});
        byte[] ipv6 = new byte[16];
        ipv6[0] = (byte) 0xfe;
        ipv6[1] = (byte) 0x80;
        ipv6[15] = 42;
        InetAddress[] answers = {business, business};
        TargetGuard guard = guard("jdbc:postgresql://db.example/bi", host -> answers);
        ConnectionIdentity target = spec("business.example", 3306, "sample");

        assertThat(guard.failure(target)).isEmpty();
        answers[1] = InetAddress.getByAddress(ipv6);
        assertThat(guard.failure(target)).contains(ConnectionFailureReason.TARGET_FORBIDDEN);
        answers[1] = InetAddress.getByAddress(new byte[] {(byte) 169, (byte) 254, 2, 42});
        assertThat(guard.failure(target)).contains(ConnectionFailureReason.TARGET_FORBIDDEN);
    }

    @Test
    void slowMetadataResolutionSharesTheTargetDeadline() {
        var properties = new DatasourceProperties(1, PROPERTIES.forbiddenHosts(), PROPERTIES.pool());
        var release = new CountDownLatch(1);
        var guard = new TargetGuard(new MetadbProperties("jdbc:postgresql://db.example/bi", "bi", "pw"),
                properties, host -> {
                    try {
                        if (host.equals("db.example")) {
                            release.await(5, TimeUnit.SECONDS);
                        } else {
                            Thread.sleep(600);
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new UnknownHostException();
                    }
                    return new InetAddress[] {InetAddress.getLoopbackAddress()};
                });
        try {
            long start = System.nanoTime();
            assertThat(guard.failure(spec("alias.example", 5432, "bi"))).contains(ConnectionFailureReason.TIMEOUT);
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isBetween(Duration.ofMillis(900), Duration.ofMillis(1500));
        } finally {
            release.countDown();
            guard.shutdown();
        }
    }

    @Test
    void saturatedWorkersNeverQueueOrRunLookupsOnTheCaller() throws Exception {
        var workers = new BoundedCalls("test-dns-", 1);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        Thread pending = Thread.startVirtualThread(() -> workers.call(System.nanoTime() + TimeUnit.SECONDS.toNanos(5),
                () -> {
                    entered.countDown();
                    return release.await(5, TimeUnit.SECONDS);
                }, false));
        try {
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(workers.call(System.nanoTime() + TimeUnit.SECONDS.toNanos(5), () -> true, false)).isFalse();
        } finally {
            release.countDown();
            pending.join();
            workers.shutdown();
        }
    }

    @Test
    void unresolvedHostStopsTheAttemptButDoesNotOverrideStaticRules() {
        TargetGuard guard = guard("jdbc:postgresql://db.example/bi", host -> {
            throw new UnknownHostException();
        });
        assertThat(guard.failure(spec("db.example", 5432, "bi"))).contains(ConnectionFailureReason.TARGET_FORBIDDEN);
        assertThat(guard.failure(spec("other.example", 5432, "bi"))).contains(ConnectionFailureReason.HOST_UNREACHABLE);
    }
}
