package org.aibi.common.persistence;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;

/**
 * Reads integrity violations of the metadata database (架构 §2.5.4). Services catch
 * {@code DataIntegrityViolationException} where they write and translate it by SQLSTATE <em>and constraint name</em>:
 * one table can have several foreign keys with different meanings (a dataset's {@code fk_dataset_datasource_id} is
 * 404, its {@code fk_dataset_owner_id} 401), so the SQLSTATE alone is not enough (#89).
 *
 * <p>The cause chain is searched for the driver's {@link SQLException}; the constraint name comes from PostgreSQL's
 * error fields ({@link ServerErrorMessage#getConstraint()}), never from the message text.
 */
public final class IntegrityViolations {

    /** PostgreSQL {@code foreign_key_violation} (INSERT/UPDATE missing parent, or {@code ON DELETE NO ACTION}). */
    public static final String FOREIGN_KEY_VIOLATION = "23503";
    /** PostgreSQL {@code restrict_violation} (raised by {@code ON DELETE RESTRICT} foreign keys). */
    public static final String RESTRICT_VIOLATION = "23001";
    /** PostgreSQL {@code unique_violation}. */
    public static final String UNIQUE_VIOLATION = "23505";

    private static final Set<String> FOREIGN_KEY_STATES = Set.of(FOREIGN_KEY_VIOLATION, RESTRICT_VIOLATION);

    private IntegrityViolations() {
    }

    /** Whether a {@link SQLException} in the cause chain (or chained by {@code getNextException}) has this SQLSTATE. */
    public static boolean hasSqlState(Throwable e, String sqlState) {
        return sqlExceptions(e).stream().anyMatch(sql -> sqlState.equals(sql.getSQLState()));
    }

    /**
     * The violated constraint of a {@code sqlState} error: empty when the chain holds no such error from PostgreSQL,
     * or PostgreSQL did not name a constraint.
     */
    public static Optional<String> constraint(Throwable e, String sqlState) {
        return constraint(e, Set.of(sqlState));
    }

    /**
     * The violated constraint of an error whose SQLSTATE is in {@code sqlStates}: empty when no such PostgreSQL error
     * is in the chain or it named no constraint.
     */
    public static Optional<String> constraint(Throwable e, Set<String> sqlStates) {
        return sqlExceptions(e).stream()
                .filter(sql -> sql.getSQLState() != null && sqlStates.contains(sql.getSQLState()))
                .filter(PSQLException.class::isInstance)
                .map(sql -> ((PSQLException) sql).getServerErrorMessage())
                .filter(Objects::nonNull)
                .map(ServerErrorMessage::getConstraint)
                .filter(Objects::nonNull)
                .findFirst();
    }

    /**
     * Whether {@code e} is a foreign key violation ({@code 23503} or {@code 23001} from {@code ON DELETE RESTRICT})
     * of one of {@code constraints}.
     */
    public static boolean isForeignKeyViolation(Throwable e, Set<String> constraints) {
        return constraint(e, FOREIGN_KEY_STATES).filter(constraints::contains).isPresent();
    }

    /** Whether {@code e} is a foreign key violation of {@code constraint}. */
    public static boolean isForeignKeyViolation(Throwable e, String constraint) {
        return isForeignKeyViolation(e, Set.of(constraint));
    }

    /**
     * The {@link SQLException}s of the cause chain, each followed by its {@code getNextException} chain: a failed JDBC
     * batch reports the server's error there.
     */
    private static List<SQLException> sqlExceptions(Throwable e) {
        List<SQLException> found = new ArrayList<>();
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable current = e; current != null && seen.add(current); current = current.getCause()) {
            if (current instanceof SQLException sql) {
                found.add(sql);
                for (SQLException next = sql.getNextException(); next != null && seen.add(next);
                        next = next.getNextException()) {
                    found.add(next);
                }
            }
        }
        return found;
    }
}
