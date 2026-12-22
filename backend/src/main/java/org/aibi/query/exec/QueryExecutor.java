package org.aibi.query.exec;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.aibi.common.error.ApiException;
import org.aibi.common.security.Role;
import org.aibi.datasource.api.DatasourceHandle;
import org.aibi.datasource.pool.DatasourcePoolRegistry;
import org.aibi.datasource.session.ReadOnlySession;
import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.Projection;
import org.aibi.query.ir.Source;
import org.aibi.query.result.ColumnKind;
import org.aibi.query.result.InferredColumn;
import org.aibi.query.sql.render.RenderedSql;
import org.springframework.stereotype.Component;

/**
 * Runs generated SQL on a datasource (架构 §2.6.2 step 5): a pooled connection, the read-only transaction with
 * statement timeout and session time zone of {@link ReadOnlySession} (ADR-006 §3), {@code setMaxRows(limit + 1)}
 * to tell whether the result was truncated (US-25), values bound as parameters only.
 *
 * <p>The only place in the query module that borrows a connection (ArchUnit, 架构 §2.4 rule 2).
 */
@Component
public class QueryExecutor {

    private final DatasourcePoolRegistry pools;
    private final ResultMapper mapper;

    public QueryExecutor(DatasourcePoolRegistry pools, ResultMapper mapper) {
        this.pools = pools;
        this.mapper = mapper;
    }

    /**
     * @param columns what each result column holds, in order; the statement must return exactly these
     * @param limit   rows to return; one more is fetched to set {@code truncated}
     * @param timeout statement timeout from configuration ({@code BI_QUERY_TIMEOUT_SECONDS}), never from the user
     * @param role    who runs the query: a VIEWER never sees the database's error text (架构 §2.6.3)
     * @param source  what the query reads, after the policy: an EDITOR sees the error text only for a
     *                {@link Source.Table} (架构 §2.6.3, #355)
     * @throws IllegalStateException when the SQL's placeholders do not match its parameters (checked before a
     *                               connection is borrowed) or the statement returns other columns: a bug, 500
     * @throws ApiException          {@code QUERY_BUSY}, {@code QUERY_TIMEOUT}, {@code DATASOURCE_UNAVAILABLE} or
     *                               {@code QUERY_FAILED} by the dialect's {@code mapError}, with message and
     *                               details as {@link ExecutionErrors} describes. {@code NOT_FOUND} and
     *                               {@code CREDENTIAL_DECRYPT_FAILED} come from the pool unchanged
     */
    public ExecutionResult execute(DatasourceHandle datasource, RenderedSql sql, List<Projection.Output> columns,
            int limit, Duration timeout, Role role, Source source) {
        Objects.requireNonNull(timeout, "timeout");
        Objects.requireNonNull(role, "role");
        int placeholders = RenderedSql.placeholderCount(sql.sql());
        if (placeholders != sql.params().size()) {
            throw new IllegalStateException(
                    "generated SQL has " + placeholders + " placeholders but " + sql.params().size() + " parameters");
        }
        if (limit < 0 || limit == Integer.MAX_VALUE) {
            throw new IllegalArgumentException("limit out of range: " + limit);
        }
        try (Connection connection = pools.borrow(datasource.id())) {
            return ReadOnlySession.withReadOnly(connection, datasource.kind(), timeout, datasource.timezone(),
                    c -> run(c, datasource, sql, columns, limit, timeout));
        } catch (SQLException e) {
            throw ExecutionErrors.of(e, datasource, source, role, timeout, null);
        }
    }

    /**
     * Executes a dynamic-schema query ({@code SELECT * FROM (<validatedSql>) AS t LIMIT ...}) for SQL dry-run and
     * SQL field inference (架构 §2.6.1, PRD US-33): infers column names and system types from
     * {@code ResultSetMetaData}, then reads up to {@code limit} rows using {@link ResultMapper}.
     */
    public DynamicExecutionResult executeDynamic(DatasourceHandle datasource, RenderedSql sql, int limit,
            Duration timeout, Role role, Source source, SqlLocationContext location) {
        Objects.requireNonNull(timeout, "timeout");
        Objects.requireNonNull(role, "role");
        int placeholders = RenderedSql.placeholderCount(sql.sql());
        if (placeholders != sql.params().size()) {
            throw new IllegalStateException(
                    "generated SQL has " + placeholders + " placeholders but " + sql.params().size() + " parameters");
        }
        if (limit < 0 || limit == Integer.MAX_VALUE) {
            throw new IllegalArgumentException("limit out of range: " + limit);
        }
        try (Connection connection = pools.borrow(datasource.id())) {
            return ReadOnlySession.withReadOnly(connection, datasource.kind(), timeout, datasource.timezone(),
                    c -> runDynamic(c, datasource, sql, limit, timeout));
        } catch (SQLException e) {
            throw ExecutionErrors.of(e, datasource, source, role, timeout, location);
        }
    }

    private ExecutionResult run(Connection connection, DatasourceHandle datasource, RenderedSql sql,
            List<Projection.Output> columns, int limit, Duration timeout) throws SQLException {
        try (PreparedStatement statement = ReadOnlySession.prepare(connection, sql.sql(), timeout)) {
            statement.setMaxRows(limit + 1);
            List<Object> params = sql.params();
            for (int i = 0; i < params.size(); i++) {
                statement.setObject(i + 1, params.get(i));
            }
            try (ResultSet rs = statement.executeQuery()) {
                int count = rs.getMetaData().getColumnCount();
                if (count != columns.size()) {
                    throw new IllegalStateException("statement returned " + count + " columns, expected " + columns.size());
                }
                List<List<Object>> rows = new ArrayList<>();
                while (rows.size() < limit && rs.next()) {
                    List<Object> row = new ArrayList<>(count);
                    for (int i = 0; i < count; i++) {
                        row.add(mapper.read(rs, i + 1, columns.get(i), datasource.kind(), datasource.timezone()));
                    }
                    rows.add(row);
                }
                return new ExecutionResult(rows, rs.next());
            }
        }
    }

    private DynamicExecutionResult runDynamic(Connection connection, DatasourceHandle datasource, RenderedSql sql,
            int limit, Duration timeout) throws SQLException {
        try (PreparedStatement statement = ReadOnlySession.prepare(connection, sql.sql(), timeout)) {
            statement.setMaxRows(limit + 1);
            List<Object> params = sql.params();
            for (int i = 0; i < params.size(); i++) {
                statement.setObject(i + 1, params.get(i));
            }
            try (ResultSet rs = statement.executeQuery()) {
                List<InferredColumn> inferred = ResultSetTypeMapper.inferColumns(rs.getMetaData(), datasource.kind());
                if (limit == 0) {
                    return new DynamicExecutionResult(inferred, List.of(), false);
                }
                List<Projection.Output> outputs = new ArrayList<>(inferred.size());
                for (int i = 0; i < inferred.size(); i++) {
                    InferredColumn col = inferred.get(i);
                    String safeName = col.columnName().isEmpty() ? "c" + i : col.columnName();
                    outputs.add(new Projection.Output("c" + i, ColumnKind.COLUMN,
                            new ColumnRef(safeName, col.dataType(), col.tzAware()),
                            col.dataType(), col.tzAware(), null, null));
                }
                List<List<Object>> rows = new ArrayList<>();
                while (rows.size() < limit && rs.next()) {
                    List<Object> row = new ArrayList<>(inferred.size());
                    for (int i = 0; i < inferred.size(); i++) {
                        row.add(mapper.read(rs, i + 1, outputs.get(i), datasource.kind(), datasource.timezone()));
                    }
                    rows.add(row);
                }
                return new DynamicExecutionResult(inferred, rows, rs.next());
            }
        }
    }
}
