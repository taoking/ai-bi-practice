package org.aibi.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongConsumer;
import java.util.stream.Collectors;

import org.aibi.common.audit.SqlFingerprint;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.aibi.common.type.DataType;
import org.aibi.datasource.api.ConnectionIdentity;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.api.DatasourceAccess;
import org.aibi.datasource.api.DatasourceCatalog;
import org.aibi.datasource.api.DatasourceHandle;
import org.aibi.datasource.api.SourceMetadata;
import org.aibi.query.exec.QueryExecutor;
import org.aibi.query.exec.ReportProgress;
import org.aibi.query.exec.ReportSource;
import org.aibi.query.exec.ReportStatement;
import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.Condition;
import org.aibi.query.plan.AstSqlGenerator;
import org.aibi.query.policy.NoopQueryPolicy;
import org.aibi.query.policy.QueryPolicy;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.request.ReportQuery;
import org.aibi.query.request.ReportSourcesQuery;
import org.aibi.query.request.ReportSourcesQuery.Alignment;
import org.aibi.query.request.ReportSourcesQuery.SourceQuery;
import org.aibi.query.request.ReportSqlQuery;
import org.aibi.query.request.ReportTimeBudget;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.GeneratedReportSql;
import org.aibi.query.result.GeneratedReportSql.Datasource;
import org.aibi.query.result.GeneratedReportSql.Kind;
import org.aibi.query.result.GeneratedSqlParam;
import org.aibi.query.result.ReportRows;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.spec.FilterOperator;
import org.aibi.query.spec.SortDirection;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.query.spi.FieldRole;
import org.aibi.query.sql.SqlGenerator;
import org.aibi.query.sqlguard.SqlGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code QueryService.generateReportSql} (PRD US-94, 架构 §2.6.8) with the real {@link SqlGuard} and SQL generator; only the
 * executor, which owns the connections, is a mock. {@code ReportSqlQueryIT} compares it with what databases run.
 */
@ExtendWith(OutputCaptureExtension.class)
class QueryServiceReportSqlTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final long DATASOURCE = 42;
    private static final long OTHER_DATASOURCE = 43;
    private static final long TABLE = 98;
    private static final long SQL = 99;
    private static final long OTHER_TABLE = 96;
    private static final long OTHER_SQL = 95;
    private static final long CITY = 101;
    private static final long DAY = 102;
    private static final long AMOUNT = 103;
    private static final CurrentUser EDITOR = new CurrentUser(7, Role.EDITOR);
    private static final String SECRET_VALUE = "secret-filter-value-7731";
    private static final String SECRET_LITERAL = "SECRET_SQL_PHONE_13900139000";
    private static final Datasource OTHER = new Datasource(OTHER_DATASOURCE, "MYSQL", "Asia/Shanghai");
    private static final LongConsumer ANY_LENGTH = length -> {
    };

    DatasourceCatalog catalog = mock(DatasourceCatalog.class);
    DatasourceAccess access = mock(DatasourceAccess.class);
    QueryPolicy policy = spy(new NoopQueryPolicy());
    SqlGenerator generator = spy(new AstSqlGenerator());
    QueryExecutor executor = mock(QueryExecutor.class);
    DatasetLookup datasets = mock(DatasetLookup.class);
    SqlGuard sqlGuard = spy(new SqlGuard());

    @BeforeEach
    void setUp() {
        when(access.canUse(any(), anyLong())).thenReturn(true);
        datasource(DATASOURCE, DatabaseKind.POSTGRESQL);
        datasource(OTHER_DATASOURCE, DatabaseKind.MYSQL);
        String sql = "SELECT city, order_date, amount FROM shop.orders WHERE phone = '" + SECRET_LITERAL + "'";
        dataset(TABLE, DATASOURCE, null);
        dataset(SQL, DATASOURCE, sql);
        dataset(OTHER_TABLE, OTHER_DATASOURCE, null);
        dataset(OTHER_SQL, OTHER_DATASOURCE, sql);
        when(executor.executeReport(any(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            List<ReportSource> sources = call.getArgument(1);
            ReportProgress progress = call.getArgument(5);
            ReportRows rows = new ReportRows(List.of(), Map.of());
            for (int i = 0; i < sources.size(); i++) {
                for (ReportStatement statement : sources.get(i).statements()) {
                    progress.running(i, List.of(i), statement.sql());
                }
                progress.read(i, rows);
            }
            return Collections.nCopies(sources.size(), rows);
        });
    }

    private void datasource(long id, DatabaseKind kind) {
        when(catalog.find(id)).thenReturn(Optional.of(new DatasourceHandle(id, kind, ZoneId.of("Asia/Shanghai"),
                new ConnectionIdentity("db.example", 5432, "sample", "bi_reader"))));
    }

    private void dataset(long id, long datasource, String sql) {
        List<DatasetLookup.Field> fields = List.of(field(CITY, "city", DataType.STRING),
                field(DAY, "order_date", DataType.DATE), field(AMOUNT, "amount", DataType.DECIMAL));
        when(datasets.find(id)).thenReturn(Optional.of(sql == null
                ? new DatasetLookup.Dataset(id, datasource, DatasetKind.TABLE, "sample", "orders", null, fields)
                : new DatasetLookup.Dataset(id, datasource, DatasetKind.SQL, null, null, sql, fields)));
    }

    private static DatasetLookup.Field field(long id, String name, DataType type) {
        return new DatasetLookup.Field(id, name, (int) id, type, false, name, FieldRole.DIMENSION, null, false);
    }

    private QueryService service() {
        return service(policy);
    }

    private QueryService service(QueryPolicy with) {
        return new QueryService(catalog, access, with, generator, executor, new QueryProperties(17, 10000, 1000),
                mock(SourceMetadata.class), datasets, sqlGuard);
    }

    private static ReportQuery.Filter filter(long field, FilterOperator operator, String values) {
        List<JsonNode> list = new ArrayList<>();
        JSON.readTree(values).forEach(list::add);
        return new ReportQuery.Filter(field, operator, list, "f");
    }

    /** All kinds of levels, asked for in another order than they run in. */
    private static ReportQuery full(QueryEntry entry, long dataset) {
        List<ReportQuery.Measure> sum = List.of(new ReportQuery.Measure("e4", AMOUNT, Aggregation.SUM),
                new ReportQuery.Measure("f4", AMOUNT, Aggregation.MAX));
        return new ReportQuery(entry, dataset,
                List.of(filter(CITY, FilterOperator.IN, "[\"" + SECRET_VALUE + "\", \"" + SECRET_VALUE + "2\"]"),
                        filter(DAY, FilterOperator.BETWEEN, "[\"2026-06-01\", \"2026-06-30\"]"),
                        filter(AMOUNT, FilterOperator.GTE, "[12.5]")),
                List.of(new ReportQuery.Group("a3", CITY, null, SortDirection.ASC),
                        new ReportQuery.Group("b3", DAY, TimeGrain.MONTH, SortDirection.DESC)),
                List.of(new ReportQuery.UniqueValue(List.of("a3"), "g3", DAY),
                        new ReportQuery.Detail(List.of("a3", "b3"), List.of(new ReportQuery.Column("c3", DAY),
                                new ReportQuery.Column("d3", AMOUNT)), List.of()),
                        new ReportQuery.Aggregates(List.of("a3", "b3"), sum), new ReportQuery.Aggregates(List.of(), sum),
                        new ReportQuery.Aggregates(List.of("a3"), List.of())),
                false);
    }

    /** The groups of one field, as {@code a3}. */
    private static ReportQuery grouped(long dataset, long field) {
        return new ReportQuery(QueryEntry.REPORT_PREVIEW, dataset, List.of(),
                List.of(new ReportQuery.Group("a3", field, null, SortDirection.ASC)),
                List.of(new ReportQuery.Aggregates(List.of("a3"), List.of())), false);
    }

    /** @param prefix of the source keys: {@code s1}, {@code s2}, ... */
    private static ReportSourcesQuery sources(String prefix, List<Alignment> alignments, ReportQuery... queries) {
        List<SourceQuery> sources = new ArrayList<>();
        for (ReportQuery query : queries) {
            sources.add(new SourceQuery(prefix + (sources.size() + 1), query));
        }
        return new ReportSourcesQuery(sources, alignments, new ReportTimeBudget(Duration.ofSeconds(17)));
    }

    /** With the datasets of the sources, and {@code unused} ones that no cell needs. */
    private static ReportSqlQuery request(List<ReportSourcesQuery> datasources, Long... unused) {
        Set<Long> ids = datasources.stream().flatMap(d -> d.sources().stream()).map(s -> s.query().datasetId())
                .collect(Collectors.toSet());
        ids.addAll(Arrays.asList(unused));
        return new ReportSqlQuery(datasources, ids);
    }

    private static QueryContext ctx(Role role) {
        return QueryContext.ofReport(7, role, QueryEntry.REPORT_PREVIEW, 501L);
    }

    private static List<String> lines(CapturedOutput output, String event) {
        return output.getAll().lines().filter(l -> l.contains(event)).toList();
    }

    /** From the entry to the report, without what only running has. The line is JSON once another test has set that up. */
    private static String facts(String line) {
        return line.substring(line.indexOf(" entry=")).replaceAll(" (durationMs|rowCount|truncated)=\\S+", "")
                .replaceAll("(?<= reportId=501).*", "");
    }

    // ---- the same as running it --------------------------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void everyStatementIsExactlyWhatRunExecutes(DatabaseKind kind, CapturedOutput output) {
        datasource(DATASOURCE, kind);
        ReportSourcesQuery first = sources("s", List.of(), full(QueryEntry.REPORT_PREVIEW, TABLE),
                full(QueryEntry.REPORT_PREVIEW, SQL));
        ReportSourcesQuery second = sources("t", List.of(), full(QueryEntry.REPORT_PREVIEW, OTHER_TABLE));
        QueryContext ctx = ctx(Role.ADMIN);
        List<Long> lengths = new ArrayList<>();

        ReportSqlQuery request = request(List.of(first, second));
        GeneratedReportSql generated = service().generateReportSql(request, ctx, lengths::add);

        verify(policy, times(3)).apply(any(), eq(ctx));
        verify(sqlGuard, times(1)).validate(any(), any());
        verifyNoInteractions(executor);
        Datasource mine = new Datasource(DATASOURCE, kind.name(), "Asia/Shanghai");
        assertThat(generated.datasources()).isEqualTo(Map.of(TABLE, mine, SQL, mine, OTHER_TABLE, OTHER));
        assertThat(generated.limit()).isEqualTo(10000);
        assertThat(generated.alignments()).isEmpty();
        assertThat(generated.statements().keySet()).containsExactly("s1", "s2", "t1");

        service().runReport(first, ctx);
        service().runReport(second, ctx);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReportSource>> captor = ArgumentCaptor.forClass(List.class);
        verify(executor, times(2)).executeReport(any(), captor.capture(), any(), any(), any(), any());
        List<List<GeneratedReportSql.Statement>> executed = captor.getAllValues().stream().flatMap(List::stream)
                .map(source -> source.statements().stream().map(QueryServiceReportSqlTest::expected).toList()).toList();
        assertThat(List.copyOf(generated.statements().values())).isEqualTo(executed);
        for (List<GeneratedReportSql.Statement> statements : executed) {
            assertThat(statements).extracting(s -> s.kind() + " " + s.groupKeys() + " " + s.valueKeys()).containsExactly(
                    "AGGREGATES [] [e4, f4]", "AGGREGATES [a3] []", "AGGREGATES [a3, b3] [e4, f4]",
                    "DETAIL [a3, b3] [c3, d3]", "UNIQUE_VALUE [a3] [g3]");
            assertThat(statements).allSatisfy(s -> {
                assertThat(s.sql()).endsWith(" LIMIT 10001");
                assertThat(s.params()).extracting(GeneratedSqlParam::value).contains(SECRET_VALUE, SECRET_VALUE + "2",
                        "2026-06-01", "12.5");
            });
        }
        assertThat(lengths).isEqualTo(executed.stream().flatMap(List::stream).map(s -> (long) s.sql().length()
                + s.params().stream().map(GeneratedSqlParam::value).collect(Collectors.joining()).length()).toList());

        List<String> viewed = lines(output, "query.sql_viewed");
        assertThat(viewed).hasSize(3).extracting(QueryServiceReportSqlTest::facts)
                .isEqualTo(lines(output, "query.executed").stream().map(QueryServiceReportSqlTest::facts).toList());
        GeneratedReportSql.Statement head = executed.get(1).getFirst();
        assertThat(facts(viewed.get(1))).isEqualTo(" entry=REPORT_PREVIEW datasourceId=42 sourceKind=SQL datasetId=99"
                + " chartId=- dashboardId=- paramCount=" + head.params().size() + " sqlLength=" + head.sql().length()
                + " sqlSha256=" + head.sqlSha256() + " statementCount=5 extraSqlSha256=" + executed.get(1).stream().skip(1)
                        .map(GeneratedReportSql.Statement::sqlSha256).collect(Collectors.joining(",")) + " reportId=501");
        assertThat(output.getAll()).doesNotContain("SELECT", SECRET_VALUE, SECRET_LITERAL, "2026-06-01");
        assertThat(generated + " " + request).doesNotContain("SELECT", SECRET_VALUE, SECRET_LITERAL, "2026-06-01");
    }

    private static GeneratedReportSql.Statement expected(ReportStatement statement) {
        ReportQuery.Level level = statement.level().level();
        List<GeneratedSqlParam> params = new ArrayList<>();
        statement.sql().params().forEach(value -> params.add(GeneratedSqlParam.of(params.size() + 1, value)));
        return new GeneratedReportSql.Statement(switch (level) {
            case ReportQuery.Aggregates ignored -> Kind.AGGREGATES;
            case ReportQuery.Detail ignored -> Kind.DETAIL;
            case ReportQuery.UniqueValue ignored -> Kind.UNIQUE_VALUE;
        }, level.groupKeys(), switch (level) {
            case ReportQuery.Aggregates a -> a.measures().stream().map(ReportQuery.Measure::key).toList();
            case ReportQuery.Detail d -> d.columns().stream().map(ReportQuery.Column::key).toList();
            case ReportQuery.UniqueValue u -> List.of(u.key());
        }, statement.sql().sql(), params, SqlFingerprint.of(statement.sql().sql()).sha256());
    }

    @Test
    void thePolicysRewriteIsPartOfEveryStatement() {
        QueryPolicy restricting = (ir, ctx) -> ir.withAddedFilter(new Condition.Compare(
                ColumnRef.of("tenant", DataType.STRING), Condition.Operator.EQ, "only-this-tenant"));

        GeneratedReportSql generated = service(restricting).generateReportSql(request(List.of(
                sources("s", List.of(), full(QueryEntry.REPORT_PREVIEW, TABLE)))), ctx(Role.EDITOR), ANY_LENGTH);

        assertThat(generated.statements().get("s1")).hasSize(5).allSatisfy(statement ->
                assertThat(statement.params()).extracting(GeneratedSqlParam::value).contains("only-this-tenant"));
    }

    // ---- alignments --------------------------------------------------------------------------------------------------

    /** As in {@code runReport}: the database matches texts, everything else is matched here. */
    @Test
    void onlyAlignmentsThatTakeAQueryAreReported(CapturedOutput output) {
        GeneratedReportSql texts = service().generateReportSql(request(List.of(sources("s",
                List.of(new Alignment("a3", "s2", List.of("s1", "s3"))), grouped(TABLE, CITY), grouped(TABLE, CITY),
                grouped(TABLE, CITY)))), ctx(Role.EDITOR), ANY_LENGTH);
        assertThat(texts.alignments())
                .containsExactly(new GeneratedReportSql.Alignment("a3", List.of("s2", "s1", "s3")));
        assertThat(texts.statements()).hasSize(3).allSatisfy((key, statements) -> assertThat(statements).hasSize(1));
        assertThat(lines(output, "query.sql_viewed")).hasSize(3)
                .allMatch(l -> l.contains(" statementCount=1 extraSqlSha256=- reportId=501"));

        assertThat(service().generateReportSql(request(List.of(sources("s",
                List.of(new Alignment("a3", "s1", List.of("s2"))), grouped(TABLE, DAY), grouped(TABLE, DAY)))),
                ctx(Role.EDITOR), ANY_LENGTH).alignments()).isEmpty();
    }

    // ---- who may see it ----------------------------------------------------------------------------------------------

    private void assertForbidden(ReportSqlQuery request, Role role, String message) {
        assertThatThrownBy(() -> service().generateReportSql(request, ctx(role), ANY_LENGTH))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.FORBIDDEN);
                    assertThat(e.getMessage()).isEqualTo(message);
                    assertThat(e.details()).isNull();
                    assertThat(e.getCause()).isNull();
                });
        verifyNoInteractions(catalog, sqlGuard, policy, generator, executor);
    }

    @Test
    void aViewerIsRefusedBeforeAnythingIsLookedUp(CapturedOutput output) {
        assertForbidden(request(List.of(sources("s", List.of(), grouped(TABLE, CITY)))), Role.VIEWER,
                new ApiException(ErrorCode.FORBIDDEN).getMessage());
        verifyNoInteractions(datasets, access);
        assertThat(output.getAll()).doesNotContain("query.");
    }

    /** Where the dataset is that refuses the report; after another source in all but the last. */
    enum Place { SAME_DATASOURCE, OTHER_DATASOURCE, UNUSED, UNUSED_AND_NOTHING_ELSE }

    /** The stored SQL must not be parsed: its error would tell an EDITOR about it. */
    @ParameterizedTest
    @CsvSource({"SAME_DATASOURCE, SELECT 1 FROM t", "SAME_DATASOURCE, SELECT FROM WHERE",
            "SAME_DATASOURCE, SELECT pg_read_file('x') AS city", "OTHER_DATASOURCE, SELECT FROM WHERE",
            "OTHER_DATASOURCE, SELECT load_file('x') AS city", "UNUSED, SELECT FROM WHERE",
            "UNUSED_AND_NOTHING_ELSE, SELECT FROM WHERE"})
    void anEditorIsRefusedTheWholeReportForOneSqlDataset(Place where, String sql, CapturedOutput output) {
        dataset(SQL, DATASOURCE, sql);
        dataset(OTHER_SQL, OTHER_DATASOURCE, sql);
        ReportQuery table = grouped(TABLE, CITY);

        assertForbidden(switch (where) {
            case SAME_DATASOURCE -> request(List.of(sources("s", List.of(), table, grouped(SQL, CITY))));
            case OTHER_DATASOURCE -> request(List.of(sources("s", List.of(), table),
                    sources("t", List.of(), grouped(OTHER_SQL, CITY))));
            case UNUSED -> request(List.of(sources("s", List.of(), table)), OTHER_SQL);
            case UNUSED_AND_NOTHING_ELSE -> request(List.of(), SQL);
        }, Role.EDITOR, "SQL 数据集的查询语句只有管理员能查看");
        assertThat(output.getAll()).doesNotContain("query.");
    }

    /** Also when the source that has a grant comes first, and when what is refused is a SQL dataset. */
    @ParameterizedTest
    @CsvSource({"OTHER_DATASOURCE, true", "OTHER_DATASOURCE, false", "UNUSED, true", "UNUSED, false"})
    void oneDatasourceWithoutAGrantRefusesTheWholeReport(Place where, boolean sqlDataset, CapturedOutput output) {
        when(access.canUse(EDITOR, OTHER_DATASOURCE)).thenReturn(false);
        long refused = sqlDataset ? OTHER_SQL : OTHER_TABLE;
        ReportSourcesQuery granted = sources("s", List.of(), grouped(TABLE, CITY));
        ReportSqlQuery request = where == Place.UNUSED ? request(List.of(granted), refused)
                : request(List.of(granted, sources("t", List.of(), grouped(refused, CITY))));

        ApiException e = catchThrowableOfType(ApiException.class,
                () -> service().generateReportSql(request, ctx(Role.EDITOR), ANY_LENGTH));

        assertThat(e.code()).isEqualTo(ErrorCode.DATASOURCE_NOT_GRANTED);
        assertThat(e.details()).isNull();
        verifyNoInteractions(catalog, sqlGuard, policy, generator, executor);
        assertThat(lines(output, "datasource.access_denied")).singleElement().asString()
                .contains("datasourceId=43 entry=REPORT_PREVIEW");
        assertThat(output.getAll()).doesNotContain("query.sql_viewed", "query.failed");
    }

    /** The right comes first, wherever the SQL dataset is: whether it is one is something about the content. */
    @Test
    void theRightIsCheckedForAllBeforeTheKind() {
        when(access.canUse(EDITOR, OTHER_DATASOURCE)).thenReturn(false);
        ReportSqlQuery request = new ReportSqlQuery(List.of(), new LinkedHashSet<>(List.of(SQL, OTHER_TABLE)));

        assertThatThrownBy(() -> service().generateReportSql(request, ctx(Role.EDITOR), ANY_LENGTH))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.DATASOURCE_NOT_GRANTED));
    }

    /** What the same user may run once it is published. */
    @Test
    void aPublishedReportRunsWithoutTheGrantButDoesNotShowItsSql() {
        when(access.canUse(EDITOR, DATASOURCE)).thenReturn(false);
        QueryContext published = QueryContext.ofReport(7, Role.EDITOR, QueryEntry.REPORT_DATA, 501L);
        service().runReport(sources("s", List.of(), full(QueryEntry.REPORT_DATA, TABLE)), published);
        verify(executor).executeReport(any(), any(), any(), any(), any(), any());

        ReportSqlQuery saved = request(List.of(sources("s", List.of(), full(QueryEntry.REPORT_DATA, TABLE))));
        // The entry that takes a report for published is a bug here, whoever asks.
        for (Role role : Role.values()) {
            assertThatThrownBy(() -> service().generateReportSql(saved,
                    QueryContext.ofReport(7, role, QueryEntry.REPORT_DATA, 501L), ANY_LENGTH))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> service().generateReportSql(saved, ctx(Role.ADMIN), ANY_LENGTH))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service().generateReportSql(request(List.of(sources("s", List.of(),
                full(QueryEntry.REPORT_PREVIEW, TABLE)))), ctx(Role.EDITOR), ANY_LENGTH))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.DATASOURCE_NOT_GRANTED));
    }

    // ---- nothing or all of it ----------------------------------------------------------------------------------------

    /** The answer to an invalid SQL comes before that to a report that is too long (openapi.yaml). */
    @ParameterizedTest
    @CsvSource({"SELECT FROM WHERE, SQL_PARSE_ERROR", "SELECT load_file('x') AS city, SQL_NOT_ALLOWED"})
    void anAdminLearnsWhatIsWrongWithTheStoredSqlBeforeAnythingIsGenerated(String sql, ErrorCode code,
            CapturedOutput output) {
        dataset(OTHER_SQL, OTHER_DATASOURCE, sql);
        LongConsumer generated = mock(LongConsumer.class);

        ApiException e = catchThrowableOfType(ApiException.class, () -> service().generateReportSql(request(List.of(
                sources("s", List.of(), grouped(TABLE, CITY)), sources("t", List.of(), grouped(OTHER_SQL, CITY)))),
                ctx(Role.ADMIN), generated));

        assertThat(e.code()).isEqualTo(code);
        assertThat(e.details()).isNotNull();
        verifyNoInteractions(generated, generator, executor);
        assertThat(output.getAll()).doesNotContain("query.");
    }

    /** Stopped at the second statement of the second source: no third one, and no line for the first source either. */
    @Test
    void theCallerCanStopIt(CapturedOutput output) {
        ApiException tooLong = new ApiException(ErrorCode.REPORT_TOO_LARGE);
        int[] calls = {0};

        assertThatThrownBy(() -> service().generateReportSql(request(List.of(sources("s", List.of(), grouped(TABLE, CITY),
                full(QueryEntry.REPORT_PREVIEW, TABLE)), sources("t", List.of(), grouped(OTHER_TABLE, CITY)))),
                ctx(Role.EDITOR), length -> {
                    if (++calls[0] == 3) {
                        throw tooLong;
                    }
                })).isSameAs(tooLong);

        assertThat(calls[0]).isEqualTo(3);
        verify(generator, times(3)).generate(any(), any());
        assertThat(output.getAll()).doesNotContain("query.");
    }

    @Test
    void sqlThatCannotBeGeneratedIsNotLoggedAsAFailedQuery(CapturedOutput output) {
        generator = (ir, kind) -> {
            throw new IllegalStateException("cannot generate");
        };
        assertThatThrownBy(() -> service().generateReportSql(request(List.of(sources("s", List.of(), grouped(TABLE, CITY)))),
                ctx(Role.EDITOR), ANY_LENGTH)).isInstanceOf(IllegalStateException.class);
        assertThat(output.getAll()).doesNotContain("query.");
    }

    @Test
    void aReportWithoutQueriesHasNoSqlAndNoLogLine(CapturedOutput output) {
        assertThat(service().generateReportSql(request(List.of()), ctx(Role.EDITOR), ANY_LENGTH))
                .isEqualTo(new GeneratedReportSql(10000, Map.of(), Map.of(), List.of()));
        assertThat(service().generateReportSql(request(List.of(), OTHER_TABLE), ctx(Role.EDITOR), ANY_LENGTH))
                .isEqualTo(new GeneratedReportSql(10000, Map.of(OTHER_TABLE, OTHER), Map.of(), List.of()));
        verify(policy, never()).apply(any(), any());
        assertThat(output.getAll()).doesNotContain("query.");
    }

    /** The answer has to name the datasource of every source, not only of those with statements. */
    @Test
    void theDatasourceOfASourceThatNoCellUsesIsTold(CapturedOutput output) {
        GeneratedReportSql generated = service().generateReportSql(request(List.of(sources("s", List.of(),
                grouped(TABLE, CITY))), OTHER_SQL), ctx(Role.ADMIN), ANY_LENGTH);

        assertThat(generated.datasources()).isEqualTo(Map.of(
                TABLE, new Datasource(DATASOURCE, "POSTGRESQL", "Asia/Shanghai"), OTHER_SQL, OTHER));
        assertThat(generated.statements()).containsOnlyKeys("s1");
        verify(policy, times(1)).apply(any(), any());
        verify(catalog, times(1)).find(DATASOURCE);
        // It is not run, so nobody has asked whether its SQL is valid.
        verifyNoInteractions(sqlGuard, executor);
        assertThat(lines(output, "query.sql_viewed")).singleElement().asString().contains("datasetId=98 ");
    }

    // ---- bugs of the caller ------------------------------------------------------------------------------------------

    @Test
    void theDatasetsOfAllSourcesMustBeNamed() {
        List<ReportSourcesQuery> datasources = List.of(sources("s", List.of(), grouped(TABLE, CITY), grouped(SQL, CITY)));
        assertThatThrownBy(() -> new ReportSqlQuery(datasources, Set.of(TABLE)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("s2");
    }

    @Test
    void aKeyStandsForOneSourceOfTheWholeReport() {
        assertThatThrownBy(() -> request(List.of(sources("s", List.of(), grouped(TABLE, CITY)),
                sources("s", List.of(), grouped(OTHER_TABLE, CITY))))).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("duplicate source s1");
    }

    @Test
    void sourcesThatDoNotGoTogetherAreABug() {
        assertThatThrownBy(() -> service().generateReportSql(request(List.of(sources("s", List.of(), grouped(TABLE, CITY),
                grouped(OTHER_TABLE, CITY)))), ctx(Role.EDITOR), ANY_LENGTH)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("different datasources");
        assertThatThrownBy(() -> service().generateReportSql(request(List.of(sources("s",
                List.of(new Alignment("a3", "s1", List.of("s2"))), grouped(TABLE, CITY), grouped(TABLE, DAY)))),
                ctx(Role.EDITOR), ANY_LENGTH)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("is STRING in its owner but DATE in source s2");
    }

    @Test
    void aDatasetThatIsGoneIsNotFound() {
        assertThatThrownBy(() -> service().generateReportSql(request(List.of(), 1234L), ctx(Role.ADMIN), ANY_LENGTH))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND));
    }
}
