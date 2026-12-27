package org.aibi.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.time.Duration;
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.aibi.common.type.DataType;
import org.aibi.datasource.api.ConnectionIdentity;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.api.DatasourceAccess;
import org.aibi.datasource.api.DatasourceCatalog;
import org.aibi.datasource.api.DatasourceHandle;
import org.aibi.datasource.api.SourceMetadata;
import org.aibi.query.exec.DynamicExecutionResult;
import org.aibi.query.exec.ExecutionResult;
import org.aibi.query.exec.QueryExecutor;
import org.aibi.query.exec.QueryFailedDetails;
import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.Condition;
import org.aibi.query.ir.Projection;
import org.aibi.query.ir.QueryIr;
import org.aibi.query.ir.SortKey;
import org.aibi.query.ir.Source;
import org.aibi.query.policy.NoopQueryPolicy;
import org.aibi.query.policy.QueryPolicy;
import org.aibi.query.request.ChartQuery;
import org.aibi.query.request.DatasetPreviewQuery;
import org.aibi.query.request.FieldValuesQuery;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.request.SqlDryRunQuery;
import org.aibi.query.request.SqlFieldInferenceQuery;
import org.aibi.query.request.TablePreviewQuery;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.ColumnKind;
import org.aibi.query.result.FieldValues;
import org.aibi.query.result.GeneratedSql;
import org.aibi.query.result.InferredColumn;
import org.aibi.query.result.InferredSql;
import org.aibi.query.result.QueryResult;
import org.aibi.query.result.ResultColumn;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.spec.ChartSpecErrorReason;
import org.aibi.query.spec.ChartType;
import org.aibi.query.spec.ResolvedSpec;
import org.aibi.query.spec.SpecError;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.query.spi.FieldRole;
import org.aibi.query.sql.SqlGenerator;
import org.aibi.query.sql.render.RenderedSql;
import org.aibi.query.sqlguard.SqlGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The pipeline of 架构 §2.6.2 steps 3-7 with its collaborators mocked (PRD US-20). */
@ExtendWith(OutputCaptureExtension.class)
class QueryServiceTest {

    static final long DATASOURCE = 42;
    static final DatasourceHandle HANDLE = new DatasourceHandle(DATASOURCE, DatabaseKind.POSTGRESQL,
            ZoneId.of("Asia/Shanghai"), new ConnectionIdentity("db.example", 5432, "sample", "bi_reader"));
    static final ColumnRef REGION = ColumnRef.of("region", DataType.STRING);
    static final ColumnRef QUANTITY = ColumnRef.of("quantity", DataType.INTEGER);
    static final String SECRET_VALUE = "secret-filter-value-7731";
    static final QueryIr IR = new QueryIr(DATASOURCE, new Source.Table("sample", "sales_orders"),
            new Projection.Aggregated(List.of(Projection.Dimension.of(REGION)),
                    List.of(new Projection.Measure(QUANTITY, Aggregation.SUM))),
            new Condition.Compare(REGION, Condition.Operator.NE, SECRET_VALUE), List.of(SortKey.desc(1)), 100);
    static final RenderedSql SQL = new RenderedSql("SELECT \"region\", SUM(\"quantity\") FROM \"sample\".\"sales_orders\""
            + " WHERE \"region\" <> ? GROUP BY \"region\"", List.of(SECRET_VALUE));
    static final QueryProperties PROPERTIES = new QueryProperties(17, 10000, 1000);

    DatasourceCatalog catalog = mock(DatasourceCatalog.class);
    DatasourceAccess access = mock(DatasourceAccess.class);
    QueryPolicy policy = spy(new NoopQueryPolicy());
    SqlGenerator generator = mock(SqlGenerator.class);
    QueryExecutor executor = mock(QueryExecutor.class);
    SourceMetadata metadata = mock(SourceMetadata.class);
    DatasetLookup datasets = mock(DatasetLookup.class);
    QueryService service;

    @BeforeEach
    void setUp() {
        when(access.canUse(any(), anyLong())).thenReturn(true);
        when(catalog.find(DATASOURCE)).thenReturn(Optional.of(HANDLE));
        when(generator.generate(any(), any())).thenReturn(SQL);
        when(executor.execute(any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(new ExecutionResult(List.of(List.of("华东", 10914L), java.util.Arrays.asList(null, 3L)), true));
        service = new QueryService(catalog, access, policy, generator, executor, PROPERTIES, metadata, datasets);
    }

    static QueryContext ctx(QueryEntry entry) {
        return new QueryContext(7, Role.VIEWER, entry);
    }

    static String expectedSha256(String sql) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(sql.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    // ---- the permission rewrite point (ADR-002 rule 3) -----------------------------------------

    @ParameterizedTest
    @EnumSource(QueryEntry.class)
    void everyEntryPassesThePolicyExactlyOnce(QueryEntry entry) {
        service.run(IR, ctx(entry));

        verify(policy, times(1)).apply(IR, ctx(entry));
        verify(generator, times(1)).generate(IR, DatabaseKind.POSTGRESQL);
    }

    @Test
    void theRewrittenIrIsWhatRuns() {
        Condition onlyEast = new Condition.Compare(REGION, Condition.Operator.EQ, "华东");
        QueryPolicy restricting = (ir, ctx) -> ir.withAddedFilter(onlyEast);
        service = new QueryService(catalog, access, restricting, generator, executor, PROPERTIES, metadata, datasets);

        service.run(IR, ctx(QueryEntry.CHART_DATA));

        verify(generator).generate(eq(IR.withAddedFilter(onlyEast)), eq(DatabaseKind.POSTGRESQL));
    }

    /** The error text an EDITOR gets depends on the source that really runs (#355). */
    @Test
    void theExecutorIsToldTheRewrittenSource() {
        Source rewritten = new Source.SqlDataset(new SqlGuard().validate(
                "SELECT region, quantity FROM \"sample\".\"sales_orders\"", DatabaseKind.POSTGRESQL));
        QueryPolicy replacing = (ir, ctx) -> new QueryIr(ir.datasourceId(), rewritten, ir.projection(), ir.filter(),
                ir.sorts(), ir.limit());
        service = new QueryService(catalog, access, replacing, generator, executor, PROPERTIES, metadata, datasets);

        service.run(IR, ctx(QueryEntry.CHART_DATA));

        verify(executor).execute(any(), any(), any(), anyInt(), any(), any(), eq(rewritten));
    }

    @Test
    void aPolicyReturningNothingStopsTheQuery() {
        service = new QueryService(catalog, access, (ir, ctx) -> null, generator, executor, PROPERTIES, metadata, datasets);

        assertThatThrownBy(() -> service.run(IR, ctx(QueryEntry.CHART_DATA))).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(generator, executor);
    }

    @Test
    void aPolicyCannotSwitchTheDatasource() {
        QueryPolicy switching = (ir, ctx) -> new QueryIr(ir.datasourceId() + 1, ir.source(), ir.projection(), ir.filter(),
                ir.sorts(), ir.limit());
        service = new QueryService(catalog, access, switching, generator, executor, PROPERTIES, metadata, datasets);

        assertThatThrownBy(() -> service.run(IR, ctx(QueryEntry.CHART_DATA))).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(generator, executor);
    }

    @Test
    void aPolicyDenialRunsNothing() {
        ApiException denied = new ApiException(ErrorCode.FORBIDDEN);
        service = new QueryService(catalog, access, (ir, ctx) -> {
            throw denied;
        }, generator, executor, PROPERTIES, metadata, datasets);

        assertThatThrownBy(() -> service.run(IR, ctx(QueryEntry.CHART_DATA))).isSameAs(denied);
        verifyNoInteractions(catalog, generator, executor);
    }

    // ---- steps 4-6 -----------------------------------------------------------------------------

    @Test
    void executesTheGeneratedSqlWithTheLimitAndTheConfiguredTimeout() {
        QueryResult result = service.run(IR, ctx(QueryEntry.CHART_PREVIEW));

        verify(executor).execute(HANDLE, SQL, IR.projection().outputs(), 100, Duration.ofSeconds(17), Role.VIEWER,
                IR.source());
        assertThat(result.columns()).containsExactly(
                new ResultColumn("d0", ColumnKind.DIMENSION, null, "region", DataType.STRING, null, null),
                new ResultColumn("m0", ColumnKind.MEASURE, null, "quantity", DataType.INTEGER, Aggregation.SUM, null));
        assertThat(result.rows()).containsExactly(List.of("华东", 10914L), java.util.Arrays.asList(null, 3L));
        assertThat(result.rowCount()).isEqualTo(2);
        assertThat(result.truncated()).isTrue();
        assertThat(result.limit()).isEqualTo(100);
    }

    // ---- BI_QUERY_MAX_ROWS (US-25) ---------------------------------------------------------------

    static QueryIr withLimit(QueryIr ir, int limit) {
        return new QueryIr(ir.datasourceId(), ir.source(), ir.projection(), ir.filter(), ir.sorts(), limit);
    }

    @Test
    void aLimitUpToTheMaximumRuns() {
        service = new QueryService(catalog, access, policy, generator, executor, new QueryProperties(17, 100, 1000), metadata, datasets);

        service.run(IR, ctx(QueryEntry.CHART_DATA));

        verify(executor).execute(HANDLE, SQL, IR.projection().outputs(), 100, Duration.ofSeconds(17), Role.VIEWER,
                IR.source());
    }

    @Test
    void aLimitAboveTheMaximumIsABugAndRunsNothing() {
        service = new QueryService(catalog, access, policy, generator, executor, new QueryProperties(17, 99, 1000), metadata, datasets);

        assertThatThrownBy(() -> service.run(IR, ctx(QueryEntry.CHART_DATA)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("BI_QUERY_MAX_ROWS");
        verifyNoInteractions(catalog, generator, executor);
    }

    @Test
    void thePolicyCannotRaiseTheLimitAboveTheMaximum() {
        QueryPolicy raising = (ir, ctx) -> withLimit(ir, 10001);
        service = new QueryService(catalog, access, raising, generator, executor, PROPERTIES, metadata, datasets);

        assertThatThrownBy(() -> service.run(IR, ctx(QueryEntry.CHART_DATA))).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(generator, executor);
    }

    @Test
    void unknownDatasourceIsNotFound() {
        when(catalog.find(DATASOURCE)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.run(IR, ctx(QueryEntry.TABLE_PREVIEW)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND));
        verifyNoInteractions(generator, executor);
    }

    // ---- step 7: the log line (PRD §2.9, CR-004) ------------------------------------------------

    @Test
    void logsOneQueryExecutedLineWithoutSqlTextOrParameterValues(CapturedOutput output) {
        service.run(IR, ctx(QueryEntry.DASHBOARD_CHART_DATA));

        List<String> lines = output.getAll().lines().filter(l -> l.contains("query.executed")).toList();
        assertThat(lines).hasSize(1);
        String line = lines.getFirst();
        String expectedFp = expectedSha256(SQL.sql());
        assertThat(line).containsPattern(
                "query\\.executed entry=DASHBOARD_CHART_DATA datasourceId=42 sourceKind=TABLE"
                        + " datasetId=- chartId=- dashboardId=- durationMs=\\d+ rowCount=2 truncated=true"
                        + " paramCount=1 sqlLength=" + SQL.sql().length() + " sqlSha256=" + expectedFp);
        assertThat(line).contains("INFO").doesNotContain("WARN");
        assertThat(output.getAll()).doesNotContain("sql=", "SELECT", "sales_orders", "WHERE", SECRET_VALUE);
    }

    @Test
    void aFailedQueryLogsTheCodeAndSqlStateWithoutSqlTextOrValues(CapturedOutput output) {
        SQLException cause = new SQLException("value \"" + SECRET_VALUE + "\" is wrong", "22P02");
        ApiException failed = new ApiException(ErrorCode.QUERY_FAILED, null, null, Map.of(), cause);
        when(executor.execute(any(), any(), any(), anyInt(), any(), any(), any())).thenThrow(failed);

        assertThatThrownBy(() -> service.run(IR, ctx(QueryEntry.FIELD_VALUES))).isSameAs(failed);

        assertThat(output.getAll()).doesNotContain("query.executed");
        List<String> lines = output.getAll().lines().filter(l -> l.contains("query.failed")).toList();
        assertThat(lines).hasSize(1);
        String line = lines.getFirst();
        String expectedFp = expectedSha256(SQL.sql());
        assertThat(line).containsPattern(
                "query\\.failed entry=FIELD_VALUES datasourceId=42 sourceKind=TABLE"
                        + " datasetId=- chartId=- dashboardId=- durationMs=\\d+ error=QUERY_FAILED"
                        + " sqlState=22P02 paramCount=1 sqlLength=" + SQL.sql().length() + " sqlSha256=" + expectedFp);
        // PR #111 review: a failed query is a warning, in plain text and in ECS JSON alike.
        assertThat(line).contains("WARN").doesNotContain("INFO");
        assertThat(output.getAll()).doesNotContain("sql=", "SELECT", "sales_orders", "WHERE", SECRET_VALUE);
    }

    @Test
    void selfReferencingSqlExceptionDoesNotContributeSqlState(CapturedOutput output) {
        SQLException cause = mock(SQLException.class);
        when(cause.getCause()).thenReturn(cause);
        when(cause.getSQLState()).thenReturn("22P02");
        ApiException failed = new ApiException(ErrorCode.QUERY_FAILED, null, null, Map.of(), cause);
        when(executor.execute(any(), any(), any(), anyInt(), any(), any(), any())).thenThrow(failed);

        assertThatThrownBy(() -> service.run(IR, ctx(QueryEntry.FIELD_VALUES))).isSameAs(failed);

        String line = output.getAll().lines().filter(l -> l.contains("query.failed")).findFirst().orElseThrow();
        assertThat(line).contains("sourceKind=TABLE", "datasetId=-", "chartId=-", "dashboardId=-",
                        "error=QUERY_FAILED", "sqlState= paramCount=1",
                        "sqlLength=" + SQL.sql().length(), "sqlSha256=" + expectedSha256(SQL.sql()))
                .doesNotContain("22P02", "sql=");
    }

    @Test
    void unsupportedIrShapesFailBeforeExecutionWithNullSqlPlaceholders(CapturedOutput output) {
        when(generator.generate(any(), any())).thenThrow(new UnsupportedOperationException("SQL datasets arrive in Sprint 4"));

        assertThatThrownBy(() -> service.run(IR, ctx(QueryEntry.CHART_DATA)))
                .isInstanceOf(UnsupportedOperationException.class);
        verifyNoInteractions(executor);
        String line = output.getAll().lines().filter(l -> l.contains("query.failed")).findFirst().orElseThrow();
        assertThat(line).containsPattern(
                "query\\.failed entry=CHART_DATA datasourceId=42 sourceKind=TABLE"
                        + " datasetId=- chartId=- dashboardId=- durationMs=\\d+"
                        + " error=UnsupportedOperationException sqlState= paramCount=0 sqlLength=0 sqlSha256=-");
        assertThat(output.getAll()).doesNotContain("sql=");
    }

    @Test
    void logsStructuredIdentifiersAndRedactsSqlAcrossChartDatasetTableAndFieldEntries(CapturedOutput output) {
        String sentinel = "SECRET_SQL_PHONE_13900139000";
        String userSql = "SELECT region, amount FROM \"sample\".\"sales_orders\" WHERE phone = '" + sentinel + "'";
        RenderedSql renderedSql = new RenderedSql("SELECT \"region\", SUM(\"amount\") FROM (" + userSql
                + ") AS \"t\" GROUP BY \"region\"", List.of());
        DatasetLookup.Dataset sqlDataset = new DatasetLookup.Dataset(DATASET, DATASOURCE, DatasetKind.SQL,
                null, null, userSql, List.of(
                        new DatasetLookup.Field(102, "region", 1, DataType.STRING, false, "大区",
                                FieldRole.DIMENSION, null, false),
                        new DatasetLookup.Field(103, "amount", 2, DataType.DECIMAL, false, "销售额",
                                FieldRole.MEASURE, Aggregation.SUM, false)));
        when(datasets.find(DATASET)).thenReturn(Optional.of(sqlDataset));
        when(metadata.findTable(DATASOURCE, "sample", "docs")).thenReturn(Optional.of(DOCS));
        when(generator.generate(any(), any())).thenReturn(renderedSql);
        when(executor.execute(any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(new ExecutionResult(List.of(List.of("华东", "100.00")), false));

        JsonNode barSpec = JSON.readTree("""
                {"specVersion": 1, "datasetId": %d, "chartType": "BAR",
                 "dimensions": [{"fieldId": 102}],
                 "measures": [{"fieldId": 103, "aggregation": "SUM"}]}
                """.formatted(DATASET));

        service.run(ChartQuery.preview(barSpec), new QueryContext(7, Role.EDITOR, QueryEntry.CHART_PREVIEW));
        service.run(ChartQuery.data(barSpec), new QueryContext(7, Role.VIEWER, QueryEntry.CHART_DATA, 301L, null));
        service.run(ChartQuery.dashboardData(barSpec, List.of()),
                new QueryContext(7, Role.VIEWER, QueryEntry.DASHBOARD_CHART_DATA, 301L, 401L));
        service.run(DATASET_PREVIEW, new QueryContext(7, Role.EDITOR, QueryEntry.DATASET_PREVIEW));
        when(executor.execute(any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(new ExecutionResult(List.of(java.util.Arrays.asList(null, 1L, null)), false));
        service.run(PREVIEW, new QueryContext(7, Role.EDITOR, QueryEntry.TABLE_PREVIEW));
        when(executor.execute(any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(new ExecutionResult(List.of(List.of("华东")), false));
        service.listFieldValues(FieldValuesQuery.dataset(DATASET, 102L, null),
                new QueryContext(7, Role.EDITOR, QueryEntry.FIELD_VALUES));
        service.listFieldValues(FieldValuesQuery.dashboardFilter(DATASET, 102L, null),
                new QueryContext(7, Role.VIEWER, QueryEntry.DASHBOARD_FILTER_VALUES, null, 401L));
        when(executor.execute(any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(new ExecutionResult(List.of(List.of("华东", "100.00")), false));
        service.run(ChartQuery.export(barSpec), new QueryContext(7, Role.VIEWER, QueryEntry.CHART_EXPORT, 301L, null));
        service.run(ChartQuery.dashboardExport(barSpec, List.of()),
                new QueryContext(7, Role.VIEWER, QueryEntry.DASHBOARD_CHART_EXPORT, 301L, 401L));

        List<String> executed = output.getAll().lines().filter(l -> l.contains("query.executed")).toList();
        assertThat(executed).hasSize(9);
        String tail = "paramCount=0 sqlLength=" + renderedSql.sql().length()
                + " sqlSha256=" + expectedSha256(renderedSql.sql());
        assertThat(executed.get(0)).contains("entry=CHART_PREVIEW datasourceId=42 sourceKind=SQL"
                + " datasetId=99 chartId=- dashboardId=-", tail);
        assertThat(executed.get(1)).contains("entry=CHART_DATA datasourceId=42 sourceKind=SQL"
                + " datasetId=99 chartId=301 dashboardId=-", tail);
        assertThat(executed.get(2)).contains("entry=DASHBOARD_CHART_DATA datasourceId=42 sourceKind=SQL"
                + " datasetId=99 chartId=301 dashboardId=401", tail);
        assertThat(executed.get(3)).contains("entry=DATASET_PREVIEW datasourceId=42 sourceKind=SQL"
                + " datasetId=99 chartId=- dashboardId=-", tail);
        assertThat(executed.get(4)).contains("entry=TABLE_PREVIEW datasourceId=42 sourceKind=TABLE"
                + " datasetId=- chartId=- dashboardId=-", tail);
        assertThat(executed.get(5)).contains("entry=FIELD_VALUES datasourceId=42 sourceKind=SQL"
                + " datasetId=99 chartId=- dashboardId=-", tail);
        assertThat(executed.get(6)).contains("entry=DASHBOARD_FILTER_VALUES datasourceId=42 sourceKind=SQL"
                + " datasetId=99 chartId=- dashboardId=401", tail);
        assertThat(executed.get(7)).contains("entry=CHART_EXPORT datasourceId=42 sourceKind=SQL"
                + " datasetId=99 chartId=301 dashboardId=-", tail);
        assertThat(executed.get(8)).contains("entry=DASHBOARD_CHART_EXPORT datasourceId=42 sourceKind=SQL"
                + " datasetId=99 chartId=301 dashboardId=401", tail);
        assertThat(output.getAll()).doesNotContain("sql=", "SELECT", "sales_orders", sentinel);
    }

    @Test
    void runDynamicLogsStructuredMetricsAndRedactsSqlOnSuccessAndFailure(CapturedOutput output) {
        String sentinel = "SECRET_DRYRUN_LITERAL_9981";
        String rawSql = "SELECT region FROM \"sample\".\"sales_orders\" WHERE phone = '" + sentinel + "';";
        String wrappedSql = "SELECT * FROM (SELECT region FROM \"sample\".\"sales_orders\" WHERE phone = '"
                + sentinel + "') AS \"t\" LIMIT 101";
        RenderedSql rendered = new RenderedSql(wrappedSql, List.of());
        when(generator.generate(any(), any())).thenReturn(rendered);

        List<InferredColumn> cols = List.of(new InferredColumn("region", 1, "varchar", DataType.STRING, false));
        when(executor.executeDynamic(any(), any(), eq(100), any(), any(), any(), any()))
                .thenReturn(new DynamicExecutionResult(cols, List.of(List.of("华东")), true));
        when(executor.executeDynamic(any(), any(), eq(0), any(), any(), any(), any()))
                .thenReturn(new DynamicExecutionResult(cols, List.of(), false));

        // 1. SQL_DRY_RUN success
        service.run(new SqlDryRunQuery(DATASOURCE, rawSql), new QueryContext(1, Role.ADMIN, QueryEntry.SQL_DRY_RUN));
        // 2. SQL_FIELD_INFERENCE success (rowCount is always 0)
        service.inferSqlColumns(new SqlFieldInferenceQuery(DATASOURCE, rawSql),
                new QueryContext(1, Role.ADMIN, QueryEntry.SQL_FIELD_INFERENCE));

        // 3. SQL_DRY_RUN execution failure
        ApiException dbFail = new ApiException(ErrorCode.QUERY_FAILED, "bad col", new QueryFailedDetails("42703"),
                Map.of(), new SQLException("column bad_col does not exist: " + sentinel, "42703"));
        when(executor.executeDynamic(any(), any(), eq(100), any(), any(), any(), any())).thenThrow(dbFail);
        assertThatThrownBy(() -> service.run(new SqlDryRunQuery(DATASOURCE, rawSql),
                new QueryContext(1, Role.ADMIN, QueryEntry.SQL_DRY_RUN))).isSameAs(dbFail);

        // 4. SQL_FIELD_INFERENCE generation failure (sql == null boundary)
        when(generator.generate(any(), any())).thenThrow(new IllegalStateException("render failure"));
        assertThatThrownBy(() -> service.inferSqlColumns(new SqlFieldInferenceQuery(DATASOURCE, rawSql),
                new QueryContext(1, Role.ADMIN, QueryEntry.SQL_FIELD_INFERENCE)))
                .isInstanceOf(IllegalStateException.class);

        String expectedFp = expectedSha256(wrappedSql);
        List<String> executed = output.getAll().lines().filter(l -> l.contains("query.executed")).toList();
        assertThat(executed).hasSize(2);
        assertThat(executed.get(0)).containsPattern(
                "query\\.executed entry=SQL_DRY_RUN datasourceId=42 sourceKind=SQL"
                        + " datasetId=- chartId=- dashboardId=- durationMs=\\d+ rowCount=1 truncated=true"
                        + " paramCount=0 sqlLength=" + wrappedSql.length() + " sqlSha256=" + expectedFp);
        assertThat(executed.get(1)).containsPattern(
                "query\\.executed entry=SQL_FIELD_INFERENCE datasourceId=42 sourceKind=SQL"
                        + " datasetId=- chartId=- dashboardId=- durationMs=\\d+ rowCount=0 truncated=false"
                        + " paramCount=0 sqlLength=" + wrappedSql.length() + " sqlSha256=" + expectedFp);

        List<String> failed = output.getAll().lines().filter(l -> l.contains("query.failed")).toList();
        assertThat(failed).hasSize(2);
        assertThat(failed.get(0)).contains("WARN").doesNotContain("INFO").containsPattern(
                "query\\.failed entry=SQL_DRY_RUN datasourceId=42 sourceKind=SQL"
                        + " datasetId=- chartId=- dashboardId=- durationMs=\\d+ error=QUERY_FAILED"
                        + " sqlState=42703 paramCount=0 sqlLength=" + wrappedSql.length() + " sqlSha256=" + expectedFp);
        assertThat(failed.get(1)).contains("WARN").doesNotContain("INFO").containsPattern(
                "query\\.failed entry=SQL_FIELD_INFERENCE datasourceId=42 sourceKind=SQL"
                        + " datasetId=- chartId=- dashboardId=- durationMs=\\d+ error=IllegalStateException"
                        + " sqlState= paramCount=0 sqlLength=0 sqlSha256=-");

        assertThat(output.getAll()).doesNotContain("sql=", "SELECT", "sales_orders", sentinel);
    }

    /**
     * Fixed vectors computed outside Java ({@code printf '%s' "$sql" | shasum -a 256 | cut -c1-16}), so that log lines
     * written by different versions stay comparable (#355).
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            SELECT 1                          | 8  | e004ebd5b5532a4b
            SELECT '华东' AS region           | 21 | bd7bc1dda0ff38b6
            """)
    void theLoggedFingerprintIsStable(String sql, int length, String sha256, CapturedOutput output) {
        String expected = "sqlLength=" + length + " sqlSha256=" + sha256;
        when(datasets.find(DATASET)).thenReturn(Optional.of(ORDERS_DATASET));
        when(generator.generate(any(), any())).thenReturn(new RenderedSql(sql, List.of()));

        service.run(IR, ctx(QueryEntry.CHART_DATA));
        GeneratedSql generated = service.generateSql(ChartQuery.preview(lineSeriesSpec(null)),
                editor(QueryEntry.CHART_PREVIEW));
        when(executor.execute(any(), any(), any(), anyInt(), any(), any(), any()))
                .thenThrow(new ApiException(ErrorCode.QUERY_FAILED));
        assertThatThrownBy(() -> service.run(IR, ctx(QueryEntry.CHART_DATA))).isInstanceOf(ApiException.class);

        for (String event : List.of("query.executed", "query.sql_viewed", "query.failed")) {
            assertThat(output.getAll().lines().filter(l -> l.contains(event))).as(event).singleElement().asString()
                    .contains(expected);
        }
        assertThat(generated.sqlSha256()).isEqualTo(sha256);
    }

    @Test
    void queryContextSupportsOptionalResourceIdsAndBackwardCompatibleConstructor() {
        QueryContext compat = new QueryContext(7, Role.VIEWER, QueryEntry.CHART_PREVIEW);
        assertThat(compat.chartId()).isNull();
        assertThat(compat.dashboardId()).isNull();

        QueryContext full = new QueryContext(7, Role.VIEWER, QueryEntry.DASHBOARD_CHART_DATA, 11L, 22L);
        assertThat(full.userId()).isEqualTo(7);
        assertThat(full.role()).isEqualTo(Role.VIEWER);
        assertThat(full.entry()).isEqualTo(QueryEntry.DASHBOARD_CHART_DATA);
        assertThat(full.chartId()).isEqualTo(11L);
        assertThat(full.dashboardId()).isEqualTo(22L);

        assertThatThrownBy(() -> new QueryContext(7, null, QueryEntry.CHART_DATA, 1L, null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new QueryContext(7, Role.VIEWER, null, 1L, null))
                .isInstanceOf(NullPointerException.class);
    }

    // ---- table preview (US-17): run(QueryRequest, ...) -----------------------------------------------

    static final TablePreviewQuery PREVIEW = new TablePreviewQuery(DATASOURCE, "sample", "docs");
    /** First column UNKNOWN (#19): a preview does not sort, so it does not matter. */
    static final SourceMetadata.Table DOCS = new SourceMetadata.Table("sample", "docs", List.of(
            new SourceMetadata.Column("payload", 1, "jsonb", DataType.UNKNOWN, false),
            new SourceMetadata.Column("id", 2, "integer", DataType.INTEGER, false),
            new SourceMetadata.Column("created_at", 3, "timestamptz", DataType.DATETIME, true)));

    static QueryContext editor(QueryEntry entry) {
        return new QueryContext(7, Role.EDITOR, entry);
    }

    @Test
    void aTablePreviewSelectsEverySyncedColumnUnsortedWithOneHundredRows() {
        when(metadata.findTable(DATASOURCE, "sample", "docs")).thenReturn(Optional.of(DOCS));
        when(executor.execute(any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(new ExecutionResult(List.of(java.util.Arrays.asList(null, 1L, null)), false));

        QueryResult result = service.run(PREVIEW, editor(QueryEntry.TABLE_PREVIEW));

        QueryIr expected = new QueryIr(DATASOURCE, new Source.Table("sample", "docs"), new Projection.Detail(List.of(
                ColumnRef.of("payload", DataType.UNKNOWN), ColumnRef.of("id", DataType.INTEGER),
                new ColumnRef("created_at", DataType.DATETIME, true))), Condition.none(), List.of(), 100);
        verify(policy, times(1)).apply(expected, editor(QueryEntry.TABLE_PREVIEW));
        verify(generator).generate(expected, DatabaseKind.POSTGRESQL);
        // PR #161 review: the datasource looked up for the 404 is the one the query runs on, read once.
        verify(catalog, times(1)).find(DATASOURCE);
        verify(executor).execute(eq(HANDLE), eq(SQL), any(), eq(100), any(), eq(Role.EDITOR), any(Source.Table.class));
        assertThat(result.columns()).containsExactly(
                new ResultColumn("c0", ColumnKind.COLUMN, null, "payload", DataType.UNKNOWN, null, null),
                new ResultColumn("c1", ColumnKind.COLUMN, null, "id", DataType.INTEGER, null, null),
                new ResultColumn("c2", ColumnKind.COLUMN, null, "created_at", DataType.DATETIME, null, null));
        assertThat(result.limit()).isEqualTo(100);
        assertThat(result.truncated()).isFalse();
    }

    @Test
    void theIdentifiersAreTheMetadatasOwn() {
        // An implementation may match more loosely than the request; the SQL still gets the stored names.
        when(metadata.findTable(DATASOURCE, "sample", "docs"))
                .thenReturn(Optional.of(new SourceMetadata.Table("Sample", "Docs", DOCS.columns())));
        when(executor.execute(any(), any(), any(), anyInt(), any(), any(), any())).thenReturn(new ExecutionResult(List.of(), false));

        service.run(PREVIEW, editor(QueryEntry.TABLE_PREVIEW));

        verify(generator).generate(org.mockito.ArgumentMatchers.argThat(ir ->
                ir.source().equals(new Source.Table("Sample", "Docs"))), eq(DatabaseKind.POSTGRESQL));
    }

    @Test
    void aPreviewAboveTheMaximumRowsIsLoweredToIt() {
        service = new QueryService(catalog, access, policy, generator, executor, new QueryProperties(17, 20, 1000), metadata, datasets);
        when(metadata.findTable(DATASOURCE, "sample", "docs")).thenReturn(Optional.of(DOCS));
        when(executor.execute(any(), any(), any(), anyInt(), any(), any(), any())).thenReturn(new ExecutionResult(List.of(), false));

        QueryResult result = service.run(PREVIEW, editor(QueryEntry.TABLE_PREVIEW));

        verify(executor).execute(any(), any(), any(), eq(20), any(), any(), any());
        assertThat(result.limit()).isEqualTo(20);
    }

    @Test
    void anUnknownDatasourceIsNotFoundBeforeTheTable() {
        when(catalog.find(DATASOURCE)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.run(PREVIEW, editor(QueryEntry.TABLE_PREVIEW)))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND);
                    assertThat(e.details()).isEqualTo(new org.aibi.common.error.NotFoundDetails(
                            org.aibi.common.error.NotFoundDetails.ResourceType.DATASOURCE));
                });
        verifyNoInteractions(metadata, generator, executor);
    }

    @Test
    void aTableMissingFromTheMetadataIsNotFoundAndRunsNothing() {
        when(metadata.findTable(DATASOURCE, "sample", "docs")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.run(PREVIEW, editor(QueryEntry.TABLE_PREVIEW)))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND);
                    assertThat(e.getMessage()).isEqualTo("表不在元数据里，请先同步元数据");
                    assertThat(e.details()).isEqualTo(new org.aibi.common.error.NotFoundDetails(
                            org.aibi.common.error.NotFoundDetails.ResourceType.TABLE));
                });
        verifyNoInteractions(generator, executor);
    }

    /** A deliberate exception to "every exit passes the policy once" (架构 §2.6.2): nothing to select, no SQL. */
    @Test
    void aTableWithoutColumnsHasAnEmptyPreviewWithoutPolicyOrQuery(CapturedOutput output) {
        when(metadata.findTable(DATASOURCE, "sample", "docs"))
                .thenReturn(Optional.of(new SourceMetadata.Table("sample", "docs", List.of())));

        QueryResult result = service.run(PREVIEW, editor(QueryEntry.TABLE_PREVIEW));

        assertThat(result.columns()).isEmpty();
        assertThat(result.rows()).isEmpty();
        assertThat(result.truncated()).isFalse();
        assertThat(result.limit()).isEqualTo(100);
        verifyNoInteractions(policy, generator, executor);
        assertThat(output.getAll()).doesNotContain("query.executed", "query.failed");
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"42P01", "42703", "1146", "1054"})
    void aTableOrColumnGoneSinceTheSyncSaysToSyncAgain(String dbCode) {
        when(metadata.findTable(DATASOURCE, "sample", "docs")).thenReturn(Optional.of(DOCS));
        SQLException cause = new SQLException("relation \"sample.docs\" does not exist", "42P01");
        when(executor.execute(any(), any(), any(), anyInt(), any(), any(), any())).thenThrow(new ApiException(
                ErrorCode.QUERY_FAILED, "relation does not exist", new QueryFailedDetails(dbCode), Map.of(), cause));

        assertThatThrownBy(() -> service.run(PREVIEW, editor(QueryEntry.TABLE_PREVIEW)))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.QUERY_FAILED);
                    assertThat(e.getMessage()).isEqualTo("表 sample.docs 在数据源里已不存在或结构已变化，请重新同步元数据");
                    assertThat(e.details()).isEqualTo(new QueryFailedDetails(dbCode));
                    assertThat(e.getCause()).isSameAs(cause);
                });
    }

    @Test
    void otherPreviewErrorsPassUnchanged() {
        when(metadata.findTable(DATASOURCE, "sample", "docs")).thenReturn(Optional.of(DOCS));
        ApiException denied = new ApiException(ErrorCode.QUERY_FAILED, "permission denied",
                new QueryFailedDetails("42501"), Map.of(), new SQLException("permission denied", "42501"));
        ApiException timeout = new ApiException(ErrorCode.QUERY_TIMEOUT);
        when(executor.execute(any(), any(), any(), anyInt(), any(), any(), any())).thenThrow(denied, timeout);

        assertThatThrownBy(() -> service.run(PREVIEW, editor(QueryEntry.TABLE_PREVIEW))).isSameAs(denied);
        assertThatThrownBy(() -> service.run(PREVIEW, editor(QueryEntry.TABLE_PREVIEW))).isSameAs(timeout);
    }

    @Test
    void theContextMustNameTheRequestsEntry() {
        assertThatThrownBy(() -> service.run(PREVIEW, editor(QueryEntry.DATASET_PREVIEW)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.run(new DatasetPreviewQuery(99), editor(QueryEntry.TABLE_PREVIEW)))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(catalog, metadata, datasets, generator, executor);
    }

    // ---- dataset preview (US-32): run(DatasetPreviewQuery, ...) -------------------------------------

    static final long DATASET = 99;
    static final DatasetPreviewQuery DATASET_PREVIEW = new DatasetPreviewQuery(DATASET);
    static final DatasetLookup.Dataset ORDERS_DATASET = new DatasetLookup.Dataset(DATASET, DATASOURCE,
            DatasetKind.TABLE, "sample", "orders", null, List.of(
                    new DatasetLookup.Field(101, "payload", 1, DataType.UNKNOWN, false, "原始报文",
                            FieldRole.DIMENSION, null, true),
                    new DatasetLookup.Field(102, "region", 2, DataType.STRING, false, "大区",
                            FieldRole.DIMENSION, null, false),
                    new DatasetLookup.Field(103, "amount", 3, DataType.DECIMAL, false, "销售额",
                            FieldRole.MEASURE, Aggregation.SUM, false),
                    new DatasetLookup.Field(104, "created_at", 4, DataType.DATETIME, true, "下单时间",
                            FieldRole.DIMENSION, null, false)));

    @Test
    void aDatasetPreviewSelectsOnlyVisibleFieldsLabelledByDisplayNameAndFieldId() {
        when(datasets.find(DATASET)).thenReturn(Optional.of(ORDERS_DATASET));
        when(executor.execute(any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(new ExecutionResult(List.of(java.util.Arrays.asList("华东", "12.5", null)), false));

        QueryResult result = service.run(DATASET_PREVIEW, editor(QueryEntry.DATASET_PREVIEW));

        QueryIr expected = new QueryIr(DATASOURCE, new Source.Table("sample", "orders"), new Projection.Detail(List.of(
                ColumnRef.of("region", DataType.STRING), ColumnRef.of("amount", DataType.DECIMAL),
                new ColumnRef("created_at", DataType.DATETIME, true))), Condition.none(), List.of(), 100);
        verify(policy, times(1)).apply(expected, editor(QueryEntry.DATASET_PREVIEW));
        verify(generator).generate(expected, DatabaseKind.POSTGRESQL);
        verify(executor).execute(eq(HANDLE), eq(SQL), any(), eq(100), any(), eq(Role.EDITOR), any(Source.Table.class));
        assertThat(result.columns()).containsExactly(
                new ResultColumn("c0", ColumnKind.COLUMN, 102L, "大区", DataType.STRING, null, null),
                new ResultColumn("c1", ColumnKind.COLUMN, 103L, "销售额", DataType.DECIMAL, null, null),
                new ResultColumn("c2", ColumnKind.COLUMN, 104L, "下单时间", DataType.DATETIME, null, null));
        assertThat(result.limit()).isEqualTo(100);
        assertThat(result.truncated()).isFalse();
    }

    @Test
    void aDatasetPreviewIsCappedByMaxRows() {
        service = new QueryService(catalog, access, policy, generator, executor, new QueryProperties(17, 25, 1000), metadata, datasets);
        when(datasets.find(DATASET)).thenReturn(Optional.of(ORDERS_DATASET));
        when(executor.execute(any(), any(), any(), anyInt(), any(), any(), any())).thenReturn(new ExecutionResult(List.of(), false));

        QueryResult result = service.run(DATASET_PREVIEW, editor(QueryEntry.DATASET_PREVIEW));

        verify(executor).execute(any(), any(), any(), eq(25), any(), any(), any());
        assertThat(result.limit()).isEqualTo(25);
    }

    @Test
    void aMissingDatasetIsNotFoundAndRunsNothing() {
        when(datasets.find(DATASET)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.run(DATASET_PREVIEW, editor(QueryEntry.DATASET_PREVIEW)))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND);
                    assertThat(e.details()).isEqualTo(new org.aibi.common.error.NotFoundDetails(
                            org.aibi.common.error.NotFoundDetails.ResourceType.DATASET));
                });
        verifyNoInteractions(catalog, policy, generator, executor);
    }

    @Test
    void aDatasetWithAllFieldsHiddenReturnsEmptyPreviewWithoutQuery(CapturedOutput output) {
        DatasetLookup.Dataset allHidden = new DatasetLookup.Dataset(DATASET, DATASOURCE, DatasetKind.TABLE,
                "sample", "orders", null, List.of(
                        new DatasetLookup.Field(101, "region", 1, DataType.STRING, false, "大区",
                                FieldRole.DIMENSION, null, true)));
        when(datasets.find(DATASET)).thenReturn(Optional.of(allHidden));

        QueryResult result = service.run(DATASET_PREVIEW, editor(QueryEntry.DATASET_PREVIEW));

        assertThat(result.columns()).isEmpty();
        assertThat(result.rows()).isEmpty();
        assertThat(result.rowCount()).isZero();
        assertThat(result.truncated()).isFalse();
        assertThat(result.limit()).isEqualTo(100);
        verifyNoInteractions(catalog, policy, generator, executor);
        assertThat(output.getAll()).doesNotContain("query.executed", "query.failed");
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"42P01", "42703", "1146", "1054"})
    void aDatasetWhoseTableOrColumnDisappearedSaysToSyncAgain(String dbCode) {
        when(datasets.find(DATASET)).thenReturn(Optional.of(ORDERS_DATASET));
        SQLException cause = new SQLException("column \"region\" does not exist", "42703");
        when(executor.execute(any(), any(), any(), anyInt(), any(), any(), any())).thenThrow(new ApiException(
                ErrorCode.QUERY_FAILED, "column does not exist", new QueryFailedDetails(dbCode), Map.of(), cause));

        assertThatThrownBy(() -> service.run(DATASET_PREVIEW, editor(QueryEntry.DATASET_PREVIEW)))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.QUERY_FAILED);
                    assertThat(e.getMessage()).isEqualTo("表 sample.orders 在数据源里已不存在或结构已变化，请重新同步元数据");
                    assertThat(e.details()).isEqualTo(new QueryFailedDetails(dbCode));
                    assertThat(e.getCause()).isSameAs(cause);
                });
    }

    @Test
    void sqlDatasetPreviewRevalidatesSqlAndWrapsInSubquerySource() {
        DatasetLookup.Dataset sqlDataset = new DatasetLookup.Dataset(DATASET, DATASOURCE, DatasetKind.SQL,
                null, null, "SELECT region, amount FROM \"sample\".\"sales_orders\";", List.of(
                        new DatasetLookup.Field(101, "region", 1, DataType.STRING, false, "大区",
                                FieldRole.DIMENSION, null, false),
                        new DatasetLookup.Field(102, "amount", 2, DataType.DECIMAL, false, "销售额",
                                FieldRole.MEASURE, Aggregation.SUM, true)));
        when(datasets.find(DATASET)).thenReturn(Optional.of(sqlDataset));
        when(executor.execute(any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(new ExecutionResult(List.of(List.of("华东")), false));

        QueryResult result = service.run(DATASET_PREVIEW, editor(QueryEntry.DATASET_PREVIEW));

        verify(policy, times(1)).apply(org.mockito.ArgumentMatchers.argThat(ir ->
                ir.source() instanceof Source.SqlDataset s
                        && s.sql().sql().equals("SELECT region, amount FROM \"sample\".\"sales_orders\"")
                        && s.sql().kind() == DatabaseKind.POSTGRESQL), eq(editor(QueryEntry.DATASET_PREVIEW)));
        assertThat(result.columns()).containsExactly(
                new ResultColumn("c0", ColumnKind.COLUMN, 101L, "大区", DataType.STRING, null, null));
    }

    @Test
    void sqlDatasetPreviewAndChartQueryRejectStoredSqlThatNoLongerPassesGuard() {
        DatasetLookup.Dataset badSqlDataset = new DatasetLookup.Dataset(DATASET, DATASOURCE, DatasetKind.SQL,
                null, null, "SELECT pg_sleep(1) AS s FROM \"sample\".\"sales_orders\"", List.of(
                        new DatasetLookup.Field(101, "s", 1, DataType.STRING, false, "s",
                                FieldRole.DIMENSION, null, false)));
        when(datasets.find(DATASET)).thenReturn(Optional.of(badSqlDataset));

        assertThatThrownBy(() -> service.run(DATASET_PREVIEW, editor(QueryEntry.DATASET_PREVIEW)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.SQL_NOT_ALLOWED));

        JsonNode chartSpec = JSON.readTree("""
                {"specVersion": 1, "datasetId": %d, "chartType": "TABLE", "mode": "DETAIL",
                 "columns": [{"fieldId": 101}]}
                """.formatted(DATASET));
        assertThatThrownBy(() -> service.run(ChartQuery.preview(chartSpec), editor(QueryEntry.CHART_PREVIEW)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.SQL_NOT_ALLOWED));
        verifyNoInteractions(policy, generator, executor);
    }

    static Stream<Arguments> storedSqlRejections() {
        List<String> rejected = List.of(
                "SELECT s\nFROM WHERE s = '" + SECRET_VALUE + "'",
                "SELECT pg_sleep(1) AS s FROM \"sample\".\"sales_orders\" WHERE s = '" + SECRET_VALUE + "'",
                "SELECT s -- " + SECRET_VALUE + "\nFROM \"sample\".\"sales_orders\"");
        List<QueryEntry> entries = List.of(QueryEntry.CHART_PREVIEW, QueryEntry.CHART_DATA,
                QueryEntry.DASHBOARD_CHART_DATA, QueryEntry.CHART_EXPORT, QueryEntry.DASHBOARD_CHART_EXPORT,
                QueryEntry.DATASET_PREVIEW, QueryEntry.FIELD_VALUES, QueryEntry.DASHBOARD_FILTER_VALUES);
        return rejected.stream().flatMap(sql -> entries.stream().map(entry -> Arguments.of(entry, sql)));
    }

    /** #380: the guard's message and details hold positions, function names and reasons, which only an ADMIN may see. */
    @ParameterizedTest
    @MethodSource("storedSqlRejections")
    void onlyAnAdminLearnsWhyAStoredSqlNoLongerPassesTheGuard(QueryEntry entry, String sql, CapturedOutput output) {
        when(datasets.find(DATASET)).thenReturn(Optional.of(new DatasetLookup.Dataset(DATASET, DATASOURCE,
                DatasetKind.SQL, null, null, sql, List.of(new DatasetLookup.Field(101, "s", 1, DataType.STRING, false,
                        "s", FieldRole.DIMENSION, null, false)))));
        ApiException guardError = catchThrowableOfType(ApiException.class,
                () -> new SqlGuard().validate(sql, DatabaseKind.POSTGRESQL));
        assertThat(guardError.details()).isNotNull();

        for (Role role : Role.values()) {
            assertThatThrownBy(() -> queryStoredSql(new QueryContext(7, role, entry))).as(role.name())
                    .isInstanceOfSatisfying(ApiException.class, e -> {
                        assertThat(e.code()).isEqualTo(guardError.code());
                        assertThat(e.getCause()).isNull();
                        assertThat(e.getSuppressed()).isEmpty();
                        if (role == Role.ADMIN) {
                            assertThat(e.getMessage()).isEqualTo(guardError.getMessage());
                            assertThat(e.details()).isEqualTo(guardError.details());
                        } else {
                            assertThat(e.getMessage()).isEqualTo("SQL 数据集的查询语句没有通过安全校验，请联系管理员处理");
                            assertThat(e.details()).isNull();
                        }
                    });
        }
        verifyNoInteractions(policy, generator, executor);
        assertThat(output.getAll()).doesNotContain("query.failed", SECRET_VALUE);
    }

    private void queryStoredSql(QueryContext ctx) {
        JsonNode spec = JSON.readTree("""
                {"specVersion": 1, "datasetId": %d, "chartType": "TABLE", "mode": "DETAIL",
                 "columns": [{"fieldId": 101}]}
                """.formatted(DATASET));
        switch (ctx.entry()) {
            case CHART_PREVIEW -> service.run(ChartQuery.preview(spec), ctx);
            case CHART_DATA -> service.run(ChartQuery.data(spec), ctx);
            case DASHBOARD_CHART_DATA -> service.run(ChartQuery.dashboardData(spec, List.of()), ctx);
            case CHART_EXPORT -> service.run(ChartQuery.export(spec), ctx);
            case DASHBOARD_CHART_EXPORT -> service.run(ChartQuery.dashboardExport(spec, List.of()), ctx);
            case DATASET_PREVIEW -> service.run(DATASET_PREVIEW, ctx);
            case FIELD_VALUES -> service.listFieldValues(FieldValuesQuery.dataset(DATASET, 101, null), ctx);
            case DASHBOARD_FILTER_VALUES ->
                    service.listFieldValues(FieldValuesQuery.dashboardFilter(DATASET, 101, null), ctx);
            case REPORT_PARAMETER_VALUES -> service.listFieldValues(
                    FieldValuesQuery.reportParameter(QueryEntry.REPORT_PARAMETER_VALUES, DATASET, 101, null, false),
                    QueryContext.ofReport(ctx.userId(), ctx.role(), QueryEntry.REPORT_PARAMETER_VALUES, 9L));
            default -> throw new IllegalArgumentException("does not query a saved dataset: " + ctx.entry());
        }
    }

    @Test
    void sqlDryRunAndFieldInferencePassPolicyAndValidateThroughSqlGuard() {
        List<InferredColumn> inferredCols = List.of(
                new InferredColumn("region", 1, "varchar", DataType.STRING, false),
                new InferredColumn("total", 2, "numeric", DataType.DECIMAL, false));
        when(executor.executeDynamic(any(), any(), eq(100), any(), any(), any(), any()))
                .thenReturn(new DynamicExecutionResult(inferredCols, List.of(List.of("华东", "10.50")), true));
        when(executor.executeDynamic(any(), any(), eq(0), any(), any(), any(), any()))
                .thenReturn(new DynamicExecutionResult(inferredCols, List.of(), false));

        QueryContext dryCtx = new QueryContext(1, Role.ADMIN, QueryEntry.SQL_DRY_RUN);
        QueryResult dryResult = service.run(
                new SqlDryRunQuery(DATASOURCE, "SELECT region, amount AS total FROM \"sample\".\"sales_orders\";"), dryCtx);

        verify(policy, times(1)).apply(org.mockito.ArgumentMatchers.argThat(ir ->
                ir.projection() instanceof Projection.AllColumns && ir.limit() == 100
                        && ir.source() instanceof Source.SqlDataset), eq(dryCtx));
        assertThat(dryResult.columns()).containsExactly(
                new ResultColumn("c0", ColumnKind.COLUMN, null, "region", DataType.STRING, null, null),
                new ResultColumn("c1", ColumnKind.COLUMN, null, "total", DataType.DECIMAL, null, null));
        assertThat(dryResult.truncated()).isTrue();
        assertThat(dryResult.limit()).isEqualTo(100);

        QueryContext inferCtx = new QueryContext(1, Role.ADMIN, QueryEntry.SQL_FIELD_INFERENCE);
        InferredSql inferred = service.inferSqlColumns(
                new SqlFieldInferenceQuery(DATASOURCE, "  SELECT region, amount AS total FROM \"sample\".\"sales_orders\"; "),
                inferCtx);

        verify(policy, times(1)).apply(org.mockito.ArgumentMatchers.argThat(ir ->
                ir.projection() instanceof Projection.AllColumns && ir.limit() == 0
                        && ir.source() instanceof Source.SqlDataset), eq(inferCtx));
        assertThat(inferred.normalizedSql()).isEqualTo("SELECT region, amount AS total FROM \"sample\".\"sales_orders\"");
        assertThat(inferred.kind()).isEqualTo(DatabaseKind.POSTGRESQL);
        assertThat(inferred.columns()).containsExactlyElementsOf(inferredCols);
    }

    @Test
    void datasetPreviewRejectsMismatchedProjectionOutputs() {
        QueryPolicy droppingColumn = (ir, ctx) -> new QueryIr(ir.datasourceId(), ir.source(),
                new Projection.Detail(List.of(ColumnRef.of("region", DataType.STRING))), ir.filter(), ir.sorts(),
                ir.limit());
        service = new QueryService(catalog, access, droppingColumn, generator, executor, PROPERTIES, metadata, datasets);
        when(datasets.find(DATASET)).thenReturn(Optional.of(ORDERS_DATASET));
        when(executor.execute(any(), any(), any(), anyInt(), any(), any(), any())).thenReturn(new ExecutionResult(List.of(), false));

        assertThatThrownBy(() -> service.run(DATASET_PREVIEW, editor(QueryEntry.DATASET_PREVIEW)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("projection outputs (1) != dataset fields (3)");
    }

    // ---- chart specs (US-20, US-21, US-40, US-52): validateSpec & ChartQuery --------------------

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final CurrentUser EDITOR = new CurrentUser(7, Role.EDITOR);

    private static JsonNode lineSeriesSpec(Long limit) {
        String limitPart = limit == null ? "" : ", \"limit\": " + limit;
        return JSON.readTree("""
                {"specVersion": 1, "datasetId": %d, "chartType": "LINE",
                 "dimensions": [{"fieldId": 104, "timeGrain": "MONTH"}],
                 "series": [{"fieldId": 102}],
                 "measures": [{"fieldId": 103, "aggregation": "SUM"}]%s}
                """.formatted(DATASET, limitPart));
    }

    @Test
    void validateSpecReturnsResolvedSpecWithTypesAndReferencedFields() {
        when(datasets.find(DATASET)).thenReturn(Optional.of(ORDERS_DATASET));

        ResolvedSpec resolved = service.validateSpec(lineSeriesSpec(null), EDITOR);

        assertThat(resolved.chartType()).isEqualTo(ChartType.LINE);
        assertThat(resolved.datasetId()).isEqualTo(DATASET);
        assertThat(resolved.dataType(102)).isEqualTo(DataType.STRING);
        assertThat(resolved.dataType(103)).isEqualTo(DataType.DECIMAL);
        assertThat(resolved.dataType(104)).isEqualTo(DataType.DATETIME);
        assertThat(resolved.referencedFieldIds()).containsExactly(104L, 102L, 103L);
        verifyNoInteractions(catalog, policy, generator, executor);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = QueryEntry.class, names = {"CHART_PREVIEW", "CHART_DATA", "DASHBOARD_CHART_DATA",
            "CHART_EXPORT", "DASHBOARD_CHART_EXPORT"})
    void chartQueryPassesPolicyOnceAndRenamesSeriesColumnToS0(QueryEntry entry) {
        when(datasets.find(DATASET)).thenReturn(Optional.of(ORDERS_DATASET));
        when(executor.execute(any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(new ExecutionResult(List.of(List.of("2026-01-01", "华东", "100.00")), false));

        ChartQuery request = new ChartQuery(entry, lineSeriesSpec(null), List.of());
        QueryResult result = service.run(request, editor(entry));

        verify(policy, times(1)).apply(any(), eq(editor(entry)));
        assertThat(result.columns()).containsExactly(
                new ResultColumn("d0", ColumnKind.DIMENSION, 104L, "下单时间", DataType.DATE, null, TimeGrain.MONTH),
                new ResultColumn("s0", ColumnKind.SERIES, 102L, "大区", DataType.STRING, null, null),
                new ResultColumn("m0", ColumnKind.MEASURE, 103L, "销售额", DataType.DECIMAL, Aggregation.SUM, null));
        assertThat(result.limit()).isEqualTo(1000);
    }

    static Stream<Arguments> chartEntriesAndMissingObjectCodes() {
        return Stream.of(QueryEntry.CHART_PREVIEW, QueryEntry.CHART_DATA, QueryEntry.DASHBOARD_CHART_DATA,
                        QueryEntry.CHART_EXPORT, QueryEntry.DASHBOARD_CHART_EXPORT)
                .flatMap(entry -> Stream.of("42P01", "42703", "1146", "1054").map(code -> Arguments.of(entry, code)));
    }

    @ParameterizedTest
    @MethodSource("chartEntriesAndMissingObjectCodes")
    void aChartWhoseTableOrColumnDisappearedSaysToSyncAgain(QueryEntry entry, String dbCode) {
        when(datasets.find(DATASET)).thenReturn(Optional.of(ORDERS_DATASET));
        ApiException failed = missingObject(dbCode);
        when(executor.execute(any(), any(), any(), anyInt(), any(), any(), any())).thenThrow(failed);

        assertThatThrownBy(() -> service.run(new ChartQuery(entry, lineSeriesSpec(null), List.of()), editor(entry)))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.QUERY_FAILED);
                    assertThat(e.getMessage()).isEqualTo("表 sample.orders 在数据源里已不存在或结构已变化，请重新同步元数据");
                    assertThat(e.details()).isEqualTo(failed.details());
                    assertThat(e.getCause()).isSameAs(failed.getCause());
                });
    }

    /** Syncing again does not repair a SQL dataset, and it has no table to name. */
    @ParameterizedTest
    @MethodSource("chartEntriesAndMissingObjectCodes")
    void aChartOnASqlDatasetIsNotToldToSyncAgain(QueryEntry entry, String dbCode) {
        when(datasets.find(DATASET)).thenReturn(Optional.of(new DatasetLookup.Dataset(DATASET, DATASOURCE,
                DatasetKind.SQL, null, null, "SELECT * FROM \"sample\".\"orders\"", ORDERS_DATASET.fields())));
        ApiException failed = missingObject(dbCode);
        when(executor.execute(any(), any(), any(), anyInt(), any(), any(), any())).thenThrow(failed);

        assertThatThrownBy(() -> service.run(new ChartQuery(entry, lineSeriesSpec(null), List.of()), editor(entry)))
                .isSameAs(failed);
    }

    private static ApiException missingObject(String dbCode) {
        return new ApiException(ErrorCode.QUERY_FAILED, "does not exist", new QueryFailedDetails(dbCode), Map.of(),
                new SQLException("does not exist", "42703"));
    }

    @Test
    void chartQueryRejectsMismatchedProjectionOutputs() {
        QueryPolicy droppingColumn = (ir, ctx) -> new QueryIr(ir.datasourceId(), ir.source(),
                new Projection.Aggregated(List.of(Projection.Dimension.of(ColumnRef.of("region", DataType.STRING))),
                        List.of()),
                ir.filter(), List.of(), ir.limit());
        service = new QueryService(catalog, access, droppingColumn, generator, executor, PROPERTIES, metadata, datasets);
        when(datasets.find(DATASET)).thenReturn(Optional.of(ORDERS_DATASET));
        when(executor.execute(any(), any(), any(), anyInt(), any(), any(), any())).thenReturn(new ExecutionResult(List.of(), false));

        assertThatThrownBy(() -> service.run(ChartQuery.preview(lineSeriesSpec(null)), editor(QueryEntry.CHART_PREVIEW)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("projection outputs (1) != spec columns (3)");
    }

    /**
     * Issue #142 comment (PR #161 review): saved chart data ({@code CHART_DATA}) always runs R11 against the live
     * {@code BI_QUERY_MAX_ROWS}, returning 422 {@code CHART_SPEC_INVALID} rather than {@code QueryService}'s 500 guard
     * when ops lowers the cap.
     */
    @Test
    void savedChartDataWithLimitAboveLoweredMaxRowsReturns422Not500() {
        service = new QueryService(catalog, access, policy, generator, executor, new QueryProperties(17, 500, 1000), metadata, datasets);
        when(datasets.find(DATASET)).thenReturn(Optional.of(ORDERS_DATASET));

        ChartQuery savedChart = ChartQuery.data(lineSeriesSpec(1000L));
        assertThatThrownBy(() -> service.run(savedChart, ctx(QueryEntry.CHART_DATA)))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.CHART_SPEC_INVALID);
                    assertThat(e.code().status().value()).isEqualTo(422);
                    assertThat(e.details()).isEqualTo(new SpecError("limit", ChartSpecErrorReason.LIMIT_EXCEEDED));
                });
        verifyNoInteractions(catalog, policy, generator, executor);
    }

    @Test
    void specReferencingUnknownOrInjectionFieldReturns422AndNeverReachesSql() {
        when(datasets.find(DATASET)).thenReturn(Optional.of(ORDERS_DATASET));

        JsonNode unknownId = JSON.readTree("""
                {"specVersion": 1, "datasetId": %d, "chartType": "BAR",
                 "dimensions": [{"fieldId": 999}],
                 "measures": [{"fieldId": 103, "aggregation": "SUM"}]}
                """.formatted(DATASET));
        assertThatThrownBy(() -> service.run(ChartQuery.preview(unknownId), editor(QueryEntry.CHART_PREVIEW)))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.CHART_SPEC_INVALID);
                    assertThat(e.details()).isEqualTo(
                            new SpecError("dimensions[0].fieldId", ChartSpecErrorReason.FIELD_NOT_FOUND));
                });

        JsonNode injectionField = JSON.readTree("""
                {"specVersion": 1, "datasetId": %d, "chartType": "BAR",
                 "dimensions": [{"fieldId": "1;DROP"}],
                 "measures": [{"fieldId": 103, "aggregation": "SUM"}]}
                """.formatted(DATASET));
        assertThatThrownBy(() -> service.run(ChartQuery.preview(injectionField), editor(QueryEntry.CHART_PREVIEW)))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.CHART_SPEC_INVALID);
                    assertThat(e.details()).isEqualTo(
                            new SpecError("dimensions[0].fieldId", ChartSpecErrorReason.INVALID_STRUCTURE));
                });

        verifyNoInteractions(catalog, policy, generator, executor);
    }

    @Test
    void pieChartIsEnabledInSprint4AndRunsWithLimit50AndMeasureDescSort() {
        when(datasets.find(DATASET)).thenReturn(Optional.of(ORDERS_DATASET));
        when(executor.execute(any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(new ExecutionResult(List.of(List.of("华东", 10914L)), false));
        JsonNode pie = JSON.readTree("""
                {"specVersion": 1, "datasetId": %d, "chartType": "PIE",
                 "dimensions": [{"fieldId": 102}],
                 "measures": [{"fieldId": 103, "aggregation": "SUM"}]}
                """.formatted(DATASET));

        ResolvedSpec resolved = service.validateSpec(pie, EDITOR);
        assertThat(resolved.chartType()).isEqualTo(ChartType.PIE);

        QueryResult result = service.run(ChartQuery.preview(pie), editor(QueryEntry.CHART_PREVIEW));
        assertThat(result.limit()).isEqualTo(50);
        assertThat(result.columns()).extracting(ResultColumn::key).containsExactly("d0", "m0");
        verify(policy, times(1)).apply(any(), eq(editor(QueryEntry.CHART_PREVIEW)));
    }

    @Test
    void chartQueryEntryMustMatchContextEntry() {
        assertThatThrownBy(() -> service.run(ChartQuery.preview(lineSeriesSpec(null)), editor(QueryEntry.CHART_DATA)))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(datasets, catalog, policy, generator, executor);
    }

    // ---- field values (PRD US-35, 架构 §2.6.1) ---------------------------------------------------

    @Test
    void fieldValuesEnumeratesDistinctNonNullAscendingWithOptionalSearchAndSupportsBothEntries() {
        when(datasets.find(DATASET)).thenReturn(Optional.of(ORDERS_DATASET));
        when(executor.execute(any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(new ExecutionResult(List.of(List.of("华东"), List.of("华北")), true));

        FieldValues values = service.listFieldValues(
                FieldValuesQuery.dataset(DATASET, 102L, "  华  "), editor(QueryEntry.FIELD_VALUES));

        assertThat(values.values()).containsExactly("华东", "华北");
        assertThat(values.truncated()).isTrue();
        ColumnRef region = ColumnRef.of("region", DataType.STRING);
        QueryIr expected = new QueryIr(DATASOURCE, new Source.Table("sample", "orders"),
                new Projection.Aggregated(List.of(Projection.Dimension.of(region)), List.of()),
                Condition.and(new Condition.IsNull(region, true), new Condition.TextContains(region, "华")),
                List.of(SortKey.asc(0)), 1000);
        verify(policy, times(1)).apply(expected, editor(QueryEntry.FIELD_VALUES));
        verify(generator).generate(expected, DatabaseKind.POSTGRESQL);

        // Blank q produces IS NOT NULL only; DASHBOARD_FILTER_VALUES entry is also accepted for VIEWER.
        when(executor.execute(any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(new ExecutionResult(List.of(List.of(10L)), false));
        FieldValues dashValues = service.listFieldValues(
                FieldValuesQuery.dashboardFilter(DATASET, 103L, "   "), ctx(QueryEntry.DASHBOARD_FILTER_VALUES));
        assertThat(dashValues.values()).containsExactly(10L);
        assertThat(dashValues.truncated()).isFalse();
        ColumnRef amount = ColumnRef.of("amount", DataType.DECIMAL);
        QueryIr expectedDash = new QueryIr(DATASOURCE, new Source.Table("sample", "orders"),
                new Projection.Aggregated(List.of(Projection.Dimension.of(amount)), List.of()),
                new Condition.IsNull(amount, true), List.of(SortKey.asc(0)), 1000);
        verify(policy, times(1)).apply(expectedDash, ctx(QueryEntry.DASHBOARD_FILTER_VALUES));
    }

    @Test
    void fieldValuesSupportsSqlDatasetsAndRevalidatesSqlThroughSqlGuard() {
        DatasetLookup.Dataset sqlDataset = new DatasetLookup.Dataset(DATASET, DATASOURCE, DatasetKind.SQL, null, null,
                "SELECT region, quantity FROM \"sample\".\"sales_orders\"",
                List.of(new DatasetLookup.Field(102, "region", 1, DataType.STRING, false, "大区", FieldRole.DIMENSION,
                        null, false)));
        when(datasets.find(DATASET)).thenReturn(Optional.of(sqlDataset));
        when(executor.execute(any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(new ExecutionResult(List.of(List.of("华东")), false));

        FieldValues values = service.listFieldValues(
                FieldValuesQuery.dataset(DATASET, 102L, null), editor(QueryEntry.FIELD_VALUES));

        assertThat(values.values()).containsExactly("华东");
        verify(policy, times(1)).apply(any(), eq(editor(QueryEntry.FIELD_VALUES)));

        // Stored SQL that violates SqlGuard is rejected before execution (ADR-006 §4 rule 9).
        DatasetLookup.Dataset badSql = new DatasetLookup.Dataset(DATASET, DATASOURCE, DatasetKind.SQL, null, null,
                "SELECT pg_sleep(1) AS region FROM \"sample\".\"sales_orders\"",
                List.of(new DatasetLookup.Field(102, "region", 1, DataType.STRING, false, "大区", FieldRole.DIMENSION,
                        null, false)));
        when(datasets.find(DATASET)).thenReturn(Optional.of(badSql));

        assertThatThrownBy(() -> service.listFieldValues(
                FieldValuesQuery.dataset(DATASET, 102L, null), editor(QueryEntry.FIELD_VALUES)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.SQL_NOT_ALLOWED));
    }

    @Test
    void fieldValuesRejectsUnknownFieldTypeMissingDatasetMissingFieldAndEntryMismatch() {
        DatasetLookup.Dataset withUnknown = new DatasetLookup.Dataset(DATASET, DATASOURCE, DatasetKind.TABLE,
                "sample", "products", null, List.of(
                        new DatasetLookup.Field(201, "spec_json", 1, DataType.UNKNOWN, false, "规格", FieldRole.DIMENSION,
                                null, true)));
        when(datasets.find(DATASET)).thenReturn(Optional.of(withUnknown));

        assertThatThrownBy(() -> service.listFieldValues(
                FieldValuesQuery.dataset(DATASET, 201L, null), editor(QueryEntry.FIELD_VALUES)))
                .isInstanceOfSatisfying(ValidationFailedException.class, e -> assertThat(e.fieldErrors()).containsExactly(
                        new FieldErrorItem("fieldId", FieldErrorItem.TYPE_MISMATCH,
                                QueryService.UNSUPPORTED_FIELD_VALUES_TYPE_MESSAGE)));

        assertThatThrownBy(() -> service.listFieldValues(
                FieldValuesQuery.dataset(DATASET, 999L, null), editor(QueryEntry.FIELD_VALUES)))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND);
                    assertThat(e.details()).isEqualTo(new NotFoundDetails(NotFoundDetails.ResourceType.DATASET_FIELD));
                });

        when(datasets.find(DATASET)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.listFieldValues(
                FieldValuesQuery.dataset(DATASET, 201L, null), editor(QueryEntry.FIELD_VALUES)))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND);
                    assertThat(e.details()).isEqualTo(new NotFoundDetails(NotFoundDetails.ResourceType.DATASET));
                });

        assertThatThrownBy(() -> service.listFieldValues(
                FieldValuesQuery.dataset(DATASET, 201L, null), editor(QueryEntry.DASHBOARD_FILTER_VALUES)))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(catalog, policy, generator, executor);
    }

    @Test
    void fieldValuesLimitUsesConfiguredLimitAndIsCappedByMaxRows() {
        service = new QueryService(catalog, access, policy, generator, executor, new QueryProperties(17, 50, 200),
                metadata, datasets);
        when(datasets.find(DATASET)).thenReturn(Optional.of(ORDERS_DATASET));
        when(executor.execute(any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(new ExecutionResult(List.of(), false));

        service.listFieldValues(FieldValuesQuery.dataset(DATASET, 102L, null), editor(QueryEntry.FIELD_VALUES));
        verify(executor).execute(any(), any(), any(), eq(50), any(), any(), any());

        service = new QueryService(catalog, access, policy, generator, executor, new QueryProperties(17, 10000, 15),
                metadata, datasets);
        service.listFieldValues(FieldValuesQuery.dataset(DATASET, 102L, null), editor(QueryEntry.FIELD_VALUES));
        verify(executor).execute(any(), any(), any(), eq(15), any(), any(), any());
    }

    @Test
    void reportParameterValuesWithGenericErrorsMasksDatabaseAndSqlErrors(CapturedOutput output) {
        when(datasets.find(DATASET)).thenReturn(Optional.of(ORDERS_DATASET));
        when(executor.execute(any(), any(), any(), anyInt(), any(), eq(Role.VIEWER), any()))
                .thenThrow(new ApiException(ErrorCode.QUERY_FAILED, "图表取数失败，请联系图表所有者"));

        QueryContext ctx = QueryContext.ofReport(7L, Role.EDITOR, QueryEntry.REPORT_PARAMETER_VALUES, 55L);
        assertThatThrownBy(() -> service.listFieldValues(
                FieldValuesQuery.reportParameter(QueryEntry.REPORT_PARAMETER_VALUES, DATASET, 102L, null, true), ctx))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.QUERY_FAILED);
                    assertThat(e.getMessage()).isEqualTo("报表取数失败，请联系报表所有者");
                    assertThat(e.details()).isNull();
                });
        assertThat(output.getAll()).contains("entry=REPORT_PARAMETER_VALUES").contains("reportId=55");

        DatasetLookup.Dataset brokenSql = new DatasetLookup.Dataset(DATASET, DATASOURCE, DatasetKind.SQL, null, null,
                "SELECT FROM sample.orders", ORDERS_DATASET.fields());
        when(datasets.find(DATASET)).thenReturn(Optional.of(brokenSql));
        QueryContext adminCtx = QueryContext.ofReport(1L, Role.ADMIN, QueryEntry.REPORT_PARAMETER_VALUES, 55L);
        assertThatThrownBy(() -> service.listFieldValues(
                FieldValuesQuery.reportParameter(QueryEntry.REPORT_PARAMETER_VALUES, DATASET, 102L, null, true),
                adminCtx))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.SQL_PARSE_ERROR);
                    assertThat(e.getMessage()).isEqualTo("SQL 数据集的查询语句没有通过安全校验，请联系管理员处理");
                    assertThat(e.details()).isNull();
                });
    }
}
