package org.aibi.query.exec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.time.ZoneId;
import java.util.List;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.datasource.api.ConnectionIdentity;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.api.DatasourceHandle;
import org.aibi.datasource.pool.DatasourcePoolRegistry;
import org.aibi.datasource.session.ReadOnlySession;
import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.Projection;
import org.aibi.query.result.DataType;
import org.aibi.query.sql.render.RenderedSql;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

/** What the executor decides before and around the database; the database side is in {@code QueryPipelineIT}. */
class QueryExecutorTest {

    static final DatasourceHandle HANDLE = new DatasourceHandle(3, DatabaseKind.POSTGRESQL, ZoneId.of("UTC"),
            new ConnectionIdentity("db.example", 5432, "sample", "bi_reader"));
    static final List<Projection.Output> ONE_COLUMN =
            new Projection.Detail(List.of(ColumnRef.of("region", DataType.STRING))).outputs();
    static final Duration TIMEOUT = Duration.ofSeconds(5);

    DatasourcePoolRegistry pools = mock(DatasourcePoolRegistry.class);
    QueryExecutor executor = new QueryExecutor(pools, new BasicResultMapper());

    @Test
    void placeholdersMustMatchParametersBeforeAConnectionIsBorrowed() {
        RenderedSql tooFewParams = new RenderedSql("SELECT \"region\" FROM t WHERE a = ? AND b = ?", List.of("x"));
        RenderedSql tooManyParams = new RenderedSql("SELECT \"region?\" FROM t", List.of("x"));

        assertThatThrownBy(() -> executor.execute(HANDLE, tooFewParams, ONE_COLUMN, 10, TIMEOUT))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("2 placeholders but 1 parameters");
        assertThatThrownBy(() -> executor.execute(HANDLE, tooManyParams, ONE_COLUMN, 10, TIMEOUT))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("0 placeholders but 1 parameters");
        verifyNoInteractions(pools);
    }

    @Test
    void anOutOfRangeLimitIsRejectedBeforeBorrowing() {
        RenderedSql sql = new RenderedSql("SELECT \"region\" FROM t", List.of());

        assertThatThrownBy(() -> executor.execute(HANDLE, sql, ONE_COLUMN, -1, TIMEOUT))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> executor.execute(HANDLE, sql, ONE_COLUMN, Integer.MAX_VALUE, TIMEOUT))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(pools);
    }

    @Test
    void noFreeConnectionIsQueryBusy() throws SQLException {
        when(pools.borrow(3)).thenThrow(new SQLTransientConnectionException("ds-3 - Connection is not available"));

        assertThatThrownBy(() -> executor.execute(HANDLE, new RenderedSql("SELECT 1", List.of()), ONE_COLUMN, 1, TIMEOUT))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.QUERY_BUSY));
    }

    @Test
    void otherDatabaseErrorsAreQueryFailedWithoutTheDriverMessage() throws SQLException {
        when(pools.borrow(3)).thenThrow(new SQLException("value 'secret-42' at db.example:5432", "XX000"));

        assertThatThrownBy(() -> executor.execute(HANDLE, new RenderedSql("SELECT 1", List.of()), ONE_COLUMN, 1, TIMEOUT))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.QUERY_FAILED);
                    assertThat(e.getMessage()).isEqualTo(ErrorCode.QUERY_FAILED.defaultMessage());
                    assertThat(e.details()).isNull();
                });
    }

    // ---- the statement itself (PR #111 review: mutants that skipped these went unnoticed) ---------

    /** A pooled connection whose statements are mocks; the query's statement is {@link #query}. */
    static final class FakeConnection {
        final Connection connection = mock(Connection.class);
        final Statement settings = mock(Statement.class);
        final PreparedStatement timeZone = mock(PreparedStatement.class);
        final PreparedStatement query = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);

        FakeConnection(String sql, int rowsInDatabase) throws SQLException {
            when(connection.getAutoCommit()).thenReturn(false);
            when(connection.createStatement()).thenReturn(settings);
            when(connection.prepareStatement(anyString())).thenAnswer(
                    call -> call.getArgument(0).equals(sql) ? query : timeZone);
            when(query.executeQuery()).thenReturn(rs);
            ResultSetMetaData meta = mock(ResultSetMetaData.class);
            when(meta.getColumnCount()).thenReturn(1);
            when(rs.getMetaData()).thenReturn(meta);
            int[] read = {0};
            when(rs.next()).thenAnswer(call -> read[0]++ < rowsInDatabase);
        }
    }

    @Test
    void theStatementIsPreparedByTheReadOnlySessionWithMaxRowsOneOverTheLimit() throws SQLException {
        RenderedSql sql = new RenderedSql("SELECT \"region\" FROM \"sample\".\"regions\" WHERE \"region\" <> ?",
                List.of("x"));
        FakeConnection fake = new FakeConnection(sql.sql(), 5);
        when(pools.borrow(3)).thenReturn(fake.connection);
        ResultMapper mapper = mock(ResultMapper.class);
        when(mapper.read(any(), anyInt(), any(), any())).thenReturn("华东");
        QueryExecutor withFakeRows = new QueryExecutor(pools, mapper);

        ExecutionResult result = withFakeRows.execute(HANDLE, sql, ONE_COLUMN, 2, TIMEOUT);

        assertThat(result.rows()).hasSize(2);
        assertThat(result.truncated()).isTrue();
        // ReadOnlySession.prepare: client-side timeout (server-side + 2 s) and fetch size (ADR-006 §3 step 3).
        verify(fake.query).setQueryTimeout(7);
        verify(fake.query).setFetchSize(ReadOnlySession.FETCH_SIZE);
        InOrder inOrder = inOrder(fake.settings, fake.query, fake.connection);
        inOrder.verify(fake.settings).execute("SET TRANSACTION READ ONLY");
        inOrder.verify(fake.query).setMaxRows(3);
        inOrder.verify(fake.query).setObject(1, "x");
        inOrder.verify(fake.query).executeQuery();
        inOrder.verify(fake.connection).rollback();
        verify(fake.query).close();
    }

    @Test
    void maxRowsIsOneEvenForALimitOfZero() throws SQLException {
        RenderedSql sql = new RenderedSql("SELECT \"region\" FROM \"sample\".\"regions\"", List.of());
        FakeConnection fake = new FakeConnection(sql.sql(), 1);
        when(pools.borrow(3)).thenReturn(fake.connection);

        ExecutionResult result = executor.execute(HANDLE, sql, ONE_COLUMN, 0, TIMEOUT);

        assertThat(result.rows()).isEmpty();
        assertThat(result.truncated()).isTrue();
        verify(fake.query).setMaxRows(1);
        verify(fake.query).setQueryTimeout(7);
        verify(fake.query).setFetchSize(ReadOnlySession.FETCH_SIZE);
    }

    @Test
    void notFoundFromThePoolPassesThrough() throws SQLException {
        ApiException notFound = new ApiException(ErrorCode.NOT_FOUND);
        when(pools.borrow(3)).thenThrow(notFound);

        assertThatThrownBy(() -> executor.execute(HANDLE, new RenderedSql("SELECT 1", List.of()), ONE_COLUMN, 1, TIMEOUT))
                .isSameAs(notFound);
    }
}
