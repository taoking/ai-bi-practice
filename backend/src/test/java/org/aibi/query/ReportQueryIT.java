package org.aibi.query;

import static org.aibi.query.PivotQueryIT.asSuperuser;
import static org.aibi.query.PivotQueryIT.changing;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;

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
import org.aibi.query.exec.QueryFailedDetails;
import org.aibi.query.exec.QueryTimeoutDetails;
import org.aibi.query.exec.ResultMapper;
import org.aibi.query.plan.AstSqlGenerator;
import org.aibi.query.policy.NoopQueryPolicy;
import org.aibi.query.policy.QueryPolicy;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.request.ReportQuery;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.QueryRowsLimitDetails;
import org.aibi.query.result.ReportRows;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.result.ValueNotUniqueDetails;
import org.aibi.query.spec.FilterOperator;
import org.aibi.query.spec.SortDirection;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.query.spi.FieldRole;
import org.aibi.query.sql.SqlGenerator;
import org.aibi.query.sql.render.RenderedSql;
import org.aibi.support.SamplePg;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reports through {@link QueryService#runReport} on PostgreSQL, MySQL and MariaDB with the pools of the application
 * (PRD US-96, 架构 §2.6.7), on datasets that only exist here.
 */
@SpringBootTest
@Import(TestcontainersConfig.class)
@ExtendWith(OutputCaptureExtension.class)
class ReportQueryIT {

    static final JsonMapper JSON = JsonMapper.builder().build();
    static final String LONG_TEXT = "分组字段里有超过 256 个字符的长文本，数据库无法可靠地区分和排序，不能出报表。请换用较短的字段分组，或把这类值筛选掉";

    static final long ORDERS = 1;
    static final long INLINE = 2;
    static final long TABLE = 3;

    /** Fields of the inline SQL and of the table; {@code NOTE} is only in the table. */
    static final long REGION = 1;
    static final long CHANNEL = 2;
    static final long DAY = 3;
    static final long AMOUNT = 4;
    static final long CUSTOMER = 5;
    static final long NOTE = 6;

    /** Fields of the sample's orders. */
    static final long ORDER_REGION = 11;
    static final long CITY = 12;
    static final long ORDER_DATE = 13;
    static final long ORDER_ID = 14;
    static final long CUSTOMER_NAME = 15;
    static final long ORDER_AMOUNT = 16;

    static final Map<DatabaseKind, Long> DATASOURCES = new EnumMap<>(DatabaseKind.class);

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

    // ---- setup -------------------------------------------------------------------------------------------------------

    static void createTable(DatabaseKind kind, String textOptions) throws SQLException {
        asSuperuser(kind, "DROP TABLE IF EXISTS sample.t531", "CREATE TABLE sample.t531 (region varchar(20),"
                + " channel varchar(20), day date, amount int, customer varchar(20), note text " + textOptions + ")");
        if (kind == DatabaseKind.POSTGRESQL) {
            asSuperuser(kind, "GRANT SELECT ON sample.t531 TO " + SamplePg.READER);
        }
    }

    @BeforeAll
    static void createTables() throws SQLException {
        for (DatabaseKind kind : DatabaseKind.values()) {
            createTable(kind, "");
        }
    }

    @AfterAll
    static void dropTables() throws SQLException {
        for (DatabaseKind kind : DatabaseKind.values()) {
            asSuperuser(kind, "DROP TABLE IF EXISTS sample.t531");
        }
    }

    @BeforeEach
    void datasources() {
        if (DATASOURCES.isEmpty()) {
            for (DatabaseKind kind : DatabaseKind.values()) {
                DATASOURCES.put(kind, save(kind));
            }
        }
    }

    /** A new datasource, so with a new pool. */
    long save(DatabaseKind kind) {
        var spec = PivotSqlIT.reader(kind);
        return jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'UTC', 'READ_ONLY', now(),
                        (SELECT id FROM app_user WHERE username = ?), now(), now())
                RETURNING id""")
                .params("t531-" + kind + "-" + System.nanoTime(), kind.name(), spec.host(), spec.port(), spec.database(),
                        spec.username(), cipher.encrypt(spec.password()), TestcontainersConfig.ADMIN_USERNAME)
                .query(Long.class).single();
    }

    static DatasetLookup.Field field(long id, String name, DataType type) {
        return new DatasetLookup.Field(id, name, (int) id, type, false, name, FieldRole.DIMENSION, null, false);
    }

    /** What the tests vary; everything else is the application's. */
    class Setup {
        final DatabaseKind kind;
        long datasource;
        String sql;
        int timeoutSeconds = 30;
        int maxRows = 10_000;
        SqlGenerator generator = new AstSqlGenerator();
        ResultMapper mapper = new JdbcResultMapper();
        final QueryPolicy policy = spy(new NoopQueryPolicy());

        Setup(DatabaseKind kind) {
            this.kind = kind;
            this.datasource = DATASOURCES.get(kind);
        }

        Optional<DatasetLookup.Dataset> dataset(long id) {
            if (id == ORDERS) {
                return Optional.of(new DatasetLookup.Dataset(id, datasource, DatasetKind.TABLE, "sample", "sales_orders", null,
                        List.of(field(ORDER_REGION, "region", DataType.STRING), field(CITY, "city", DataType.STRING),
                                field(ORDER_DATE, "order_date", DataType.DATE), field(ORDER_ID, "order_id", DataType.INTEGER),
                                field(CUSTOMER_NAME, "customer_name", DataType.STRING),
                                field(ORDER_AMOUNT, "amount", DataType.DECIMAL))));
            }
            List<DatasetLookup.Field> fields = List.of(field(REGION, "region", DataType.STRING),
                    field(CHANNEL, "channel", DataType.STRING), field(DAY, "day", DataType.DATE),
                    field(AMOUNT, "amount", DataType.INTEGER), field(CUSTOMER, "customer", DataType.STRING),
                    field(NOTE, "note", DataType.STRING));
            return Optional.of(id == INLINE
                    ? new DatasetLookup.Dataset(id, datasource, DatasetKind.SQL, null, null, sql, fields)
                    : new DatasetLookup.Dataset(id, datasource, DatasetKind.TABLE, "sample", "t531", null, fields));
        }

        ReportRows run(ReportQuery request) {
            return run(request, Role.EDITOR);
        }

        ReportRows run(ReportQuery request, Role role) {
            QueryService service = new QueryService(catalog, access, policy, generator, new QueryExecutor(pools, mapper),
                    new QueryProperties(timeoutSeconds, maxRows, 1000), metadata, this::dataset);
            return service.runReport(request, QueryContext.ofReport(1, role, QueryEntry.REPORT_DATA, 7L));
        }

        ApiException failure(ReportQuery request, Role role) {
            ApiException e = catchThrowableOfType(ApiException.class, () -> run(request, role));
            assertThat(e).as("expected an ApiException").isNotNull();
            return e;
        }
    }

    // ---- requests ----------------------------------------------------------------------------------------------------

    static ReportQuery report(long dataset, List<ReportQuery.Filter> filters, List<ReportQuery.Group> groups,
            ReportQuery.Level... levels) {
        return new ReportQuery(QueryEntry.REPORT_DATA, dataset, filters, groups, List.of(levels), false);
    }

    static ReportQuery.Filter filter(long field, FilterOperator operator, String values) {
        List<JsonNode> nodes = new ArrayList<>();
        JSON.readTree(values).forEach(nodes::add);
        return new ReportQuery.Filter(field, operator, nodes, "sources[0].filters[0]");
    }

    static ReportQuery.Group group(String key, long field, TimeGrain grain, SortDirection direction) {
        return new ReportQuery.Group(key, field, grain, direction);
    }

    static ReportQuery.Aggregates aggregates(List<String> groups, ReportQuery.Measure... measures) {
        return new ReportQuery.Aggregates(groups, List.of(measures));
    }

    static ReportQuery.Measure measure(long field, Aggregation aggregation) {
        return new ReportQuery.Measure(aggregation + "-" + field, field, aggregation);
    }

    static ReportQuery.Detail detail(List<String> groups, List<Long> columns, Long... sorts) {
        return new ReportQuery.Detail(groups, columns.stream().map(c -> new ReportQuery.Column("c" + c, c)).toList(),
                Arrays.stream(sorts).map(s -> new ReportQuery.Sort(s, SortDirection.ASC)).toList());
    }

    static ReportQuery.UniqueValue unique(List<String> groups, long field) {
        return new ReportQuery.UniqueValue(groups, "cell-" + field, field);
    }

    /** {@code [numbers] values}, so that whole levels can be compared. */
    static List<String> lines(ReportRows rows, int level) {
        return rows.levels().get(level).rows().stream()
                .map(r -> Arrays.toString(r.numbers()) + " " + Arrays.toString(r.values())).toList();
    }

    // ---- T1 of CR-008: rows, subtotals, total ------------------------------------------------------------------------------

    /** East China, June 2026: 143 orders in 3 cities and without one. */
    static ReportQuery t1() {
        return report(ORDERS, List.of(filter(ORDER_DATE, FilterOperator.BETWEEN, "[\"2026-06-01\", \"2026-06-30\"]"),
                        filter(ORDER_REGION, FilterOperator.EQ, "[\"华东\"]")),
                List.of(group("a3", CITY, null, SortDirection.ASC)),
                detail(List.of("a3"), List.of(ORDER_ID, ORDER_DATE, CUSTOMER_NAME, ORDER_AMOUNT), ORDER_DATE, ORDER_ID),
                aggregates(List.of("a3"), measure(CUSTOMER_NAME, Aggregation.COUNT_DISTINCT),
                        measure(ORDER_AMOUNT, Aggregation.SUM)),
                aggregates(List.of(), measure(CUSTOMER_NAME, Aggregation.COUNT_DISTINCT),
                        measure(ORDER_AMOUNT, Aggregation.SUM)));
    }

    /** The numbers of {@code report-samples/valid/t1-group-detail-subtotal.json}. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void rowsAddUpToTheSubtotalsOfTheirGroup(DatabaseKind kind) {
        Setup setup = new Setup(kind);

        ReportRows result = setup.run(t1());

        verify(setup.policy, times(1)).apply(any(), any());
        Object[] cities = result.groupValues().get("a3");
        // The order of Chinese texts differs between the databases, but nulls are last.
        assertThat(cities).containsExactlyInAnyOrder("上海", "南京", "杭州", null).endsWith((Object) null);
        Map<Object, String> bySubtotal = new HashMap<>();
        result.levels().get(1).rows().forEach(row -> {
            int number = row.numbers()[0];
            List<ReportRows.Row> rows = result.levels().get(0).rows().stream().filter(r -> r.numbers()[0] == number).toList();
            BigDecimal sum = rows.stream().map(r -> (BigDecimal) r.values()[3]).reduce(BigDecimal.ZERO, BigDecimal::add);
            assertThat((BigDecimal) row.values()[1]).isEqualByComparingTo(sum);
            assertThat(row.values()[0]).isEqualTo(rows.stream().map(r -> r.values()[2]).filter(c -> c != null).distinct().count());
            // Sorted by date, then by ID.
            assertThat(rows).isSortedAccordingTo(Comparator.comparing((ReportRows.Row r) -> (LocalDate) r.values()[1])
                    .thenComparing(r -> (Long) r.values()[0]));
            bySubtotal.put(cities[number - 1], rows.size() + " rows, " + row.values()[0] + " customers, "
                    + sum.stripTrailingZeros().toPlainString());
        });
        Map<Object, String> expected = new HashMap<>(Map.of("上海", "43 rows, 12 customers, 29638.8",
                "南京", "41 rows, 12 customers, 23104.3", "杭州", "51 rows, 12 customers, 39595.2"));
        expected.put(null, "8 rows, 5 customers, 11636.4");
        assertThat(bySubtotal).isEqualTo(expected);
        // The rows come city by city in the order of the numbers.
        assertThat(result.levels().get(0).rows()).hasSize(143)
                .extracting(r -> r.numbers()[0]).isSorted().contains(1, 2, 3, 4);
        assertThat(result.levels().get(2).rows()).singleElement().satisfies(total -> {
            assertThat(total.values()[0]).isEqualTo(12L);
            assertThat((BigDecimal) total.values()[1]).isEqualByComparingTo("103974.7");
        });
    }

    // ---- small data, the same on all databases -----------------------------------------------------------------------------

    static final Object[][] SALES = {
            {"north", "web", "2026-01-05", 10, "ann"}, {"north", "web", "2026-01-20", 20, "bob"},
            {"north", "shop", "2026-02-03", 40, "ann"}, {"south", null, "2026-02-10", 7, null},
            {"south", "web", "2026-02-11", null, "cid"}, {null, "shop", null, 100, "bob"}};

    /** Descending, by month, with nulls among the groups, the rows and the measures; rows that only differ by their sort. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void numbersAreInTheOrderOfTheReport(DatabaseKind kind) {
        Setup setup = new Setup(kind);
        setup.sql = PivotQueryIT.inline(SALES);

        ReportRows result = setup.run(report(INLINE, List.of(),
                List.of(group("r", REGION, null, SortDirection.DESC), group("m", DAY, TimeGrain.MONTH, SortDirection.DESC)),
                aggregates(List.of(), measure(AMOUNT, Aggregation.SUM), measure(AMOUNT, Aggregation.COUNT)),
                aggregates(List.of("r"), measure(AMOUNT, Aggregation.SUM), measure(CUSTOMER, Aggregation.COUNT_DISTINCT)),
                aggregates(List.of("r", "m"), measure(AMOUNT, Aggregation.SUM)),
                detail(List.of("r", "m"), List.of(CUSTOMER, AMOUNT), DAY),
                aggregates(List.of("m")),
                unique(List.of("m", "r"), REGION)));

        assertThat(result.groupValues().get("r")).containsExactly("south", "north", null);
        assertThat(result.groupValues().get("m"))
                .containsExactly(LocalDate.of(2026, 2, 1), LocalDate.of(2026, 1, 1), null);
        assertThat(lines(result, 0)).containsExactly("[] [177, 5]");
        assertThat(lines(result, 1)).containsExactly("[1] [7, 1]", "[2] [70, 2]", "[3] [100, 1]");
        assertThat(lines(result, 2)).containsExactly("[1, 1] [7]", "[2, 1] [40]", "[2, 2] [30]", "[3, 3] [100]");
        assertThat(lines(result, 3)).containsExactly("[1, 1] [null, 7]", "[1, 1] [cid, null]", "[2, 1] [ann, 40]",
                "[2, 2] [ann, 10]", "[2, 2] [bob, 20]", "[3, 3] [bob, 100]");
        assertThat(lines(result, 4)).containsExactly("[1] []", "[2] []", "[3] []");
        assertThat(lines(result, 5)).containsExactly("[1, 1] [south]", "[1, 2] [north]", "[2, 2] [north]", "[3, 3] [null]");
    }

    /**
     * MySQL and MariaDB ignore case, so {@code east}, {@code East} and {@code EAST} are one group, whose spelling may differ
     * between statements and rows. PostgreSQL has a group for each.
     */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void mixedCaseBelongsToTheSameNumberOnEveryLevel(DatabaseKind kind) {
        Setup setup = new Setup(kind);
        setup.sql = PivotQueryIT.inline(new Object[] {"east", "web", "2026-01-01", 1, "a"},
                new Object[] {"East", "WEB", "2026-01-02", 2, "A"}, new Object[] {"EAST", "Shop", "2026-01-03", 4, "b"},
                new Object[] {"West", "shop", "2026-01-04", 8, "a"}, new Object[] {"west", null, "2026-01-05", 16, null},
                new Object[] {null, "Web", "2026-01-06", 32, "a"});

        for (SortDirection direction : SortDirection.values()) {
            ReportRows result = setup.run(report(INLINE, List.of(),
                    List.of(group("r", REGION, null, direction), group("c", CHANNEL, null, direction)),
                    detail(List.of("r", "c"), List.of(REGION, CHANNEL, AMOUNT), DAY),
                    aggregates(List.of("r"), measure(AMOUNT, Aggregation.SUM)),
                    aggregates(List.of("r", "c"), measure(AMOUNT, Aggregation.SUM))));

            for (int level : List.of(1, 2)) {
                Map<List<Integer>, Long> sums = new HashMap<>();
                for (ReportRows.Row row : result.levels().get(0).rows()) {
                    List<Integer> key = Arrays.stream(row.numbers()).limit(level).boxed().toList();
                    sums.merge(key, (Long) row.values()[2], Long::sum);
                    // The numbers lead to the values of the row, in one of their spellings.
                    assertThat(lower(result.groupValues().get("r")[row.numbers()[0] - 1])).isEqualTo(lower(row.values()[0]));
                    assertThat(lower(result.groupValues().get("c")[row.numbers()[1] - 1])).isEqualTo(lower(row.values()[1]));
                }
                Map<List<Integer>, Long> subtotals = new HashMap<>();
                result.levels().get(level).rows().forEach(row -> subtotals.put(
                        Arrays.stream(row.numbers()).boxed().toList(), ((Number) row.values()[0]).longValue()));
                assertThat(subtotals).isEqualTo(sums);
            }
            assertThat(result.groupValues().get("r")).hasSize(kind == DatabaseKind.POSTGRESQL ? 6 : 3).endsWith((Object) null);
            assertThat(result.groupValues().get("c")).hasSize(kind == DatabaseKind.POSTGRESQL ? 6 : 3).endsWith((Object) null);
            if (kind != DatabaseKind.POSTGRESQL) {
                assertThat(result.levels().get(1).rows()).extracting(r -> r.values()[0].toString()).containsExactlyElementsOf(
                        direction == SortDirection.ASC ? List.of("7", "24", "32") : List.of("24", "7", "32"));
            }
        }
    }

    static String lower(Object text) {
        return text == null ? null : ((String) text).toLowerCase(Locale.ROOT);
    }

    /** Totals still have their row; that the others have none is not a mismatch. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void withoutDataOnlyTheTotalsHaveARow(DatabaseKind kind, CapturedOutput output) {
        Setup setup = new Setup(kind);
        setup.sql = PivotQueryIT.inline(SALES);

        ReportRows result = setup.run(report(INLINE, List.of(filter(REGION, FilterOperator.EQ, "[\"nowhere\"]")),
                List.of(group("r", REGION, null, SortDirection.ASC)),
                aggregates(List.of(), measure(AMOUNT, Aggregation.SUM), measure(AMOUNT, Aggregation.COUNT),
                        measure(CUSTOMER, Aggregation.COUNT_DISTINCT)),
                aggregates(List.of("r"), measure(AMOUNT, Aggregation.SUM)), detail(List.of("r"), List.of(AMOUNT), DAY),
                unique(List.of("r"), CUSTOMER), unique(List.of(), CUSTOMER)));

        assertThat(lines(result, 0)).containsExactly("[] [null, 0, 0]");
        assertThat(result.levels().subList(1, 5)).allSatisfy(level -> assertThat(level.rows()).isEmpty());
        assertThat(result.groupValues()).containsOnlyKeys("r").hasEntrySatisfying("r", v -> assertThat(v).isEmpty());
        assertThat(output.getAll()).contains(" rowCount=1 truncated=false paramCount=1 ", " statementCount=5 ");
    }

    // ---- unique values --------------------------------------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void aUniqueValueIsReturnedPerCombinationAndNullIsOneToo(DatabaseKind kind) {
        Setup setup = new Setup(kind);
        setup.sql = PivotQueryIT.inline(new Object[] {"a", "web", "2026-01-01", 1, "x"}, new Object[] {"a", "web", "2026-01-02", 2, "x"},
                new Object[] {"b", "web", "2026-01-03", 3, null}, new Object[] {"b", "web", "2026-01-03", 4, null});
        List<ReportQuery.Group> byRegion = List.of(group("r", REGION, null, SortDirection.ASC));

        ReportRows result = setup.run(report(INLINE, List.of(), byRegion, unique(List.of("r"), CUSTOMER),
                unique(List.of(), CHANNEL)));

        assertThat(lines(result, 0)).containsExactly("[1] [x]", "[2] [null]");
        assertThat(lines(result, 1)).containsExactly("[] [web]");

        // Two values; a null and a value; without groups. Even if there are too many rows as well.
        setup.sql = PivotQueryIT.inline(SALES);
        for (ReportQuery request : List.of(report(INLINE, List.of(), byRegion, unique(List.of("r"), CUSTOMER)),
                report(INLINE, List.of(filter(REGION, FilterOperator.EQ, "[\"south\"]")), byRegion,
                        unique(List.of("r"), CUSTOMER)),
                report(INLINE, List.of(), List.of(), unique(List.of(), CUSTOMER)))) {
            for (int maxRows : List.of(10_000, 1)) {
                setup.maxRows = maxRows;
                ApiException e = setup.failure(request, Role.EDITOR);
                assertThat(e.code()).isEqualTo(ErrorCode.REPORT_DATA_INVALID);
                assertThat(e.details()).isEqualTo(new ValueNotUniqueDetails("cell-" + CUSTOMER));
                assertThat(JSON.writeValueAsString(e.details()))
                        .isEqualTo("{\"reason\":\"VALUE_NOT_UNIQUE\",\"cellId\":\"cell-5\"}");
            }
        }
    }

    // ---- limits ----------------------------------------------------------------------------------------------------------

    /** 143 rows fit in 143, not in 142; the statements after the one that does not fit are not run. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void moreThanTheMaximumIsAnErrorNotCutOff(DatabaseKind kind, CapturedOutput output) {
        Setup setup = new Setup(kind);
        setup.maxRows = 143;
        assertThat(setup.run(t1()).levels().get(0).rows()).hasSize(143);

        setup.maxRows = 142;
        ApiException e = setup.failure(t1(), Role.EDITOR);

        assertThat(e.code()).isEqualTo(ErrorCode.REPORT_TOO_LARGE);
        assertThat(e.details()).isEqualTo(new QueryRowsLimitDetails(142));
        assertThat(JSON.writeValueAsString(e.details())).isEqualTo("{\"limit\":\"QUERY_ROWS\",\"max\":142}");
        assertThat(failures(output)).singleElement().asString()
                .contains("error=REPORT_TOO_LARGE", "paramCount=3", "statementIndex=3 reportId=7");

        // 4 cities: the second statement.
        setup.maxRows = 3;
        assertThat(setup.failure(t1(), Role.EDITOR).details()).isEqualTo(new QueryRowsLimitDetails(3));
        assertThat(failures(output)).hasSize(2).last().asString().contains("statementIndex=2 ");
    }

    static List<String> failures(CapturedOutput output) {
        return output.getAll().lines().filter(l -> l.contains("query.failed")).toList();
    }

    // ---- long texts (max_sort_length of MySQL and MariaDB) ---------------------------------------------------------------------

    /**
     * Texts that only differ after 1024 bytes cannot be numbered reliably by MySQL and MariaDB: refused as groups on every kind
     * of level, but fine as values. PostgreSQL numbers them.
     */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void longTextsAreRefusedAsGroupsExceptOnPostgres(DatabaseKind kind) throws SQLException {
        String prefix = "a".repeat(1100);
        List<ReportQuery.Group> byNote = List.of(group("n", NOTE, null, SortDirection.ASC));
        try {
            for (String options : PivotQueryIT.collations(kind)) {
                createTable(kind, options);
                asSuperuser(kind, "INSERT INTO sample.t531 VALUES ('r', 'web', NULL, 1, 'c', '" + prefix + "x'),"
                        + " ('r', 'web', NULL, 2, 'c', '" + prefix + "y'), ('r', 'web', NULL, 4, 'c', '" + prefix + "x')");
                for (ReportQuery.Level level : List.of(aggregates(List.of("n"), measure(AMOUNT, Aggregation.SUM)),
                        detail(List.of("n"), List.of(AMOUNT), AMOUNT), unique(List.of("n"), CUSTOMER))) {
                    Setup setup = new Setup(kind);
                    ReportQuery request = report(TABLE, List.of(), byNote, level);
                    if (kind == DatabaseKind.POSTGRESQL) {
                        assertThat(setup.run(request).groupValues().get("n")).containsExactly(prefix + "x", prefix + "y");
                        continue;
                    }
                    // Before the row limit too.
                    for (int maxRows : List.of(10_000, 1)) {
                        setup.maxRows = maxRows;
                        ApiException e = setup.failure(request, Role.ADMIN);
                        assertThat(e.code()).as(options).isEqualTo(ErrorCode.QUERY_FAILED);
                        assertThat(e.getMessage()).as(options).isEqualTo(LONG_TEXT);
                        assertThat(e.details()).as(options).isNull();
                    }
                }
                ReportRows asValue = new Setup(kind).run(report(TABLE, List.of(),
                        List.of(group("r", REGION, null, SortDirection.ASC)), detail(List.of("r"), List.of(NOTE), AMOUNT)));
                assertThat(asValue.levels().getFirst().rows()).extracting(r -> r.values()[0])
                        .containsExactly(prefix + "x", prefix + "y", prefix + "x");
            }
        } finally {
            createTable(kind, "");
        }
    }

    // ---- one snapshot, one timeout ------------------------------------------------------------------------------------------

    /**
     * While the first statement is read, someone adds a region that sorts before the others. With the database's default of
     * {@code READ COMMITTED} the next statements would see it, and their numbers would be one higher.
     */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void rowsAddedBetweenTheStatementsAreNotSeen(DatabaseKind kind) throws SQLException {
        asSuperuser(kind, "DELETE FROM sample.t531", "INSERT INTO sample.t531 (region, amount) VALUES ('b', 1), ('b', 2), ('c', 4)");
        ReportQuery request = report(TABLE, List.of(), List.of(group("r", REGION, null, SortDirection.ASC)),
                aggregates(List.of("r"), measure(AMOUNT, Aggregation.SUM)), detail(List.of("r"), List.of(AMOUNT), AMOUNT),
                aggregates(List.of(), measure(AMOUNT, Aggregation.SUM)));
        String isolation = kind == DatabaseKind.POSTGRESQL ? null : PivotQueryIT.isolation(kind);
        if (isolation != null) {
            asSuperuser(kind, "SET GLOBAL TRANSACTION ISOLATION LEVEL READ COMMITTED");
        }
        try {
            Setup setup = new Setup(kind);
            // Its connections are opened now, with the new default.
            setup.datasource = save(kind);
            try (Connection pooled = pools.borrow(setup.datasource)) {
                assertThat(pooled.getTransactionIsolation()).isEqualTo(Connection.TRANSACTION_READ_COMMITTED);
                pooled.rollback();
            }
            boolean[] written = {false};
            JdbcResultMapper mapper = new JdbcResultMapper();
            setup.mapper = (rs, index, column, database, zone) -> {
                if (!written[0]) {
                    written[0] = true;
                    asSuperuser(kind, "INSERT INTO sample.t531 (region, amount) VALUES ('a', 32), ('b', 64)");
                }
                return mapper.read(rs, index, column, database, zone);
            };

            ReportRows result = setup.run(request);

            assertThat(written[0]).isTrue();
            assertThat(result.groupValues().get("r")).containsExactly("b", "c");
            assertThat(lines(result, 0)).containsExactly("[1] [3]", "[2] [4]");
            assertThat(lines(result, 1)).containsExactly("[1] [1]", "[1] [2]", "[2] [4]");
            assertThat(lines(result, 2)).containsExactly("[] [7]");
            // The rows were there to be seen.
            assertThat(lines(setup.run(request), 2)).containsExactly("[] [103]");
            pools.evict(setup.datasource);
        } finally {
            if (isolation != null) {
                asSuperuser(kind, "SET GLOBAL TRANSACTION ISOLATION LEVEL " + isolation.replace('-', ' '));
            }
        }
    }

    /** What a table without transactions would do: the statements see different data. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void statementsThatSeeDifferentDataAreRefused(DatabaseKind kind, CapturedOutput output) {
        Setup setup = new Setup(kind);
        setup.sql = PivotQueryIT.inline(SALES);
        // The rows, which run last, without those of the south.
        setup.generator = changing(2, sql -> sql.replaceFirst("(?s)^(.*) ORDER BY ", "$1 WHERE region <> 'south' ORDER BY "));

        ApiException e = setup.failure(report(INLINE, List.of(), List.of(group("r", REGION, null, SortDirection.ASC)),
                detail(List.of("r"), List.of(AMOUNT), DAY), aggregates(List.of("r"), measure(AMOUNT, Aggregation.SUM))),
                Role.ADMIN);

        assertThat(e.code()).isEqualTo(ErrorCode.QUERY_FAILED);
        assertThat(e.getMessage()).isEqualTo("查询期间数据发生了变化，小计对不上，请重试");
        assertThat(e.details()).isNull();
        assertThat(failures(output)).singleElement().asString().contains("error=QUERY_FAILED", "statementIndex=0 reportId=7");
    }

    /** Every statement takes 0.4 seconds, all 5 together 2: more than the 1 second for the request. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void allStatementsShareOneTimeout(DatabaseKind kind, CapturedOutput output) {
        Setup setup = new Setup(kind);
        setup.sql = PivotQueryIT.inline(new Object[] {"north", "web", "2026-01-05", 10, "ann"});
        ReportQuery request = report(INLINE, List.of(), List.of(), IntStream.range(0, 5)
                .mapToObj(i -> aggregates(List.of(), measure(AMOUNT, Aggregation.SUM))).toArray(ReportQuery.Level[]::new));
        String sleep = kind == DatabaseKind.POSTGRESQL ? "CAST(pg_sleep(0.4) AS text)" : "SLEEP(0.4)";
        setup.generator = (ir, database) -> {
            RenderedSql sql = new AstSqlGenerator().generate(ir, database);
            return new RenderedSql("SELECT q.* FROM (" + sql.sql() + ") q CROSS JOIN (SELECT " + sleep + " AS z) s"
                    + " WHERE s.z IS NOT NULL", sql.params());
        };
        // Fast enough with time for all of them; also warms up the pool.
        assertThat(setup.run(request).levels()).hasSize(5);

        setup.timeoutSeconds = 1;
        long started = System.nanoTime();
        ApiException e = setup.failure(request, Role.VIEWER);

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isBetween(Duration.ofMillis(1000), Duration.ofMillis(2000));
        assertThat(e.code()).isEqualTo(ErrorCode.QUERY_TIMEOUT);
        assertThat(e.details()).isEqualTo(new QueryTimeoutDetails(1));
        assertThat(failures(output)).singleElement().asString().contains("error=QUERY_TIMEOUT")
                .containsPattern("statementIndex=[34]");
    }

    // ---- database errors ----------------------------------------------------------------------------------------------------

    /** The total works, the subtotals name a column that does not exist. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void aFailingStatementTellsEachRoleWhatItMaySee(DatabaseKind kind, CapturedOutput output) {
        String leak = "leak_column_531";
        String code = kind == DatabaseKind.POSTGRESQL ? "42703" : "1054";
        UnaryOperator<String> failing = sql -> sql.replaceFirst(" FROM ", ", " + leak + " FROM ");
        Setup setup = new Setup(kind);
        setup.sql = PivotQueryIT.inline(SALES);
        ReportQuery onSql = report(INLINE, List.of(), List.of(group("r", REGION, null, SortDirection.ASC)),
                aggregates(List.of(), measure(AMOUNT, Aggregation.SUM)), aggregates(List.of("r")));
        ReportQuery generic = new ReportQuery(onSql.entry(), INLINE, onSql.filters(), onSql.groups(), onSql.levels(), true);

        List<ApiException> errors = new ArrayList<>();
        for (var attempt : List.of(Map.entry(onSql, Role.EDITOR), Map.entry(onSql, Role.VIEWER),
                Map.entry(onSql, Role.ADMIN), Map.entry(generic, Role.ADMIN), Map.entry(t1(), Role.EDITOR))) {
            setup.generator = changing(2, failing);
            errors.add(setup.failure(attempt.getKey(), attempt.getValue()));
        }

        assertThat(errors).extracting(ApiException::code).containsOnly(ErrorCode.QUERY_FAILED);
        assertThat(errors.get(0).getMessage()).isEqualTo("SQL 数据集查询失败（数据库错误码 " + code + "），请联系管理员处理");
        assertThat(errors.get(0).details()).isEqualTo(new QueryFailedDetails(code));
        for (int viewer : List.of(1, 3)) {
            assertThat(errors.get(viewer).getMessage()).isEqualTo("报表取数失败，请联系报表所有者");
            assertThat(errors.get(viewer).details()).isNull();
        }
        assertThat(errors.get(2).getMessage()).contains(leak);
        assertThat(errors.get(4).getMessage())
                .isEqualTo("表 sample.sales_orders 在数据源里已不存在或结构已变化，请重新同步元数据");
        assertThat(output.getAll()).doesNotContain(leak, "query.executed");
        assertThat(failures(output)).hasSize(5).allMatch(l -> l.contains("statementIndex=2 reportId=7"));
    }

    // ---- many levels --------------------------------------------------------------------------------------------------------

    /** All orders of the sample by region, city and month: the rows of the finest level add up to every other. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void everyLevelOfTheSampleFitsTogether(DatabaseKind kind) {
        List<List<String>> keys = List.of(List.of(), List.of("r"), List.of("m"), List.of("r", "m"), List.of("r", "c"),
                List.of("r", "c", "m"));
        ReportRows result = new Setup(kind).run(report(ORDERS, List.of(),
                List.of(group("r", ORDER_REGION, null, SortDirection.DESC), group("c", CITY, null, SortDirection.ASC),
                        group("m", ORDER_DATE, TimeGrain.MONTH, SortDirection.DESC)),
                keys.stream().map(k -> aggregates(k, measure(ORDER_ID, Aggregation.COUNT),
                        measure(ORDER_AMOUNT, Aggregation.SUM))).toArray(ReportQuery.Level[]::new)));

        assertThat(result.levels().get(0).rows().getFirst().values()[0]).isEqualTo(10952L);
        List<ReportRows.Row> finest = result.levels().get(5).rows();
        for (int level = 0; level < 5; level++) {
            int[] positions = keys.get(level).stream().mapToInt(List.of("r", "c", "m")::indexOf).toArray();
            Map<List<Integer>, BigDecimal> sums = new HashMap<>();
            finest.forEach(row -> sums.merge(Arrays.stream(positions).mapToObj(p -> row.numbers()[p]).toList(),
                    ((BigDecimal) row.values()[1]).stripTrailingZeros(), (a, b) -> a.add(b).stripTrailingZeros()));
            Map<List<Integer>, BigDecimal> totals = new HashMap<>();
            result.levels().get(level).rows().forEach(row -> totals.put(
                    Arrays.stream(row.numbers()).boxed().toList(), ((BigDecimal) row.values()[1]).stripTrailingZeros()));
            assertThat(totals).as(keys.get(level).toString()).isEqualTo(sums);
        }
        assertThat(new HashSet<>(Arrays.asList(result.groupValues().get("m")))).hasSize(result.groupValues().get("m").length);
        assertThat(result.groupValues().get("m")).isSortedAccordingTo((a, b) -> ((LocalDate) b).compareTo((LocalDate) a));
    }
}
