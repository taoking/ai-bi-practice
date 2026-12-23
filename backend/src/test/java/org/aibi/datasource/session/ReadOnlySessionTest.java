package org.aibi.datasource.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.ZoneId;

import org.aibi.datasource.api.DatabaseKind;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InOrder;

/** The four steps of ADR-006 §3 in order (架构 §2.7.2); the real database is covered by ExecutionGuardIT. */
class ReadOnlySessionTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    Connection connection = mock(Connection.class);
    Statement statement = mock(Statement.class);
    PreparedStatement timezone = mock(PreparedStatement.class);

    @BeforeEach
    void connection() throws SQLException {
        when(connection.getAutoCommit()).thenReturn(false);
        when(connection.createStatement()).thenReturn(statement);
        when(connection.prepareStatement("SELECT set_config('TimeZone', ?, true)")).thenReturn(timezone);
    }

    @Test
    void metadataUsesRepeatableReadBeforeTheFirstSelect() throws SQLException {
        ReadOnlySession.withMetadataSnapshot(connection, DatabaseKind.POSTGRESQL, Duration.ofSeconds(5), SHANGHAI,
                c -> c.nativeSQL("tables and columns"));
        InOrder order = inOrder(connection, statement, timezone);
        order.verify(statement).execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY");
        order.verify(timezone).execute();
        order.verify(connection).nativeSQL("tables and columns");
        order.verify(connection).rollback();
    }

    @Test
    void setsUpTheTransactionRunsTheWorkAndRollsBack() throws SQLException {
        String result = ReadOnlySession.withReadOnly(connection, DatabaseKind.POSTGRESQL, Duration.ofSeconds(30), SHANGHAI,
                c -> {
                    c.nativeSQL("work");
                    return "done";
                });

        assertThat(result).isEqualTo("done");
        InOrder order = inOrder(connection, statement, timezone);
        order.verify(statement).execute("SET TRANSACTION READ ONLY");
        order.verify(statement).execute("SET LOCAL statement_timeout = 30000");
        order.verify(statement).execute("SET LOCAL lock_timeout = '5s'");
        order.verify(statement).execute("SET LOCAL search_path = pg_catalog");
        order.verify(timezone).setString(1, "Asia/Shanghai");
        order.verify(timezone).execute();
        order.verify(connection).nativeSQL("work");
        order.verify(connection).rollback();
    }

    @Test
    void rollsBackWhenTheWorkFails() throws SQLException {
        SQLException failure = new SQLException("cannot execute INSERT in a read-only transaction", "25006");

        assertThatThrownBy(() -> ReadOnlySession.withReadOnly(connection, DatabaseKind.POSTGRESQL, Duration.ofSeconds(1),
                ZoneId.of("UTC"), c -> {
                    throw failure;
                })).isSameAs(failure);
        verify(connection).rollback();
    }

    @Test
    void rollsBackWhenTheSetupFails() throws SQLException {
        when(statement.execute(anyString())).thenThrow(new SQLException("broken", "08006"));

        assertThatThrownBy(() -> ReadOnlySession.withReadOnly(connection, DatabaseKind.POSTGRESQL, Duration.ofSeconds(1),
                ZoneId.of("UTC"), c -> "never")).isInstanceOf(SQLException.class);
        verify(connection).rollback();
    }

    @Test
    void aFailingRollbackDoesNotHideTheWorksException() throws SQLException {
        doThrow(new SQLException("connection gone", "08006")).when(connection).rollback();
        SQLException failure = new SQLException("query failed", "42601");

        assertThatThrownBy(() -> ReadOnlySession.withReadOnly(connection, DatabaseKind.POSTGRESQL, Duration.ofSeconds(1),
                ZoneId.of("UTC"), c -> {
                    throw failure;
                })).isSameAs(failure);
    }

    @Test
    void refusesAutoCommitConnections() throws SQLException {
        when(connection.getAutoCommit()).thenReturn(true);

        assertThatThrownBy(() -> ReadOnlySession.withReadOnly(connection, DatabaseKind.POSTGRESQL, Duration.ofSeconds(1),
                ZoneId.of("UTC"), c -> "never")).isInstanceOf(IllegalStateException.class);
        verify(connection, never()).createStatement();
    }

    // ---- MySQL (架构 §2.7.2 step 1, §2.8.3) --------------------------------------------------------

    @Test
    void mysqlSetsTimeoutAndZoneThenStartsAReadOnlyTransaction() throws SQLException {
        PreparedStatement zone = mock(PreparedStatement.class);
        when(connection.prepareStatement("SET time_zone = ?")).thenReturn(zone);

        String result = ReadOnlySession.withReadOnly(connection, DatabaseKind.MYSQL, Duration.ofSeconds(30), SHANGHAI,
                c -> {
                    c.nativeSQL("work");
                    return "done";
                });

        assertThat(result).isEqualTo("done");
        InOrder order = inOrder(connection, statement, zone);
        order.verify(statement).execute("SET SESSION max_execution_time = 30000");
        order.verify(zone).setString(1, "Asia/Shanghai");
        order.verify(zone).execute();
        order.verify(statement).execute("START TRANSACTION READ ONLY");
        order.verify(connection).nativeSQL("work");
        order.verify(connection).rollback();
    }

    /** Before START TRANSACTION, where it still applies, and without SESSION, so it does not outlive it (#434). */
    @ParameterizedTest
    @EnumSource(value = DatabaseKind.class, names = {"MYSQL", "MARIADB"})
    void mysqlFamilySnapshotSetsRepeatableReadRightBeforeTheTransaction(DatabaseKind kind) throws SQLException {
        PreparedStatement zone = mock(PreparedStatement.class);
        when(connection.prepareStatement("SET time_zone = ?")).thenReturn(zone);

        ReadOnlySession.withMetadataSnapshot(connection, kind, Duration.ofSeconds(30), SHANGHAI,
                c -> c.nativeSQL("work"));

        InOrder order = inOrder(connection, statement, zone);
        order.verify(statement).execute(kind == DatabaseKind.MARIADB
                ? "SET SESSION max_statement_time = 30.000" : "SET SESSION max_execution_time = 30000");
        order.verify(zone).execute();
        order.verify(statement).execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ");
        order.verify(statement).execute("START TRANSACTION READ ONLY");
        order.verify(connection).nativeSQL("work");
        order.verify(connection).rollback();
        verify(statement, times(3)).execute(anyString());
    }

    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void ordinaryQueriesKeepTheDefaultIsolationLevel(DatabaseKind kind) throws SQLException {
        when(connection.prepareStatement("SET time_zone = ?")).thenReturn(mock(PreparedStatement.class));

        ReadOnlySession.withReadOnly(connection, kind, Duration.ofSeconds(30), SHANGHAI, c -> "x");

        verify(statement, never()).execute(contains("ISOLATION LEVEL"));
    }

    @Test
    void mysqlUtcIsWrittenAsAnOffset() throws SQLException {
        PreparedStatement zone = mock(PreparedStatement.class);
        when(connection.prepareStatement("SET time_zone = ?")).thenReturn(zone);

        ReadOnlySession.withReadOnly(connection, DatabaseKind.MYSQL, Duration.ofSeconds(1), ZoneId.of("UTC"), c -> "x");

        verify(zone).setString(1, "+00:00");
        assertThat(ReadOnlySession.mysqlTimeZone(java.time.ZoneOffset.UTC)).isEqualTo("+00:00");
        assertThat(ReadOnlySession.mysqlTimeZone(ZoneId.of("Etc/UTC"))).isEqualTo("Etc/UTC");
        assertThat(ReadOnlySession.isUtc(ZoneId.of("UTC"))).isTrue();
        assertThat(ReadOnlySession.isUtc(SHANGHAI)).isFalse();
    }

    @Test
    void mysqlRollsBackWhenTheZoneIsRejected() throws SQLException {
        PreparedStatement zone = mock(PreparedStatement.class);
        when(connection.prepareStatement("SET time_zone = ?")).thenReturn(zone);
        when(zone.execute()).thenThrow(new SQLException("Unknown or incorrect time zone", "HY000", 1298));

        assertThatThrownBy(() -> ReadOnlySession.withReadOnly(connection, DatabaseKind.MYSQL, Duration.ofSeconds(1),
                SHANGHAI, c -> "never")).isInstanceOf(SQLException.class);
        verify(connection).rollback();
        verify(statement, never()).execute("START TRANSACTION READ ONLY");
    }

    @Test
    void mysqlRefusesAutoCommitConnections() throws SQLException {
        when(connection.getAutoCommit()).thenReturn(true);

        assertThatThrownBy(() -> ReadOnlySession.withReadOnly(connection, DatabaseKind.MYSQL, Duration.ofSeconds(1),
                ZoneId.of("UTC"), c -> "never")).isInstanceOf(IllegalStateException.class);
        verify(connection, never()).createStatement();
    }

    @Test
    void preparedStatementsGetTheClientTimeoutAndFetchSize() throws SQLException {
        PreparedStatement prepared = mock(PreparedStatement.class);
        when(connection.prepareStatement("SELECT 1")).thenReturn(prepared);

        assertThat(ReadOnlySession.prepare(connection, "SELECT 1", Duration.ofMillis(1500))).isSameAs(prepared);

        verify(prepared).setQueryTimeout(4);
        verify(prepared).setFetchSize(ReadOnlySession.FETCH_SIZE);
    }
}
