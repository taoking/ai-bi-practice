package org.aibi.query.sql.ast;

import java.util.Objects;

import org.aibi.query.sqlguard.ValidatedSql;

/**
 * Where a {@link Select} reads from (ADR-003): a physical table or a SQL dataset as an aliased subquery
 * ({@link SubquerySource}, ADR-003 rules 3 and 8).
 */
public sealed interface FromItem {

    /**
     * {@code schema.table}, both names from synced metadata (ADR-003 rule 2).
     *
     * @param schema PG schema; for MySQL the database the table lives in
     */
    record TableSource(String schema, String table) implements FromItem {

        public TableSource {
            Identifiers.check(schema, "schema");
            Identifiers.check(table, "table");
        }
    }

    /**
     * A validated SQL query wrapped as an aliased subquery {@code (<sql>) AS <alias>} (ADR-003 rules 3 and 8).
     * Only {@link ValidatedSql} (produced by {@code SqlGuard}) is accepted.
     */
    record SubquerySource(ValidatedSql sql, String alias) implements FromItem {

        public SubquerySource {
            Objects.requireNonNull(sql, "sql");
            Identifiers.check(alias, "alias");
        }
    }
}
