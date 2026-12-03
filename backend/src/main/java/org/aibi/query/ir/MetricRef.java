package org.aibi.query.ir;

import java.util.Objects;

/**
 * Reserved reference to a metric of the v2 semantic layer (ADR-002 rule 4). v1 never sets it; SQL generation
 * rejects an IR that has one.
 */
public record MetricRef(String key) {

    public MetricRef {
        Objects.requireNonNull(key, "key");
    }
}
