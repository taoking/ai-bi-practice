package org.aibi.datasource.connect;

import java.time.ZoneId;
import java.util.Objects;
import java.util.regex.Pattern;

import org.aibi.datasource.api.ConnectionIdentity;
import org.aibi.datasource.api.DatabaseKind;

/**
 * Everything needed to open a connection to a datasource, with the plain password.
 *
 * <p>The constructor re-checks the field formats of US-10 even though requests are validated before: the
 * fields end up in driver properties, so this is the second guard against connection-parameter injection
 * (ADR-006 §2 rule 1). {@link #toString()} never prints the password.
 */
public record ConnectionSpec(
        DatabaseKind kind,
        String host,
        int port,
        String database,
        String username,
        String password,
        ZoneId timezone) {

    /** Host name or IPv4 (openapi {@code Host}). */
    public static final Pattern HOST = Pattern.compile("^[A-Za-z0-9.-]{1,253}$");
    /** Database or user name (openapi {@code DbIdentifier}). */
    public static final Pattern DB_IDENTIFIER = Pattern.compile("^[A-Za-z0-9_$-]{1,64}$");

    public ConnectionSpec {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(password, "password");
        Objects.requireNonNull(timezone, "timezone");
        require(host != null && HOST.matcher(host).matches(), "host");
        require(port >= 1 && port <= 65535, "port");
        require(database != null && DB_IDENTIFIER.matcher(database).matches(), "database");
        require(username != null && DB_IDENTIFIER.matcher(username).matches(), "username");
    }

    public ConnectionIdentity identity() {
        return new ConnectionIdentity(host, port, database, username);
    }

    @Override
    public String toString() {
        return "ConnectionSpec[kind=" + kind + ", host=" + host + ", port=" + port + ", database=" + database
                + ", username=" + username + ", password=***, timezone=" + timezone + "]";
    }

    private static void require(boolean valid, String field) {
        if (!valid) {
            throw new IllegalArgumentException("invalid connection field: " + field);
        }
    }
}
