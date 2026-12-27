package org.aibi.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.common.security.Role;
import org.aibi.common.type.DataType;
import org.aibi.datasource.api.ConnectionIdentity;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.api.DatasourceAccess;
import org.aibi.datasource.api.DatasourceCatalog;
import org.aibi.datasource.api.DatasourceHandle;
import org.aibi.datasource.api.SourceMetadata;
import org.aibi.query.exec.ExecutionResult;
import org.aibi.query.exec.PivotRows;
import org.aibi.query.exec.PivotStatement;
import org.aibi.query.exec.QueryExecutor;
import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.Condition;
import org.aibi.query.ir.QueryIr;
import org.aibi.query.plan.AstSqlGenerator;
import org.aibi.query.policy.NoopQueryPolicy;
import org.aibi.query.policy.QueryPolicy;
import org.aibi.query.request.ChartQuery;
import org.aibi.query.request.ExtraFilter;
import org.aibi.query.request.ExtraFilterException;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.GeneratedSql;
import org.aibi.query.result.GeneratedSqlParam;
import org.aibi.query.result.GeneratedSqlStatement;
import org.aibi.query.spec.FilterOperator;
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
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code QueryService.generateSql} (PRD US-94, 架构 §2.6.4) with the real {@link SqlGuard} and SQL generator; only the
 * executor, which owns the connections, is a mock.
 */
@ExtendWith(OutputCaptureExtension.class)
class QueryServiceGenerateSqlTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final long DATASOURCE = 42;
    private static final long TABLE_DATASET = 98;
    private static final long SQL_DATASET = 99;
    private static final String SECRET_LITERAL = "SECRET_SQL_PHONE_13900139000";
    private static final String SECRET_VALUE = "secret-filter-value-7731";
    private static final String USER_SQL =
            "SELECT region, amount, created_at FROM \"sample\".\"orders\" WHERE phone = '" + SECRET_LITERAL + "'";
    private static final Pattern FINGERPRINT = Pattern.compile("paramCount=\\d+ sqlLength=\\d+ sqlSha256=[0-9a-f]{16}");

    DatasourceCatalog catalog = mock(DatasourceCatalog.class);
    DatasourceAccess access = mock(DatasourceAccess.class);
    QueryPolicy policy = spy(new NoopQueryPolicy());
    SqlGenerator generator = spy(new AstSqlGenerator());
    QueryExecutor executor = mock(QueryExecutor.class);
    SourceMetadata metadata = mock(SourceMetadata.class);
    DatasetLookup datasets = mock(DatasetLookup.class);
    SqlGuard sqlGuard = spy(new SqlGuard());

    @BeforeEach
    void setUp() {
        when(access.canUse(any(), anyLong())).thenReturn(true);
        useDatasource(DatabaseKind.POSTGRESQL);
        when(datasets.find(TABLE_DATASET)).thenReturn(Optional.of(new DatasetLookup.Dataset(TABLE_DATASET, DATASOURCE,
                DatasetKind.TABLE, "sample", "orders", null, fields())));
        useSqlDataset(USER_SQL);
        when(executor.execute(any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(new ExecutionResult(List.of(), false));
    }

    private void useDatasource(DatabaseKind kind) {
        when(catalog.find(DATASOURCE)).thenReturn(Optional.of(new DatasourceHandle(DATASOURCE, kind,
                ZoneId.of("Asia/Shanghai"), new ConnectionIdentity("db.example", 5432, "sample", "bi_reader"))));
    }

    private void useSqlDataset(String sql) {
        when(datasets.find(SQL_DATASET)).thenReturn(Optional.of(new DatasetLookup.Dataset(SQL_DATASET, DATASOURCE,
                DatasetKind.SQL, null, null, sql, fields())));
    }

    private static List<DatasetLookup.Field> fields() {
        return List.of(
                new DatasetLookup.Field(102, "region", 1, DataType.STRING, false, "大区", FieldRole.DIMENSION, null, false),
                new DatasetLookup.Field(103, "amount", 2, DataType.DECIMAL, false, "销售额", FieldRole.MEASURE,
                        Aggregation.SUM, false),
                new DatasetLookup.Field(104, "created_at", 3, DataType.DATETIME, false, "下单时间",
                        FieldRole.DIMENSION, null, false),
                new DatasetLookup.Field(105, "city", 4, DataType.STRING, false, "城市", FieldRole.DIMENSION, null, false),
                new DatasetLookup.Field(106, "channel", 5, DataType.STRING, false, "渠道", FieldRole.DIMENSION, null,
                        false));
    }

    private QueryService service() {
        return service(policy, 10000);
    }

    private QueryService service(QueryPolicy policy, int maxRows) {
        return new QueryService(catalog, access, policy, generator, executor, new QueryProperties(17, maxRows, 1000), metadata,
                datasets, sqlGuard);
    }

    /** Filters that bind a string, a wildcard pattern, a precise decimal and date-times. */
    private static JsonNode spec(long datasetId) {
        return JSON.readerFor(JsonNode.class)
                .with(tools.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).readValue("""
                {"specVersion": 1, "datasetId": %d, "chartType": "BAR",
                 "dimensions": [{"fieldId": 102}],
                 "measures": [{"fieldId": 103, "aggregation": "SUM"}],
                 "filters": [{"fieldId": 102, "operator": "NE", "values": ["%s"]},
                             {"fieldId": 102, "operator": "CONTAINS", "values": ["50%%"]},
                             {"fieldId": 103, "operator": "GTE", "values": [12345678901234567890.123456789]},
                             {"fieldId": 104, "operator": "GTE", "values": ["2026-01-05"]}],
                 "limit": 50}
                """.formatted(datasetId, SECRET_VALUE));
    }

    private static boolean onDashboard(QueryEntry entry) {
        return entry == QueryEntry.DASHBOARD_CHART_DATA || entry == QueryEntry.DASHBOARD_CHART_EXPORT;
    }

    private static ChartQuery request(QueryEntry entry, long datasetId) {
        return new ChartQuery(entry, spec(datasetId), !onDashboard(entry) ? List.of()
                : List.of(new ExtraFilter(102, FilterOperator.IN, List.of("华东", "华北"), 0)));
    }

    private static QueryContext ctx(Role role, QueryEntry entry) {
        return switch (entry) {
            case CHART_DATA, CHART_EXPORT -> new QueryContext(7, role, entry, 301L, null);
            case DASHBOARD_CHART_DATA, DASHBOARD_CHART_EXPORT -> new QueryContext(7, role, entry, 301L, 401L);
            default -> new QueryContext(7, role, entry);
        };
    }

    private static QueryContext preview(Role role) {
        return ctx(role, QueryEntry.CHART_PREVIEW);
    }

    private static List<String> lines(CapturedOutput output, String event) {
        return output.getAll().lines().filter(l -> l.contains(event)).toList();
    }

    private static String fingerprint(String line) {
        Matcher matcher = FINGERPRINT.matcher(line);
        assertThat(matcher.find()).as(line).isTrue();
        return matcher.group();
    }

    private void assertForbidden(ChartQuery request, QueryContext ctx, String message) {
        assertThatThrownBy(() -> service().generateSql(request, ctx))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.FORBIDDEN);
                    assertThat(e.getMessage()).isEqualTo(message);
                    assertThat(e.details()).isNull();
                    assertThat(e.getCause()).isNull();
                });
        verifyNoInteractions(catalog, sqlGuard, policy, generator, executor);
    }

    // ---- same statement as run, one policy call, no execution ----------------------------------

    @ParameterizedTest
    @EnumSource(value = QueryEntry.class, names = {"CHART_PREVIEW", "CHART_DATA", "DASHBOARD_CHART_DATA",
            "CHART_EXPORT", "DASHBOARD_CHART_EXPORT"})
    void tableDatasetSqlAndParamsAreExactlyWhatRunExecutes(QueryEntry entry, CapturedOutput output) {
        assertSameAsRun(entry, TABLE_DATASET, Role.EDITOR, output);
    }

    @ParameterizedTest
    @EnumSource(value = QueryEntry.class, names = {"CHART_PREVIEW", "CHART_DATA", "DASHBOARD_CHART_DATA",
            "CHART_EXPORT", "DASHBOARD_CHART_EXPORT"})
    void sqlDatasetSqlAndParamsAreExactlyWhatRunExecutes(QueryEntry entry, CapturedOutput output) {
        assertSameAsRun(entry, SQL_DATASET, Role.ADMIN, output);
    }

    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void everyDialectGeneratesWhatItRuns(DatabaseKind kind, CapturedOutput output) {
        useDatasource(kind);
        assertThat(assertSameAsRun(QueryEntry.CHART_DATA, TABLE_DATASET, Role.ADMIN, output).datasourceType())
                .isEqualTo(kind);
    }

    private GeneratedSql assertSameAsRun(QueryEntry entry, long datasetId, Role role, CapturedOutput output) {
        ChartQuery request = request(entry, datasetId);
        QueryContext ctx = ctx(role, entry);

        GeneratedSql generated = service().generateSql(request, ctx);

        verify(policy, times(1)).apply(any(), eq(ctx));
        verifyNoInteractions(executor, metadata);

        service().run(request, ctx);

        ArgumentCaptor<RenderedSql> executed = ArgumentCaptor.forClass(RenderedSql.class);
        verify(executor).execute(any(), executed.capture(), any(), eq(generated.limit()), any(), any(), any());
        assertThat(generated.sql()).isEqualTo(executed.getValue().sql());
        List<GeneratedSqlParam> bound = new ArrayList<>();
        for (Object value : executed.getValue().params()) {
            bound.add(GeneratedSqlParam.of(bound.size() + 1, value));
        }
        assertThat(generated.params()).isNotEmpty().isEqualTo(bound);

        // The fingerprint identifies the statement in the query log (US-94).
        String viewed = lines(output, "query.sql_viewed").getFirst();
        String run = lines(output, "query.executed").getFirst();
        assertThat(fingerprint(viewed)).isEqualTo(fingerprint(run)).endsWith("sqlSha256=" + generated.sqlSha256());
        return generated;
    }

    // ---- pivot tables: every statement (架构 §2.6.4, §2.6.5) -------------------------------------

    /** Three row dimensions, a column dimension and all options on: the most statements there can be. */
    private static ChartQuery pivotRequest(QueryEntry entry, long datasetId) {
        JsonNode spec = JSON.readTree("""
                {"specVersion": 1, "datasetId": %d, "chartType": "PIVOT",
                 "dimensions": [{"fieldId": 102}, {"fieldId": 105}, {"fieldId": 104, "timeGrain": "MONTH"}],
                 "series": [{"fieldId": 106}],
                 "measures": [{"fieldId": 103, "aggregation": "SUM"}, {"fieldId": 103, "aggregation": "AVG"},
                              {"fieldId": 103, "aggregation": "MAX"}],
                 "filters": [{"fieldId": 102, "operator": "NE", "values": ["%s"]}],
                 "limit": 50}
                """.formatted(datasetId, SECRET_VALUE));
        return new ChartQuery(entry, spec, !onDashboard(entry) ? List.of()
                : List.of(new ExtraFilter(102, FilterOperator.IN, List.of("华东", "华北"), 0)));
    }

    private static List<GeneratedSqlParam> bound(RenderedSql sql) {
        List<GeneratedSqlParam> bound = new ArrayList<>();
        for (Object value : sql.params()) {
            bound.add(GeneratedSqlParam.of(bound.size() + 1, value));
        }
        return bound;
    }

    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void everyStatementOfAPivotTableIsExactlyWhatRunExecutes(DatabaseKind kind, CapturedOutput output) {
        useDatasource(kind);
        when(executor.executePivot(any(), any(), any(), any(), any(), any()))
                .thenReturn(new PivotRows(List.of(), false, List.of()));
        ChartQuery request = pivotRequest(QueryEntry.DASHBOARD_CHART_DATA, TABLE_DATASET);
        QueryContext ctx = ctx(Role.EDITOR, QueryEntry.DASHBOARD_CHART_DATA);

        GeneratedSql generated = service().generateSql(request, ctx);

        verify(policy, times(1)).apply(any(), any());
        verifyNoInteractions(executor, metadata);

        service().run(request, ctx);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<PivotStatement>> captor = ArgumentCaptor.forClass(List.class);
        verify(executor).executePivot(any(), captor.capture(), any(), any(), any(), any());
        List<PivotStatement> executed = captor.getValue();
        PivotStatement finest = executed.stream().filter(s -> s.level().finest()).findFirst().orElseThrow();
        assertThat(generated.sql()).isEqualTo(finest.sql().sql());
        assertThat(generated.params()).hasSize(3).isEqualTo(bound(finest.sql()));
        assertThat(generated.datasourceType()).isEqualTo(kind);
        assertThat(generated.limit()).isEqualTo(50);
        assertThat(generated.additionalStatements()).isEqualTo(executed.stream().filter(s -> s != finest)
                .map(s -> new GeneratedSqlStatement(s.level().rowDimensionCount(), s.level().bySeries(), s.sql().sql(),
                        bound(s.sql()), s.level().isColumnTotals() ? 66 : 50,
                        QueryServiceTest.expectedSha256(s.sql().sql()))).toList());
        assertThat(generated.additionalStatements()).extracting(s -> s.rowDimensionCount() + "/" + s.bySeries())
                .containsExactly("0/true", "3/false", "2/true", "2/false", "1/true", "1/false", "0/false");

        String extra = generated.additionalStatements().stream().map(GeneratedSqlStatement::sqlSha256)
                .collect(Collectors.joining(","));
        for (String event : List.of("query.sql_viewed", "query.executed")) {
            assertThat(lines(output, event)).singleElement().asString().contains("paramCount=3 sqlLength="
                    + generated.sql().length() + " sqlSha256=" + QueryServiceTest.expectedSha256(generated.sql())
                    + " statementCount=8 extraSqlSha256=" + extra);
        }
        assertThat(output.getAll()).doesNotContain("SELECT", SECRET_VALUE, "华东");
    }

    /** What the policy adds or lowers must show in every statement, not only in the cells'. */
    @Test
    void thePolicysRewriteIsPartOfEveryStatementOfAPivotTable() {
        QueryPolicy restricting = (ir, ctx) -> {
            QueryIr filtered = ir.withAddedFilter(new Condition.Compare(ColumnRef.of("region", DataType.STRING),
                    Condition.Operator.EQ, "only-this-region"));
            return new QueryIr(filtered.datasourceId(), filtered.source(), filtered.projection(), filtered.filter(),
                    filtered.sorts(), 20);
        };

        GeneratedSql generated = service(restricting, 10000)
                .generateSql(pivotRequest(QueryEntry.CHART_PREVIEW, TABLE_DATASET), preview(Role.EDITOR));

        assertThat(generated.limit()).isEqualTo(20);
        assertThat(generated.params()).extracting(GeneratedSqlParam::value).containsExactly(SECRET_VALUE, "only-this-region");
        assertThat(generated.additionalStatements()).hasSize(7).allSatisfy(statement -> {
            assertThat(statement.params()).isEqualTo(generated.params());
            assertThat(statement.limit()).isEqualTo(statement.rowDimensionCount() == 0 && statement.bySeries() ? 66 : 20);
            assertThat(statement.sql()).endsWith(" LIMIT " + (statement.limit() + 1));
        });
    }

    @Test
    void aPivotTableWithTheCellsOnlyHasAnEmptyListOfOtherStatements(CapturedOutput output) {
        JsonNode spec = JSON.readTree("""
                {"specVersion": 1, "datasetId": %d, "chartType": "PIVOT", "dimensions": [{"fieldId": 102}],
                 "measures": [{"fieldId": 103, "aggregation": "SUM"}], "options": {"showColumnTotals": false}}
                """.formatted(TABLE_DATASET));

        assertThat(service().generateSql(ChartQuery.preview(spec), preview(Role.EDITOR)).additionalStatements()).isEmpty();
        assertThat(lines(output, "query.sql_viewed")).singleElement().asString()
                .contains(" statementCount=1 extraSqlSha256=-");
    }

    @ParameterizedTest
    @EnumSource(value = QueryEntry.class, names = {"CHART_PREVIEW", "CHART_DATA", "DASHBOARD_CHART_DATA",
            "CHART_EXPORT", "DASHBOARD_CHART_EXPORT"})
    void theSqlOfAPivotTableIsRefusedLikeAnyOtherBeforeAnythingIsGenerated(QueryEntry entry, CapturedOutput output) {
        for (String sql : List.of(USER_SQL, "SELEC region FRM '" + SECRET_LITERAL)) {
            useSqlDataset(sql);
            assertForbidden(pivotRequest(entry, SQL_DATASET), ctx(Role.EDITOR, entry), "SQL 数据集的查询语句只有管理员能查看");
        }
        assertForbidden(pivotRequest(entry, TABLE_DATASET), ctx(Role.VIEWER, entry), ErrorCode.FORBIDDEN.defaultMessage());
        assertNothingLogged(output);
    }

    /** Nothing half done: a level that cannot be generated fails the whole request. */
    @Test
    void aPivotLevelThatCannotBeGeneratedFailsWithoutLogging(CapturedOutput output) {
        doCallRealMethod().doCallRealMethod().doThrow(new UnsupportedOperationException("not supported"))
                .when(generator).generate(any(), any());

        assertThatThrownBy(() -> service().generateSql(pivotRequest(QueryEntry.CHART_PREVIEW, TABLE_DATASET),
                preview(Role.EDITOR))).isInstanceOf(UnsupportedOperationException.class);
        verifyNoInteractions(executor);
        assertNothingLogged(output);
    }

    @Test
    void returnsTheStatementWithTextValuesAndTheDatasourceSettings() {
        GeneratedSql generated = service().generateSql(request(QueryEntry.DASHBOARD_CHART_DATA, TABLE_DATASET),
                ctx(Role.EDITOR, QueryEntry.DASHBOARD_CHART_DATA));

        assertThat(generated.sql()).contains("FROM \"sample\".\"orders\"", "LIMIT 51").doesNotContain(SECRET_VALUE);
        assertThat(generated.params()).containsExactly(
                new GeneratedSqlParam(1, DataType.STRING, SECRET_VALUE),
                new GeneratedSqlParam(2, DataType.STRING, "%50!%%"),
                new GeneratedSqlParam(3, DataType.DECIMAL, "12345678901234567890.123456789"),
                new GeneratedSqlParam(4, DataType.DATETIME, "2026-01-05T00:00:00"),
                new GeneratedSqlParam(5, DataType.STRING, "华东"),
                new GeneratedSqlParam(6, DataType.STRING, "华北"));
        assertThat(generated.datasourceType()).isEqualTo(DatabaseKind.POSTGRESQL);
        assertThat(generated.timezone()).isEqualTo("Asia/Shanghai");
        assertThat(generated.limit()).isEqualTo(50);
        assertThat(generated.sqlSha256()).isEqualTo(QueryServiceTest.expectedSha256(generated.sql()));
        assertThat(generated.ignoredFilterIds()).isNull();
    }

    @Test
    void thePolicysRewriteIsPartOfTheStatement() {
        QueryPolicy restricting = (ir, ctx) -> {
            QueryIr filtered = ir.withAddedFilter(new Condition.Compare(ColumnRef.of("region", DataType.STRING),
                    Condition.Operator.EQ, "only-this-region"));
            return new QueryIr(filtered.datasourceId(), filtered.source(), filtered.projection(), filtered.filter(),
                    filtered.sorts(), 20);
        };

        GeneratedSql generated = service(restricting, 10000)
                .generateSql(request(QueryEntry.CHART_PREVIEW, TABLE_DATASET), preview(Role.EDITOR));

        assertThat(generated.params()).extracting(GeneratedSqlParam::value).contains("only-this-region");
        assertThat(generated.limit()).isEqualTo(20);
        assertThat(generated.sql()).contains("LIMIT 21");
    }

    // ---- permission: denied unless allowed, before SqlGuard ------------------------------------

    @ParameterizedTest
    @EnumSource(value = QueryEntry.class, names = {"CHART_PREVIEW", "CHART_DATA", "DASHBOARD_CHART_DATA",
            "CHART_EXPORT", "DASHBOARD_CHART_EXPORT"})
    void anEditorIsRefusedOnASqlDatasetWithoutAnyTraceOfTheSql(QueryEntry entry, CapturedOutput output) {
        assertForbidden(request(entry, SQL_DATASET), ctx(Role.EDITOR, entry), "SQL 数据集的查询语句只有管理员能查看");
        assertThat(output.getAll()).doesNotContain("query.sql_viewed", "query.failed", "sqlLength", "sqlSha256", SECRET_LITERAL, SECRET_VALUE);
    }

    @Test
    void anEditorGets403RatherThanTheGuardsErrorOnBrokenOrForbiddenSql() {
        for (String broken : List.of("SELEC region FRM '" + SECRET_LITERAL, "DELETE FROM orders")) {
            useSqlDataset(broken);
            assertForbidden(request(QueryEntry.CHART_DATA, SQL_DATASET), ctx(Role.EDITOR, QueryEntry.CHART_DATA),
                    "SQL 数据集的查询语句只有管理员能查看");
        }
    }

    @ParameterizedTest
    @EnumSource(DatasetKind.class)
    void aViewerIsRefusedBeforeTheSpecIsRead(DatasetKind kind) {
        assertForbidden(request(QueryEntry.CHART_DATA, kind == DatasetKind.SQL ? SQL_DATASET : TABLE_DATASET),
                ctx(Role.VIEWER, QueryEntry.CHART_DATA), ErrorCode.FORBIDDEN.defaultMessage());
        assertForbidden(ChartQuery.preview(JSON.readTree("{}")), preview(Role.VIEWER),
                ErrorCode.FORBIDDEN.defaultMessage());
        verifyNoInteractions(datasets);
    }

    // ---- other failures: order and logs --------------------------------------------------------

    @Test
    void anInvalidSpecIs422BeforeTheDatasetKindIsChecked() {
        JsonNode unknownField = JSON.readTree("""
                {"specVersion": 1, "datasetId": %d, "chartType": "BAR", "dimensions": [{"fieldId": 999}],
                 "measures": [{"fieldId": 103, "aggregation": "SUM"}]}
                """.formatted(SQL_DATASET));

        assertThatThrownBy(() -> service().generateSql(ChartQuery.preview(unknownField), preview(Role.EDITOR)))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.CHART_SPEC_INVALID));
        verifyNoInteractions(sqlGuard, policy, generator, executor);
    }

    @Test
    void anAdminGetsTheGuardsErrorsAndNothingSensitiveIsLogged(CapturedOutput output) {
        ChartQuery request = request(QueryEntry.CHART_DATA, SQL_DATASET);
        QueryContext ctx = ctx(Role.ADMIN, QueryEntry.CHART_DATA);

        useSqlDataset("SELECT region FROM WHERE phone = '" + SECRET_LITERAL + "'");
        assertThatThrownBy(() -> service().generateSql(request, ctx)).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo(ErrorCode.SQL_PARSE_ERROR));
        useSqlDataset("SELECT pg_sleep(1) AS region FROM orders WHERE phone = '" + SECRET_LITERAL + "'");
        assertThatThrownBy(() -> service().generateSql(request, ctx)).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo(ErrorCode.SQL_NOT_ALLOWED));

        verifyNoInteractions(policy, generator, executor);
        assertNothingLogged(output);
    }

    @Test
    void anExtraFilterOfTheWrongTypeIsReportedToTheDashboardModule(CapturedOutput output) {
        ChartQuery request = ChartQuery.dashboardData(spec(TABLE_DATASET),
                List.of(new ExtraFilter(103, FilterOperator.EQ, List.of(SECRET_VALUE), 2)));

        assertThatThrownBy(() -> service().generateSql(request, ctx(Role.EDITOR, QueryEntry.DASHBOARD_CHART_DATA)))
                .isInstanceOfSatisfying(ExtraFilterException.class, e -> assertThat(e.requestIndex()).isEqualTo(2))
                .hasMessageNotContaining(SECRET_VALUE);
        verifyNoInteractions(policy, generator, executor);
        assertNothingLogged(output);
    }

    @Test
    void policyChecksAndGenerationFailuresApplyAsInRunWithoutLogging(CapturedOutput output) {
        ChartQuery request = request(QueryEntry.CHART_PREVIEW, TABLE_DATASET);
        QueryContext ctx = preview(Role.EDITOR);

        assertThatThrownBy(() -> service((ir, c) -> null, 10000).generateSql(request, ctx))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> service((ir, c) -> new QueryIr(ir.datasourceId() + 1, ir.source(), ir.projection(),
                ir.filter(), ir.sorts(), ir.limit()), 10000).generateSql(request, ctx))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> service((ir, c) -> new QueryIr(ir.datasourceId(), ir.source(), ir.projection(),
                ir.filter(), ir.sorts(), 101), 100).generateSql(request, ctx))
                .isInstanceOf(IllegalStateException.class);
        ApiException denied = new ApiException(ErrorCode.FORBIDDEN);
        assertThatThrownBy(() -> service((ir, c) -> {
            throw denied;
        }, 10000).generateSql(request, ctx)).isSameAs(denied);
        verifyNoInteractions(catalog, generator, executor);

        doThrow(new UnsupportedOperationException("not supported")).when(generator).generate(any(), any());
        assertThatThrownBy(() -> service().generateSql(request, ctx)).isInstanceOf(UnsupportedOperationException.class);
        verifyNoInteractions(executor);
        assertNothingLogged(output);
    }

    @Test
    void aDatasourceThatIsGoneIsNotFound() {
        when(catalog.find(DATASOURCE)).thenReturn(Optional.empty());

        for (long dataset : List.of(TABLE_DATASET, SQL_DATASET)) {
            assertThatThrownBy(() -> service().generateSql(request(QueryEntry.CHART_DATA, dataset),
                    ctx(Role.ADMIN, QueryEntry.CHART_DATA))).isInstanceOfSatisfying(ApiException.class, e -> {
                        assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND);
                        assertThat(e.details())
                                .isEqualTo(new NotFoundDetails(NotFoundDetails.ResourceType.DATASOURCE));
                    });
        }
        verifyNoInteractions(generator, executor);
    }

    @Test
    void theContextMustNameTheRequestsEntry() {
        assertThatThrownBy(() -> service().generateSql(request(QueryEntry.CHART_DATA, TABLE_DATASET),
                preview(Role.ADMIN))).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(datasets, catalog, policy, generator, executor);
    }

    private static void assertNothingLogged(CapturedOutput output) {
        assertThat(output.getAll()).doesNotContain("query.sql_viewed", "query.failed", "query.executed", SECRET_LITERAL,
                SECRET_VALUE, "12345678901234567890");
    }

    // ---- query.sql_viewed (PRD §2.9) -----------------------------------------------------------

    @Test
    void logsOneSqlViewedLineWithoutSqlTextOrValues(CapturedOutput output) {
        GeneratedSql dashboard = service().generateSql(request(QueryEntry.DASHBOARD_CHART_DATA, SQL_DATASET),
                ctx(Role.ADMIN, QueryEntry.DASHBOARD_CHART_DATA));
        GeneratedSql unsaved = service().generateSql(request(QueryEntry.CHART_PREVIEW, TABLE_DATASET),
                preview(Role.EDITOR));

        assertThat(dashboard.sql()).contains(SECRET_LITERAL);
        List<String> lines = lines(output, "query.sql_viewed");
        assertThat(lines).hasSize(2);
        // Plain text or ECS JSON, depending on whether a Spring test ran in this JVM before.
        assertThat(lines.get(0)).contains("INFO").contains("query.sql_viewed entry=DASHBOARD_CHART_DATA datasourceId=42"
                + " sourceKind=SQL datasetId=99 chartId=301 dashboardId=401 paramCount=6 sqlLength="
                + dashboard.sql().length() + " sqlSha256=" + dashboard.sqlSha256());
        assertThat(lines.get(1)).contains("INFO").contains("query.sql_viewed entry=CHART_PREVIEW datasourceId=42"
                + " sourceKind=TABLE datasetId=98 chartId=- dashboardId=- paramCount=4 sqlLength="
                + unsaved.sql().length() + " sqlSha256=" + unsaved.sqlSha256());
        assertThat(output.getAll()).doesNotContain("query.executed", "SELECT", "sample", "orders", SECRET_LITERAL,
                SECRET_VALUE, "%50!%%", "12345678901234567890", "华东");
        assertThat(dashboard.toString() + dashboard.params()).doesNotContain("SELECT", SECRET_LITERAL, SECRET_VALUE,
                "华东");
    }
}
