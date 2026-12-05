package org.aibi.support;

import java.sql.BatchUpdateException;

import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.dao.DataIntegrityViolationException;

/**
 * Integrity violations as PostgreSQL reports them and Spring translates them, for unit tests of the services'
 * translation by constraint name (架构 §2.5.4, #89). Races that end in these errors cannot be timed in an
 * integration test.
 */
public final class Violations {

    private Violations() {
    }

    /** {@code 23503} on {@code constraint}. */
    public static DataIntegrityViolationException foreignKey(String constraint) {
        return of("23503", constraint);
    }

    /** {@code 23001} ({@code ON DELETE RESTRICT}) on {@code constraint}. */
    public static DataIntegrityViolationException restrict(String constraint) {
        return of("23001", constraint);
    }

    /** {@code sqlState} on {@code constraint}, the driver's exception as the cause. */
    public static DataIntegrityViolationException of(String sqlState, String constraint) {
        return new DataIntegrityViolationException("violation", psql(sqlState, constraint));
    }

    /** A failed JDBC batch: the server's error hangs off {@code getNextException}, not the cause. */
    public static DataIntegrityViolationException inBatch(String sqlState, String constraint) {
        BatchUpdateException batch = new BatchUpdateException("batch failed", sqlState, new int[0]);
        batch.setNextException(psql(sqlState, constraint));
        return new DataIntegrityViolationException("violation", batch);
    }

    /** What PostgreSQL sends; {@code constraint} {@code null} leaves the constraint field out. */
    public static PSQLException psql(String sqlState, String constraint) {
        String fields = "SERROR\0VERROR\0C" + sqlState + "\0Mviolation\0spublic\0tsome_table\0"
                + (constraint == null ? "" : "n" + constraint + "\0");
        return new PSQLException(new ServerErrorMessage(fields), true);
    }
}
