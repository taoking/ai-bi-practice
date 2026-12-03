package org.aibi.query.sql.ast;

/**
 * Where a {@link Select} reads from (ADR-003): a table now; a SQL dataset as an aliased subquery
 * ({@code SubquerySource(ValidatedSql, alias)}, ADR-003 rule 3 and 8) arrives with the SQL guard in Sprint 4. The
 * renderer switches over this interface, so the new kind has one place to go.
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
}
