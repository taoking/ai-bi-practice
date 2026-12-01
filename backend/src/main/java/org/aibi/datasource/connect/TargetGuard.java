package org.aibi.datasource.connect;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

import org.aibi.common.config.MetadbProperties;
import org.postgresql.Driver;
import org.postgresql.PGProperty;
import org.springframework.stereotype.Component;

/**
 * Refuses datasources that point at the metadata database (ADR-006 §2 rule 4, US-10): same host, port and
 * database as the backend's own connection, or a host name listed in {@code BI_METADB_SERVICE_HOSTS}.
 *
 * <p>This only catches misconfiguration; an IP address or another alias gets through. Real isolation
 * comes from separate instances and accounts (架构 §1.2).
 */
@Component
public class TargetGuard {

    private final List<String> forbiddenHosts;
    private final List<Endpoint> metadb;

    public TargetGuard(MetadbProperties metadb, DatasourceProperties properties) {
        this.forbiddenHosts = properties.forbiddenHosts().stream().map(h -> h.toLowerCase(Locale.ROOT)).toList();
        this.metadb = endpoints(metadb.url());
    }

    public boolean forbids(ConnectionSpec spec) {
        String host = spec.host().toLowerCase(Locale.ROOT);
        if (forbiddenHosts.contains(host)) {
            return true;
        }
        return metadb.stream().anyMatch(e -> e.host().equals(host) && e.port() == spec.port()
                && e.database().equals(spec.database()));
    }

    /** Host, port and database of each host in the metadb JDBC URL; empty when the URL cannot be parsed. */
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
                endpoints.add(new Endpoint(hosts[i].toLowerCase(Locale.ROOT), Integer.parseInt(port.trim()), database));
            } catch (NumberFormatException e) {
                // a host without a usable port cannot be compared; the host-name list still applies
            }
        }
        return List.copyOf(endpoints);
    }

    record Endpoint(String host, int port, String database) {
    }
}
