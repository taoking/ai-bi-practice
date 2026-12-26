package org.aibi.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.IntConsumer;
import java.util.stream.Collectors;

import org.aibi.common.audit.SqlFingerprint;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.security.Role;
import org.aibi.common.type.DataType;
import org.aibi.datasource.api.ConnectionIdentity;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.api.DatasourceAccess;
import org.aibi.datasource.api.DatasourceCatalog;
import org.aibi.datasource.api.DatasourceHandle;
import org.aibi.datasource.api.SourceMetadata;
import org.aibi.query.exec.QueryExecutor;
import org.aibi.query.exec.QueryFailedDetails;
import org.aibi.query.exec.ReportStatement;
import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.Condition;
import org.aibi.query.ir.Projection;
import org.aibi.query.ir.QueryIr;
import org.aibi.query.ir.SortKey;
import org.aibi.query.ir.Source;
import org.aibi.query.plan.AstSqlGenerator;
import org.aibi.query.policy.NoopQueryPolicy;
import org.aibi.query.policy.QueryPolicy;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.request.ReportQuery;
import org.aibi.query.request.ReportSourcesQuery;
import org.aibi.query.request.ReportSourcesQuery.Alignment;
import org.aibi.query.request.ReportSourcesQuery.SourceQuery;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.ReportRows;
import org.aibi.query.spec.FilterOperator;
import org.aibi.query.spec.SortDirection;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.query.spi.FieldRole;
import org.aibi.query.sql.SqlGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import tools.jackson.databind.node.StringNode;

/**
 * Reports in {@code QueryService} (架构 §2.6.7): one policy call per source, whose result reaches every level, and one log
 * line. The executor is a mock, see {@code ReportQueryIT} for the real one; the right to use the datasource is in
 * {@code QueryServiceAccessTest}.
 */
@ExtendWith(OutputCaptureExtension.class)
class QueryServiceReportTest {

    private static final long DATASOURCE = 42;
    private static final long TABLE_DATASET = 98;
    private static final long SQL_DATASET = 99;
    private static final long BROKEN_DATASET = 97;
    private static final QueryContext CTX = QueryContext.ofReport(7, Role.EDITOR, QueryEntry.REPORT_DATA, 501L);

    DatasourceCatalog catalog = mock(DatasourceCatalog.class);
    DatasourceAccess access = mock(DatasourceAccess.class);
    QueryExecutor executor = mock(QueryExecutor.class);
    DatasetLookup datasets = mock(DatasetLookup.class);
    AstSqlGenerator generator = new AstSqlGenerator();

    @BeforeEach
    void setUp() {
        when(access.canUse(any(), anyLong())).thenReturn(true);
        dataset(TABLE_DATASET, null);
        dataset(SQL_DATASET, "SELECT city, order_date, amount FROM \"sample\".\"orders\"");
        dataset(BROKEN_DATASET, "SELECT pg_read_file('x') AS city");
        when(catalog.find(DATASOURCE)).thenReturn(Optional.of(new DatasourceHandle(DATASOURCE, DatabaseKind.POSTGRESQL,
                ZoneId.of("UTC"), new ConnectionIdentity("db.example", 5432, "sample", "bi_reader"))));
    }

    private void dataset(long id, String sql) {
        List<DatasetLookup.Field> fields = List.of(field(101, "city", DataType.STRING),
                field(102, "order_date", DataType.DATE), field(103, "amount", DataType.DECIMAL));
        when(datasets.find(id)).thenReturn(Optional.of(sql == null
                ? new DatasetLookup.Dataset(id, DATASOURCE, DatasetKind.TABLE, "sample", "orders", null, fields)
                : new DatasetLookup.Dataset(id, DATASOURCE, DatasetKind.SQL, null, null, sql, fields)));
    }

    private static DatasetLookup.Field field(long id, String name, DataType type) {
        return new DatasetLookup.Field(id, name, (int) id, type, false, name, FieldRole.DIMENSION, null, false);
    }

    private QueryService service(QueryPolicy policy, SqlGenerator sqlGenerator) {
        return new QueryService(catalog, access, policy, sqlGenerator, executor, new QueryProperties(17, 10000, 1000),
                mock(SourceMetadata.class), datasets);
    }

    private QueryService service() {
        return service(new NoopQueryPolicy(), generator);
    }

    /** The rows, their subtotals and the total: asked for in the order of the cells, run in the opposite one. */
    private static ReportQuery request(QueryEntry entry, long datasetId, boolean genericErrors) {
        List<ReportQuery.Measure> sum = List.of(new ReportQuery.Measure("e4", 103, Aggregation.SUM));
        return new ReportQuery(entry, datasetId,
                List.of(new ReportQuery.Filter(101, FilterOperator.NE, List.of(StringNode.valueOf("nowhere")), "f0")),
                List.of(new ReportQuery.Group("a3", 101, null, SortDirection.ASC)),
                List.of(new ReportQuery.Detail(List.of("a3"), List.of(new ReportQuery.Column("b3", 102)), List.of()),
                        new ReportQuery.Aggregates(List.of("a3"), sum), new ReportQuery.Aggregates(List.of(), sum)),
                genericErrors);
    }

    private static ReportQuery request(long datasetId) {
        return request(QueryEntry.REPORT_DATA, datasetId, false);
    }

    /** The executor's part: reports {@code position} as the current statement, then returns or throws. */
    private void executorStopsAt(int position, Object outcome) {
        when(executor.executeReport(any(), any(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            call.<IntConsumer>getArgument(6).accept(position);
            if (outcome instanceof RuntimeException e) {
                throw e;
            }
            return outcome;
        });
    }

    private static ReportRows rows(int... rowsPerLevel) {
        List<ReportRows.LevelRows> levels = new ArrayList<>();
        for (int count : rowsPerLevel) {
            levels.add(new ReportRows.LevelRows(List.of("a3"), Collections.nCopies(count,
                    new ReportRows.Row(new int[] {1}, new Object[] {1L}))));
        }
        return new ReportRows(levels, Map.of("a3", new Object[] {"x"}));
    }

    private List<ReportStatement> executed() {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReportStatement>> statements = ArgumentCaptor.forClass(List.class);
        verify(executor).executeReport(any(), statements.capture(), any(), any(), any(), any(), any());
        return statements.getValue();
    }

    private static String logLine(CapturedOutput output, String event) {
        List<String> lines = output.getAll().lines().filter(l -> l.contains(event)).toList();
        assertThat(lines).hasSize(1);
        return lines.getFirst();
    }

    // ---- the policy --------------------------------------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(value = QueryEntry.class, names = {"REPORT_PREVIEW", "REPORT_DATA", "REPORT_EXPORT"})
    void thePolicyRunsOnceOnSourceAndFilterAndItsRewriteReachesEveryStatement(QueryEntry entry) {
        executorStopsAt(0, rows(1, 1, 1));
        QueryPolicy policy = mock(QueryPolicy.class);
        when(policy.apply(any(), any())).thenAnswer(call -> {
            QueryIr ir = call.getArgument(0);
            assertThat(ir.projection()).isEqualTo(Projection.AllColumns.INSTANCE);
            assertThat(ir.source()).isEqualTo(new Source.Table("sample", "orders"));
            assertThat(ir.sorts()).isEmpty();
            return ir.withAddedFilter(new Condition.Compare(ColumnRef.of("tenant", DataType.STRING),
                    Condition.Operator.EQ, "only-this-tenant"));
        });
        QueryContext ctx = QueryContext.ofReport(7, Role.EDITOR, entry, null);

        service(policy, generator).runReport(request(entry, TABLE_DATASET, false), ctx);

        verify(policy, times(1)).apply(any(), eq(ctx));
        assertThat(executed()).hasSize(3).allSatisfy(statement -> {
            assertThat(statement.sql().params()).containsExactly("nowhere", "only-this-tenant");
            assertThat(statement.sql().sql()).contains("\"tenant\" = ?").endsWith(" LIMIT 10001");
        });
    }

    @Test
    void aPolicyThatReturnsSomethingElseIsABug() {
        List<QueryPolicy> policies = List.of((ir, ctx) -> null,
                (ir, ctx) -> new QueryIr(ir.datasourceId() + 1, ir.source(), ir.projection(), ir.filter(), ir.sorts(), 1),
                (ir, ctx) -> new QueryIr(ir.datasourceId(), ir.source(), ir.projection(), ir.filter(), ir.sorts(), 10001),
                (ir, ctx) -> new QueryIr(ir.datasourceId(), ir.source(),
                        new Projection.Detail(List.of(ColumnRef.of("city", DataType.STRING))), ir.filter(),
                        List.of(SortKey.asc(0)), 1));
        for (QueryPolicy policy : policies) {
            assertThatThrownBy(() -> service(policy, generator).runReport(request(TABLE_DATASET), CTX))
                    .isInstanceOf(IllegalStateException.class);
        }
        verifyNoInteractions(executor);
    }

    // ---- the request -------------------------------------------------------------------------------------------------

    @Test
    void theEntriesOfRequestAndContextMustAgree() {
        assertThatThrownBy(() -> service().runReport(request(QueryEntry.REPORT_PREVIEW, TABLE_DATASET, false), CTX))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(datasets, access, executor);
    }

    @Test
    void uncheckedFiltersAreABugAndRunNothing(CapturedOutput output) {
        ReportQuery request = new ReportQuery(QueryEntry.REPORT_DATA, TABLE_DATASET,
                List.of(new ReportQuery.Filter(103, FilterOperator.EQ, List.of(StringNode.valueOf("SECRET")), "f0")),
                List.of(), List.of(new ReportQuery.UniqueValue(List.of(), "a1", 101)), false);

        assertThatThrownBy(() -> service().runReport(request, CTX)).isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining("SECRET");
        verifyNoInteractions(executor);
        assertThat(output.getAll()).doesNotContain("query.failed");
    }

    @Test
    void theExecutorGetsTheGroupsTheTimeoutAndThePolicedSource() {
        ReportRows rows = rows(5, 2, 1);
        executorStopsAt(0, rows);

        assertThat(service().runReport(request(TABLE_DATASET), CTX)).isSameAs(rows);

        verify(executor).executeReport(any(), any(), eq(request(TABLE_DATASET).groups()), eq(Duration.ofSeconds(17)),
                eq(Role.EDITOR), eq(new Source.Table("sample", "orders")), any());
        assertThat(executed()).extracting(s -> s.level().index()).containsExactly(2, 1, 0);
    }

    // ---- who sees what of an error (架构 §2.6.3, §2.6.7) ----------------------------------------------------------------

    @ParameterizedTest
    @CsvSource({"ADMIN, false, ADMIN", "ADMIN, true, VIEWER", "EDITOR, false, EDITOR", "EDITOR, true, VIEWER",
            "VIEWER, false, VIEWER", "VIEWER, true, VIEWER"})
    void genericErrorsAreThoseOfAViewer(Role role, boolean genericErrors, Role errorRole) {
        executorStopsAt(0, rows(1, 1, 1));
        QueryPolicy policy = spy(new NoopQueryPolicy());
        QueryContext ctx = QueryContext.ofReport(7, role, QueryEntry.REPORT_DATA, 501L);

        service(policy, generator).runReport(request(QueryEntry.REPORT_DATA, SQL_DATASET, genericErrors), ctx);

        verify(executor).executeReport(any(), any(), any(), any(), eq(errorRole), any(), any());
        // The policy decides on who is really asking.
        verify(policy).apply(any(), eq(ctx));
    }

    @ParameterizedTest
    @CsvSource({"ADMIN, false, true", "ADMIN, true, false", "EDITOR, false, false", "VIEWER, false, false"})
    void onlyAnAdminLearnsWhyTheStoredSqlIsRejected(Role role, boolean genericErrors, boolean details) {
        ApiException e = catchThrowableOfType(ApiException.class, () -> service().runReport(
                request(QueryEntry.REPORT_DATA, BROKEN_DATASET, genericErrors),
                QueryContext.ofReport(7, role, QueryEntry.REPORT_DATA, 501L)));

        assertThat(e.code()).isEqualTo(ErrorCode.SQL_NOT_ALLOWED);
        assertThat(e.details() != null).isEqualTo(details);
        assertThat(e.getCause()).isNull();
        if (!details) {
            assertThat(e.getMessage()).isEqualTo("SQL 数据集的查询语句没有通过安全校验，请联系管理员处理");
        }
        verifyNoInteractions(executor);
    }

    @Test
    void aMissingColumnOfATableTellsToSyncAgain() {
        executorStopsAt(2, new ApiException(ErrorCode.QUERY_FAILED, "column gone", new QueryFailedDetails("42703")));

        assertThatThrownBy(() -> service().runReport(request(TABLE_DATASET), CTX)).isInstanceOf(ApiException.class)
                .hasMessage("表 sample.orders 在数据源里已不存在或结构已变化，请重新同步元数据");
        assertThatThrownBy(() -> service().runReport(request(SQL_DATASET), CTX)).isInstanceOf(ApiException.class)
                .hasMessage("column gone");
    }

    // ---- the log -----------------------------------------------------------------------------------------------------

    private static String fingerprint(ReportStatement statement) {
        return SqlFingerprint.of(statement.sql().sql()).sha256();
    }

    @Test
    void aSourceHasOneLogLineWithEveryFingerprint(CapturedOutput output) {
        executorStopsAt(0, rows(5, 2, 1));

        service().runReport(request(SQL_DATASET), CTX);

        List<ReportStatement> statements = executed();
        assertThat(logLine(output, "query.executed")).contains("entry=REPORT_DATA datasourceId=42 sourceKind=SQL"
                + " datasetId=99 chartId=- dashboardId=- durationMs=", " rowCount=8 truncated=false paramCount=1 sqlLength="
                + statements.getFirst().sql().sql().length() + " sqlSha256=" + fingerprint(statements.getFirst())
                + " statementCount=3 extraSqlSha256=" + statements.stream().skip(1)
                        .map(QueryServiceReportTest::fingerprint).collect(Collectors.joining(",")) + " reportId=501");
        assertThat(output.getAll()).doesNotContain("query.failed", "SELECT", "nowhere");
    }

    @Test
    void aPreviewHasNoReportId(CapturedOutput output) {
        executorStopsAt(0, rows(1));
        ReportQuery request = new ReportQuery(QueryEntry.REPORT_PREVIEW, TABLE_DATASET, List.of(), List.of(),
                List.of(new ReportQuery.UniqueValue(List.of(), "a1", 101)), false);

        service().runReport(request, QueryContext.ofReport(7, Role.ADMIN, QueryEntry.REPORT_PREVIEW, null));

        assertThat(logLine(output, "query.executed"))
                .contains("entry=REPORT_PREVIEW ", " statementCount=1 extraSqlSha256=- reportId=-");
    }

    /** 0 stands for none in particular: no connection, or levels that do not fit together. */
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3})
    void aFailureIsLoggedWithTheStatementItIsAbout(int position, CapturedOutput output) {
        ApiException failure = new ApiException(ErrorCode.REPORT_TOO_LARGE);
        executorStopsAt(position, failure);

        assertThatThrownBy(() -> service().runReport(request(TABLE_DATASET), CTX)).isSameAs(failure);

        assertThat(logLine(output, "query.failed")).contains("entry=REPORT_DATA datasourceId=42 sourceKind=TABLE datasetId=98",
                " error=REPORT_TOO_LARGE sqlState= paramCount=1 ",
                " sqlSha256=" + fingerprint(executed().get(Math.max(position - 1, 0))) + " statementIndex=" + position
                        + " reportId=501").doesNotContain("statementCount", "extraSqlSha256");
        assertThat(output.getAll()).doesNotContain("query.executed", "nowhere");
    }

    @Test
    void aLevelWhoseSqlCannotBeGeneratedIsLoggedWithoutOne(CapturedOutput output) {
        int[] calls = {0};
        SqlGenerator failsOnSecond = (ir, kind) -> {
            if (++calls[0] == 2) {
                throw new IllegalStateException("cannot generate");
            }
            return generator.generate(ir, kind);
        };

        assertThatThrownBy(() -> service(new NoopQueryPolicy(), failsOnSecond).runReport(request(TABLE_DATASET), CTX))
                .isInstanceOf(IllegalStateException.class);

        verifyNoInteractions(executor);
        assertThat(logLine(output, "query.failed")).contains("error=IllegalStateException sqlState= paramCount=0"
                + " sqlLength=0 sqlSha256=- statementIndex=2 reportId=501");
    }

    // ---- several sources (#589 implements them) ----------------------------------------------------------------------

    @Test
    void oneSourceWithoutAlignmentsIsReadAsBefore() {
        ReportRows rows = rows(1, 1, 1);
        executorStopsAt(0, rows);
        QueryService service = service();

        Map<String, ReportRows> bySource = service.runReport(new ReportSourcesQuery(
                List.of(new SourceQuery("s1", request(TABLE_DATASET))), List.of(), service.reportTimeBudget()), CTX);

        assertThat(bySource).containsOnlyKeys("s1");
        assertThat(bySource.get("s1")).isSameAs(rows);
    }

    @Test
    void severalSourcesAndAlignmentsAreRefusedBeforeAnythingIsRead() {
        List<SourceQuery> sources = List.of(new SourceQuery("s1", request(TABLE_DATASET)),
                new SourceQuery("s2", request(TABLE_DATASET)));
        QueryService service = service();

        for (List<Alignment> alignments : List.of(List.<Alignment>of(),
                List.of(new Alignment("a3", "s1", List.of("s2"))))) {
            ReportSourcesQuery request = new ReportSourcesQuery(sources, alignments, service.reportTimeBudget());
            assertThatThrownBy(() -> service.runReport(request, CTX)).isInstanceOf(UnsupportedOperationException.class);
        }
        verifyNoInteractions(datasets, catalog, executor);
    }

    /** Failing for a group that is not shown would be wrong, and so would ignoring the mark (#589). */
    @Test
    void aUniqueValueToBeMarkedIsRefusedBeforeAnythingIsRead() {
        ReportQuery request = new ReportQuery(QueryEntry.REPORT_DATA, TABLE_DATASET, List.of(), List.of(),
                List.of(new ReportQuery.UniqueValue(List.of(), "a1", 101, true)), false);
        QueryService service = service();

        assertThatThrownBy(() -> service.runReport(request, CTX)).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> service.runReport(new ReportSourcesQuery(List.of(new SourceQuery("s1", request)),
                List.of(), service.reportTimeBudget()), CTX)).isInstanceOf(UnsupportedOperationException.class);
        verifyNoInteractions(datasets, catalog, executor);
    }

    @Test
    void sourcesOfAnotherEntryThanTheContextAreABug() {
        ReportQuery preview = request(QueryEntry.REPORT_PREVIEW, TABLE_DATASET, false);
        QueryService service = service();
        ReportSourcesQuery request = new ReportSourcesQuery(List.of(new SourceQuery("s1", preview)), List.of(),
                service.reportTimeBudget());

        assertThatThrownBy(() -> service.runReport(request, CTX)).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(datasets, catalog, executor);
    }

    @Test
    void theBudgetOfAReportIsTheQueryTimeoutAndNewEachTime() {
        QueryService service = service();
        service.reportTimeBudget().spend(Duration.ofSeconds(5));

        assertThat(service.reportTimeBudget().remaining()).isEqualTo(Duration.ofSeconds(17));
    }

    @Test
    void renumberingByValueIsNotThereYet() {
        assertThatThrownBy(() -> rows(1).alignedByValue("a3", new Object[] {"x"}, "s2"))
                .isInstanceOf(UnsupportedOperationException.class);
    }
}
