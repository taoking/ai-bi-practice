package org.aibi.query.sqlguard;

import java.util.Objects;

import org.aibi.datasource.api.DatabaseKind;

/**
 * A SQL query that has passed all three layers of {@link SqlGuard} for a specific dialect
 * (ADR-003 rule 3, ADR-006 §4 rule 9).
 *
 * <p>The constructor is package-private so only {@link SqlGuard} can vouch for a SQL string
 * (also enforced by {@code ArchitectureTest.validatedSqlOnlyConstructedBySqlGuard}).
 */
public final class ValidatedSql {

    private final String sql;
    private final DatabaseKind kind;

    ValidatedSql(String sql, DatabaseKind kind) {
        this.sql = Objects.requireNonNull(sql, "sql");
        this.kind = Objects.requireNonNull(kind, "kind");
        if (sql.isEmpty()) {
            throw new IllegalArgumentException("sql must not be empty");
        }
    }

    /** Preprocessed SQL text (trimmed, single trailing semicolon stripped). */
    public String sql() {
        return sql;
    }

    /** Dialect this SQL was validated against. */
    public DatabaseKind kind() {
        return kind;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof ValidatedSql other)) {
            return false;
        }
        return sql.equals(other.sql) && kind == other.kind;
    }

    @Override
    public int hashCode() {
        return Objects.hash(sql, kind);
    }

    @Override
    public String toString() {
        return "ValidatedSql[kind=" + kind + ", length=" + sql.length() + "]";
    }
}
