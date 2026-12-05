package org.aibi.datasource.api;

import java.util.Objects;

/** What other modules show of a datasource: its name and type (e.g. openapi {@code Dataset.datasourceName}). */
public record DatasourceSummary(long id, String name, DatabaseKind kind) {

    public DatasourceSummary {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(kind, "kind");
    }
}
