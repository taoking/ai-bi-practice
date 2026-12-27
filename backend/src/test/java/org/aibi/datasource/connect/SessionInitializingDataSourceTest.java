package org.aibi.datasource.connect;

import static org.mockito.Mockito.times;
import static org.mockito.ArgumentMatchers.anyString;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.List;

import javax.sql.DataSource;

import org.aibi.datasource.api.DatabaseKind;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InOrder;

/** 架构 §2.7.1: session setup runs on every new connection, in auto-commit mode, before anyone uses it. */
class SessionInitializingDataSourceTest {

    DataSource driver = mock(DataSource.class);
    Connection connection = mock(Connection.class);
    Statement statement = mock(Statement.class);

    @BeforeEach
    void driver() throws SQLException {
        when(driver.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
    }

    @Test
    void runsTheThreeStatementsInAutoCommitMode() throws SQLException {
        when(connection.getAutoCommit()).thenReturn(false);

        Connection result = new SessionInitializingDataSource(driver, DatabaseKind.POSTGRESQL).getConnection();

        assertThat(result).isSameAs(connection);
        InOrder order = inOrder(connection, statement);
        order.verify(connection).setAutoCommit(true);
        order.verify(statement).execute("SET SESSION CHARACTERISTICS AS TRANSACTION READ ONLY");
        order.verify(statement).execute("SET standard_conforming_strings = on");
        order.verify(statement).execute("SET search_path = pg_catalog");
        order.verify(statement).close();
    }

    @Test
    void closesTheConnectionWhenSetupFails() throws SQLException {
        when(connection.getAutoCommit()).thenReturn(true);
        when(statement.execute("SET search_path = pg_catalog")).thenThrow(new SQLException("nope", "42501"));

        assertThatThrownBy(() -> new SessionInitializingDataSource(driver, DatabaseKind.POSTGRESQL).getConnection())
                .isInstanceOf(SQLException.class).hasMessage("nope");
        verify(connection).close();
    }

    @Test
    void credentialsCannotBeOverridden() {
        assertThatThrownBy(() -> new SessionInitializingDataSource(driver, DatabaseKind.POSTGRESQL).getConnection("u", "p"))
                .isInstanceOf(SQLFeatureNotSupportedException.class);
    }

    private static final String FIXED_SETTINGS = "SESSION sql_mode = '"
            + "ONLY_FULL_GROUP_BY,STRICT_TRANS_TABLES,NO_ZERO_IN_DATE,NO_ZERO_DATE,ERROR_FOR_DIVISION_BY_ZERO,"
            + "NO_ENGINE_SUBSTITUTION', SESSION div_precision_increment = 30";
    private static final String COLLATION = "SET SESSION collation_connection = "
            + "IF(@@character_set_database = 'utf8mb4', @@collation_database, @@collation_connection)";

    /**
     * ADR-006 §2 rule 3, ADR-007 rule 1: one statement, in auto-commit mode. The collation comes in one of its own, since
     * a server may refuse it (架构 §2.7.1).
     */
    @Test
    void mysqlRunsOneStatementWithReadOnlySqlModeAndDivisionPrecisionThenTheCollation() throws SQLException {
        when(connection.getAutoCommit()).thenReturn(false);

        new SessionInitializingDataSource(driver, DatabaseKind.MYSQL).getConnection();

        InOrder order = inOrder(connection, statement);
        order.verify(connection).setAutoCommit(true);
        order.verify(statement).execute("SET SESSION transaction_read_only = ON, " + FIXED_SETTINGS);
        order.verify(statement).execute(COLLATION);
        order.verify(statement).close();
        verify(statement, times(2)).execute(anyString());
        assertThat(SessionInitializingDataSource.MYSQL_SQL_MODE).doesNotContain("ANSI_QUOTES", "NO_BACKSLASH_ESCAPES");
    }

    @Test
    void mariaDbSetsTheCollationToo() throws SQLException {
        new SessionInitializingDataSource(driver, DatabaseKind.MARIADB).getConnection();

        InOrder order = inOrder(statement);
        order.verify(statement).execute("SET SESSION TRANSACTION READ ONLY");
        order.verify(statement).execute("SET " + FIXED_SETTINGS);
        order.verify(statement).execute(COLLATION);
        order.verify(statement).close();
        verify(statement, times(3)).execute(anyString());
    }

    /** Every new connection, not only the first of a pool. */
    @Test
    void everyConnectionGetsTheCollation() throws SQLException {
        var dataSource = new SessionInitializingDataSource(driver, DatabaseKind.MYSQL);

        dataSource.getConnection();
        dataSource.getConnection();

        verify(statement, times(2)).execute(COLLATION);
    }

    /** Refused for want of a privilege, an unknown collation, a server without the variable. */
    @ParameterizedTest
    @CsvSource({"42000, 1227", "HY000, 1273", "HY000, 1193"})
    void aServerThatRefusesTheCollationStaysUsable(String state, int code) throws SQLException {
        when(statement.execute(COLLATION)).thenThrow(new SQLException("refused", state, code));

        for (DatabaseKind kind : List.of(DatabaseKind.MYSQL, DatabaseKind.MARIADB)) {
            assertThat(new SessionInitializingDataSource(driver, kind).getConnection()).isSameAs(connection);
        }
        verify(connection, never()).close();
    }

    /** Lost, killed, or unknown: the connection must not go into the pool with another collation than the rest. */
    @ParameterizedTest
    @CsvSource({"08S01, 0", "70100, 1317", ", 0"})
    void aConnectionThatBreaksWhileTheCollationIsSetIsNotUsed(String state, int code) throws SQLException {
        when(statement.execute(COLLATION)).thenThrow(new SQLException("gone", state, code));

        assertThatThrownBy(() -> new SessionInitializingDataSource(driver, DatabaseKind.MYSQL).getConnection())
                .isInstanceOf(SQLException.class).hasMessage("gone");
        verify(connection).close();
    }

    /** The fixed settings are the guard, so a server that refuses those is not used. */
    @Test
    void aServerThatRefusesTheFixedSettingsIsNotUsed() throws SQLException {
        when(statement.execute("SET SESSION transaction_read_only = ON, " + FIXED_SETTINGS))
                .thenThrow(new SQLException("refused", "42000", 1227));

        assertThatThrownBy(() -> new SessionInitializingDataSource(driver, DatabaseKind.MYSQL).getConnection())
                .hasMessage("refused");
        verify(connection).close();
        verify(statement, never()).execute(COLLATION);
    }
}
