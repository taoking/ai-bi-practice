package org.aibi.datasource.connect;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Properties;
import java.util.Set;
import java.util.function.ToLongFunction;

import jakarta.annotation.PreDestroy;

import org.aibi.common.config.MetadbProperties;
import org.aibi.datasource.api.ConnectionFailureReason;
import org.aibi.datasource.api.ConnectionIdentity;
import org.postgresql.Driver;
import org.postgresql.PGProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Refuses datasources that point at the metadata database (ADR-006 §2 rule 4, US-10): same host, port and
 * database as the backend's own connection, or a host name listed in {@code BI_METADB_SERVICE_HOSTS}.
 *
 * <p>Host names are compared after normalization (PR #71 review): case, trailing dots ({@code metadb.}),
 * the other ways to write an IPv4 address ({@code 127.1}, {@code 2130706433}, {@code 0x7f.1},
 * {@code 0177.0.0.1}; both the decimal reading Java uses and the octal / hex reading of
 * {@code inet_aton}), and loopback: {@code localhost}, {@code *.localhost}, {@code 127.0.0.0/8} and
 * {@code 0.0.0.0} all count as the same host.
 *
 * <p>Reject link-local destinations and compare all resolved addresses. DNS can still change. Real
 * isolation comes from separate instances and accounts (架构 §1.2).
 */
@Component
public class TargetGuard {

    static final String LOOPBACK = "<loopback>";

    private static final String LINK_LOCAL = "<link-local>";

    private final Set<String> forbiddenHosts;
    private final List<Endpoint> metadb;

    @FunctionalInterface
    interface Resolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private final Resolver resolver;
    private final long timeoutNanos;
    private final BoundedCalls lookups = new BoundedCalls("datasource-dns-", 8);

    @PreDestroy
    void shutdown() {
        lookups.shutdown();
    }

    @Autowired
    public TargetGuard(MetadbProperties metadb, DatasourceProperties properties) {
        this(metadb, properties, InetAddress::getAllByName);
    }

    TargetGuard(MetadbProperties metadb, DatasourceProperties properties, Resolver resolver) {
        this.resolver = resolver;
        this.timeoutNanos = properties.connectionTestTimeout().toNanos();
        Set<String> names = new LinkedHashSet<>();
        properties.forbiddenHosts().forEach(h -> names.add(normalizeName(h)));
        this.forbiddenHosts = Collections.unmodifiableSet(names);
        this.metadb = endpoints(metadb.url());
    }

    /** Run without credentials, before decrypting a stored password. */
    public Optional<ConnectionFailureReason> failure(ConnectionIdentity target) {
        long deadline = System.nanoTime() + timeoutNanos;
        Set<String> names = aliases(target.host());
        List<Endpoint> matching = metadb.stream()
                .filter(e -> e.port() == target.port() && e.database().equals(target.database())).toList();
        if (forbiddenHosts.contains(normalizeName(target.host())) || names.contains(LINK_LOCAL)
                || matching.stream().anyMatch(e -> !Collections.disjoint(e.aliases(), names))) {
            return Optional.of(ConnectionFailureReason.TARGET_FORBIDDEN);
        }
        return lookups.call(deadline, () -> resolvedFailure(target.host(), names, matching, deadline),
                Optional.of(ConnectionFailureReason.TIMEOUT));
    }

    private Optional<ConnectionFailureReason> resolvedFailure(String host, Set<String> names, List<Endpoint> matching,
            long deadline) {
        try {
            addAddresses(host, names);
            if (names.contains(LINK_LOCAL)) {
                return Optional.of(ConnectionFailureReason.TARGET_FORBIDDEN);
            }
            for (Endpoint endpoint : matching) {
                if (Thread.currentThread().isInterrupted() || deadline - System.nanoTime() <= 0) {
                    return Optional.of(ConnectionFailureReason.TIMEOUT);
                }
                Set<String> metadata = new LinkedHashSet<>(endpoint.aliases());
                addAddresses(endpoint.host(), metadata);
                if (!Collections.disjoint(metadata, names)) {
                    return Optional.of(ConnectionFailureReason.TARGET_FORBIDDEN);
                }
            }
            return Optional.empty();
        } catch (UnknownHostException e) {
            // No second, unchecked attempt by the driver when the addresses could not be compared.
            return Optional.of(ConnectionFailureReason.HOST_UNREACHABLE);
        }
    }

    private void addAddresses(String host, Set<String> names) throws UnknownHostException {
        InetAddress[] addresses = resolver.resolve(host);
        if (addresses.length == 0) {
            throw new UnknownHostException();
        }
        for (InetAddress address : addresses) {
            names.add(address.getHostAddress());
            if (address.isLoopbackAddress() || address.isAnyLocalAddress()) {
                names.add(LOOPBACK);
            }
            if (address.isLinkLocalAddress()) {
                names.add(LINK_LOCAL);
            }
        }
    }

    /** Lower case without trailing dots. */
    static String normalizeName(String host) {
        String name = host.trim().toLowerCase(Locale.ROOT);
        int end = name.length();
        while (end > 0 && name.charAt(end - 1) == '.') {
            end--;
        }
        return name.substring(0, end);
    }

    /** Every form the host may take: its normalized name, the IPv4 readings, and {@link #LOOPBACK}. */
    static Set<String> aliases(String host) {
        String name = normalizeName(host);
        Set<String> aliases = new LinkedHashSet<>();
        aliases.add(name);
        boolean loopback = name.equals("localhost") || name.endsWith(".localhost");
        for (ToLongFunction<String> reading : List.<ToLongFunction<String>>of(TargetGuard::decimalPart, TargetGuard::atonPart)) {
            OptionalLong address = ipv4(name, reading);
            if (address.isPresent()) {
                long value = address.getAsLong();
                aliases.add(dotted(value));
                if ((value >>> 16) == 0xa9fe) {
                    aliases.add(LINK_LOCAL);
                }
                loopback |= (value >>> 24) == 127 || value == 0;
            }
        }
        if (loopback) {
            aliases.add(LOOPBACK);
        }
        return aliases;
    }

    /**
     * Parses 1-4 dot-separated parts the way {@code inet_aton} does: the last part fills the remaining
     * bytes ({@code 127.1} = {@code 127.0.0.1}).
     */
    private static OptionalLong ipv4(String name, ToLongFunction<String> partReader) {
        String[] parts = name.split("\\.", -1);
        if (parts.length < 1 || parts.length > 4) {
            return OptionalLong.empty();
        }
        long result = 0;
        for (int i = 0; i < parts.length; i++) {
            long part = partReader.applyAsLong(parts[i]);
            boolean last = i == parts.length - 1;
            long max = last ? (1L << (8 * (4 - i))) - 1 : 255;
            if (part < 0 || part > max) {
                return OptionalLong.empty();
            }
            result = last ? (result << (8 * (4 - i))) | part : (result << 8) | part;
        }
        return OptionalLong.of(result);
    }

    /** Decimal digits only, leading zeros allowed (Java's reading); -1 if not a number. */
    private static long decimalPart(String part) {
        if (part.isEmpty() || part.length() > 10 || !part.chars().allMatch(Character::isDigit)) {
            return -1;
        }
        return Long.parseLong(part);
    }

    /** {@code 0x} hex, leading-zero octal or decimal ({@code inet_aton}'s reading); -1 if not a number. */
    private static long atonPart(String part) {
        try {
            if (part.startsWith("0x")) {
                return part.length() > 2 && part.length() <= 10 ? Long.parseLong(part.substring(2), 16) : -1;
            }
            if (part.length() > 1 && part.startsWith("0")) {
                return part.length() <= 12 ? Long.parseLong(part.substring(1), 8) : -1;
            }
            return decimalPart(part);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String dotted(long address) {
        return ((address >>> 24) & 255) + "." + ((address >>> 16) & 255) + "." + ((address >>> 8) & 255) + "." + (address & 255);
    }

    /** Host aliases, port and database of each host in the metadb JDBC URL; empty when it cannot be parsed. */
    static List<Endpoint> endpoints(String jdbcUrl) {
        Properties parsed = jdbcUrl == null ? null : Driver.parseURL(jdbcUrl, null);
        if (parsed == null) {
            return List.of();
        }
        String[] hosts = parsed.getProperty(PGProperty.PG_HOST.getName(), "").split(",");
        String[] ports = parsed.getProperty(PGProperty.PG_PORT.getName(), "").split(",");
        String database = parsed.getProperty(PGProperty.PG_DBNAME.getName(), "");
        List<Endpoint> endpoints = new ArrayList<>();
        for (int i = 0; i < hosts.length; i++) {
            String port = i < ports.length ? ports[i] : "5432";
            try {
                endpoints.add(new Endpoint(hosts[i], aliases(hosts[i]), Integer.parseInt(port.trim()), database));
            } catch (NumberFormatException e) {
                // a host without a usable port cannot be compared; the host-name list still applies
            }
        }
        return List.copyOf(endpoints);
    }

    record Endpoint(String host, Set<String> aliases, int port, String database) {
    }
}
