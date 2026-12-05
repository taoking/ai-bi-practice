package org.aibi.query;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.datasource.api.DatasourceCatalog;
import org.aibi.datasource.api.DatasourceHandle;
import org.aibi.datasource.api.SourceMetadata;
import org.aibi.query.exec.ExecutionResult;
import org.aibi.query.exec.QueryExecutor;
import org.aibi.query.exec.QueryFailedDetails;
import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.Condition;
import org.aibi.query.ir.Projection;
import org.aibi.query.ir.QueryIr;
import org.aibi.query.ir.Source;
import org.aibi.query.policy.QueryPolicy;
import org.aibi.query.request.DatasetPreviewQuery;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.request.QueryRequest;
import org.aibi.query.request.RowLimits;
import org.aibi.query.request.TablePreviewQuery;
import org.aibi.query.result.QueryResult;
import org.aibi.query.result.ResultColumn;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.query.sql.SqlGenerator;
import org.aibi.query.sql.render.RenderedSql;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The single entry to user data (ADR-002 rule 2, 架构 §2.6.1). Every data endpoint calls it; nothing else
 * borrows a datasource connection.
 *
 * <p>{@link #run(QueryRequest, QueryContext)} is the public entry: it builds the IR from the request (架构 §2.6.2 steps
 * 1-2) and hands it to the package-private {@link #run(QueryIr, QueryContext)}, which does policy (3) → SQL
 * generation (4) → execution in the read-only session (5) → result mapping (6) → the {@code query.executed} log
 * line (7). The IR stays internal (ADR-002 rule 1). Requests so far: table preview (#140) and dataset preview (#141);
 * the chart and field value requests join with their endpoints.
 */
@Service
public class QueryService {

    private static final Logger log = LoggerFactory.getLogger(QueryService.class);

    static final String TABLE_NOT_SYNCED_MESSAGE = "表不在元数据里，请先同步元数据";
    static final String RESYNC_MESSAGE = "表 %s.%s 在数据源里已不存在或结构已变化，请重新同步元数据";
    /** Undefined table / column: PG SQLSTATE 42P01 / 42703, MySQL error 1146 / 1054. */
    private static final Set<String> MISSING_OBJECT_CODES = Set.of("42P01", "42703", "1146", "1054");

    private final DatasourceCatalog datasources;
    private final QueryPolicy policy;
    private final SqlGenerator sqlGenerator;
    private final QueryExecutor executor;
    private final QueryProperties properties;
    private final SourceMetadata metadata;
    private final DatasetLookup datasets;

    QueryService(DatasourceCatalog datasources, QueryPolicy policy, SqlGenerator sqlGenerator, QueryExecutor executor,
            QueryProperties properties, SourceMetadata metadata, DatasetLookup datasets) {
        this.datasources = datasources;
        this.policy = policy;
        this.sqlGenerator = sqlGenerator;
        this.executor = executor;
        this.properties = properties;
        this.metadata = metadata;
        this.datasets = datasets;
    }

    /**
     * Runs a data endpoint's request (架构 §2.6.1, §2.6.2).
     *
     * @param ctx its {@code entry} must be the request's
     * @throws ApiException             404 {@code NOT_FOUND} ({@code DATASOURCE}, {@code TABLE} or {@code DATASET}),
     *                                  and the errors of the IR run
     * @throws IllegalArgumentException when {@code ctx} names another entry than the request
     */
    public QueryResult run(QueryRequest request, QueryContext ctx) {
        if (request.entry() != ctx.entry()) {
            throw new IllegalArgumentException("request of " + request.entry() + " run as " + ctx.entry());
        }
        return switch (request) {
            case TablePreviewQuery preview -> previewTable(preview, ctx);
            case DatasetPreviewQuery preview -> previewDataset(preview, ctx);
        };
    }

    /**
     * Table preview (PRD US-17, openapi {@code previewSourceTable}): every synced column, no sort (database order,
     * so {@code UNKNOWN} columns do not matter, #19), {@link RowLimits#PREVIEW} rows capped by
     * {@code BI_QUERY_MAX_ROWS}. Schema, table and column names in the SQL are the stored metadata's. A table gone
     * from the database since the sync fails with 502 {@code QUERY_FAILED} and {@value #RESYNC_MESSAGE}.
     */
    private QueryResult previewTable(TablePreviewQuery request, QueryContext ctx) {
        DatasourceHandle datasource = datasources.find(request.datasourceId())
                .orElseThrow(QueryService::datasourceNotFound);
        SourceMetadata.Table table = metadata.findTable(request.datasourceId(), request.schema(), request.table())
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, TABLE_NOT_SYNCED_MESSAGE,
                        new NotFoundDetails(NotFoundDetails.ResourceType.TABLE)));
        int limit = RowLimits.capped(RowLimits.defaultFor(QueryEntry.TABLE_PREVIEW), properties.maxRows());
        if (table.columns().isEmpty()) {
            // PG allows a table without columns; there is nothing to select. A deliberate exception to "every exit
            // passes QueryPolicy exactly once and logs query.executed" (架构 §2.6.2, US-20): no IR, no SQL, no
            // connection. The v1 policy changes nothing; once a policy can deny a table, ask it here first (#150).
            return new QueryResult(List.of(), List.of(), false, limit);
        }
        List<ColumnRef> columns = table.columns().stream()
                .map(c -> new ColumnRef(c.name(), c.dataType(), c.tzAware())).toList();
        QueryIr ir = new QueryIr(request.datasourceId(), new Source.Table(table.schema(), table.name()),
                new Projection.Detail(columns), Condition.none(), List.of(), limit);
        try {
            return run(ir, ctx, () -> datasource, QueryService::columns);
        } catch (ApiException e) {
            throw resyncHint(e, table.schema(), table.name());
        }
    }

    /**
     * Dataset preview (PRD US-32, openapi {@code previewDataset}): visible fields only, labelled with their display
     * names and {@code fieldId}, unsorted (database order, #19), {@link RowLimits#PREVIEW} rows capped by
     * {@code BI_QUERY_MAX_ROWS}. When every field is hidden (or the table has no columns), returns an empty result
     * without hitting the database (same deliberate exception as {@link #previewTable}, #150).
     */
    private QueryResult previewDataset(DatasetPreviewQuery request, QueryContext ctx) {
        DatasetLookup.Dataset dataset = datasets.find(request.datasetId())
                .orElseThrow(QueryService::datasetNotFound);
        if (dataset.kind() != DatasetKind.TABLE) {
            throw new UnsupportedOperationException("SQL datasets arrive in Sprint 4");
        }
        int limit = RowLimits.capped(RowLimits.defaultFor(QueryEntry.DATASET_PREVIEW), properties.maxRows());
        List<DatasetLookup.Field> visible = dataset.fields().stream().filter(f -> !f.hidden()).toList();
        if (visible.isEmpty()) {
            return new QueryResult(List.of(), List.of(), false, limit);
        }
        List<ColumnRef> columns = visible.stream()
                .map(f -> new ColumnRef(f.columnName(), f.dataType(), f.tzAware())).toList();
        QueryIr ir = new QueryIr(dataset.datasourceId(), new Source.Table(dataset.schema(), dataset.table()),
                new Projection.Detail(columns), Condition.none(), List.of(), limit);
        try {
            return run(ir, ctx,
                    () -> datasources.find(dataset.datasourceId()).orElseThrow(QueryService::datasourceNotFound),
                    outputs -> datasetColumns(outputs, visible));
        } catch (ApiException e) {
            throw resyncHint(e, dataset.schema(), dataset.table());
        }
    }

    /**
     * A table or column of the synced metadata that the database no longer has (PG {@code 42P01} / {@code 42703},
     * MySQL {@code 1146} / {@code 1054}) means the metadata is stale: the message says to sync again (PRD US-17),
     * keeping {@code details.dbCode}. Other errors pass unchanged.
     */
    private static ApiException resyncHint(ApiException e, String schema, String table) {
        if (e.code() == ErrorCode.QUERY_FAILED && e.details() instanceof QueryFailedDetails details
                && MISSING_OBJECT_CODES.contains(details.dbCode())) {
            return new ApiException(ErrorCode.QUERY_FAILED, RESYNC_MESSAGE.formatted(schema, table), details, Map.of(),
                    e.getCause());
        }
        return e;
    }

    private static ApiException datasourceNotFound() {
        return new ApiException(ErrorCode.NOT_FOUND, null, new NotFoundDetails(NotFoundDetails.ResourceType.DATASOURCE));
    }

    private static ApiException datasetNotFound() {
        return new ApiException(ErrorCode.NOT_FOUND, null, new NotFoundDetails(NotFoundDetails.ResourceType.DATASET));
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
        return run(ir, ctx, () -> datasources.find(ir.datasourceId()).orElseThrow(QueryService::datasourceNotFound),
                QueryService::columns);
    }

    /**
     * @param lookup       the IR's datasource, asked for after the policy (step 3); a request that has already looked
     *                     it up (table preview) passes it on instead of reading it again
     * @param columnMapper turns the IR outputs into {@link ResultColumn}s (with field IDs and display names when the
     *                     query is on a dataset)
     */
    private QueryResult run(QueryIr ir, QueryContext ctx, Supplier<DatasourceHandle> lookup,
            Function<List<Projection.Output>, List<ResultColumn>> columnMapper) {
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
        // The policy cannot change the datasource (checked above), so the IR's datasource is the policed one's.
        DatasourceHandle datasource = lookup.get();
        RenderedSql sql = null;
        try {
            sql = sqlGenerator.generate(policed, datasource.kind());
            List<Projection.Output> outputs = policed.projection().outputs();
            ExecutionResult rows = executor.execute(datasource, sql, outputs, policed.limit(), properties.timeout(),
                    ctx.role());
            QueryResult result = new QueryResult(columnMapper.apply(outputs), rows.rows(), rows.truncated(),
                    policed.limit());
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

    /** Column descriptions of a dataset preview: each output paired with its dataset field's ID and display name. */
    private static List<ResultColumn> datasetColumns(List<Projection.Output> outputs,
            List<DatasetLookup.Field> fields) {
        if (outputs.size() != fields.size()) {
            throw new IllegalStateException(
                    "projection outputs (" + outputs.size() + ") != dataset fields (" + fields.size() + ")");
        }
        List<ResultColumn> result = new ArrayList<>(outputs.size());
        for (int i = 0; i < outputs.size(); i++) {
            Projection.Output o = outputs.get(i);
            DatasetLookup.Field f = fields.get(i);
            result.add(new ResultColumn(o.key(), o.kind(), f.id(), f.displayName(), o.type(), o.aggregation(),
                    o.timeGrain()));
        }
        return result;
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
