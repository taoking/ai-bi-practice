package org.aibi.datasource.api;

import java.time.ZoneId;
import java.util.Objects;

/**
 * What the query module needs to know about a saved datasource (架构 §2.2): its type (dialect), the session time
 * zone (US-24) and where it points, to clean driver messages ({@code ConnectionErrors.sanitize}). No password.
 */
public record DatasourceHandle(long id, DatabaseKind kind, ZoneId timezone, ConnectionIdentity identity) {

    public DatasourceHandle {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(timezone, "timezone");
        Objects.requireNonNull(identity, "identity");
    }
}
