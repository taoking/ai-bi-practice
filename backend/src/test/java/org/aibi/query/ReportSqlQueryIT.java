package org.aibi.query;

import static org.aibi.query.ReportQueryIT.aggregates;
import static org.aibi.query.ReportQueryIT.field;
import static org.aibi.query.ReportQueryIT.filter;
import static org.aibi.query.ReportQueryIT.group;
import static org.aibi.query.ReportQueryIT.measure;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.aibi.TestcontainersConfig;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.security.Role;
import org.aibi.common.type.DataType;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.api.DatasourceAccess;
import org.aibi.datasource.api.DatasourceCatalog;
import org.aibi.datasource.api.SourceMetadata;
import org.aibi.datasource.pool.DatasourcePoolRegistry;
import org.aibi.query.exec.JdbcResultMapper;
import org.aibi.query.exec.QueryExecutor;
import org.aibi.query.plan.AstSqlGenerator;
import org.aibi.query.policy.NoopQueryPolicy;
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
import org.aibi.query.result.TimeGrain;
import org.aibi.query.spec.FilterOperator;
import org.aibi.query.spec.SortDirection;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * {@link QueryService#generateReportSql} against what PostgreSQL, MySQL and MariaDB run for the same report (PRD US-94,
 * 架构 §2.6.8), as {@code query.executed} tells. The rest is in {@link QueryServiceReportSqlTest}.
 */
@SpringBootTest
@Import(TestcontainersConfig.class)
@ExtendWith(OutputCaptureExtension.class)
class ReportSqlQueryIT {

    private static final long REGIONS = 1;
    private static final long ORDERS = 2;
    private static final long SQL_ORDERS = 3;
    private static final long OTHER_ORDERS = 4;

    private static final long REGION_NAME = 21;
    private static final long MANAGER = 22;
    private static final long REGION = 31;
    private static final long ORDER_DATE = 32;
    private static final long AMOUNT = 33;

    private static final Pattern FINGERPRINTS = Pattern.compile("sqlSha256=(\\w+) .*extraSqlSha256=(\\S+) ");

    @Autowired
    DatasourceCatalog catalog;

    @Autowired
    DatasourceAccess access;

    @Autowired
    DatasourcePoolRegistry pools;

    @Autowired
    SourceMetadata metadata;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    CredentialCipher cipher;

    private final List<Long> created = new ArrayList<>();

    @AfterEach
    void deleteDatasources() {
        created.forEach(pools::evict);
        created.forEach(id -> jdbc.sql("DELETE FROM datasource WHERE id = ?").param(id).update());
    }

    private long save(DatabaseKind kind, String host, int port, String ciphertext) {
        var spec = PivotSqlIT.reader(kind);
        created.add(jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'UTC', 'READ_ONLY', now(),
                        (SELECT id FROM app_user WHERE username = ?), now(), now())
                RETURNING id""")
                .params("t672-" + kind + "-" + System.nanoTime(), kind.name(), host, port, spec.database(), spec.username(),
                        ciphertext, TestcontainersConfig.ADMIN_USERNAME)
                .query(Long.class).single());
        return created.getLast();
    }

    private long live(DatabaseKind kind) {
        var spec = PivotSqlIT.reader(kind);
        return save(kind, spec.host(), spec.port(), cipher.encrypt(spec.password()));
    }

    /** Nobody listens there, and its password cannot be decrypted. */
    private long dead(DatabaseKind kind) {
        return save(kind, "127.0.0.1", 1, "v1:not-a-ciphertext");
    }

    private static Map<Long, DatasetLookup.Dataset> datasets(DatabaseKind kind, long datasource, long other) {
        List<DatasetLookup.Field> orders = List.of(field(REGION, "region", DataType.STRING),
                field(ORDER_DATE, "order_date", DataType.DATE), field(AMOUNT, "amount", DataType.DECIMAL));
        String schema = kind == DatabaseKind.POSTGRESQL ? "\"sample\"" : "`sample`";
        Map<Long, DatasetLookup.Dataset> datasets = new HashMap<>();
        datasets.put(REGIONS, new DatasetLookup.Dataset(REGIONS, datasource, DatasetKind.TABLE, "sample", "regions", null,
                List.of(field(REGION_NAME, "region_name", DataType.STRING), field(MANAGER, "manager", DataType.STRING))));
        datasets.put(ORDERS, new DatasetLookup.Dataset(ORDERS, datasource, DatasetKind.TABLE, "sample", "sales_orders",
                null, orders));
        datasets.put(SQL_ORDERS, new DatasetLookup.Dataset(SQL_ORDERS, datasource, DatasetKind.SQL, null, null,
                "SELECT region, order_date, amount FROM " + schema + ".sales_orders WHERE amount > 0", orders));
        datasets.put(OTHER_ORDERS, new DatasetLookup.Dataset(OTHER_ORDERS, other, DatasetKind.TABLE, "sample",
                "sales_orders", null, orders));
        return datasets;
    }

    private QueryService service(DatasourcePoolRegistry registry, Map<Long, DatasetLookup.Dataset> datasets) {
        return new QueryService(catalog, access, new NoopQueryPolicy(), new AstSqlGenerator(),
                new QueryExecutor(registry, new JdbcResultMapper()), new QueryProperties(30, 10_000, 1000), metadata,
                id -> Optional.ofNullable(datasets.get(id)));
    }

    /** Subtotals, the total, months and rows of the orders in a region and a time. */
    private static ReportQuery orders(QueryEntry entry, long dataset) {
        ReportQuery.Measure sum = measure(AMOUNT, Aggregation.SUM);
        return new ReportQuery(entry, dataset,
                List.of(filter(REGION, FilterOperator.IN, "[\"华东\", \"华北\"]"),
                        filter(ORDER_DATE, FilterOperator.BETWEEN, "[\"2026-05-01\", \"2026-06-30\"]"),
                        filter(AMOUNT, FilterOperator.GTE, "[0.5]")),
                List.of(group("a3", REGION, null, SortDirection.ASC),
                        group("b3", ORDER_DATE, TimeGrain.MONTH, SortDirection.DESC)),
                List.of(new ReportQuery.Detail(List.of("a3", "b3"), List.of(new ReportQuery.Column("c3", ORDER_DATE),
                                new ReportQuery.Column("d3", AMOUNT)), List.of()),
                        aggregates(List.of("a3", "b3"), sum), aggregates(List.of("a3"), sum), aggregates(List.of(), sum)),
                false);
    }

    private static ReportSourcesQuery sources(List<Alignment> alignments, SourceQuery... sources) {
        return new ReportSourcesQuery(List.of(sources), alignments, new ReportTimeBudget(Duration.ofSeconds(30)));
    }

    /** Two datasources; in the first the regions decide which groups the two sources of orders have. */
    private static List<ReportSourcesQuery> report() {
        ReportQuery regions = new ReportQuery(QueryEntry.REPORT_PREVIEW, REGIONS, List.of(),
                List.of(group("a3", REGION_NAME, null, SortDirection.ASC)), List.of(aggregates(List.of("a3")),
                        new ReportQuery.UniqueValue(List.of("a3"), "g3", MANAGER)), false);
        return List.of(
                sources(List.of(new Alignment("a3", "regions", List.of("orders", "sql"))), new SourceQuery("regions", regions),
                        new SourceQuery("orders", orders(QueryEntry.REPORT_PREVIEW, ORDERS)),
                        new SourceQuery("sql", orders(QueryEntry.REPORT_PREVIEW, SQL_ORDERS))),
                sources(List.of(), new SourceQuery("other", orders(QueryEntry.REPORT_PREVIEW, OTHER_ORDERS))));
    }

    private static List<List<String>> fingerprints(CapturedOutput output, String event) {
        return output.getAll().lines().filter(l -> l.contains(event)).map(line -> {
            Matcher matcher = FINGERPRINTS.matcher(line + " ");
            assertThat(matcher.find()).as(line).isTrue();
            List<String> all = new ArrayList<>(List.of(matcher.group(1)));
            all.addAll(List.of(matcher.group(2).split(",")));
            return all;
        }).toList();
    }

    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void theFingerprintsAreThoseOfTheExecutedStatementsAndNoConnectionIsNeeded(DatabaseKind kind, CapturedOutput output) {
        DatabaseKind otherKind = DatabaseKind.values()[(kind.ordinal() + 1) % DatabaseKind.values().length];
        long datasource = live(kind);
        long other = live(otherKind);
        Map<Long, DatasetLookup.Dataset> datasets = datasets(kind, datasource, other);
        ReportSqlQuery request = new ReportSqlQuery(report(), datasets.keySet());
        QueryContext ctx = QueryContext.ofReport(1, Role.ADMIN, QueryEntry.REPORT_PREVIEW, 7L);

        DatasourcePoolRegistry untouched = mock(DatasourcePoolRegistry.class);
        GeneratedReportSql generated = service(untouched, datasets).generateReportSql(request, ctx, length -> {
        });

        verifyNoInteractions(untouched);
        GeneratedReportSql.Datasource mine = new GeneratedReportSql.Datasource(datasource, kind.name(), "UTC");
        assertThat(generated.datasources()).isEqualTo(Map.of(REGIONS, mine, ORDERS, mine, SQL_ORDERS, mine,
                OTHER_ORDERS, new GeneratedReportSql.Datasource(other, otherKind.name(), "UTC")));
        assertThat(generated.alignments())
                .containsExactly(new GeneratedReportSql.Alignment("a3", List.of("regions", "orders", "sql")));
        List<List<String>> viewed = fingerprints(output, "query.sql_viewed");
        assertThat(viewed).extracting(List::size).containsExactly(2, 4, 4, 4);
        assertThat(generated.statements().values().stream().map(statements -> statements.stream()
                .map(GeneratedReportSql.Statement::sqlSha256).toList()).toList()).isEqualTo(viewed);

        QueryService live = service(pools, datasets);
        report().forEach(sources -> live.runReport(sources, ctx));

        List<List<String>> executed = new ArrayList<>(fingerprints(output, "query.executed"));
        // The owner of the group also has the check of the rules, which runs first, and the alignment, the last.
        assertThat(executed.getFirst()).hasSize(4);
        executed.set(0, executed.getFirst().subList(1, 3));
        assertThat(executed).isEqualTo(viewed);

        // Datasources that nobody can connect to: running fails, generating gives the same statements.
        Map<Long, DatasetLookup.Dataset> stopped = datasets(kind, dead(kind), dead(otherKind));
        assertThat(service(pools, stopped).generateReportSql(request, ctx, length -> {
        }).statements()).isEqualTo(generated.statements());
        assertThat(catchThrowableOfType(RuntimeException.class,
                () -> service(pools, stopped).runReport(report().getFirst(), ctx))).isNotNull();
        assertThat(output.getAll()).doesNotContain("华东", "GROUP BY");
    }

    /** An EDITOR may run what others have published in a restricted datasource, but not see its SQL. */
    @Test
    void thePublishedReportOfARestrictedDatasourceRunsButDoesNotShowItsSql(CapturedOutput output) {
        long open = live(DatabaseKind.POSTGRESQL);
        long restricted = live(DatabaseKind.MYSQL);
        Map<Long, DatasetLookup.Dataset> datasets = datasets(DatabaseKind.POSTGRESQL, open, restricted);
        jdbc.sql("UPDATE datasource SET access_mode = 'GRANTED' WHERE id = ?").param(restricted).update();
        QueryService service = service(pools, datasets);

        assertThat(service.runReport(sources(List.of(), new SourceQuery("other", orders(QueryEntry.REPORT_DATA,
                OTHER_ORDERS))), QueryContext.ofReport(672_672, Role.EDITOR, QueryEntry.REPORT_DATA, 7L)))
                .containsOnlyKeys("other");

        ReportSqlQuery request = new ReportSqlQuery(List.of(
                sources(List.of(), new SourceQuery("orders", orders(QueryEntry.REPORT_PREVIEW, ORDERS))),
                sources(List.of(), new SourceQuery("other", orders(QueryEntry.REPORT_PREVIEW, OTHER_ORDERS)))),
                Set.of(ORDERS, OTHER_ORDERS));
        ApiException e = catchThrowableOfType(ApiException.class, () -> service.generateReportSql(request,
                QueryContext.ofReport(672_672, Role.EDITOR, QueryEntry.REPORT_PREVIEW, 7L), length -> {
                }));
        assertThat(e).isNotNull();
        assertThat(e.code()).isEqualTo(ErrorCode.DATASOURCE_NOT_GRANTED);
        assertThat(output.getAll()).doesNotContain("query.sql_viewed");
    }
}
