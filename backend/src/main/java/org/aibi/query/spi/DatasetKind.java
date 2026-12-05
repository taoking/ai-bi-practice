package org.aibi.query.spi;

/** Kind of a dataset, same values as {@code DatasetKind} in openapi.yaml: one table (US-30) or a SQL query (US-33). */
public enum DatasetKind {
    TABLE,
    SQL
}
