package org.aibi.common.error;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.dao.DataAccessException;

/**
 * Makes exceptions safe to log (架构 §2.10). A database error can carry row values: PostgreSQL's detail of a
 * CHECK or NOT NULL violation is {@code Failing row contains (...)}, every column of the row, so a datasource's
 * {@code password_ciphertext} as well; Spring JDBC and Spring Data JDBC copy that text, and entity
 * {@code toString()}s, into the messages of their own exceptions (#82).
 *
 * <p>A chain with a {@link SQLException} or a {@link DataAccessException} in it is logged as a copy without any
 * of the original messages. A {@code SQLException} keeps its SQLState and the names PostgreSQL reports (schema,
 * table, column, data type, constraint), never the primary message or the detail, which can hold values. Every
 * other exception in the chain keeps only its class name. Stack traces, causes and suppressed exceptions are kept.
 * Any other chain is returned as it is.
 */
public final class LogSafeExceptions {

    static final String REMOVED = "message removed, may contain row data";

    private LogSafeExceptions() {
    }

    /** {@code ex} itself, or a redacted copy when it involves the database; {@code null} stays {@code null}. */
    public static Throwable redact(Throwable ex) {
        if (ex == null || !touchesDatabase(ex, Collections.newSetFromMap(new IdentityHashMap<>()))) {
            return ex;
        }
        return copy(ex, new IdentityHashMap<>());
    }

    private static boolean touchesDatabase(Throwable ex, Set<Throwable> seen) {
        if (ex == null || !seen.add(ex)) {
            return false;
        }
        if (ex instanceof SQLException || ex instanceof DataAccessException) {
            return true;
        }
        for (Throwable suppressed : ex.getSuppressed()) {
            if (touchesDatabase(suppressed, seen)) {
                return true;
            }
        }
        return touchesDatabase(ex.getCause(), seen);
    }

    private static Throwable copy(Throwable ex, IdentityHashMap<Throwable, Throwable> copies) {
        if (ex == null) {
            return null;
        }
        Throwable done = copies.get(ex);
        if (done != null) {
            return done;
        }
        Redacted copy = new Redacted(ex.getClass().getName() + ": " + summary(ex));
        copy.setStackTrace(ex.getStackTrace());
        copies.put(ex, copy);
        Throwable cause = ex.getCause();
        if (cause != null && cause != ex) {
            copy.initCause(copy(cause, copies));
        }
        for (Throwable suppressed : ex.getSuppressed()) {
            copy.addSuppressed(copy(suppressed, copies));
        }
        return copy;
    }

    private static String summary(Throwable ex) {
        if (!(ex instanceof SQLException sql)) {
            return "[" + REMOVED + "]";
        }
        List<String> parts = new ArrayList<>();
        parts.add("SQLState " + sql.getSQLState());
        ServerErrorMessage server = ex instanceof PSQLException psql ? psql.getServerErrorMessage() : null;
        if (server != null) {
            add(parts, "schema", server.getSchema());
            add(parts, "table", server.getTable());
            add(parts, "column", server.getColumn());
            add(parts, "datatype", server.getDatatype());
            add(parts, "constraint", server.getConstraint());
        }
        return String.join(", ", parts) + " [" + REMOVED + "]";
    }

    private static void add(List<String> parts, String name, String value) {
        if (value != null) {
            parts.add(name + " " + value);
        }
    }

    /** The copy of one exception: the original class name leads the message, the original frames are kept. */
    static final class Redacted extends RuntimeException {

        Redacted(String message) {
            super(message);
        }

        /** The original frames are set afterwards; the frames of this copy's creation would only mislead. */
        @Override
        public synchronized Throwable fillInStackTrace() {
            return this;
        }
    }
}
