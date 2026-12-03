package org.aibi.datasource.connect;

import static org.mockito.Mockito.times;
import static org.mockito.ArgumentMatchers.anyString;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;

import javax.sql.DataSource;

import org.aibi.datasource.api.DatabaseKind;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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

    /** ADR-006 §2 rule 3, ADR-007 rule 1: one statement, in auto-commit mode. */
    @Test
    void mysqlRunsOneStatementWithReadOnlySqlModeAndDivisionPrecision() throws SQLException {
        when(connection.getAutoCommit()).thenReturn(false);

        new SessionInitializingDataSource(driver, DatabaseKind.MYSQL).getConnection();

        InOrder order = inOrder(connection, statement);
        order.verify(connection).setAutoCommit(true);
        order.verify(statement).execute("SET SESSION transaction_read_only = ON, SESSION sql_mode = '"
                + "ONLY_FULL_GROUP_BY,STRICT_TRANS_TABLES,NO_ZERO_IN_DATE,NO_ZERO_DATE,ERROR_FOR_DIVISION_BY_ZERO,"
                + "NO_ENGINE_SUBSTITUTION', SESSION div_precision_increment = 30");
        order.verify(statement).close();
        verify(statement, times(1)).execute(anyString());
        assertThat(SessionInitializingDataSource.MYSQL_SQL_MODE).doesNotContain("ANSI_QUOTES", "NO_BACKSLASH_ESCAPES");
    }
}
