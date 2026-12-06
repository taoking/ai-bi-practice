package org.aibi.query.ir;

import java.util.Objects;

import org.aibi.query.sqlguard.ValidatedSql;

/** Where the rows come from (ADR-002 rule 4): a physical table or a SQL dataset subquery. */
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
     * A SQL dataset (or ad-hoc SQL for dry-run / field inference) wrapped as a subquery (ADR-003 rule 3,
     * ADR-006 §4 rule 9). Always carries a fresh {@link ValidatedSql} produced by {@code SqlGuard}.
     */
    record SqlDataset(ValidatedSql sql) implements Source {

        public SqlDataset {
            Objects.requireNonNull(sql, "sql");
        }
    }
}
