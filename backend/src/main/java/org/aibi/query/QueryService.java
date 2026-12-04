package org.aibi.query;

import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.datasource.api.DatasourceCatalog;
import org.aibi.datasource.api.DatasourceHandle;
import org.aibi.query.exec.ExecutionResult;
import org.aibi.query.exec.QueryExecutor;
import org.aibi.query.ir.Projection;
import org.aibi.query.ir.QueryIr;
import org.aibi.query.policy.QueryPolicy;
import org.aibi.query.request.QueryContext;
import org.aibi.query.result.QueryResult;
import org.aibi.query.result.ResultColumn;
import org.aibi.query.sql.SqlGenerator;
import org.aibi.query.sql.render.RenderedSql;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The single entry to user data (ADR-002 rule 2, 架构 §2.6.1). Every data endpoint calls it; nothing else
 * borrows a datasource connection.
 *
 * <p>Sprint 2 builds the second half of the fixed steps of 架构 §2.6.2, from the IR on: policy (3) → SQL
 * generation (4) → execution in the read-only session (5) → result mapping (6) → the {@code query.executed} log
 * line (7). The public methods taking a request ({@code run(QueryRequest, QueryContext)}, {@code validateSpec},
 * {@code inferSqlColumns}) arrive with the spec parsing and the endpoints in Sprint 3. Until then the pipeline is
 * reachable only through {@link #run(QueryIr, QueryContext)}, which is package-private: the IR stays internal
 * (ADR-002 rule 1) and there is no HTTP endpoint for it.
 */
@Service
public class QueryService {

    private static final Logger log = LoggerFactory.getLogger(QueryService.class);

    private final DatasourceCatalog datasources;
    private final QueryPolicy policy;
    private final SqlGenerator sqlGenerator;
    private final QueryExecutor executor;
    private final QueryProperties properties;

    QueryService(DatasourceCatalog datasources, QueryPolicy policy, SqlGenerator sqlGenerator, QueryExecutor executor,
            QueryProperties properties) {
        this.datasources = datasources;
        this.policy = policy;
        this.sqlGenerator = sqlGenerator;
        this.executor = executor;
        this.properties = properties;
    }

    /**
     * Runs an IR: steps 3 to 7 of 架构 §2.6.2. Every call passes {@link QueryPolicy#apply} exactly once.
     *
     * @throws ApiException          404 {@code NOT_FOUND} for an unknown datasource, and the execution errors of
     *                               {@link QueryExecutor#execute}
     * @throws IllegalStateException when the policy returns no IR or another datasource, or the limit is above
     *                               {@code BI_QUERY_MAX_ROWS} (the request layer checks it first): a bug, 500
     */
    QueryResult run(QueryIr ir, QueryContext ctx) {
        long started = System.nanoTime();
        QueryIr policed = policy.apply(ir, ctx);
        if (policed == null) {
            throw new IllegalStateException("QueryPolicy returned no IR");
        }
        if (policed.datasourceId() != ir.datasourceId()) {
            throw new IllegalStateException("QueryPolicy must not change the datasource");
        }
        // US-25: requests above BI_QUERY_MAX_ROWS are rejected (R11) and defaults capped before an IR is built.
        if (policed.limit() > properties.maxRows()) {
            throw new IllegalStateException(
                    "limit " + policed.limit() + " above BI_QUERY_MAX_ROWS " + properties.maxRows());
        }
        DatasourceHandle datasource = datasources.find(policed.datasourceId()).orElseThrow(() -> new ApiException(
                ErrorCode.NOT_FOUND, null, new NotFoundDetails(NotFoundDetails.ResourceType.DATASOURCE)));
        RenderedSql sql = null;
        try {
            sql = sqlGenerator.generate(policed, datasource.kind());
            List<Projection.Output> outputs = policed.projection().outputs();
            ExecutionResult rows = executor.execute(datasource, sql, outputs, policed.limit(), properties.timeout(),
                    ctx.role());
            QueryResult result = new QueryResult(columns(outputs), rows.rows(), rows.truncated(), policed.limit());
            // PRD §2.9: SQL text and the number of parameters, never their values.
            log.info("query.executed entry={} datasourceId={} durationMs={} rowCount={} truncated={} paramCount={} sql={}",
                    ctx.entry(), datasource.id(), elapsedMillis(started), result.rowCount(), result.truncated(),
                    sql.params().size(), sql.sql());
            return result;
        } catch (RuntimeException e) {
            log.warn("query.failed entry={} datasourceId={} durationMs={} error={} sqlState={} paramCount={} sql={}",
                    ctx.entry(), datasource.id(), elapsedMillis(started), errorName(e), sqlState(e),
                    sql == null ? 0 : sql.params().size(), sql == null ? "" : sql.sql());
            throw e;
        }
    }

    /** Column descriptions of an IR-built query: no dataset field, the column name as label. */
    private static List<ResultColumn> columns(List<Projection.Output> outputs) {
        return outputs.stream().map(o -> new ResultColumn(o.key(), o.kind(), null, o.column().name(), o.type(),
                o.aggregation(), o.timeGrain())).toList();
    }

    private static long elapsedMillis(long started) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    }

    private static String errorName(RuntimeException e) {
        return e instanceof ApiException api ? api.code().name() : e.getClass().getSimpleName();
    }

    /** SQLSTATE of the database error, if any; the message is left out because it may hold values. */
    private static String sqlState(Throwable e) {
        for (Throwable t = e; t != null && t.getCause() != t; t = t.getCause()) {
            if (t instanceof SQLException sql && sql.getSQLState() != null) {
                return sql.getSQLState();
            }
        }
        return "";
    }
}
