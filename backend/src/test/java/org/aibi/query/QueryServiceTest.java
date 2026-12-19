package org.aibi.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.time.Duration;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.common.security.Role;
import org.aibi.common.type.DataType;
import org.aibi.datasource.api.ConnectionIdentity;
import org.aibi.datasource.api.DatabaseKind;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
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
    QueryPolicy policy = spy(new NoopQueryPolicy());
    SqlGenerator generator = mock(SqlGenerator.class);
    QueryExecutor executor = mock(QueryExecutor.class);
    SourceMetadata metadata = mock(SourceMetadata.class);
    DatasetLookup datasets = mock(DatasetLookup.class);
    QueryService service;

    @BeforeEach
    void setUp() {
        when(catalog.find(DATASOURCE)).thenReturn(Optional.of(HANDLE));
        when(generator.generate(any(), any())).thenReturn(SQL);
        when(executor.execute(any(), any(), any(), anyInt(), any(), any()))
                .thenReturn(new ExecutionResult(List.of(List.of("华东", 10914L), java.util.Arrays.asList(null, 3L)), true));
        service = new QueryService(catalog, policy, generator, executor, PROPERTIES, metadata, datasets);
    }

    static QueryContext ctx(QueryEntry entry) {
        return new QueryContext(7, Role.VIEWER, entry);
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
        service = new QueryService(catalog, restricting, generator, executor, PROPERTIES, metadata, datasets);

        service.run(IR, ctx(QueryEntry.CHART_DATA));

        verify(generator).generate(eq(IR.withAddedFilter(onlyEast)), eq(DatabaseKind.POSTGRESQL));
    }

    @Test
    void aPolicyReturningNothingStopsTheQuery() {
        service = new QueryService(catalog, (ir, ctx) -> null, generator, executor, PROPERTIES, metadata, datasets);

        assertThatThrownBy(() -> service.run(IR, ctx(QueryEntry.CHART_DATA))).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(generator, executor);
    }

    @Test
    void aPolicyCannotSwitchTheDatasource() {
        QueryPolicy switching = (ir, ctx) -> new QueryIr(ir.datasourceId() + 1, ir.source(), ir.projection(), ir.filter(),
                ir.sorts(), ir.limit());
        service = new QueryService(catalog, switching, generator, executor, PROPERTIES, metadata, datasets);

        assertThatThrownBy(() -> service.run(IR, ctx(QueryEntry.CHART_DATA))).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(generator, executor);
    }

    @Test
    void aPolicyDenialRunsNothing() {
        ApiException denied = new ApiException(ErrorCode.FORBIDDEN);
        service = new QueryService(catalog, (ir, ctx) -> {
            throw denied;
        }, generator, executor, PROPERTIES, metadata, datasets);

        assertThatThrownBy(() -> service.run(IR, ctx(QueryEntry.CHART_DATA))).isSameAs(denied);
        verifyNoInteractions(catalog, generator, executor);
    }

    // ---- steps 4-6 -----------------------------------------------------------------------------

    @Test
    void executesTheGeneratedSqlWithTheLimitAndTheConfiguredTimeout() {
        QueryResult result = service.run(IR, ctx(QueryEntry.CHART_PREVIEW));

        verify(executor).execute(HANDLE, SQL, IR.projection().outputs(), 100, Duration.ofSeconds(17), Role.VIEWER);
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
        service = new QueryService(catalog, policy, generator, executor, new QueryProperties(17, 100, 1000), metadata, datasets);

        service.run(IR, ctx(QueryEntry.CHART_DATA));

        verify(executor).execute(HANDLE, SQL, IR.projection().outputs(), 100, Duration.ofSeconds(17), Role.VIEWER);
    }

    @Test
    void aLimitAboveTheMaximumIsABugAndRunsNothing() {
        service = new QueryService(catalog, policy, generator, executor, new QueryProperties(17, 99, 1000), metadata, datasets);

        assertThatThrownBy(() -> service.run(IR, ctx(QueryEntry.CHART_DATA)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("BI_QUERY_MAX_ROWS");
        verifyNoInteractions(catalog, generator, executor);
    }

    @Test
    void thePolicyCannotRaiseTheLimitAboveTheMaximum() {
        QueryPolicy raising = (ir, ctx) -> withLimit(ir, 10001);
        service = new QueryService(catalog, raising, generator, executor, PROPERTIES, metadata, datasets);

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

    // ---- step 7: the log line (PRD §2.9) -------------------------------------------------------

    @Test
    void logsOneQueryExecutedLineWithoutParameterValues(CapturedOutput output) {
        service.run(IR, ctx(QueryEntry.DASHBOARD_CHART_DATA));

        List<String> lines = output.getAll().lines().filter(l -> l.contains("query.executed")).toList();
        assertThat(lines).hasSize(1);
        // Plain text when run alone, ECS JSON (quotes escaped) once a Spring context has set up logging.
        assertThat(lines.getFirst().replace("\\\"", "\"")).contains("entry=DASHBOARD_CHART_DATA", "datasourceId=42", "durationMs=",
                "rowCount=2", "truncated=true", "paramCount=1", "sql=" + SQL.sql());
        assertThat(output.getAll()).doesNotContain(SECRET_VALUE);
    }

    @Test
    void aFailedQueryLogsTheCodeAndSqlStateButNoValues(CapturedOutput output) {
        SQLException cause = new SQLException("value \"" + SECRET_VALUE + "\" is wrong", "22P02");
        ApiException failed = new ApiException(ErrorCode.QUERY_FAILED, null, null, Map.of(), cause);
        when(executor.execute(any(), any(), any(), anyInt(), any(), any())).thenThrow(failed);

        assertThatThrownBy(() -> service.run(IR, ctx(QueryEntry.FIELD_VALUES))).isSameAs(failed);

        assertThat(output.getAll()).doesNotContain("query.executed");
        List<String> lines = output.getAll().lines().filter(l -> l.contains("query.failed")).toList();
        assertThat(lines).hasSize(1);
        assertThat(lines.getFirst()).contains("entry=FIELD_VALUES", "datasourceId=42", "error=QUERY_FAILED",
                "sqlState=22P02", "paramCount=1");
        // PR #111 review: a failed query is a warning, in plain text and in ECS JSON alike.
        assertThat(lines.getFirst()).contains("WARN").doesNotContain("INFO");
        assertThat(output.getAll()).doesNotContain(SECRET_VALUE);
    }

    @Test
    void selfReferencingSqlExceptionDoesNotContributeSqlState(CapturedOutput output) {
        SQLException cause = mock(SQLException.class);
        when(cause.getCause()).thenReturn(cause);
        when(cause.getSQLState()).thenReturn("22P02");
        ApiException failed = new ApiException(ErrorCode.QUERY_FAILED, null, null, Map.of(), cause);
        when(executor.execute(any(), any(), any(), anyInt(), any(), any())).thenThrow(failed);

        assertThatThrownBy(() -> service.run(IR, ctx(QueryEntry.FIELD_VALUES))).isSameAs(failed);

        assertThat(output.getAll()).contains("query.failed", "sqlState=").doesNotContain("22P02");
    }

    @Test
    void unsupportedIrShapesFailBeforeExecution(CapturedOutput output) {
        when(generator.generate(any(), any())).thenThrow(new UnsupportedOperationException("SQL datasets arrive in Sprint 4"));

        assertThatThrownBy(() -> service.run(IR, ctx(QueryEntry.CHART_DATA)))
                .isInstanceOf(UnsupportedOperationException.class);
        verifyNoInteractions(executor);
        assertThat(output.getAll()).contains("query.failed", "error=UnsupportedOperationException");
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
        when(executor.execute(any(), any(), any(), anyInt(), any(), any()))
                .thenReturn(new ExecutionResult(List.of(java.util.Arrays.asList(null, 1L, null)), false));

        QueryResult result = service.run(PREVIEW, editor(QueryEntry.TABLE_PREVIEW));

        QueryIr expected = new QueryIr(DATASOURCE, new Source.Table("sample", "docs"), new Projection.Detail(List.of(
                ColumnRef.of("payload", DataType.UNKNOWN), ColumnRef.of("id", DataType.INTEGER),
                new ColumnRef("created_at", DataType.DATETIME, true))), Condition.none(), List.of(), 100);
        verify(policy, times(1)).apply(expected, editor(QueryEntry.TABLE_PREVIEW));
        verify(generator).generate(expected, DatabaseKind.POSTGRESQL);
        // PR #161 review: the datasource looked up for the 404 is the one the query runs on, read once.
        verify(catalog, times(1)).find(DATASOURCE);
        verify(executor).execute(eq(HANDLE), eq(SQL), any(), eq(100), any(), eq(Role.EDITOR));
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
        when(executor.execute(any(), any(), any(), anyInt(), any(), any())).thenReturn(new ExecutionResult(List.of(), false));

        service.run(PREVIEW, editor(QueryEntry.TABLE_PREVIEW));

        verify(generator).generate(org.mockito.ArgumentMatchers.argThat(ir ->
                ir.source().equals(new Source.Table("Sample", "Docs"))), eq(DatabaseKind.POSTGRESQL));
    }

    @Test
    void aPreviewAboveTheMaximumRowsIsLoweredToIt() {
        service = new QueryService(catalog, policy, generator, executor, new QueryProperties(17, 20, 1000), metadata, datasets);
        when(metadata.findTable(DATASOURCE, "sample", "docs")).thenReturn(Optional.of(DOCS));
        when(executor.execute(any(), any(), any(), anyInt(), any(), any())).thenReturn(new ExecutionResult(List.of(), false));

        QueryResult result = service.run(PREVIEW, editor(QueryEntry.TABLE_PREVIEW));

        verify(executor).execute(any(), any(), any(), eq(20), any(), any());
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
        when(executor.execute(any(), any(), any(), anyInt(), any(), any())).thenThrow(new ApiException(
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
        when(executor.execute(any(), any(), any(), anyInt(), any(), any())).thenThrow(denied, timeout);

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
        when(executor.execute(any(), any(), any(), anyInt(), any(), any()))
                .thenReturn(new ExecutionResult(List.of(java.util.Arrays.asList("华东", "12.5", null)), false));

        QueryResult result = service.run(DATASET_PREVIEW, editor(QueryEntry.DATASET_PREVIEW));

        QueryIr expected = new QueryIr(DATASOURCE, new Source.Table("sample", "orders"), new Projection.Detail(List.of(
                ColumnRef.of("region", DataType.STRING), ColumnRef.of("amount", DataType.DECIMAL),
                new ColumnRef("created_at", DataType.DATETIME, true))), Condition.none(), List.of(), 100);
        verify(policy, times(1)).apply(expected, editor(QueryEntry.DATASET_PREVIEW));
        verify(generator).generate(expected, DatabaseKind.POSTGRESQL);
        verify(executor).execute(eq(HANDLE), eq(SQL), any(), eq(100), any(), eq(Role.EDITOR));
        assertThat(result.columns()).containsExactly(
                new ResultColumn("c0", ColumnKind.COLUMN, 102L, "大区", DataType.STRING, null, null),
                new ResultColumn("c1", ColumnKind.COLUMN, 103L, "销售额", DataType.DECIMAL, null, null),
                new ResultColumn("c2", ColumnKind.COLUMN, 104L, "下单时间", DataType.DATETIME, null, null));
        assertThat(result.limit()).isEqualTo(100);
        assertThat(result.truncated()).isFalse();
    }

    @Test
    void aDatasetPreviewIsCappedByMaxRows() {
        service = new QueryService(catalog, policy, generator, executor, new QueryProperties(17, 25, 1000), metadata, datasets);
        when(datasets.find(DATASET)).thenReturn(Optional.of(ORDERS_DATASET));
        when(executor.execute(any(), any(), any(), anyInt(), any(), any())).thenReturn(new ExecutionResult(List.of(), false));

        QueryResult result = service.run(DATASET_PREVIEW, editor(QueryEntry.DATASET_PREVIEW));

        verify(executor).execute(any(), any(), any(), eq(25), any(), any());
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
        when(executor.execute(any(), any(), any(), anyInt(), any(), any())).thenThrow(new ApiException(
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
        when(executor.execute(any(), any(), any(), anyInt(), any(), any()))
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

    @Test
    void sqlDryRunAndFieldInferencePassPolicyAndValidateThroughSqlGuard() {
        List<InferredColumn> inferredCols = List.of(
                new InferredColumn("region", 1, "varchar", DataType.STRING, false),
                new InferredColumn("total", 2, "numeric", DataType.DECIMAL, false));
        when(executor.executeDynamic(any(), any(), eq(100), any(), any(), any()))
                .thenReturn(new DynamicExecutionResult(inferredCols, List.of(List.of("华东", "10.50")), true));
        when(executor.executeDynamic(any(), any(), eq(0), any(), any(), any()))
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
        service = new QueryService(catalog, droppingColumn, generator, executor, PROPERTIES, metadata, datasets);
        when(datasets.find(DATASET)).thenReturn(Optional.of(ORDERS_DATASET));
        when(executor.execute(any(), any(), any(), anyInt(), any(), any())).thenReturn(new ExecutionResult(List.of(), false));

        assertThatThrownBy(() -> service.run(DATASET_PREVIEW, editor(QueryEntry.DATASET_PREVIEW)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("projection outputs (1) != dataset fields (3)");
    }

    // ---- chart specs (US-20, US-21, US-40, US-52): validateSpec & ChartQuery --------------------

    private static final JsonMapper JSON = JsonMapper.builder().build();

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

        ResolvedSpec resolved = service.validateSpec(lineSeriesSpec(null));

        assertThat(resolved.chartType()).isEqualTo(ChartType.LINE);
        assertThat(resolved.datasetId()).isEqualTo(DATASET);
        assertThat(resolved.dataType(102)).isEqualTo(DataType.STRING);
        assertThat(resolved.dataType(103)).isEqualTo(DataType.DECIMAL);
        assertThat(resolved.dataType(104)).isEqualTo(DataType.DATETIME);
        assertThat(resolved.referencedFieldIds()).containsExactly(104L, 102L, 103L);
        verifyNoInteractions(catalog, policy, generator, executor);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = QueryEntry.class, names = {"CHART_PREVIEW", "CHART_DATA", "DASHBOARD_CHART_DATA"})
    void chartQueryPassesPolicyOnceAndRenamesSeriesColumnToS0(QueryEntry entry) {
        when(datasets.find(DATASET)).thenReturn(Optional.of(ORDERS_DATASET));
        when(executor.execute(any(), any(), any(), anyInt(), any(), any()))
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

    @Test
    void chartQueryRejectsMismatchedProjectionOutputs() {
        QueryPolicy droppingColumn = (ir, ctx) -> new QueryIr(ir.datasourceId(), ir.source(),
                new Projection.Aggregated(List.of(Projection.Dimension.of(ColumnRef.of("region", DataType.STRING))),
                        List.of()),
                ir.filter(), List.of(), ir.limit());
        service = new QueryService(catalog, droppingColumn, generator, executor, PROPERTIES, metadata, datasets);
        when(datasets.find(DATASET)).thenReturn(Optional.of(ORDERS_DATASET));
        when(executor.execute(any(), any(), any(), anyInt(), any(), any())).thenReturn(new ExecutionResult(List.of(), false));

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
        service = new QueryService(catalog, policy, generator, executor, new QueryProperties(17, 500, 1000), metadata, datasets);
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
        when(executor.execute(any(), any(), any(), anyInt(), any(), any()))
                .thenReturn(new ExecutionResult(List.of(List.of("华东", 10914L)), false));
        JsonNode pie = JSON.readTree("""
                {"specVersion": 1, "datasetId": %d, "chartType": "PIE",
                 "dimensions": [{"fieldId": 102}],
                 "measures": [{"fieldId": 103, "aggregation": "SUM"}]}
                """.formatted(DATASET));

        ResolvedSpec resolved = service.validateSpec(pie);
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
        when(executor.execute(any(), any(), any(), anyInt(), any(), any()))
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
        when(executor.execute(any(), any(), any(), anyInt(), any(), any()))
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
        when(executor.execute(any(), any(), any(), anyInt(), any(), any()))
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
        service = new QueryService(catalog, policy, generator, executor, new QueryProperties(17, 50, 200),
                metadata, datasets);
        when(datasets.find(DATASET)).thenReturn(Optional.of(ORDERS_DATASET));
        when(executor.execute(any(), any(), any(), anyInt(), any(), any()))
                .thenReturn(new ExecutionResult(List.of(), false));

        service.listFieldValues(FieldValuesQuery.dataset(DATASET, 102L, null), editor(QueryEntry.FIELD_VALUES));
        verify(executor).execute(any(), any(), any(), eq(50), any(), any());

        service = new QueryService(catalog, policy, generator, executor, new QueryProperties(17, 10000, 15),
                metadata, datasets);
        service.listFieldValues(FieldValuesQuery.dataset(DATASET, 102L, null), editor(QueryEntry.FIELD_VALUES));
        verify(executor).execute(any(), any(), any(), eq(15), any(), any());
    }
}
