package org.aibi.query.ir;

import java.util.Objects;

/** Where the rows come from (ADR-002 rule 4): a physical table or, from Sprint 4, a SQL dataset. */
public sealed interface Source {

    /**
     * A table of the datasource. Schema and table names come from synced metadata (ADR-003 rule 2).
     *
     * @param schema PG schema; for MySQL the database the table lives in
     */
    record Table(String schema, String table) implements Source {

        public Table {
            Objects.requireNonNull(schema, "schema");
            Objects.requireNonNull(table, "table");
            if (schema.isEmpty() || table.isEmpty()) {
                throw new IllegalArgumentException("schema and table must not be empty");
            }
        }
    }

    /**
     * Placeholder for a SQL dataset used as a subquery (Sprint 4). It will carry the {@code ValidatedSql} that
     * {@code SqlGuard} produces on every query (ADR-006 §4 rule 9); until then SQL generation rejects it.
     */
    record SqlDataset(long datasetId) implements Source {
    }
}
