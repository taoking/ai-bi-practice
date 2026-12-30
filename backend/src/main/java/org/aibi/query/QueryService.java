package org.aibi.query;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongConsumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.aibi.common.audit.SqlFingerprint;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.CauseChain;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.aibi.common.type.DataType;
import org.aibi.datasource.api.DatasourceAccess;
import org.aibi.datasource.api.DatasourceCatalog;
import org.aibi.datasource.api.DatasourceHandle;
import org.aibi.datasource.api.SourceMetadata;
import org.aibi.query.exec.DynamicExecutionResult;
import org.aibi.query.exec.ExecutionResult;
import org.aibi.query.exec.PivotRows;
import org.aibi.query.exec.PivotStatement;
import org.aibi.query.exec.QueryExecutor;
import org.aibi.query.exec.QueryFailedDetails;
import org.aibi.query.exec.ReportSource;
import org.aibi.query.exec.ReportStatement;
import org.aibi.query.exec.SqlLocationContext;
import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.Condition;
import org.aibi.query.ir.KeyAlignment;
import org.aibi.query.ir.PivotLevel;
import org.aibi.query.ir.PivotLevels;
import org.aibi.query.ir.Projection;
import org.aibi.query.ir.QueryIr;
import org.aibi.query.ir.ReportFilters;
import org.aibi.query.ir.ReportLevel;
import org.aibi.query.ir.ReportLevels;
import org.aibi.query.ir.SortKey;
import org.aibi.query.ir.Source;
import org.aibi.query.ir.SpecToIr;
import org.aibi.query.policy.QueryPolicy;
import org.aibi.query.request.ChartQuery;
import org.aibi.query.request.DatasetPreviewQuery;
import org.aibi.query.request.ExtraFilter;
import org.aibi.query.request.FieldValuesQuery;
import org.aibi.query.request.FilterProblem;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.request.QueryRequest;
import org.aibi.query.request.ReportQuery;
import org.aibi.query.request.ReportSourcesQuery;
import org.aibi.query.request.ReportSqlQuery;
import org.aibi.query.request.ReportTimeBudget;
import org.aibi.query.request.RowLimits;
import org.aibi.query.request.SqlDryRunQuery;
import org.aibi.query.request.SqlFieldInferenceQuery;
import org.aibi.query.request.TablePreviewQuery;
import org.aibi.query.result.ColumnKind;
import org.aibi.query.result.FieldValues;
import org.aibi.query.result.GeneratedReportSql;
import org.aibi.query.result.GeneratedSql;
import org.aibi.query.result.GeneratedSqlParam;
import org.aibi.query.result.GeneratedSqlStatement;
import org.aibi.query.result.InferredColumn;
import org.aibi.query.result.InferredSql;
import org.aibi.query.result.QueryResult;
import org.aibi.query.result.ReportRows;
import org.aibi.query.result.ResultColumn;
import org.aibi.query.spec.ChartSpec;
import org.aibi.query.spec.ChartSpecParser;
import org.aibi.query.spec.ChartType;
import org.aibi.query.spec.ResolvedSpec;
import org.aibi.query.spec.SortDirection;
import org.aibi.query.spec.SpecValidator;
import org.aibi.query.spec.TableMode;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.query.sql.SqlGenerator;
import org.aibi.query.sql.dialect.Dialect;
import org.aibi.query.sql.render.RenderedSql;
import org.aibi.query.sqlguard.SqlGuard;
import org.aibi.query.sqlguard.ValidatedSql;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import tools.jackson.databind.JsonNode;

/**
 * The single entry to user data (ADR-002 rule 2, 架构 §2.6.1). Every data endpoint calls it; nothing else
 * borrows a datasource connection.
 *
 * <p>{@link #run(QueryRequest, QueryContext)} is the public entry: it builds the IR from the request (架构 §2.6.2 steps
 * 1-2) and hands it to the package-private {@link #run(QueryIr, QueryContext)}, which does policy (3) → SQL
 * generation (4) → execution in the read-only session (5) → result mapping (6) → the {@code query.executed} log
 * line (7). The IR stays internal (ADR-002 rule 1). {@link #generateSql} shares steps 1 to 4 and stops there. A pivot
 * table takes several statements in steps 3 to 7 (架构 §2.6.5), and so does a report, which has a request and a result of
 * its own ({@link #runReport(ReportQuery, QueryContext)}, 架构 §2.6.7); {@link #generateReportSql} is to it what
 * {@link #generateSql} is to a chart (架构 §2.6.8).
 *
 * <p>The public methods also decide whether the right to use the datasource is needed ({@link AccessRule}, 架构
 * §2.14.3). It is looked up once per request, by {@link #findDatasource} or {@link #findDataset}, as soon as the
 * datasource is known and before anything that would tell about its content. Both need the rule and return an
 * {@link Accessed}, which everything after them asks for ({@link #datasourceOf}, for one) and which takes the role for
 * error texts to the executor. Do not read {@code datasets} or {@code datasources} anywhere else.
 */
@Service
public class QueryService {

    private static final Logger log = LoggerFactory.getLogger(QueryService.class);

    static final String TABLE_NOT_SYNCED_MESSAGE = "表不在元数据里，请先同步元数据";
    static final String RESYNC_MESSAGE = "表 %s 在数据源里已不存在或结构已变化，请重新同步元数据";
    static final String UNSUPPORTED_FIELD_VALUES_TYPE_MESSAGE = "不支持查询该字段的取值";
    static final String SQL_DATASET_SQL_FORBIDDEN_MESSAGE = "SQL 数据集的查询语句只有管理员能查看";
    static final String STORED_SQL_REJECTED_MESSAGE = "SQL 数据集的查询语句没有通过安全校验，请联系管理员处理";
    /** Undefined table / column: PG SQLSTATE 42P01 / 42703, MySQL error 1146 / 1054. */
    private static final Set<String> MISSING_OBJECT_CODES = Set.of("42P01", "42703", "1146", "1054");
    /** A type left out is 422 at {@code chartType} for saving, running and viewing the SQL alike (架构 §2.6.1). */
    private static final Set<ChartType> AVAILABLE_CHART_TYPES = EnumSet.allOf(ChartType.class);

    private final DatasourceCatalog datasources;
    private final DatasourceAccess access;
    private final QueryPolicy policy;
    private final SqlGenerator sqlGenerator;
    private final QueryExecutor executor;
    private final QueryProperties properties;
    private final SourceMetadata metadata;
    private final DatasetLookup datasets;
    private final SqlGuard sqlGuard;

    @Autowired
    QueryService(DatasourceCatalog datasources, DatasourceAccess access, QueryPolicy policy, SqlGenerator sqlGenerator,
            QueryExecutor executor, QueryProperties properties, SourceMetadata metadata, DatasetLookup datasets, SqlGuard sqlGuard) {
        this.datasources = datasources;
        this.access = access;
        this.policy = policy;
        this.sqlGenerator = sqlGenerator;
        this.executor = executor;
        this.properties = properties;
        this.metadata = metadata;
        this.datasets = datasets;
        this.sqlGuard = sqlGuard;
    }

    QueryService(DatasourceCatalog datasources, DatasourceAccess access, QueryPolicy policy, SqlGenerator sqlGenerator,
            QueryExecutor executor, QueryProperties properties, SourceMetadata metadata, DatasetLookup datasets) {
        this(datasources, access, policy, sqlGenerator, executor, properties, metadata, datasets, new SqlGuard());
    }

    /**
     * Parses and validates the chart spec that {@code user} is about to save (rules R1～R19, 架构 §2.6.1) without
     * executing it. Always needs the right to use the datasource (架构 §2.14.3).
     *
     * @throws ApiException 422 {@code CHART_SPEC_INVALID} with {@link org.aibi.query.spec.SpecError} details; between
     *                      R3 (the dataset exists) and R4 (its fields), 403 {@code DATASOURCE_NOT_GRANTED}
     */
    public ResolvedSpec validateSpec(JsonNode spec, CurrentUser user) {
        return resolveSpec(spec, AccessRule.GRANT_REQUIRED, user, null).value();
    }

    /**
     * Checks the filters of a report's source by the rules of a chart's (R4, R8～R10, R17, R18; 架构 §2.6.7 step 2), for
     * the {@code report} module to do so when it validates a template. Nothing is read or executed.
     *
     * @param fields every field of the source's dataset
     * @return empty when all of them are fine; else one problem about the list if it is too long, then at most one per
     *         filter, in the order of the filters
     */
    public static List<FilterProblem> checkFilters(Collection<DatasetLookup.Field> fields,
            List<ReportQuery.Filter> filters) {
        return ReportFilters.check(fields, filters);
    }

    // ---- the right to use the datasource (架构 §2.14.3) ---------------------------------------------

    /**
     * Something read under an {@link AccessRule}, or derived from it.
     *
     * @param errorRole the role that decides how much of a database error the user sees (架构 §2.6.3)
     */
    record Accessed<T>(T value, Role errorRole) {

        <R> Accessed<R> with(R derived) {
            return new Accessed<>(derived, errorRole);
        }
    }

    /**
     * Asks once whether the user may use the datasource.
     *
     * @param entry for the log; {@code null} when saving a chart
     * @return the role for error texts: the user's own, or VIEWER for an EDITOR without the right
     */
    private Role checkAccess(AccessRule rule, CurrentUser user, QueryEntry entry, long datasourceId) {
        return switch (rule) {
            case GRANT_REQUIRED -> {
                if (!access.canUse(user, datasourceId)) {
                    // Who: the userId of the MDC. No names (架构 §2.14.6).
                    log.info("datasource.access_denied datasourceId={} entry={}", datasourceId,
                            entry == null ? "-" : entry);
                    throw new ApiException(ErrorCode.DATASOURCE_NOT_GRANTED);
                }
                yield user.role();
            }
            case PUBLISHED -> user.role() == Role.EDITOR && !access.canUse(user, datasourceId)
                    ? Role.VIEWER : user.role();
        };
    }

    private static CurrentUser user(QueryContext ctx) {
        return new CurrentUser(ctx.userId(), ctx.role());
    }

    /** The datasource a request names itself: 404, then the right to use it. */
    private Accessed<DatasourceHandle> findDatasource(long id, AccessRule rule, QueryContext ctx) {
        DatasourceHandle datasource = datasources.find(id).orElseThrow(QueryService::datasourceNotFound);
        return new Accessed<>(datasource, checkAccess(rule, user(ctx), ctx.entry(), id));
    }

    /** A dataset, once the user may use its datasource; empty when it does not exist. */
    private Optional<Accessed<DatasetLookup.Dataset>> findDataset(long id, AccessRule rule, CurrentUser user,
            QueryEntry entry) {
        return datasets.find(id).map(dataset ->
                new Accessed<>(dataset, checkAccess(rule, user, entry, dataset.datasourceId())));
    }

    /** The datasource of a dataset, whose own check covers it. */
    private Accessed<DatasourceHandle> datasourceOf(Accessed<DatasetLookup.Dataset> dataset) {
        return dataset.with(datasources.find(dataset.value().datasourceId())
                .orElseThrow(QueryService::datasourceNotFound));
    }

    /**
     * Parses and validates a chart spec (R1～R19). The rule is applied inside the lookup of the dataset, so after R3 and
     * before R4: a refused user learns nothing about the dataset's fields.
     */
    Accessed<ResolvedSpec> resolveSpec(JsonNode spec, AccessRule rule, CurrentUser user, QueryEntry entry) {
        ChartSpec parsed = ChartSpecParser.parse(spec, AVAILABLE_CHART_TYPES);
        AtomicReference<Accessed<DatasetLookup.Dataset>> accessed = new AtomicReference<>();
        ResolvedSpec resolved = SpecValidator.validate(parsed, id -> {
            Optional<Accessed<DatasetLookup.Dataset>> dataset = findDataset(id, rule, user, entry);
            dataset.ifPresent(accessed::set);
            return dataset.map(Accessed::value);
        }, properties.maxRows());
        return accessed.get().with(resolved);
    }

    // ---- requests ----------------------------------------------------------------------------------

    /**
     * Runs a data endpoint's request (架构 §2.6.1, §2.6.2).
     *
     * @param ctx its {@code entry} must be the request's
     * @throws ApiException             404 {@code NOT_FOUND} ({@code DATASOURCE}, {@code TABLE} or {@code DATASET}),
     *                                  403 {@code DATASOURCE_NOT_GRANTED} ({@link AccessRule#toRun}), 422
     *                                  {@code CHART_SPEC_INVALID} / {@code SQL_PARSE_ERROR} /
     *                                  {@code SQL_NOT_ALLOWED}, and the errors of the IR run
     * @throws IllegalArgumentException when {@code ctx} names another entry than the request
     */
    public QueryResult run(QueryRequest request, QueryContext ctx) {
        if (request.entry() != ctx.entry()) {
            throw new IllegalArgumentException("request of " + request.entry() + " run as " + ctx.entry());
        }
        AccessRule rule = AccessRule.toRun(ctx.entry());
        return switch (request) {
            case TablePreviewQuery preview -> previewTable(preview, rule, ctx);
            case DatasetPreviewQuery preview -> previewDataset(preview, rule, ctx);
            case ChartQuery chart -> runChart(chart, rule, ctx);
            case FieldValuesQuery fieldValues -> runFieldValues(fieldValues, rule, ctx);
            case SqlDryRunQuery dryRun -> dryRunSql(dryRun, rule, ctx);
            case SqlFieldInferenceQuery inference -> runSqlFieldInference(inference, rule, ctx);
        };
    }

    /**
     * Enumerates distinct non-null values of a dataset field in ascending order (PRD US-35, 架构 §2.6.1), capped at
     * {@code BI_FIELD_VALUES_LIMIT} (and {@code BI_QUERY_MAX_ROWS}). Supports both {@code TABLE} and {@code SQL}
     * datasets and both {@code FIELD_VALUES} and {@code DASHBOARD_FILTER_VALUES} entries.
     *
     * @throws ApiException              404 {@code NOT_FOUND} ({@code DATASET}, {@code DATASET_FIELD} or
     *                                   {@code DATASOURCE}), 403 {@code DATASOURCE_NOT_GRANTED}
     *                                   ({@code FIELD_VALUES}), 422 {@code SQL_PARSE_ERROR} /
     *                                   {@code SQL_NOT_ALLOWED}, and execution errors
     * @throws ValidationFailedException 400 {@code VALIDATION_FAILED} ({@code fieldId}, {@code TYPE_MISMATCH}) when the
     *                                   field has {@code UNKNOWN} type
     * @throws IllegalArgumentException  when {@code ctx} names another entry than the request
     */
    public FieldValues listFieldValues(FieldValuesQuery request, QueryContext ctx) {
        if (request.entry() != ctx.entry()) {
            throw new IllegalArgumentException("request of " + request.entry() + " run as " + ctx.entry());
        }
        QueryResult result = runFieldValues(request, AccessRule.toRun(ctx.entry()), ctx);
        List<Object> values = new ArrayList<>(result.rows().size());
        for (List<Object> row : result.rows()) {
            Object value = row.getFirst();
            if (value != null) {
                values.add(value);
            }
        }
        return new FieldValues(values, result.truncated());
    }

    /**
     * Infers the column metadata of a SQL dataset query by validating it through {@link SqlGuard} and executing
     * {@code SELECT * FROM (<sql>) AS t LIMIT 0} through the standard pipeline (PRD US-33, 架构 §2.6.1).
     */
    public InferredSql inferSqlColumns(SqlFieldInferenceQuery request, QueryContext ctx) {
        if (request.entry() != ctx.entry()) {
            throw new IllegalArgumentException("request of " + request.entry() + " run as " + ctx.entry());
        }
        return inferSqlColumns(request, AccessRule.toRun(ctx.entry()), ctx);
    }

    private InferredSql inferSqlColumns(SqlFieldInferenceQuery request, AccessRule rule, QueryContext ctx) {
        Accessed<DatasourceHandle> accessed = findDatasource(request.datasourceId(), rule, ctx);
        DatasourceHandle datasource = accessed.value();
        ValidatedSql validated = sqlGuard.validate(request.sql(), datasource.kind());
        int limit = RowLimits.capped(RowLimits.defaultFor(QueryEntry.SQL_FIELD_INFERENCE), properties.maxRows());
        QueryIr ir = new QueryIr(datasource.id(), new Source.SqlDataset(validated), Projection.AllColumns.INSTANCE,
                Condition.none(), List.of(), limit);
        DynamicExecutionResult result = runDynamic(ir, ctx, null, () -> accessed, request.sql(), validated.sql());
        return new InferredSql(validated.sql(), datasource.kind(), result.columns());
    }

    /**
     * The SQL and bind values {@link #run(QueryRequest, QueryContext)} would execute for the same request, without
     * executing it (PRD US-94, 架构 §2.6.4): no datasource connection is borrowed. For a pivot table these are all its
     * statements, the finest level's first and the others in {@link GeneratedSql#additionalStatements()}; what only
     * shows when they run, such as too many columns, is not reported here.
     *
     * <p>Always needs the right to use the datasource, for a published chart too, although {@link #run} does not: the SQL
     * names the source's tables and columns (架构 §2.14.3).
     *
     * <p>Order matters: the dataset-kind check needs the resolved spec, so it follows the 422 of the spec, but it comes
     * before {@link SqlGuard}, so that a refused EDITOR learns nothing about the SQL (length, fingerprint, parse error).
     * Failures are not logged as {@code query.failed}.
     *
     * @throws ApiException             403 {@code FORBIDDEN} (VIEWER; EDITOR on anything but a single-table dataset), 422
     *                                  {@code CHART_SPEC_INVALID} / {@code SQL_PARSE_ERROR} / {@code SQL_NOT_ALLOWED},
     *                                  404 {@code NOT_FOUND} ({@code DATASOURCE}); 403 {@code DATASOURCE_NOT_GRANTED}
     *                                  where {@link #validateSpec(JsonNode, CurrentUser)} has it
     * @throws org.aibi.query.request.ExtraFilterException when an extra filter does not fit its field
     * @throws IllegalArgumentException when {@code ctx} names another entry than the request
     */
    public GeneratedSql generateSql(ChartQuery request, QueryContext ctx) {
        if (request.entry() != ctx.entry()) {
            throw new IllegalArgumentException("request of " + request.entry() + " run as " + ctx.entry());
        }
        if (ctx.role() != Role.ADMIN && ctx.role() != Role.EDITOR) {
            throw new ApiException(ErrorCode.FORBIDDEN);
        }
        Accessed<ResolvedSpec> accessed = resolveSpec(request.spec(), AccessRule.GRANT_REQUIRED, user(ctx), ctx.entry());
        ResolvedSpec resolved = accessed.value();
        DatasetLookup.Dataset dataset = resolved.dataset();
        if (!mayViewSql(ctx.role(), dataset.kind())) {
            throw new ApiException(ErrorCode.FORBIDDEN, SQL_DATASET_SQL_FORBIDDEN_MESSAGE);
        }
        ChartPlan plan = planChart(accessed, request.extraFilters(), ctx);
        if (resolved.spec() instanceof ChartSpec.Pivot) {
            return generatePivotSql(resolved, plan, ctx);
        }
        PolicedQuery query = applyPolicy(plan.ir(), ctx, plan.lookup());
        RenderedSql sql = render(query);
        DatasourceHandle datasource = query.datasource();
        GeneratedSql generated = new GeneratedSql(sql.sql(), generatedParams(sql), datasource.kind(),
                datasource.timezone().getId(), query.ir().limit(), SqlFingerprint.of(sql.sql()).sha256());
        logSqlViewed(ctx, datasource.id(), query.ir().source(), dataset.id(), sql, "");
        return generated;
    }

    /** {@link #generateSql} for a pivot table, once the caller may see its SQL: every statement {@link #runPivot} runs. */
    private GeneratedSql generatePivotSql(ResolvedSpec resolved, ChartPlan chart, QueryContext ctx) {
        PivotPlan plan = planPivot(resolved, chart, ctx);
        DatasourceHandle datasource = plan.datasource();
        List<PivotStatement> statements = plan.levels().stream().map(level -> generate(level, datasource)).toList();
        PivotStatement finest = statements.stream().filter(s -> s.level().finest()).findFirst().orElseThrow();
        List<GeneratedSqlStatement> additional = statements.stream().filter(s -> !s.level().finest())
                .map(s -> new GeneratedSqlStatement(s.level().rowDimensionCount(), s.level().bySeries(), s.sql().sql(),
                        generatedParams(s.sql()), s.level().ir().limit(), SqlFingerprint.of(s.sql().sql()).sha256()))
                .toList();
        QueryIr ir = finest.level().ir();
        GeneratedSql generated = new GeneratedSql(finest.sql().sql(), generatedParams(finest.sql()), datasource.kind(),
                datasource.timezone().getId(), ir.limit(), SqlFingerprint.of(finest.sql().sql()).sha256(), additional,
                null, null);
        logSqlViewed(ctx, datasource.id(), ir.source(), resolved.dataset().id(), finest.sql(),
                statementFields(statements));
        return generated;
    }

    private static List<GeneratedSqlParam> generatedParams(RenderedSql sql) {
        List<GeneratedSqlParam> params = new ArrayList<>(sql.params().size());
        for (Object value : sql.params()) {
            params.add(GeneratedSqlParam.of(params.size() + 1, value));
        }
        return params;
    }

    /** Denies by default (PRD US-94): only ADMIN, or EDITOR on what is known to be a single-table dataset. */
    private static boolean mayViewSql(Role role, DatasetKind kind) {
        return role == Role.ADMIN || (role == Role.EDITOR && kind == DatasetKind.TABLE);
    }

    /**
     * Chart preview / saved chart data / dashboard chart data (PRD US-20, US-40, US-49, US-52; 架构 §2.6.1).
     * Every run re-validates R1～R19 (including R11 against the live {@code BI_QUERY_MAX_ROWS}) and, for SQL
     * datasets, re-validates the stored SQL through {@link SqlGuard} (ADR-006 §4 rule 9).
     */
    private QueryResult runChart(ChartQuery request, AccessRule rule, QueryContext ctx) {
        return runChart(resolveSpec(request.spec(), rule, user(ctx), ctx.entry()), request.extraFilters(), ctx);
    }

    /** Runs a validated spec. A pivot table takes several statements (架构 §2.6.5), every other chart one. */
    QueryResult runChart(Accessed<ResolvedSpec> accessed, List<ExtraFilter> extraFilters, QueryContext ctx) {
        ResolvedSpec resolved = accessed.value();
        DatasetLookup.Dataset dataset = resolved.dataset();
        ChartPlan plan = planChart(accessed, extraFilters, ctx);
        try {
            if (resolved.spec() instanceof ChartSpec.Pivot) {
                return runPivot(resolved, plan, ctx);
            }
            return run(plan.ir(), ctx, dataset.id(), plan.lookup(), outputs -> chartColumns(outputs, resolved));
        } catch (ApiException e) {
            throw dataset.kind() == DatasetKind.TABLE ? resyncHint(e, dataset.schema(), dataset.table()) : e;
        }
    }

    /**
     * A chart query ready for the policy.
     *
     * @param lookup the datasource, see {@link #run(QueryIr, QueryContext, Long, Supplier, Function)}
     */
    private record ChartPlan(QueryIr ir, Supplier<Accessed<DatasourceHandle>> lookup) {
    }

    /** Step 2 of 架构 §2.6.2 for a chart, shared by {@link #runChart} and {@link #generateSql}. */
    private ChartPlan planChart(Accessed<ResolvedSpec> accessed, List<ExtraFilter> extraFilters, QueryContext ctx) {
        ResolvedSpec resolved = accessed.value();
        Accessed<DatasetLookup.Dataset> dataset = accessed.with(resolved.dataset());
        if (dataset.value().kind() == DatasetKind.SQL) {
            Accessed<DatasourceHandle> datasource = datasourceOf(dataset);
            ValidatedSql validated = revalidateStoredSql(dataset.value(), datasource.value(), ctx.role());
            QueryIr ir = SpecToIr.toIr(resolved, extraFilters, properties.maxRows(), new Source.SqlDataset(validated));
            return new ChartPlan(ir, () -> datasource);
        }
        return new ChartPlan(SpecToIr.toIr(resolved, extraFilters, properties.maxRows()), () -> datasourceOf(dataset));
    }

    /**
     * The queries of a pivot table, ready for {@link SqlGenerator}.
     *
     * @param levels    in execution order, see {@link PivotLevels#of}
     * @param errorRole see {@link Accessed}
     */
    record PivotPlan(List<PivotLevel> levels, DatasourceHandle datasource, Role errorRole) {
    }

    /**
     * Steps 2 and 3 for a pivot table (架构 §2.6.5): the policy sees the finest level only, exactly once, and the other
     * levels are derived from what it returns. Running a pivot table and showing its SQL both start here.
     *
     * @param resolved a {@link ChartSpec.Pivot}
     * @throws IllegalStateException as {@link #run(QueryIr, QueryContext)}, and when the policy changes what the finest
     *                               level selects or how it is sorted: the levels could not be matched any more
     */
    PivotPlan planPivot(Accessed<ResolvedSpec> resolved, List<ExtraFilter> extraFilters, QueryContext ctx) {
        return planPivot(resolved.value(), planChart(resolved, extraFilters, ctx), ctx);
    }

    private PivotPlan planPivot(ResolvedSpec resolved, ChartPlan plan, QueryContext ctx) {
        if (!(resolved.spec() instanceof ChartSpec.Pivot pivot)) {
            throw new IllegalArgumentException("not a pivot table: " + resolved.spec().chartType());
        }
        PolicedQuery finest = applyPolicy(plan.ir(), ctx, plan.lookup());
        if (!finest.ir().projection().equals(plan.ir().projection()) || !finest.ir().sorts().equals(plan.ir().sorts())) {
            throw new IllegalStateException("QueryPolicy must not change the projection or sorts of a pivot table");
        }
        boolean countLongTexts = Dialect.forKind(finest.datasource().kind()).capabilities().sortsTextPrefix();
        return new PivotPlan(PivotLevels.of(pivot, finest.ir(), countLongTexts), finest.datasource(),
                finest.errorRole());
    }

    /**
     * Steps 3 to 7 for a pivot table (架构 §2.6.5): one statement per level in one snapshot, one {@link QueryResult}, one
     * log line. A failure is logged with the statement it is about; one that is about none, such as no free connection or
     * levels that do not fit together, with the finest level's and {@code statementIndex=0}.
     */
    private QueryResult runPivot(ResolvedSpec resolved, ChartPlan chart, QueryContext ctx) {
        long started = System.nanoTime();
        PivotPlan plan = planPivot(resolved, chart, ctx);
        long datasourceId = plan.datasource().id();
        long datasetId = resolved.dataset().id();
        PivotLevel finest = plan.levels().stream().filter(PivotLevel::finest).findFirst().orElseThrow();
        QueryIr ir = finest.ir();
        List<PivotStatement> statements = new ArrayList<>(plan.levels().size());
        AtomicInteger current = new AtomicInteger();
        try {
            for (PivotLevel level : plan.levels()) {
                current.set(statements.size() + 1);
                statements.add(generate(level, plan.datasource()));
            }
            current.set(0);
            PivotRows rows = executor.executePivot(plan.datasource(), statements, properties.timeout(),
                    plan.errorRole(), ir.source(), current::set);
            QueryResult result = new QueryResult(
                    chartColumns(finest.projection().aggregated().outputs(), resolved), rows.rows(), rows.truncated(),
                    ir.limit(), rows.totals(), null, null);
            logExecuted(ctx, datasourceId, ir.source(), datasetId, started, result.rowCount(), result.truncated(),
                    sqlOf(finest, statements), statementFields(statements));
            return result;
        } catch (RuntimeException e) {
            int index = current.get();
            PivotLevel failed = index == 0 ? finest : plan.levels().get(index - 1);
            logFailed(ctx, datasourceId, ir.source(), datasetId, started, e, sqlOf(failed, statements),
                    " statementIndex=" + index);
            throw e;
        }
    }

    /** Step 4 for one level of a pivot table. */
    private PivotStatement generate(PivotLevel level, DatasourceHandle datasource) {
        return new PivotStatement(level, sqlGenerator.generate(level.ir(), datasource.kind()));
    }

    /** The SQL of a level, or {@code null} if it has not been generated. */
    private static RenderedSql sqlOf(PivotLevel level, List<PivotStatement> statements) {
        return statements.stream().filter(s -> s.level() == level).map(PivotStatement::sql).findFirst().orElse(null);
    }

    /**
     * What a pivot table adds to {@code query.executed} and {@code query.sql_viewed}: how many statements, and the
     * fingerprints of all but the finest level's in execution order, {@code -} when there are none.
     */
    private static String statementFields(List<PivotStatement> statements) {
        return statementFields(statements.size(),
                statements.stream().filter(s -> !s.level().finest()).map(PivotStatement::sql));
    }

    static String statementFields(int count, Stream<RenderedSql> others) {
        String fingerprints = others.map(sql -> SqlFingerprint.of(sql.sql()).sha256()).collect(Collectors.joining(","));
        return " statementCount=" + count + " extraSqlSha256=" + (fingerprints.isEmpty() ? "-" : fingerprints);
    }

    // ---- reports (架构 §2.6.7) ----------------------------------------------------------------------

    /**
     * Reads everything a report needs from one source: totals per combination of groups, rows, and values that are unique
     * per combination, each with the numbers of its groups. One statement per level, all in one snapshot and one timeout;
     * nothing is cut off, more rows than {@code BI_QUERY_MAX_ROWS} are an error.
     *
     * @param request its {@code genericErrors} make database errors and those of the stored SQL read as for a VIEWER; so
     *                they do for an EDITOR without the right to use the datasource, who can only run what is published
     * @param ctx     its {@code entry} must be the request's
     * @throws ApiException             404 {@code NOT_FOUND} ({@code DATASET} or {@code DATASOURCE}), 403
     *                                  {@code DATASOURCE_NOT_GRANTED} ({@link AccessRule#toRun}), 422
     *                                  {@code SQL_PARSE_ERROR} / {@code SQL_NOT_ALLOWED}, 422
     *                                  {@code REPORT_DATA_INVALID}, 422 {@code REPORT_TOO_LARGE}, and execution errors
     * @throws IllegalStateException    when {@link #checkFilters} finds something wrong with the filters: a bug, 500
     * @throws IllegalArgumentException when {@code ctx} names another entry than the request, or the request asks for what
     *                                  a checked template does not
     */
    public ReportRows runReport(ReportQuery request, QueryContext ctx) {
        String key = "";
        return runReport(new ReportSourcesQuery(List.of(new ReportSourcesQuery.SourceQuery(key, request)), List.of(),
                reportTimeBudget()), false, ctx).get(key);
    }

    /**
     * Reads everything a report needs from the sources in one datasource (架构 §2.6.7), all in one snapshot and what is left of
     * the {@code budget}, and gives the linked sources of each alignment the owner's numbers for the group. Every source needs
     * the right to use the datasource, passes the policy and has a log line as in {@link #runReport(ReportQuery, QueryContext)};
     * nothing is read unless all of them may be.
     *
     * @return by source key, in the order of the request
     * @throws ApiException             as {@link #runReport(ReportQuery, QueryContext)}; also 422 {@code REPORT_DATA_INVALID}
     *                                  with {@link org.aibi.query.result.ReportKeyDetails}
     * @throws IllegalArgumentException when {@code ctx} names another entry than the sources, their datasets are in different
     *                                  datasources, or an alignment has fields of different types
     */
    public Map<String, ReportRows> runReport(ReportSourcesQuery request, QueryContext ctx) {
        return runReport(request, true, ctx);
    }

    /** @param named whether the details of errors name the source */
    private Map<String, ReportRows> runReport(ReportSourcesQuery request, boolean named, QueryContext ctx) {
        // The request has checked that all sources have the same entry.
        ReportQuery first = request.sources().getFirst().query();
        if (first.entry() != ctx.entry()) {
            throw new IllegalArgumentException("request of " + first.entry() + " run as " + ctx.entry());
        }
        List<String> keys = request.sources().stream().map(ReportSourcesQuery.SourceQuery::key).toList();
        List<ReportPlan> plans = new ArrayList<>(keys.size());
        for (ReportSourcesQuery.SourceQuery source : request.sources()) {
            plans.add(planReport(source.query(), named ? source.key() : null, ctx));
            requireSameDatasource(plans.getFirst().datasource(), plans.getLast().datasource());
        }
        List<KeyAlignment> texts = new ArrayList<>();
        List<ReportSourcesQuery.Alignment> others = new ArrayList<>();
        for (ReportSourcesQuery.Alignment alignment : request.alignments()) {
            KeyAlignment byDatabase = textAlignment(alignment, keys, plans);
            if (byDatabase == null) {
                others.add(alignment);
            } else {
                texts.add(byDatabase);
            }
        }

        ReportLog progress = new ReportLog(ctx, plans);
        try {
            List<ReportRows> rows = new ArrayList<>(executor.executeReport(plans.getFirst().datasource(),
                    plans.stream().map(ReportPlan::source).toList(), texts, properties.timeout(), request.budget(),
                    progress));
            for (ReportSourcesQuery.Alignment alignment : others) {
                int owner = keys.indexOf(alignment.ownerKey());
                for (String linkedKey : alignment.linkedKeys()) {
                    int linked = keys.indexOf(linkedKey);
                    progress.matching(linked);
                    rows.set(linked, rows.get(linked).alignedByValue(alignment.groupKey(),
                            rows.get(owner).groupValues().get(alignment.groupKey()), linkedKey));
                }
            }
            progress.executed();
            Map<String, ReportRows> byKey = new LinkedHashMap<>();
            for (int i = 0; i < keys.size(); i++) {
                byKey.put(keys.get(i), rows.get(i));
            }
            return Collections.unmodifiableMap(byKey);
        } catch (RuntimeException e) {
            progress.failed(e);
            throw e instanceof ApiException api ? resyncHint(api, progress.reads()) : e;
        }
    }

    private static void requireSameDatasource(DatasourceHandle first, DatasourceHandle other) {
        if (other.id() != first.id()) {
            throw new IllegalArgumentException("sources in different datasources");
        }
    }

    /** What the database has to do for an alignment; {@code null} when it is no text and the values tell. */
    private static KeyAlignment textAlignment(ReportSourcesQuery.Alignment alignment, List<String> keys,
            List<ReportPlan> plans) {
        List<KeyAlignment.Member> members = new ArrayList<>();
        SortDirection direction = null;
        DataType type = null;
        for (String key : Stream.concat(Stream.of(alignment.ownerKey()), alignment.linkedKeys().stream()).toList()) {
            int position = keys.indexOf(key);
            ReportPlan plan = plans.get(position);
            ReportQuery.Group group = plan.source().groups().stream()
                    .filter(g -> g.key().equals(alignment.groupKey())).findFirst().orElseThrow();
            // The levels have been made with it, so it is there.
            DatasetLookup.Field field = plan.dataset().fields().stream().filter(f -> f.id() == group.fieldId())
                    .findFirst().orElseThrow();
            if (type == null) {
                type = field.dataType();
                direction = group.direction();
            } else if (field.dataType() != type) {
                throw new IllegalArgumentException("group " + alignment.groupKey() + " is " + type + " in its owner but "
                        + field.dataType() + " in source " + key);
            }
            if (type == DataType.STRING) {
                members.add(new KeyAlignment.Member(position, key, plan.base(),
                        ColumnRef.of(field.columnName(), field.dataType())));
            }
        }
        return type != DataType.STRING ? null : new KeyAlignment(alignment.groupKey(),
                direction == SortDirection.ASC ? SortKey.Direction.ASC : SortKey.Direction.DESC, members);
    }

    /** A new budget of {@code BI_QUERY_TIMEOUT_SECONDS} for the queries of one report. */
    public ReportTimeBudget reportTimeBudget() {
        return new ReportTimeBudget(properties.timeout());
    }

    /**
     * One source of a report, ready to run.
     *
     * @param base  what the policy let through, see {@link ReportLevels#base}
     * @param nanos how long the policy and the SQL took
     */
    record ReportPlan(DatasetLookup.Dataset dataset, DatasourceHandle datasource, QueryIr base, ReportSource source,
            long nanos) {
    }

    /**
     * One source of a report whose SQL has yet to be generated.
     *
     * @param key     for the details of errors, or {@code null}
     * @param levels  in execution order
     * @param started when the policy was asked
     */
    private record ReportLevelsPlan(ReportQuery request, String key, DatasetLookup.Dataset dataset, PolicedQuery policed,
            List<ReportLevel> levels, long started) {

        /** @param statements one for each level */
        ReportPlan with(List<ReportStatement> statements) {
            return new ReportPlan(dataset, policed.datasource(), policed.ir(),
                    new ReportSource(key, statements, request.groups(), policed.errorRole(), policed.ir().source()),
                    System.nanoTime() - started);
        }
    }

    /** Steps 1 to 4 for one source that is going to run. SQL that cannot be generated is logged as a failure. */
    private ReportPlan planReport(ReportQuery request, String key, QueryContext ctx) {
        ReportLevelsPlan plan = planLevels(request, key, findDataset(request.datasetId(), AccessRule.toRun(ctx.entry()),
                user(ctx), ctx.entry()).orElseThrow(QueryService::datasetNotFound), ctx);
        List<ReportStatement> statements = new ArrayList<>(plan.levels().size());
        try {
            generate(plan, statements::add);
        } catch (RuntimeException e) {
            logFailed(ctx, plan.policed().datasource().id(), plan.policed().ir().source(), plan.dataset().id(),
                    plan.started(), e, null, " statementIndex=" + (statements.size() + 1) + reportId(ctx));
            throw e;
        }
        return plan.with(statements);
    }

    /**
     * Steps 2 and 3 for one source: the stored SQL, the filters, the policy, which sees the source and the filters, exactly
     * once, and the levels, which are derived from what it returns. Running a report and showing its SQL both start here.
     *
     * @param found the dataset of the request
     */
    private ReportLevelsPlan planLevels(ReportQuery request, String key, Accessed<DatasetLookup.Dataset> found,
            QueryContext ctx) {
        DatasetLookup.Dataset dataset = found.value();
        Accessed<DatasetLookup.Dataset> accessed = request.genericErrors() ? new Accessed<>(dataset, Role.VIEWER) : found;
        if (dataset.kind() == DatasetKind.SQL) {
            Accessed<DatasourceHandle> datasource = datasourceOf(accessed);
            Source source = new Source.SqlDataset(
                    revalidateStoredSql(dataset, datasource.value(), accessed.errorRole()));
            return planLevels(request, key, dataset, source, () -> datasource, ctx);
        }
        return planLevels(request, key, dataset, new Source.Table(dataset.schema(), dataset.table()),
                () -> datasourceOf(accessed), ctx);
    }

    private ReportLevelsPlan planLevels(ReportQuery request, String key, DatasetLookup.Dataset dataset, Source source,
            Supplier<Accessed<DatasourceHandle>> lookup, QueryContext ctx) {
        long started = System.nanoTime();
        QueryIr base = ReportLevels.base(request, dataset, source, properties.maxRows());
        PolicedQuery policed = applyPolicy(base, ctx, lookup);
        if (!policed.ir().projection().equals(base.projection()) || !policed.ir().sorts().equals(base.sorts())) {
            throw new IllegalStateException("QueryPolicy must not change the projection or sorts of a report");
        }
        List<ReportLevel> levels = ReportLevels.of(request, dataset.fields(), policed.ir(),
                Dialect.forKind(policed.datasource().kind()).capabilities().sortsTextPrefix());
        return new ReportLevelsPlan(request, key, dataset, policed, levels, started);
    }

    /** Step 4 for one source: one statement after the other, so that {@code to} can stop it. */
    private void generate(ReportLevelsPlan plan, Consumer<ReportStatement> to) {
        for (ReportLevel level : plan.levels()) {
            to.accept(new ReportStatement(level,
                    sqlGenerator.generate(level.ir(), plan.policed().datasource().kind())));
        }
    }

    /** What the lines of a report have at the end. */
    static String reportId(QueryContext ctx) {
        return " reportId=" + formatOptionalId(ctx.reportId());
    }

    /**
     * {@link #resyncHint(ApiException, String, String)} for a statement that may have read several sources. With a SQL dataset
     * among them it is not known that a table is to blame.
     */
    private static ApiException resyncHint(ApiException e, List<ReportPlan> read) {
        if (read.stream().anyMatch(plan -> plan.dataset().kind() != DatasetKind.TABLE)) {
            return e;
        }
        return resyncHint(e, read.stream().map(plan -> plan.dataset().schema() + "." + plan.dataset().table()).distinct()
                .collect(Collectors.joining(" 或 ")));
    }

    /**
     * Re-validates a saved SQL dataset's SQL before a query (ADR-006 §4 rule 9). Only an ADMIN learns why it was
     * rejected: everyone else gets the same code with {@value #STORED_SQL_REJECTED_MESSAGE} and no details, because the
     * guard's message and details hold positions and function names of SQL they may not see (架构 §2.6.3, #380). The
     * guard's exception is not kept as the cause, so its text cannot come back through it.
     */
    private ValidatedSql revalidateStoredSql(DatasetLookup.Dataset dataset, DatasourceHandle datasource,
            Role role) {
        try {
            return sqlGuard.validate(dataset.sql(), datasource.kind());
        } catch (ApiException e) {
            throw role == Role.ADMIN ? e : new ApiException(e.code(), STORED_SQL_REJECTED_MESSAGE);
        }
    }

    // ---- the SQL of a report (架构 §2.6.8) ------------------------------------------------------------

    /**
     * The SQL and bind values that {@link #runReport(ReportSourcesQuery, QueryContext)} would execute for all datasources
     * of a report, without executing them (PRD US-94, 架构 §2.6.8): no datasource connection is borrowed. What depends on the
     * results is only {@link GeneratedReportSql#alignments() reported}.
     *
     * <p>Always needs the right to use the datasource of every dataset, for a published report too (架构 §2.14.3). It is all
     * or nothing, and each step is done for all sources before the next one begins: the right, the kind of the datasets, the
     * stored SQL and the policy, then the statements. So an EDITOR who is refused because of a SQL dataset does not learn
     * whether its SQL is valid. Failures are not logged as {@code query.failed}, nor as {@code query.sql_viewed}, which has
     * one line per source with statements.
     *
     * @param ctx       its {@code entry} is {@code REPORT_PREVIEW} like that of the sources, also for a saved report
     * @param generated told the {@linkplain GeneratedReportSql.Statement#textLength() length} of every statement as soon as
     *                  there is one; when it throws, nothing more is generated and the exception reaches the caller
     * @return also tells the row limit and the datasource of every dataset, whether or not there are statements
     * @throws ApiException             403 {@code FORBIDDEN} (VIEWER; EDITOR when any dataset is a SQL dataset), 403
     *                                  {@code DATASOURCE_NOT_GRANTED}, 422 {@code SQL_PARSE_ERROR} / {@code SQL_NOT_ALLOWED},
     *                                  404 {@code NOT_FOUND} ({@code DATASET} or {@code DATASOURCE})
     * @throws IllegalStateException    as {@link #runReport(ReportQuery, QueryContext)}
     * @throws IllegalArgumentException as {@link #runReport(ReportSourcesQuery, QueryContext)}, and for any other entry
     */
    public GeneratedReportSql generateReportSql(ReportSqlQuery request, QueryContext ctx, LongConsumer generated) {
        if (ctx.entry() != QueryEntry.REPORT_PREVIEW || request.datasources().stream()
                .anyMatch(datasource -> datasource.sources().getFirst().query().entry() != ctx.entry())) {
            throw new IllegalArgumentException("the SQL of a report is only shown as " + QueryEntry.REPORT_PREVIEW);
        }
        if (ctx.role() != Role.ADMIN && ctx.role() != Role.EDITOR) {
            throw new ApiException(ErrorCode.FORBIDDEN);
        }
        Map<Long, Accessed<DatasetLookup.Dataset>> found = new LinkedHashMap<>();
        for (long datasetId : request.datasetIds()) {
            found.put(datasetId, findDataset(datasetId, AccessRule.GRANT_REQUIRED, user(ctx), ctx.entry())
                    .orElseThrow(QueryService::datasetNotFound));
        }
        if (!found.values().stream().allMatch(dataset -> mayViewSql(ctx.role(), dataset.value().kind()))) {
            throw new ApiException(ErrorCode.FORBIDDEN, SQL_DATASET_SQL_FORBIDDEN_MESSAGE);
        }
        List<List<ReportLevelsPlan>> levels = new ArrayList<>(request.datasources().size());
        Map<Long, DatasourceHandle> handles = new LinkedHashMap<>();
        for (ReportSourcesQuery datasource : request.datasources()) {
            List<ReportLevelsPlan> sources = new ArrayList<>(datasource.sources().size());
            for (ReportSourcesQuery.SourceQuery source : datasource.sources()) {
                sources.add(planLevels(source.query(), source.key(), found.get(source.query().datasetId()), ctx));
                DatasourceHandle handle = sources.getLast().policed().datasource();
                requireSameDatasource(sources.getFirst().policed().datasource(), handle);
                handles.put(source.query().datasetId(), handle);
            }
            levels.add(sources);
        }
        // Those of the sources that no cell uses.
        found.forEach((datasetId, dataset) -> handles.computeIfAbsent(datasetId, id -> datasourceOf(dataset).value()));

        List<ReportPlan> plans = new ArrayList<>();
        Map<String, List<GeneratedReportSql.Statement>> shown = new LinkedHashMap<>();
        List<GeneratedReportSql.Alignment> alignments = new ArrayList<>();
        for (int i = 0; i < levels.size(); i++) {
            List<ReportPlan> planned = new ArrayList<>(levels.get(i).size());
            for (ReportLevelsPlan source : levels.get(i)) {
                List<ReportStatement> statements = new ArrayList<>(source.levels().size());
                List<GeneratedReportSql.Statement> texts = new ArrayList<>(source.levels().size());
                generate(source, statement -> {
                    statements.add(statement);
                    texts.add(shown(statement));
                    generated.accept(texts.getLast().textLength());
                });
                planned.add(source.with(statements));
                shown.put(source.key(), List.copyOf(texts));
            }
            alignments.addAll(alignmentQueries(request.datasources().get(i), planned));
            plans.addAll(planned);
        }
        Map<Long, GeneratedReportSql.Datasource> datasourceOfDataset = new LinkedHashMap<>();
        handles.forEach((datasetId, handle) -> datasourceOfDataset.put(datasetId,
                new GeneratedReportSql.Datasource(handle.id(), handle.kind().name(), handle.timezone().getId())));
        GeneratedReportSql result = new GeneratedReportSql(properties.maxRows(), datasourceOfDataset, shown, alignments);
        for (ReportPlan plan : plans) {
            List<ReportStatement> statements = plan.source().statements();
            logSqlViewed(ctx, plan.datasource().id(), plan.source().source(), plan.dataset().id(),
                    statements.getFirst().sql(), statementFields(statements.size(),
                            statements.stream().skip(1).map(ReportStatement::sql)) + reportId(ctx));
        }
        return result;
    }

    private static GeneratedReportSql.Statement shown(ReportStatement statement) {
        ReportQuery.Level level = statement.level().level();
        GeneratedReportSql.Kind kind = switch (level) {
            case ReportQuery.Aggregates ignored -> GeneratedReportSql.Kind.AGGREGATES;
            case ReportQuery.Detail ignored -> GeneratedReportSql.Kind.DETAIL;
            case ReportQuery.UniqueValue ignored -> GeneratedReportSql.Kind.UNIQUE_VALUE;
        };
        List<String> valueKeys = switch (level) {
            case ReportQuery.Aggregates aggregates -> aggregates.measures().stream().map(ReportQuery.Measure::key).toList();
            case ReportQuery.Detail detail -> detail.columns().stream().map(ReportQuery.Column::key).toList();
            case ReportQuery.UniqueValue unique -> List.of(unique.key());
        };
        RenderedSql sql = statement.sql();
        return new GeneratedReportSql.Statement(kind, level.groupKeys(), valueKeys, sql.sql(), generatedParams(sql),
                SqlFingerprint.of(sql.sql()).sha256());
    }

    /** The alignments that take a query, as {@link #runReport} tells them from the others. */
    private static List<GeneratedReportSql.Alignment> alignmentQueries(ReportSourcesQuery request, List<ReportPlan> plans) {
        List<String> keys = request.sources().stream().map(ReportSourcesQuery.SourceQuery::key).toList();
        return request.alignments().stream().filter(alignment -> textAlignment(alignment, keys, plans) != null)
                .map(alignment -> new GeneratedReportSql.Alignment(alignment.groupKey(),
                        Stream.concat(Stream.of(alignment.ownerKey()), alignment.linkedKeys().stream()).toList()))
                .toList();
    }

    /**
     * Table preview (PRD US-17, openapi {@code previewSourceTable}): every synced column, no sort (database order,
     * so {@code UNKNOWN} columns do not matter, #19), {@link RowLimits#PREVIEW} rows capped by
     * {@code BI_QUERY_MAX_ROWS}. Schema, table and column names in the SQL are the stored metadata's. A table gone
     * from the database since the sync fails with 502 {@code QUERY_FAILED} and {@value #RESYNC_MESSAGE}.
     */
    private QueryResult previewTable(TablePreviewQuery request, AccessRule rule, QueryContext ctx) {
        Accessed<DatasourceHandle> datasource = findDatasource(request.datasourceId(), rule, ctx);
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
            return run(ir, ctx, null, () -> datasource, QueryService::columns);
        } catch (ApiException e) {
            throw resyncHint(e, table.schema(), table.name());
        }
    }

    /**
     * Dataset preview (PRD US-32, openapi {@code previewDataset}): visible fields only, labelled with their display
     * names and {@code fieldId}, unsorted (database order, #19), {@link RowLimits#PREVIEW} rows capped by
     * {@code BI_QUERY_MAX_ROWS}. Supports both {@code TABLE} and {@code SQL} datasets (re-validating the SQL on
     * every preview, ADR-006 §4 rule 9). When every field is hidden (or the table has no columns), returns an empty
     * result without hitting the database (same deliberate exception as {@link #previewTable}, #150).
     */
    private QueryResult previewDataset(DatasetPreviewQuery request, AccessRule rule, QueryContext ctx) {
        Accessed<DatasetLookup.Dataset> accessed = findDataset(request.datasetId(), rule, user(ctx), ctx.entry())
                .orElseThrow(QueryService::datasetNotFound);
        DatasetLookup.Dataset dataset = accessed.value();
        int limit = RowLimits.capped(RowLimits.defaultFor(QueryEntry.DATASET_PREVIEW), properties.maxRows());
        List<DatasetLookup.Field> visible = dataset.fields().stream().filter(f -> !f.hidden()).toList();
        if (visible.isEmpty()) {
            return new QueryResult(List.of(), List.of(), false, limit);
        }
        List<ColumnRef> columns = visible.stream()
                .map(f -> new ColumnRef(f.columnName(), f.dataType(), f.tzAware())).toList();
        if (dataset.kind() == DatasetKind.SQL) {
            Accessed<DatasourceHandle> datasource = datasourceOf(accessed);
            ValidatedSql validated = revalidateStoredSql(dataset, datasource.value(), ctx.role());
            QueryIr ir = new QueryIr(dataset.datasourceId(), new Source.SqlDataset(validated),
                    new Projection.Detail(columns), Condition.none(), List.of(), limit);
            return run(ir, ctx, request.datasetId(), () -> datasource, outputs -> datasetColumns(outputs, visible));
        }
        QueryIr ir = new QueryIr(dataset.datasourceId(), new Source.Table(dataset.schema(), dataset.table()),
                new Projection.Detail(columns), Condition.none(), List.of(), limit);
        try {
            return run(ir, ctx, request.datasetId(), () -> datasourceOf(accessed),
                    outputs -> datasetColumns(outputs, visible));
        } catch (ApiException e) {
            throw resyncHint(e, dataset.schema(), dataset.table());
        }
    }

    /**
     * Field values enumeration (PRD US-35, openapi {@code listDatasetFieldValues} / {@code listDashboardFilterValues} /
     * {@code listReportParameterValues}): single-dimension aggregation with no measures, {@code IS NOT NULL}, optional
     * case-insensitive substring search {@code q}, ascending order, capped at {@code BI_FIELD_VALUES_LIMIT} (and
     * {@code BI_QUERY_MAX_ROWS}).
     */
    private QueryResult runFieldValues(FieldValuesQuery request, AccessRule rule, QueryContext ctx) {
        Accessed<DatasetLookup.Dataset> found = findDataset(request.datasetId(), rule, user(ctx), ctx.entry())
                .orElseThrow(QueryService::datasetNotFound);
        DatasetLookup.Dataset dataset = found.value();
        Accessed<DatasetLookup.Dataset> accessed = request.genericErrors()
                ? new Accessed<>(dataset, Role.VIEWER)
                : found;
        DatasetLookup.Field field = dataset.fields().stream()
                .filter(f -> f.id() == request.fieldId())
                .findFirst()
                .orElseThrow(QueryService::datasetFieldNotFound);
        if (field.dataType() == DataType.UNKNOWN) {
            throw new ValidationFailedException(List.of(
                    new FieldErrorItem("fieldId", FieldErrorItem.TYPE_MISMATCH, UNSUPPORTED_FIELD_VALUES_TYPE_MESSAGE)));
        }
        ColumnRef column = new ColumnRef(field.columnName(), field.dataType(), field.tzAware());
        Condition filter = new Condition.IsNull(column, true);
        String strippedQ = request.q() == null ? "" : request.q().strip();
        if (!strippedQ.isEmpty()) {
            filter = Condition.and(filter, new Condition.TextContains(column, strippedQ));
        }
        int limit = RowLimits.capped(properties.fieldValuesLimit(), properties.maxRows());
        Projection projection = new Projection.Aggregated(List.of(Projection.Dimension.of(column)), List.of());
        List<SortKey> sorts = List.of(SortKey.asc(0));
        boolean reportEntry = request.entry() == QueryEntry.REPORT_PREVIEW
                || request.entry() == QueryEntry.REPORT_PARAMETER_VALUES;
        String moreFields = reportEntry ? " reportId=" + formatOptionalId(ctx.reportId()) : "";
        if (dataset.kind() == DatasetKind.SQL) {
            Accessed<DatasourceHandle> datasource = datasourceOf(accessed);
            ValidatedSql validated = revalidateStoredSql(dataset, datasource.value(), accessed.errorRole());
            QueryIr ir = new QueryIr(dataset.datasourceId(), new Source.SqlDataset(validated), projection, filter, sorts,
                    limit);
            try {
                return run(ir, ctx, request.datasetId(), () -> datasource,
                        outputs -> datasetColumns(outputs, List.of(field)), moreFields);
            } catch (ApiException e) {
                throw reportViewerError(e, reportEntry, accessed.errorRole());
            }
        }
        QueryIr ir = new QueryIr(dataset.datasourceId(), new Source.Table(dataset.schema(), dataset.table()), projection,
                filter, sorts, limit);
        try {
            return run(ir, ctx, request.datasetId(), () -> datasourceOf(accessed),
                    outputs -> datasetColumns(outputs, List.of(field)), moreFields);
        } catch (ApiException e) {
            throw resyncHint(reportViewerError(e, reportEntry, accessed.errorRole()), dataset.schema(), dataset.table());
        }
    }

    private static ApiException reportViewerError(ApiException e, boolean reportEntry, Role errorRole) {
        if (reportEntry && errorRole == Role.VIEWER && e.code() == ErrorCode.QUERY_FAILED && e.details() == null) {
            return new ApiException(ErrorCode.QUERY_FAILED, "报表取数失败，请联系报表所有者", null, Map.of(),
                    e.getCause());
        }
        return e;
    }

    /**
     * SQL dry-run (PRD US-33, US-34, openapi {@code dryRunSql}): validates the SQL, runs it wrapped as a subquery
     * with {@link RowLimits#PREVIEW} rows capped by {@code BI_QUERY_MAX_ROWS}, and returns columns labelled by raw
     * column name with {@code fieldId = null}.
     */
    private QueryResult dryRunSql(SqlDryRunQuery request, AccessRule rule, QueryContext ctx) {
        Accessed<DatasourceHandle> accessed = findDatasource(request.datasourceId(), rule, ctx);
        DatasourceHandle datasource = accessed.value();
        ValidatedSql validated = sqlGuard.validate(request.sql(), datasource.kind());
        int limit = RowLimits.capped(RowLimits.defaultFor(QueryEntry.SQL_DRY_RUN), properties.maxRows());
        QueryIr ir = new QueryIr(datasource.id(), new Source.SqlDataset(validated), Projection.AllColumns.INSTANCE,
                Condition.none(), List.of(), limit);
        DynamicExecutionResult dynamic = runDynamic(ir, ctx, null, () -> accessed, request.sql(), validated.sql());
        return new QueryResult(inferredColumns(dynamic.columns()), dynamic.rows(), dynamic.truncated(), limit);
    }

    private QueryResult runSqlFieldInference(SqlFieldInferenceQuery request, AccessRule rule, QueryContext ctx) {
        InferredSql inferred = inferSqlColumns(request, rule, ctx);
        return new QueryResult(inferredColumns(inferred.columns()), List.of(), false, 0);
    }

    /**
     * A table or column of the synced metadata that the database no longer has (PG {@code 42P01} / {@code 42703},
     * MySQL {@code 1146} / {@code 1054}) means the metadata is stale: the message says to sync again (PRD US-17),
     * keeping {@code details.dbCode}. Other errors pass unchanged.
     */
    private static ApiException resyncHint(ApiException e, String schema, String table) {
        return resyncHint(e, schema + "." + table);
    }

    private static ApiException resyncHint(ApiException e, String table) {
        if (e.code() == ErrorCode.QUERY_FAILED && e.details() instanceof QueryFailedDetails details
                && MISSING_OBJECT_CODES.contains(details.dbCode())) {
            return new ApiException(ErrorCode.QUERY_FAILED, RESYNC_MESSAGE.formatted(table), details, Map.of(),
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

    private static ApiException datasetFieldNotFound() {
        return new ApiException(ErrorCode.NOT_FOUND, null,
                new NotFoundDetails(NotFoundDetails.ResourceType.DATASET_FIELD));
    }

    /**
     * Runs an IR: steps 3 to 7 of 架构 §2.6.2. Every call passes {@link QueryPolicy#apply} exactly once. The
     * {@link AccessRule} is that of the entry, as in {@link #run(QueryRequest, QueryContext)}.
     *
     * @throws ApiException          404 {@code NOT_FOUND} for an unknown datasource, 403
     *                               {@code DATASOURCE_NOT_GRANTED}, and the execution errors of
     *                               {@link QueryExecutor#execute}
     * @throws IllegalStateException when the policy returns no IR or another datasource, or the limit is above
     *                               {@code BI_QUERY_MAX_ROWS} (the request layer checks it first): a bug, 500
     */
    QueryResult run(QueryIr ir, QueryContext ctx) {
        Supplier<Accessed<DatasourceHandle>> lookup = () -> findDatasource(ir.datasourceId(),
                AccessRule.toRun(ctx.entry()), ctx);
        if (ir.projection() instanceof Projection.AllColumns) {
            String trimmed = ir.source() instanceof Source.SqlDataset s ? s.sql().sql() : null;
            DynamicExecutionResult dynamic = runDynamic(ir, ctx, null, lookup, trimmed, trimmed);
            return new QueryResult(inferredColumns(dynamic.columns()), dynamic.rows(), dynamic.truncated(), ir.limit());
        }
        return run(ir, ctx, null, lookup, QueryService::columns);
    }

    /**
     * @param datasetId    saved dataset ID when the query targets a dataset, or {@code null} for table preview,
     *                     ad-hoc SQL dry-run/inference, or direct IR calls
     * @param lookup       the IR's datasource, asked for after the policy (step 3); a request that has already looked
     *                     it up (table preview) passes it on instead of reading it again
     * @param columnMapper turns the IR outputs into {@link ResultColumn}s (with field IDs and display names when the
     *                     query is on a dataset)
     */
    private QueryResult run(QueryIr ir, QueryContext ctx, Long datasetId,
            Supplier<Accessed<DatasourceHandle>> lookup,
            Function<List<Projection.Output>, List<ResultColumn>> columnMapper) {
        return run(ir, ctx, datasetId, lookup, columnMapper, "");
    }

    private QueryResult run(QueryIr ir, QueryContext ctx, Long datasetId,
            Supplier<Accessed<DatasourceHandle>> lookup,
            Function<List<Projection.Output>, List<ResultColumn>> columnMapper, String moreFields) {
        long started = System.nanoTime();
        PolicedQuery query = applyPolicy(ir, ctx, lookup);
        QueryIr policed = query.ir();
        DatasourceHandle datasource = query.datasource();
        RenderedSql sql = null;
        try {
            sql = render(query);
            List<Projection.Output> outputs = policed.projection().outputs();
            ExecutionResult rows = executor.execute(datasource, sql, outputs, policed.limit(), properties.timeout(),
                    query.errorRole(), policed.source());
            QueryResult result = new QueryResult(columnMapper.apply(outputs), rows.rows(), rows.truncated(),
                    policed.limit());
            logExecuted(ctx, datasource.id(), policed.source(), datasetId, started, result.rowCount(),
                    result.truncated(), sql, moreFields);
            return result;
        } catch (RuntimeException e) {
            logFailed(ctx, datasource.id(), policed.source(), datasetId, started, e, sql, moreFields);
            throw e;
        }
    }

    private DynamicExecutionResult runDynamic(QueryIr ir, QueryContext ctx, Long datasetId,
            Supplier<Accessed<DatasourceHandle>> lookup, String rawSql, String trimmedSql) {
        long started = System.nanoTime();
        PolicedQuery query = applyPolicy(ir, ctx, lookup);
        QueryIr policed = query.ir();
        DatasourceHandle datasource = query.datasource();
        RenderedSql sql = null;
        try {
            sql = render(query);
            SqlLocationContext location = (rawSql != null && trimmedSql != null)
                    ? SqlLocationContext.forWrapped(rawSql, trimmedSql, sql.sql())
                    : null;
            DynamicExecutionResult result = executor.executeDynamic(datasource, sql, policed.limit(),
                    properties.timeout(), query.errorRole(), policed.source(), location);
            logExecuted(ctx, datasource.id(), policed.source(), datasetId, started, result.rows().size(),
                    result.truncated(), sql, "");
            return result;
        } catch (RuntimeException e) {
            logFailed(ctx, datasource.id(), policed.source(), datasetId, started, e, sql, "");
            throw e;
        }
    }

    /**
     * What the policy let through, and the datasource it runs on.
     *
     * @param errorRole see {@link Accessed}
     */
    private record PolicedQuery(QueryIr ir, DatasourceHandle datasource, Role errorRole) {
    }

    /** Step 3 of 架构 §2.6.2: the policy, exactly once, its checks, then the datasource. */
    private PolicedQuery applyPolicy(QueryIr ir, QueryContext ctx, Supplier<Accessed<DatasourceHandle>> lookup) {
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
        Accessed<DatasourceHandle> datasource = lookup.get();
        return new PolicedQuery(policed, datasource.value(), datasource.errorRole());
    }

    /** Step 4 of 架构 §2.6.2. */
    private RenderedSql render(PolicedQuery query) {
        return sqlGenerator.generate(query.ir(), query.datasource().kind());
    }

    /** Column descriptions of an IR-built query: no dataset field, the column name as label. */
    private static List<ResultColumn> columns(List<Projection.Output> outputs) {
        return outputs.stream().map(o -> new ResultColumn(o.key(), o.kind(), null, o.column().name(), o.type(),
                o.aggregation(), o.timeGrain())).toList();
    }

    /** Column descriptions of a dynamic SQL query (dry-run / inference): {@code fieldId = null}, raw column label. */
    private static List<ResultColumn> inferredColumns(List<InferredColumn> columns) {
        List<ResultColumn> result = new ArrayList<>(columns.size());
        for (int i = 0; i < columns.size(); i++) {
            InferredColumn col = columns.get(i);
            result.add(new ResultColumn("c" + i, ColumnKind.COLUMN, null, col.columnName(), col.dataType(), null, null));
        }
        return result;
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

    /**
     * Column descriptions of a chart query: pairs each IR output with its dataset field's ID and display name, and
     * renames series dimensions from {@code dN} to {@code s0} with {@link ColumnKind#SERIES} (openapi.yaml
     * {@code ResultColumn}).
     */
    private static List<ResultColumn> chartColumns(List<Projection.Output> outputs, ResolvedSpec resolved) {
        ChartSpec spec = resolved.spec();
        List<ResultColumn> result = new ArrayList<>(outputs.size());
        if (spec instanceof ChartSpec.Table table && table.mode() == TableMode.DETAIL) {
            List<ChartSpec.Column> cols = table.columns();
            if (outputs.size() != cols.size()) {
                throw new IllegalStateException(
                        "projection outputs (" + outputs.size() + ") != spec columns (" + cols.size() + ")");
            }
            for (int i = 0; i < cols.size(); i++) {
                Projection.Output o = outputs.get(i);
                DatasetLookup.Field f = resolved.field(cols.get(i).fieldId());
                result.add(new ResultColumn("c" + i, ColumnKind.COLUMN, f.id(), f.displayName(), o.type(), null, null));
            }
            return result;
        }
        List<ChartSpec.Dimension> dims = spec.allDimensions();
        List<ChartSpec.Dimension> series = spec.allSeries();
        List<ChartSpec.Measure> measures = spec.allMeasures();
        int expected = dims.size() + series.size() + measures.size();
        if (outputs.size() != expected) {
            throw new IllegalStateException(
                    "projection outputs (" + outputs.size() + ") != spec columns (" + expected + ")");
        }
        int idx = 0;
        for (int i = 0; i < dims.size(); i++, idx++) {
            Projection.Output o = outputs.get(idx);
            DatasetLookup.Field f = resolved.field(dims.get(i).fieldId());
            result.add(new ResultColumn("d" + i, ColumnKind.DIMENSION, f.id(), f.displayName(), o.type(), null,
                    o.timeGrain()));
        }
        for (int i = 0; i < series.size(); i++, idx++) {
            Projection.Output o = outputs.get(idx);
            DatasetLookup.Field f = resolved.field(series.get(i).fieldId());
            result.add(new ResultColumn("s" + i, ColumnKind.SERIES, f.id(), f.displayName(), o.type(), null,
                    o.timeGrain()));
        }
        for (int i = 0; i < measures.size(); i++, idx++) {
            Projection.Output o = outputs.get(idx);
            DatasetLookup.Field f = resolved.field(measures.get(i).fieldId());
            result.add(new ResultColumn("m" + i, ColumnKind.MEASURE, f.id(), f.displayName(), o.type(),
                    o.aggregation(), null));
        }
        return result;
    }

    /**
     * PRD §2.9, 架构 §2.6.2 step 7, CR-004: structured metrics and unsalted 16-hex SHA-256 fingerprint only.
     *
     * @param moreFields what a pivot table or report adds to the line (架构 §2.6.5, §2.6.7), each with a space in front;
     *                   empty for others
     */
    static void logExecuted(QueryContext ctx, long datasourceId, Source source, Long datasetId,
            long started, int rowCount, boolean truncated, RenderedSql sql, String moreFields) {
        SqlFingerprint fingerprint = SqlFingerprint.of(sql.sql());
        log.info("query.executed entry={} datasourceId={} sourceKind={} datasetId={} chartId={} dashboardId={}"
                        + " durationMs={} rowCount={} truncated={} paramCount={} sqlLength={} sqlSha256={}{}",
                ctx.entry(), datasourceId, sourceKind(source), formatOptionalId(datasetId),
                formatOptionalId(ctx.chartId()), formatOptionalId(ctx.dashboardId()), elapsedMillis(started),
                rowCount, truncated, sql.params().size(), fingerprint.length(), fingerprint.sha256(), moreFields);
    }

    static void logFailed(QueryContext ctx, long datasourceId, Source source, Long datasetId,
            long started, RuntimeException e, RenderedSql sql, String moreFields) {
        int paramCount = sql == null ? 0 : sql.params().size();
        SqlFingerprint fingerprint = sql == null ? new SqlFingerprint(0, "-") : SqlFingerprint.of(sql.sql());
        log.warn("query.failed entry={} datasourceId={} sourceKind={} datasetId={} chartId={} dashboardId={}"
                        + " durationMs={} error={} sqlState={} paramCount={} sqlLength={} sqlSha256={}{}",
                ctx.entry(), datasourceId, sourceKind(source), formatOptionalId(datasetId),
                formatOptionalId(ctx.chartId()), formatOptionalId(ctx.dashboardId()), elapsedMillis(started),
                errorName(e), sqlState(e), paramCount, fingerprint.length(), fingerprint.sha256(), moreFields);
    }

    /**
     * 架构 §2.6.4 step 7, §2.6.8 step 4: who looked at which statement, without SQL text or bind values.
     *
     * @param moreFields as in {@link #logExecuted}
     */
    private static void logSqlViewed(QueryContext ctx, long datasourceId, Source source, long datasetId,
            RenderedSql sql, String moreFields) {
        SqlFingerprint fingerprint = SqlFingerprint.of(sql.sql());
        log.info("query.sql_viewed entry={} datasourceId={} sourceKind={} datasetId={} chartId={} dashboardId={}"
                        + " paramCount={} sqlLength={} sqlSha256={}{}",
                ctx.entry(), datasourceId, sourceKind(source), datasetId, formatOptionalId(ctx.chartId()),
                formatOptionalId(ctx.dashboardId()), sql.params().size(), fingerprint.length(), fingerprint.sha256(),
                moreFields);
    }

    private static String sourceKind(Source source) {
        return switch (source) {
            case Source.Table ignored -> "TABLE";
            case Source.SqlDataset ignored -> "SQL";
        };
    }

    private static String formatOptionalId(Long id) {
        return id == null ? "-" : Long.toString(id);
    }

    private static long elapsedMillis(long started) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    }

    private static String errorName(RuntimeException e) {
        return e instanceof ApiException api ? api.code().name() : e.getClass().getSimpleName();
    }

    /** SQLSTATE of the database error, if any; the message is left out because it may hold values. */
    private static String sqlState(Throwable e) {
        // CauseChain prevents cycles but still visits a self-cause. Keep omitting its SQLSTATE from logs.
        return CauseChain.first(e, t -> t instanceof SQLException sql && sql.getCause() != sql
                ? sql.getSQLState() : null).orElse("");
    }
}
