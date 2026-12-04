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
import org.aibi.common.security.Role;
import org.aibi.common.type.DataType;
import org.aibi.datasource.api.ConnectionIdentity;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.api.DatasourceCatalog;
import org.aibi.datasource.api.DatasourceHandle;
import org.aibi.query.exec.ExecutionResult;
import org.aibi.query.exec.QueryExecutor;
import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.Condition;
import org.aibi.query.ir.Projection;
import org.aibi.query.ir.QueryIr;
import org.aibi.query.ir.SortKey;
import org.aibi.query.ir.Source;
import org.aibi.query.policy.NoopQueryPolicy;
import org.aibi.query.policy.QueryPolicy;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.ColumnKind;
import org.aibi.query.result.QueryResult;
import org.aibi.query.result.ResultColumn;
import org.aibi.query.sql.SqlGenerator;
import org.aibi.query.sql.render.RenderedSql;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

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
    static final QueryProperties PROPERTIES = new QueryProperties(17, 10000);

    DatasourceCatalog catalog = mock(DatasourceCatalog.class);
    QueryPolicy policy = spy(new NoopQueryPolicy());
    SqlGenerator generator = mock(SqlGenerator.class);
    QueryExecutor executor = mock(QueryExecutor.class);
    QueryService service;

    @BeforeEach
    void setUp() {
        when(catalog.find(DATASOURCE)).thenReturn(Optional.of(HANDLE));
        when(generator.generate(any(), any())).thenReturn(SQL);
        when(executor.execute(any(), any(), any(), anyInt(), any(), any()))
                .thenReturn(new ExecutionResult(List.of(List.of("华东", 10914L), java.util.Arrays.asList(null, 3L)), true));
        service = new QueryService(catalog, policy, generator, executor, PROPERTIES);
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
        service = new QueryService(catalog, restricting, generator, executor, PROPERTIES);

        service.run(IR, ctx(QueryEntry.CHART_DATA));

        verify(generator).generate(eq(IR.withAddedFilter(onlyEast)), eq(DatabaseKind.POSTGRESQL));
    }

    @Test
    void aPolicyReturningNothingStopsTheQuery() {
        service = new QueryService(catalog, (ir, ctx) -> null, generator, executor, PROPERTIES);

        assertThatThrownBy(() -> service.run(IR, ctx(QueryEntry.CHART_DATA))).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(generator, executor);
    }

    @Test
    void aPolicyCannotSwitchTheDatasource() {
        QueryPolicy switching = (ir, ctx) -> new QueryIr(ir.datasourceId() + 1, ir.source(), ir.projection(), ir.filter(),
                ir.sorts(), ir.limit());
        service = new QueryService(catalog, switching, generator, executor, PROPERTIES);

        assertThatThrownBy(() -> service.run(IR, ctx(QueryEntry.CHART_DATA))).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(generator, executor);
    }

    @Test
    void aPolicyDenialRunsNothing() {
        ApiException denied = new ApiException(ErrorCode.FORBIDDEN);
        service = new QueryService(catalog, (ir, ctx) -> {
            throw denied;
        }, generator, executor, PROPERTIES);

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
        service = new QueryService(catalog, policy, generator, executor, new QueryProperties(17, 100));

        service.run(IR, ctx(QueryEntry.CHART_DATA));

        verify(executor).execute(HANDLE, SQL, IR.projection().outputs(), 100, Duration.ofSeconds(17), Role.VIEWER);
    }

    @Test
    void aLimitAboveTheMaximumIsABugAndRunsNothing() {
        service = new QueryService(catalog, policy, generator, executor, new QueryProperties(17, 99));

        assertThatThrownBy(() -> service.run(IR, ctx(QueryEntry.CHART_DATA)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("BI_QUERY_MAX_ROWS");
        verifyNoInteractions(catalog, generator, executor);
    }

    @Test
    void thePolicyCannotRaiseTheLimitAboveTheMaximum() {
        QueryPolicy raising = (ir, ctx) -> withLimit(ir, 10001);
        service = new QueryService(catalog, raising, generator, executor, PROPERTIES);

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
    void unsupportedIrShapesFailBeforeExecution(CapturedOutput output) {
        when(generator.generate(any(), any())).thenThrow(new UnsupportedOperationException("SQL datasets arrive in Sprint 4"));

        assertThatThrownBy(() -> service.run(IR, ctx(QueryEntry.CHART_DATA)))
                .isInstanceOf(UnsupportedOperationException.class);
        verifyNoInteractions(executor);
        assertThat(output.getAll()).contains("query.failed", "error=UnsupportedOperationException");
    }
}
