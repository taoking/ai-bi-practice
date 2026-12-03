package org.aibi.query.exec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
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
import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.Projection;
import org.aibi.query.result.DataType;
import org.aibi.query.sql.render.RenderedSql;
import org.junit.jupiter.api.Test;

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

    @Test
    void notFoundFromThePoolPassesThrough() throws SQLException {
        ApiException notFound = new ApiException(ErrorCode.NOT_FOUND);
        when(pools.borrow(3)).thenThrow(notFound);

        assertThatThrownBy(() -> executor.execute(HANDLE, new RenderedSql("SELECT 1", List.of()), ONE_COLUMN, 1, TIMEOUT))
                .isSameAs(notFound);
    }
}
