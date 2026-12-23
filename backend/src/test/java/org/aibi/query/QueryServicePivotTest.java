package org.aibi.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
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
import org.aibi.datasource.api.DatasourceCatalog;
import org.aibi.datasource.api.DatasourceHandle;
import org.aibi.datasource.api.SourceMetadata;
import org.aibi.query.exec.PivotRows;
import org.aibi.query.exec.PivotStatement;
import org.aibi.query.exec.QueryExecutor;
import org.aibi.query.exec.QueryFailedDetails;
import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.Condition;
import org.aibi.query.ir.PivotLevel;
import org.aibi.query.ir.Projection;
import org.aibi.query.ir.QueryIr;
import org.aibi.query.ir.SortKey;
import org.aibi.query.plan.AstSqlGenerator;
import org.aibi.query.policy.NoopQueryPolicy;
import org.aibi.query.policy.QueryPolicy;
import org.aibi.query.request.ExtraFilter;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.ColumnKind;
import org.aibi.query.result.PivotTotals;
import org.aibi.query.result.QueryResult;
import org.aibi.query.result.ResultColumn;
import org.aibi.query.spec.ChartSpecParser;
import org.aibi.query.spec.FilterOperator;
import org.aibi.query.spec.ResolvedSpec;
import org.aibi.query.spec.SpecValidator;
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
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Pivot tables in {@code QueryService} (架构 §2.6.5): one policy call per request, whose result reaches every level; one
 * result; one log line. The executor is a mock, see {@code PivotQueryIT} for the real one.
 */
@ExtendWith(OutputCaptureExtension.class)
class QueryServicePivotTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final long DATASOURCE = 42;
    private static final long TABLE_DATASET = 98;
    private static final long SQL_DATASET = 99;
    private static final int MAX_ROWS = 10000;
    private static final QueryContext CTX = new QueryContext(7, Role.EDITOR, QueryEntry.DASHBOARD_CHART_DATA, 301L, 401L);
    private static final ExtraFilter EXTRA = new ExtraFilter(103, FilterOperator.IN, List.of("web", "store"), 0);

    DatasourceCatalog catalog = mock(DatasourceCatalog.class);
    QueryExecutor executor = mock(QueryExecutor.class);
    DatasetLookup datasets = mock(DatasetLookup.class);
    AstSqlGenerator generator = new AstSqlGenerator();

    @BeforeEach
    void setUp() {
        List<DatasetLookup.Field> fields = List.of(field(101, "region", DataType.STRING),
                field(102, "city", DataType.STRING), field(103, "channel", DataType.STRING),
                field(104, "order_date", DataType.DATE), field(105, "product", DataType.STRING),
                field(106, "amount", DataType.DECIMAL));
        when(datasets.find(TABLE_DATASET)).thenReturn(Optional.of(new DatasetLookup.Dataset(TABLE_DATASET, DATASOURCE,
                DatasetKind.TABLE, "sample", "orders", null, fields)));
        when(datasets.find(SQL_DATASET)).thenReturn(Optional.of(new DatasetLookup.Dataset(SQL_DATASET, DATASOURCE,
                DatasetKind.SQL, null, null, "SELECT region, city, channel, order_date, product, amount FROM \"sample\".\"orders\"", fields)));
        useDatasource(DatabaseKind.POSTGRESQL);
    }

    private static DatasetLookup.Field field(long id, String name, DataType type) {
        return new DatasetLookup.Field(id, name, (int) id, type, false, name, FieldRole.DIMENSION, null, false);
    }

    private void useDatasource(DatabaseKind kind) {
        when(catalog.find(DATASOURCE)).thenReturn(Optional.of(new DatasourceHandle(DATASOURCE, kind,
                ZoneId.of("UTC"), new ConnectionIdentity("db.example", 5432, "sample", "bi_reader"))));
    }

    private QueryService service(QueryPolicy policy) {
        return new QueryService(catalog, policy, generator, executor, new QueryProperties(17, MAX_ROWS, 1000),
                mock(SourceMetadata.class), datasets);
    }

    private static JsonNode spec(long datasetId) {
        return JSON.readTree("""
                {"specVersion": 1, "datasetId": %d, "chartType": "PIVOT",
                 "dimensions": [{"fieldId": 101}, {"fieldId": 102}, {"fieldId": 105}],
                 "series": [{"fieldId": 104, "timeGrain": "QUARTER"}, {"fieldId": 103}],
                 "measures": [{"fieldId": 106, "aggregation": "SUM"}, {"fieldId": 106, "aggregation": "AVG"}],
                 "filters": [{"fieldId": 101, "operator": "NE", "values": ["nowhere"]}],
                 "limit": 50}
                """.formatted(datasetId));
    }

    /** {@code QueryService.validateSpec} without its check for available chart types: {@code PIVOT} is still closed. */
    private ResolvedSpec resolve(JsonNode spec) {
        return SpecValidator.validate(ChartSpecParser.parse(spec), datasets, MAX_ROWS);
    }

    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void thePolicyRunsOnceOnTheFinestLevelAndItsRewriteReachesEveryStatement(DatabaseKind kind) {
        useDatasource(kind);
        QueryPolicy policy = mock(QueryPolicy.class);
        when(policy.apply(any(), any())).thenAnswer(call -> {
            QueryIr ir = call.<QueryIr>getArgument(0).withAddedFilter(new Condition.Compare(
                    ColumnRef.of("tenant", DataType.STRING), Condition.Operator.EQ, "only-this-tenant"));
            assertThat(ir.projection()).isInstanceOfSatisfying(Projection.Aggregated.class,
                    p -> assertThat(p.dimensions()).hasSize(5));
            return new QueryIr(ir.datasourceId(), ir.source(), ir.projection(), ir.filter(), ir.sorts(), 20);
        });

        QueryService.PivotPlan plan = service(policy).planPivot(resolve(spec(TABLE_DATASET)), List.of(EXTRA), CTX);

        verify(policy, times(1)).apply(any(), eq(CTX));
        verifyNoInteractions(executor);
        assertThat(plan.datasource().kind()).isEqualTo(kind);
        assertThat(plan.levels()).hasSize(8);
        for (PivotLevel level : plan.levels()) {
            RenderedSql sql = generator.generate(level.ir(), plan.datasource().kind());
            // The spec's own filter, the dashboard's and the policy's, in every statement.
            assertThat(sql.params()).containsExactly("nowhere", "web", "store", "only-this-tenant");
            assertThat(sql.sql()).contains("tenant").endsWith(level.isColumnTotals() ? " LIMIT 101" : " LIMIT 21");
            assertThat(sql.sql().split("DENSE_RANK\\(\\) OVER", -1))
                    .hasSize(level.projection().aggregated().dimensions().size() + 1);
            // All dimensions but the quarter are texts; PostgreSQL sorts them as a whole.
            long texts = level.projection().aggregated().dimensions().stream().filter(d -> d.timeGrain() == null).count();
            assertThat(sql.sql().split("CHAR_LENGTH\\(`\\w+`\\) > 256 THEN 1 END\\) OVER \\(\\)", -1))
                    .hasSize(kind == DatabaseKind.POSTGRESQL ? 1 : (int) texts + 1);
        }
    }

    @Test
    void sqlDatasetsAreTheSourceOfEveryLevel() {
        QueryPolicy policy = spy(new NoopQueryPolicy());

        QueryService.PivotPlan plan = service(policy).planPivot(resolve(spec(SQL_DATASET)), List.of(), CTX);

        verify(policy, times(1)).apply(any(), any());
        assertThat(plan.levels()).hasSize(8).allSatisfy(level ->
                assertThat(generator.generate(level.ir(), DatabaseKind.POSTGRESQL).sql())
                        .contains("FROM (SELECT region, city, channel, order_date, product, amount FROM \"sample\".\"orders\") AS \"t\""));
    }

    @Test
    void aPolicyThatChangesTheProjectionOrTheSortsIsABug() {
        ResolvedSpec resolved = resolve(spec(TABLE_DATASET));
        QueryPolicy reordersMeasures = (ir, ctx) -> {
            Projection.Aggregated p = (Projection.Aggregated) ir.projection();
            return new QueryIr(ir.datasourceId(), ir.source(),
                    new Projection.Aggregated(p.dimensions(), p.measures().reversed()), ir.filter(), ir.sorts(), ir.limit());
        };
        QueryPolicy reversesASort = (ir, ctx) -> new QueryIr(ir.datasourceId(), ir.source(), ir.projection(), ir.filter(),
                ir.sorts().stream().map(s -> SortKey.desc(s.output())).toList(), ir.limit());

        for (QueryPolicy policy : List.of(reordersMeasures, reversesASort, (QueryPolicy) (ir, ctx) -> null)) {
            assertThatThrownBy(() -> service(policy).planPivot(resolved, List.of(), CTX))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    // ---- running (架构 §2.6.5 steps 5 to 7) ----------------------------------------------------------------------

    /** The executor's part: reports {@code position} as the current statement, then returns or throws. */
    private void executorStopsAt(int position, Object outcome) {
        when(executor.executePivot(any(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            call.<IntConsumer>getArgument(5).accept(position);
            if (outcome instanceof RuntimeException e) {
                throw e;
            }
            return outcome;
        });
    }

    private static String logLine(CapturedOutput output, String event) {
        List<String> lines = output.getAll().lines().filter(l -> l.contains(event)).toList();
        assertThat(lines).hasSize(1);
        return lines.getFirst();
    }

    private String fingerprint(PivotLevel level) {
        return SqlFingerprint.of(generator.generate(level.ir(), DatabaseKind.POSTGRESQL).sql()).sha256();
    }

    @Test
    void theResultHasTheColumnsOfTheCellsAndTheRequestOneLogLine(CapturedOutput output) {
        QueryPolicy policy = spy(new NoopQueryPolicy());
        ResolvedSpec resolved = resolve(spec(SQL_DATASET));
        List<List<Object>> cells = List.of(List.of("east", "a", "p", LocalDate.of(2026, 1, 1), "web", 1, 2));
        PivotTotals total = new PivotTotals(0, false, false, List.of(List.of(1, 2)));
        executorStopsAt(0, new PivotRows(cells, true, List.of(total)));
        List<PivotLevel> levels = service(new NoopQueryPolicy()).planPivot(resolved, List.of(EXTRA), CTX).levels();

        QueryResult result = service(policy).runChart(resolved, List.of(EXTRA), CTX);

        verify(policy, times(1)).apply(any(), any());
        assertThat(result.columns()).extracting(ResultColumn::key).containsExactly("d0", "d1", "d2", "s0", "s1", "m0", "m1");
        assertThat(result.columns()).extracting(ResultColumn::kind).startsWith(ColumnKind.DIMENSION)
                .contains(ColumnKind.SERIES, ColumnKind.MEASURE).doesNotContain(ColumnKind.COLUMN);
        assertThat(result.rows()).isEqualTo(cells);
        assertThat(result.truncated()).isTrue();
        assertThat(result.limit()).isEqualTo(50);
        assertThat(result.totals()).containsExactly(total);
        assertThat(result.ignoredFilterIds()).isNull();

        List<PivotStatement> statements = levels.stream()
                .map(l -> new PivotStatement(l, generator.generate(l.ir(), DatabaseKind.POSTGRESQL))).toList();
        verify(executor).executePivot(any(), eq(statements), eq(Duration.ofSeconds(17)), eq(Role.EDITOR),
                eq(levels.getFirst().ir().source()), any());
        // The first level is the column totals, the second the cells.
        assertThat(levels.get(1).finest()).isTrue();
        RenderedSql finest = statements.get(1).sql();
        String extra = levels.stream().filter(l -> !l.finest()).map(this::fingerprint).collect(Collectors.joining(","));
        assertThat(logLine(output, "query.executed")).contains("entry=DASHBOARD_CHART_DATA datasourceId=42 sourceKind=SQL"
                + " datasetId=99 chartId=301 dashboardId=401 durationMs=", " rowCount=1 truncated=true paramCount=3 sqlLength="
                + finest.sql().length() + " sqlSha256=" + fingerprint(levels.get(1)) + " statementCount=8 extraSqlSha256=" + extra);
        assertThat(output.getAll()).doesNotContain("query.failed", "SELECT", "nowhere");
    }

    /** One row dimension without subtotals or totals: only the cells are queried. */
    @Test
    void withoutOtherStatementsTheirFingerprintsAreADash(CapturedOutput output) {
        executorStopsAt(0, new PivotRows(List.of(), false, List.of()));
        ResolvedSpec resolved = resolve(JSON.readTree("""
                {"specVersion": 1, "datasetId": 98, "chartType": "PIVOT", "dimensions": [{"fieldId": 101}],
                 "measures": [{"fieldId": 106, "aggregation": "SUM"}], "options": {"showColumnTotals": false}}
                """));

        QueryResult result = service(new NoopQueryPolicy()).runChart(resolved, List.of(), CTX);

        assertThat(result.totals()).isEmpty();
        assertThat(logLine(output, "query.executed")).contains(" statementCount=1 extraSqlSha256=-");
    }

    /** 0 stands for none in particular: no connection, or levels that do not fit together. */
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3, 8})
    void aFailureIsLoggedWithTheStatementItIsAbout(int position, CapturedOutput output) {
        ResolvedSpec resolved = resolve(spec(TABLE_DATASET));
        ApiException failure = new ApiException(ErrorCode.QUERY_TIMEOUT);
        executorStopsAt(position, failure);
        List<PivotLevel> levels = service(new NoopQueryPolicy()).planPivot(resolved, List.of(), CTX).levels();

        assertThatThrownBy(() -> service(new NoopQueryPolicy()).runChart(resolved, List.of(), CTX)).isSameAs(failure);

        PivotLevel level = levels.get(position == 0 ? 1 : position - 1);
        String line = logLine(output, "query.failed");
        assertThat(line).contains("sourceKind=TABLE datasetId=98 chartId=301 dashboardId=401 durationMs=",
                " error=QUERY_TIMEOUT sqlState= paramCount=1 sqlLength=", " sqlSha256=" + fingerprint(level)
                        + " statementIndex=" + position).doesNotContain("statementCount", "extraSqlSha256");
        assertThat(output.getAll()).doesNotContain("query.executed", "nowhere");
    }

    @Test
    void aLevelWhoseSqlCannotBeGeneratedIsLoggedWithoutOne(CapturedOutput output) {
        SqlGenerator failsOnThird = new SqlGenerator() {
            private int calls;

            @Override
            public RenderedSql generate(QueryIr ir, DatabaseKind kind) {
                if (++calls == 3) {
                    throw new IllegalStateException("cannot generate");
                }
                return generator.generate(ir, kind);
            }
        };
        QueryService service = new QueryService(catalog, new NoopQueryPolicy(), failsOnThird, executor,
                new QueryProperties(17, MAX_ROWS, 1000), mock(SourceMetadata.class), datasets);

        assertThatThrownBy(() -> service.runChart(resolve(spec(TABLE_DATASET)), List.of(), CTX))
                .isInstanceOf(IllegalStateException.class);

        verifyNoInteractions(executor);
        assertThat(logLine(output, "query.failed"))
                .contains("error=IllegalStateException sqlState= paramCount=0 sqlLength=0 sqlSha256=- statementIndex=3");
    }

    /** A table changed since the sync: the hint of single-table datasets applies to every level. */
    @Test
    void aMissingColumnTellsToSyncAgain() {
        executorStopsAt(4, new ApiException(ErrorCode.QUERY_FAILED, "column gone", new QueryFailedDetails("42703")));

        assertThatThrownBy(() -> service(new NoopQueryPolicy()).runChart(resolve(spec(TABLE_DATASET)), List.of(), CTX))
                .isInstanceOf(ApiException.class).hasMessage("表 sample.orders 在数据源里已不存在或结构已变化，请重新同步元数据");
    }

    @Test
    void onlyPivotTablesHaveLevels() {
        ResolvedSpec bar = resolve(JSON.readTree("""
                {"specVersion": 1, "datasetId": 98, "chartType": "BAR", "dimensions": [{"fieldId": 101}],
                 "measures": [{"fieldId": 106, "aggregation": "SUM"}]}
                """));

        assertThatThrownBy(() -> service(new NoopQueryPolicy()).planPivot(bar, List.of(), CTX))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void pivotTablesStayClosedToRequests() {
        assertThatThrownBy(() -> service(new NoopQueryPolicy()).validateSpec(spec(TABLE_DATASET)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.CHART_SPEC_INVALID));
    }
}
