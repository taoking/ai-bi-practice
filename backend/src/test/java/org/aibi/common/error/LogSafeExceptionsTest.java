package org.aibi.common.error;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.sql.SQLException;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;

/** #82, 架构 §2.10: database errors are logged without their messages, which can carry row values. */
class LogSafeExceptionsTest {

    private static final String ROW = "Failing row contains (7, pg, v1:c2VjcmV0LWNpcGhlcnRleHQ=, UTC).";

    @Test
    void checkViolationKeepsSqlStateAndNamesButNoRow() {
        PSQLException psql = checkViolation();
        assertThat(psql.getMessage()).contains("v1:");
        DataIntegrityViolationException spring = new DataIntegrityViolationException(
                "PreparedStatementCallback; SQL [INSERT INTO datasource ...]; " + psql.getMessage(), psql);
        RuntimeException outer = new RuntimeException("Failed to execute InsertRoot{entity=secret-entity}", spring);

        Throwable safe = LogSafeExceptions.redact(outer);

        String printed = printed(safe);
        assertThat(printed).doesNotContain("v1:", "Failing row", "secret-entity", "violates check constraint",
                "INSERT INTO");
        assertThat(printed)
                .contains("java.lang.RuntimeException: [" + LogSafeExceptions.REMOVED + "]")
                .contains("org.springframework.dao.DataIntegrityViolationException: [" + LogSafeExceptions.REMOVED + "]")
                .contains("org.postgresql.util.PSQLException: SQLState 23514, schema public, table datasource, "
                        + "constraint ck_datasource_x [" + LogSafeExceptions.REMOVED + "]");
    }

    @Test
    void stackTracesAreKept() {
        PSQLException psql = checkViolation();
        DataIntegrityViolationException spring = new DataIntegrityViolationException("x " + psql.getMessage(), psql);

        Throwable safe = LogSafeExceptions.redact(spring);

        assertThat(safe.getStackTrace()).isEqualTo(spring.getStackTrace());
        assertThat(safe.getCause().getStackTrace()).isEqualTo(psql.getStackTrace());
        assertThat(safe.getCause().getCause()).isNull();
    }

    @Test
    void sqlExceptionWithoutServerMessageKeepsOnlySqlState() {
        SQLException sql = new SQLException("value 'v1:abc' too long", "22001");

        String printed = printed(LogSafeExceptions.redact(new IllegalStateException("wrap v1:abc", sql)));

        assertThat(printed).doesNotContain("v1:")
                .contains("java.sql.SQLException: SQLState 22001 [" + LogSafeExceptions.REMOVED + "]");
    }

    @Test
    void dataAccessExceptionWithoutSqlExceptionIsRedactedToo() {
        OptimisticLockingFailureException ex = new OptimisticLockingFailureException("entity Datasource[v1:abc]");

        assertThat(printed(LogSafeExceptions.redact(ex))).doesNotContain("v1:")
                .contains(OptimisticLockingFailureException.class.getName());
    }

    @Test
    void databaseErrorInAnApiExceptionCauseIsRedacted() {
        ApiException api = new ApiException(ErrorCode.UNAUTHENTICATED, null, null, Map.of(),
                new DataIntegrityViolationException("fk " + checkViolation().getMessage(), checkViolation()));

        assertThat(printed(LogSafeExceptions.redact(api))).doesNotContain("v1:", "Failing row");
    }

    @Test
    void suppressedDatabaseErrorIsRedacted() {
        IllegalStateException ex = new IllegalStateException("close failed");
        ex.addSuppressed(checkViolation());

        String printed = printed(LogSafeExceptions.redact(ex));

        assertThat(printed).doesNotContain("v1:", "close failed").contains("Suppressed:").contains("SQLState 23514");
    }

    @Test
    void chainWithoutDatabaseErrorIsUnchanged() {
        IllegalStateException ex = new IllegalStateException("boom", new IllegalArgumentException("inner"));

        assertThat(LogSafeExceptions.redact(ex)).isSameAs(ex);
        assertThat(LogSafeExceptions.redact(null)).isNull();
    }

    @Test
    void causeCycleEnds() {
        IllegalStateException a = new IllegalStateException("a");
        IllegalStateException b = new IllegalStateException("b", checkViolation());
        a.initCause(b);
        b.addSuppressed(a);

        Throwable safe = LogSafeExceptions.redact(a);

        assertThat(printed(safe)).doesNotContain("v1:");
        assertThat(safe.getCause().getSuppressed()).containsExactly(safe);
    }

    /** What PostgreSQL sends for a CHECK violation; the driver puts the detail into the message by default. */
    private static PSQLException checkViolation() {
        String fields = "SERROR\0VERROR\0C23514\0Mnew row for relation \"datasource\" violates check constraint "
                + "\"ck_datasource_x\"\0D" + ROW + "\0spublic\0tdatasource\0nck_datasource_x\0";
        return new PSQLException(new ServerErrorMessage(fields), true);
    }

    private static String printed(Throwable ex) {
        StringWriter out = new StringWriter();
        ex.printStackTrace(new PrintWriter(out));
        return out.toString();
    }
}
