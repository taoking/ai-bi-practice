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

import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.security.Role;
import org.aibi.common.type.DataType;
import org.aibi.datasource.api.ConnectionIdentity;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.api.DatasourceCatalog;
import org.aibi.datasource.api.DatasourceHandle;
import org.aibi.datasource.api.SourceMetadata;
import org.aibi.query.exec.QueryExecutor;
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
import org.aibi.query.spec.ChartSpecParser;
import org.aibi.query.spec.FilterOperator;
import org.aibi.query.spec.ResolvedSpec;
import org.aibi.query.spec.SpecValidator;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.query.spi.FieldRole;
import org.aibi.query.sql.render.RenderedSql;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** {@code QueryService.planPivot} (架构 §2.6.5): one policy call per request, whose result reaches every level. */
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
