package org.aibi.query;

import static org.aibi.query.CrossDbAssert.Mode.EXACT;
import static org.aibi.query.CrossDbAssert.Mode.NUMERIC;
import static org.aibi.query.CrossDbAssert.Mode.RELATIVE;
import static org.aibi.query.CrossDbAssert.row;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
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
import org.aibi.datasource.SampleMariaDb;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.api.DatasourceCatalog;
import org.aibi.datasource.api.SourceMetadata;
import org.aibi.datasource.pool.DatasourcePoolRegistry;
import org.aibi.query.CrossDbAssert.Mode;
import org.aibi.query.exec.JdbcResultMapper;
import org.aibi.query.exec.PivotTooManyColumnsDetails;
import org.aibi.query.exec.QueryExecutor;
import org.aibi.query.exec.QueryFailedDetails;
import org.aibi.query.exec.QueryTimeoutDetails;
import org.aibi.query.exec.ResultMapper;
import org.aibi.query.ir.QueryIr;
import org.aibi.query.plan.AstSqlGenerator;
import org.aibi.query.policy.NoopQueryPolicy;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.result.PivotTotals;
import org.aibi.query.result.QueryResult;
import org.aibi.query.result.ResultColumn;
import org.aibi.query.spec.ChartSpecParser;
import org.aibi.query.spec.ResolvedSpec;
import org.aibi.query.spec.SpecValidator;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.query.spi.FieldRole;
import org.aibi.query.sql.SqlGenerator;
import org.aibi.query.sql.render.RenderedSql;
import org.aibi.support.SampleMysql;
import org.aibi.support.SamplePg;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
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
 * Pivot tables through {@link QueryService#runChart} on PostgreSQL, MySQL and MariaDB with the pools of the application
 * (PRD US-53, 架构 §2.6.5). {@code PIVOT} is closed to requests until it can also show its SQL, so the validated spec is
 * passed in, on datasets that only exist here.
 */
@SpringBootTest
@Import(TestcontainersConfig.class)
@ExtendWith(OutputCaptureExtension.class)
class PivotQueryIT {

    static final JsonMapper JSON = JsonMapper.builder().build();
    static final long ORDERS = 1;
    static final long INLINE = 2;
    static final long TABLE = 3;
    static final String LONG_TEXT = "维度里有超过 256 个字符的长文本，数据库无法可靠地区分和排序，不能画成透视表。请换用较短的字段做维度，或把这类值筛选掉";

    static final Map<DatabaseKind, Long> DATASOURCES = new EnumMap<>(DatabaseKind.class);

    @Autowired
    DatasourceCatalog catalog;

    @Autowired
    DatasourcePoolRegistry pools;

    @Autowired
    SourceMetadata metadata;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    CredentialCipher cipher;

    // ---- setup -------------------------------------------------------------------------------------------------

    @BeforeAll
    static void createTables() throws SQLException {
        for (DatabaseKind kind : DatabaseKind.values()) {
            asSuperuser(kind, "DROP TABLE IF EXISTS sample.t437_live", "DROP TABLE IF EXISTS sample.t437_notes",
                    "CREATE TABLE sample.t437_live (region varchar(20), channel varchar(20), amount int)",
                    "CREATE TABLE sample.t437_notes (region varchar(20), channel varchar(20), note text, amount int)");
            if (kind == DatabaseKind.POSTGRESQL) {
                asSuperuser(kind, "GRANT SELECT ON sample.t437_live, sample.t437_notes TO " + SamplePg.READER);
            }
        }
    }

    @AfterAll
    static void dropTables() throws SQLException {
        for (DatabaseKind kind : DatabaseKind.values()) {
            asSuperuser(kind, "DROP TABLE IF EXISTS sample.t437_live", "DROP TABLE IF EXISTS sample.t437_notes");
        }
    }

    static Connection superuser(DatabaseKind kind) throws SQLException {
        return switch (kind) {
            case POSTGRESQL -> SamplePg.raw(SamplePg.SUPERUSER, SamplePg.SUPERUSER_PASSWORD);
            case MYSQL -> SampleMysql.raw(SampleMysql.SUPERUSER, SampleMysql.SUPERUSER_PASSWORD);
            case MARIADB -> SampleMariaDb.admin();
        };
    }

    static void asSuperuser(DatabaseKind kind, String... statements) throws SQLException {
        try (Connection connection = superuser(kind); Statement statement = connection.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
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
                .params("t437-" + kind + "-" + System.nanoTime(), kind.name(), spec.host(), spec.port(), spec.database(),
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
        String table = "t437_live";
        int timeoutSeconds = 30;
        int maxRows = 10_000;
        SqlGenerator generator = new AstSqlGenerator();
        ResultMapper mapper = new JdbcResultMapper();

        Setup(DatabaseKind kind) {
            this.kind = kind;
            this.datasource = DATASOURCES.get(kind);
        }

        Optional<DatasetLookup.Dataset> dataset(long id) {
            List<DatasetLookup.Field> own = List.of(field(1, "region", DataType.STRING), field(2, "channel", DataType.STRING),
                    field(3, "note", DataType.STRING), field(4, "day", DataType.DATE), field(5, "amount", DataType.INTEGER),
                    field(6, "customer", DataType.STRING), field(7, "moment", DataType.DATETIME),
                    field(8, "code", DataType.INTEGER));
            if (id == ORDERS) {
                List<String> names = List.of("region", "city", "product_code", "channel", "order_date", "order_id", "quantity",
                        "amount", "customer_name", "unit_price", "discount");
                return Optional.of(new DatasetLookup.Dataset(id, datasource, DatasetKind.TABLE, "sample", "sales_orders", null,
                        IntStream.range(0, names.size()).mapToObj(i -> field(i + 1, names.get(i),
                                SampleExpected.column(names.get(i)).type())).toList()));
            }
            return Optional.of(id == INLINE
                    ? new DatasetLookup.Dataset(id, datasource, DatasetKind.SQL, null, null, sql, own)
                    : new DatasetLookup.Dataset(id, datasource, DatasetKind.TABLE, "sample", table, null, own));
        }

        QueryResult run(String spec) {
            return run(spec, Role.EDITOR);
        }

        QueryResult run(String spec, Role role) {
            ResolvedSpec resolved = SpecValidator.validate(ChartSpecParser.parse(JSON.readTree(spec)), this::dataset, maxRows);
            QueryService service = new QueryService(catalog, new NoopQueryPolicy(), generator, new QueryExecutor(pools, mapper),
                    new QueryProperties(timeoutSeconds, maxRows, 1000), metadata, this::dataset);
            return service.runChart(resolved, List.of(), new QueryContext(1, role, QueryEntry.CHART_DATA));
        }

        ApiException failure(String spec, Role role) {
            ApiException e = catchThrowableOfType(ApiException.class, () -> run(spec, role));
            assertThat(e).as("expected an ApiException").isNotNull();
            return e;
        }
    }

    static String spec(long dataset, String dimensions, String series, String measures, String more) {
        return "{\"specVersion\": 1, \"chartType\": \"PIVOT\", \"datasetId\": " + dataset + ", \"dimensions\": [" + dimensions
                + "], \"series\": [" + series + "], \"measures\": [" + measures + "]" + more + "}";
    }

    static String dim(int... fields) {
        return String.join(", ", Arrays.stream(fields).mapToObj(f -> "{\"fieldId\": " + f + "}").toList());
    }

    static String measure(int field, String aggregation) {
        return "{\"fieldId\": " + field + ", \"aggregation\": \"" + aggregation + "\"}";
    }

    static PivotTotals totals(QueryResult result, int rowDimensionCount, boolean bySeries) {
        return result.totals().stream()
                .filter(t -> t.rowDimensionCount() == rowDimensionCount && t.bySeries() == bySeries).findFirst().orElseThrow();
    }

    // ---- the same expected values on all databases -------------------------------------------------------------------

    /** {@code region, channel, day, amount, customer}, in the SQL all three understand. */
    static String inline(Object[]... rows) {
        List<String> selects = new ArrayList<>();
        for (Object[] row : rows) {
            selects.add("SELECT " + PivotSqlIT.text((String) row[0]) + " AS region, " + PivotSqlIT.text((String) row[1])
                    + " AS channel, CAST(" + PivotSqlIT.text((String) row[2]) + " AS date) AS day, " + row[3] + " AS amount, "
                    + PivotSqlIT.text((String) row[4]) + " AS customer");
        }
        return String.join(" UNION ALL ", selects);
    }

    static final String SUM_DISTINCT_AVG_COUNT = String.join(", ", measure(5, "SUM"), measure(6, "COUNT_DISTINCT"),
            measure(5, "AVG"), measure(5, "COUNT"));
    static final List<Mode> MEASURE_MODES = List.of(NUMERIC, EXACT, RELATIVE, EXACT);

    static void assertRows(String what, List<List<Object>> actual, List<List<Object>> expected) {
        List<Mode> modes = new ArrayList<>(Collections.nCopies(expected.getFirst().size() - 4, EXACT));
        modes.addAll(MEASURE_MODES);
        CrossDbAssert.assertSameRowsInOrder(what, expected, actual, modes);
    }

    /**
     * Written by hand, one set for all databases. Distinct customers and averages do not add up from the cells; there are
     * nulls in both kinds of dimension, in the customer and in the amount.
     */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void subtotalsAreComputedFromTheRowsNotFromTheCells(DatabaseKind kind) {
        Setup setup = new Setup(kind);
        setup.sql = inline(new Object[] {"north", "web", "2026-01-05", 10, "ann"},
                new Object[] {"north", "web", "2026-01-20", 20, "bob"},
                new Object[] {"north", "shop", "2026-01-31", 40, "ann"},
                new Object[] {"north", "web", "2026-02-01", 5, "ann"},
                new Object[] {"south", null, "2026-02-10", 7, null},
                new Object[] {"south", "web", "2026-02-11", null, "cid"},
                new Object[] {null, "shop", null, 100, "bob"});

        QueryResult result = setup.run(spec(INLINE, "{\"fieldId\": 1}, {\"fieldId\": 4, \"timeGrain\": \"MONTH\"}", dim(2),
                SUM_DISTINCT_AVG_COUNT, ""));

        LocalDate january = LocalDate.of(2026, 1, 1);
        LocalDate february = LocalDate.of(2026, 2, 1);
        assertThat(result.columns()).extracting(ResultColumn::key).containsExactly("d0", "d1", "s0", "m0", "m1", "m2", "m3");
        assertThat(result.truncated()).isFalse();
        assertRows("cells", result.rows(), List.of(
                row("north", january, "shop", 40, 1L, 40, 1L), row("north", january, "web", 30, 2L, 15, 2L),
                row("north", february, "web", 5, 1L, 5, 1L),
                row("south", february, "web", null, 1L, null, 0L), row("south", february, null, 7, 0L, 7, 1L),
                row(null, null, "shop", 100, 1L, 100, 1L)));
        assertThat(result.totals()).extracting(t -> t.rowDimensionCount() + "/" + t.bySeries())
                .containsExactly("0/true", "2/false", "1/true", "1/false", "0/false");
        assertThat(result.totals()).noneMatch(PivotTotals::truncated);
        assertRows("column totals", totals(result, 0, true).rows(), List.of(
                row("shop", 140, 2L, 70, 2L), row("web", 35, 3L, new BigDecimal("11.66666666666666667"), 3L),
                row(null, 7, 0L, 7, 1L)));
        assertRows("row totals", totals(result, 2, false).rows(), List.of(
                row("north", january, 70, 2L, new BigDecimal("23.33333333333333333"), 3L), row("north", february, 5, 1L, 5, 1L),
                row("south", february, 7, 1L, 7, 1L), row(null, null, 100, 1L, 100, 1L)));
        assertRows("subtotals", totals(result, 1, true).rows(), List.of(
                row("north", "shop", 40, 1L, 40, 1L), row("north", "web", 35, 2L, new BigDecimal("11.66666666666666667"), 3L),
                row("south", "web", null, 1L, null, 0L), row("south", null, 7, 0L, 7, 1L),
                row(null, "shop", 100, 1L, 100, 1L)));
        assertRows("row totals of the subtotals", totals(result, 1, false).rows(), List.of(
                row("north", 75, 2L, new BigDecimal("18.75"), 4L), row("south", 7, 1L, 7, 1L), row(null, 100, 1L, 100, 1L)));
        assertRows("grand total", totals(result, 0, false).rows(),
                List.of(row(182, 3L, new BigDecimal("30.33333333333333333"), 6L)));
    }

    /**
     * MySQL and MariaDB ignore case, so {@code east}, {@code East} and {@code EAST} are one group whose name differs from
     * statement to statement; every level must write it the same. PostgreSQL has three groups.
     */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void aGroupIsSpelledTheSameOnEveryLevel(DatabaseKind kind) {
        Setup setup = new Setup(kind);
        setup.sql = inline(new Object[] {"east", "x", "2026-01-01", 1, "a"}, new Object[] {"East", "Y", "2026-01-02", 2, "A"},
                new Object[] {"EAST", "y", "2026-01-03", 4, "b"}, new Object[] {"West", "X", "2026-01-04", 8, "a"},
                new Object[] {"west", null, "2026-01-05", 16, null}, new Object[] {null, "x", "2026-01-06", 32, "a"});

        // A row for each day, so that the region is repeated.
        QueryResult result = setup.run(spec(INLINE, dim(1, 4), dim(2), SUM_DISTINCT_AVG_COUNT, ""));

        for (PivotTotals level : result.totals()) {
            if (level.rowDimensionCount() > 0) {
                assertThat(level.rows().stream().map(List::getFirst).distinct().toList())
                        .isEqualTo(result.rows().stream().map(List::getFirst).distinct().toList());
            }
            if (level.bySeries()) {
                int column = level.rowDimensionCount();
                assertThat(level.rows()).extracting(r -> r.get(column)).containsOnlyElementsOf(
                        result.rows().stream().map(r -> r.get(2)).toList());
            }
        }
        List<Object> regionSums = totals(result, 1, false).rows().stream().map(r -> r.get(1)).toList();
        List<Object> regionCustomers = totals(result, 1, false).rows().stream().map(r -> r.get(2)).toList();
        List<Object> columnSums = totals(result, 0, true).rows().stream().map(r -> r.get(1)).toList();
        if (kind == DatabaseKind.POSTGRESQL) {
            assertThat(regionSums).hasSize(6).last().isEqualTo(32L);
            assertThat(columnSums).hasSize(5).last().isEqualTo(16L);
        } else {
            assertThat(regionSums).containsExactly(7L, 24L, 32L);
            assertThat(regionCustomers).containsExactly(2L, 1L, 1L);
            assertThat(columnSums).containsExactly(41L, 6L, 16L);
            assertThat(totals(result, 1, false).rows()).extracting(r -> String.valueOf(r.getFirst()).toLowerCase())
                    .containsExactly("east", "west", "null");
        }
    }


    /** The sample's 10952 orders against {@code expected.json}: with averages, which only the database can compute. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void theSampleOrdersHaveTheTotalsOfExpectedJson(DatabaseKind kind) {
        String quarter = "{\"fieldId\": 5, \"timeGrain\": \"QUARTER\"}";
        QueryResult sums = new Setup(kind).run(spec(ORDERS, dim(1, 2, 3), quarter,
                String.join(", ", measure(6, "COUNT"), measure(7, "SUM"), measure(8, "SUM")), ", \"limit\": 10000"));
        QueryResult averages = new Setup(kind).run(spec(ORDERS, dim(1, 2), quarter,
                String.join(", ", measure(7, "AVG"), measure(10, "AVG"), measure(11, "AVG"), measure(8, "AVG")), ""));

        assertThat(sums.totals()).hasSize(7);
        JsonNode expected = SampleExpected.salesOrders();
        List<List<Object>> quarters = new ArrayList<>();
        expected.get("by_quarter").forEach(g -> quarters.add(row(LocalDate.parse(g.get("quarter").asString()),
                g.get("orders").asLong(), g.get("quantity").asLong(), SampleExpected.decimal(g.get("amount")))));
        CrossDbAssert.assertSameRowsInOrder("quarters", quarters, totals(sums, 0, true).rows(),
                List.of(EXACT, EXACT, EXACT, NUMERIC));
        CrossDbAssert.assertSameRows("regions", CrossDbQueryIT.expectedGroups("by_region", "region", false),
                totals(sums, 1, false).rows(), 1, List.of(EXACT, EXACT, EXACT, NUMERIC));
        CrossDbAssert.assertSameRows("averages by region", CrossDbQueryIT.expectedGroups("by_region", "region", true).stream()
                        .map(r -> row(r.getFirst(), r.get(4), r.get(5), r.get(6), r.get(7))).toList(),
                totals(averages, 1, false).rows(), 1, List.of(EXACT, RELATIVE, RELATIVE, RELATIVE, RELATIVE));
        JsonNode all = expected.get("totals");
        CrossDbAssert.assertSameRowsInOrder("all orders", List.of(row(all.get("orders").asLong(), all.get("quantity").asLong(),
                SampleExpected.decimal(all.get("amount")))), totals(sums, 0, false).rows(), List.of(EXACT, EXACT, NUMERIC));
        CrossDbAssert.assertSameRowsInOrder("averages of all orders", List.of(CrossDbQueryIT.AVERAGE_KEYS.stream()
                        .map(k -> (Object) SampleExpected.decimal(all.get(k))).toList()), totals(averages, 0, false).rows(),
                List.of(RELATIVE, RELATIVE, RELATIVE, RELATIVE));
    }

    // ---- limits --------------------------------------------------------------------------------------------------------

    /** 8 quarters, but a limit of 5: of the spec, then of {@code BI_QUERY_MAX_ROWS}. Neither counts columns. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void theColumnTotalsAreCompleteWhateverTheLimit(DatabaseKind kind) {
        String quarter = "{\"fieldId\": 5, \"timeGrain\": \"QUARTER\"}";
        QueryResult full = new Setup(kind).run(spec(ORDERS, dim(1, 2), quarter, measure(7, "SUM"), ""));
        Setup capped = new Setup(kind);
        capped.maxRows = 5;
        QueryResult tiny = new Setup(kind).run(spec(ORDERS, dim(1, 2), quarter, measure(7, "SUM"), ", \"limit\": 5"));

        for (QueryResult result : List.of(tiny, capped.run(spec(ORDERS, dim(1, 2), quarter, measure(7, "SUM"), "")))) {
            // The first city already has 8 quarters: no whole group fits.
            assertThat(result).isEqualTo(new QueryResult(result.columns(), List.of(), true, 5, List.of(), null, null));
        }

        QueryResult twenty = new Setup(kind).run(spec(ORDERS, dim(1, 2), quarter, measure(7, "SUM"), ", \"limit\": 20"));
        assertThat(twenty.truncated()).isTrue();
        assertThat(twenty.rows()).hasSize(16).isEqualTo(full.rows().subList(0, 16));
        assertThat(totals(twenty, 0, true)).isEqualTo(totals(full, 0, true));
        assertThat(totals(twenty, 0, true).rows()).hasSize(8);
        assertThat(totals(twenty, 0, false)).isEqualTo(totals(full, 0, false));
        assertThat(totals(twenty, 2, false).rows()).isEqualTo(totals(full, 2, false).rows().subList(0, 2));
        assertThat(totals(twenty, 1, true).rows()).isEqualTo(totals(full, 1, true).rows().subList(0, 8));
        assertThat(totals(twenty, 1, false).rows()).isEqualTo(totals(full, 1, false).rows().subList(0, 1));
    }

    /** 3 measures: 66 column values fit into 200 columns, 67 do not. The limit of the spec is smaller than either. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void moreThan200ColumnsAreRefusedWithoutRunningTheOtherStatements(DatabaseKind kind, CapturedOutput output) {
        String day = "{\"fieldId\": 5, \"timeGrain\": \"DAY\"}";
        String measures = String.join(", ", measure(7, "SUM"), measure(8, "SUM"), measure(6, "COUNT"));
        String until = ", \"limit\": 10, \"filters\": [{\"fieldId\": 5, \"operator\": \"BETWEEN\", \"values\": [\"2025-01-01\", \"%s\"]}]";

        QueryResult fits = new Setup(kind).run(spec(ORDERS, dim(1), day, measures, until.formatted("2025-03-07")));
        ApiException e = new Setup(kind).failure(spec(ORDERS, dim(1), day, measures, until.formatted("2025-03-08")), Role.VIEWER);

        // No region has all of its days within 10 rows, but the columns were counted.
        assertThat(fits.truncated()).isTrue();
        assertThat(e.code()).isEqualTo(ErrorCode.PIVOT_TOO_MANY_COLUMNS);
        assertThat(e.details()).isEqualTo(new PivotTooManyColumnsDetails(200));
        assertThat(output.getAll().lines().filter(l -> l.contains("query.failed")).toList()).singleElement().asString()
                .contains("error=PIVOT_TOO_MANY_COLUMNS", "paramCount=2", "statementIndex=1");
    }

    // ---- one snapshot -----------------------------------------------------------------------------------------------------

    /**
     * While the first statement is read, someone adds a region that sorts before the others. With the database's default of
     * {@code READ COMMITTED} the next statements would see it: all ranks move by one and the totals land on the wrong region.
     */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void rowsAddedBetweenTheStatementsAreNotSeen(DatabaseKind kind) throws SQLException {
        String table = "sample.t437_live";
        asSuperuser(kind, "DELETE FROM " + table, "INSERT INTO " + table
                + " VALUES ('b', 'web', 1), ('b', 'shop', 2), ('c', 'web', 4), ('c', 'shop', 8), ('d', 'web', 16)");
        // With a limit and no new column, so that every level fits: only the numbers would be wrong.
        String spec = spec(TABLE, dim(1), dim(2), measure(5, "SUM"), ", \"limit\": 4");
        String isolation = kind == DatabaseKind.POSTGRESQL ? null : isolation(kind);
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
                    asSuperuser(kind, "INSERT INTO " + table + " VALUES ('a', 'web', 32), ('b', 'web', 64)");
                }
                return mapper.read(rs, index, column, database, zone);
            };

            QueryResult result = setup.run(spec);

            assertThat(written[0]).isTrue();
            assertThat(result.rows()).containsExactly(row("b", "shop", 2L), row("b", "web", 1L), row("c", "shop", 8L),
                    row("c", "web", 4L));
            assertThat(totals(result, 0, true).rows()).containsExactly(row("shop", 10L), row("web", 21L));
            assertThat(totals(result, 1, false).rows()).containsExactly(row("b", 3L), row("c", 12L));
            assertThat(totals(result, 0, false).rows()).containsExactly(row(31L));
            // The rows were there to be seen.
            assertThat(totals(setup.run(spec), 0, false).rows()).containsExactly(row(127L));
            pools.evict(setup.datasource);
        } finally {
            if (isolation != null) {
                asSuperuser(kind, "SET GLOBAL TRANSACTION ISOLATION LEVEL " + isolation.replace('-', ' '));
            }
        }
    }

    static String isolation(DatabaseKind kind) throws SQLException {
        try (Connection c = superuser(kind); Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT @@global.transaction_isolation")) {
            rs.next();
            return rs.getString(1);
        }
    }

    // ---- failures ------------------------------------------------------------------------------------------------------------

    /** Changes the SQL of statement {@code number}, counting from 1. */
    static SqlGenerator changing(int number, UnaryOperator<String> change) {
        int[] calls = {0};
        return (QueryIr ir, DatabaseKind kind) -> {
            RenderedSql sql = new AstSqlGenerator().generate(ir, kind);
            return ++calls[0] == number ? new RenderedSql(change.apply(sql.sql()), sql.params()) : sql;
        };
    }

    /** Statements 1 (column totals) and 2 (cells) work, 4 (subtotals) names a column that does not exist. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void aFailingSubtotalTellsAnEditorNothingOfTheSqlDataset(DatabaseKind kind, CapturedOutput output) {
        String leak = "leak_column_437";
        String code = kind == DatabaseKind.POSTGRESQL ? "42703" : "1054";
        Setup setup = new Setup(kind);
        setup.sql = inline(new Object[] {"north", "web", "2026-01-05", 10, "ann"});
        String sqlDataset = spec(INLINE, dim(1, 4), dim(2), measure(5, "SUM"), "");
        UnaryOperator<String> failing = sql -> sql.replaceFirst(" FROM ", ", " + leak + " FROM ");

        setup.generator = changing(4, failing);
        ApiException editor = setup.failure(sqlDataset, Role.EDITOR);
        setup.generator = changing(4, failing);
        ApiException viewer = setup.failure(sqlDataset, Role.VIEWER);
        setup.generator = changing(4, failing);
        ApiException admin = setup.failure(sqlDataset, Role.ADMIN);
        setup.generator = changing(4, failing);
        ApiException onTable = setup.failure(spec(ORDERS, dim(1, 2), dim(4), measure(7, "SUM"), ""), Role.EDITOR);

        assertThat(List.of(editor, viewer, admin, onTable)).extracting(ApiException::code).containsOnly(ErrorCode.QUERY_FAILED);
        assertThat(editor.getMessage()).isEqualTo("SQL 数据集查询失败（数据库错误码 " + code + "），请联系管理员处理");
        assertThat(editor.details()).isEqualTo(new QueryFailedDetails(code));
        assertThat(viewer.getMessage()).isEqualTo("图表取数失败，请联系图表所有者");
        assertThat(viewer.details()).isNull();
        assertThat(admin.getMessage()).contains(leak);
        assertThat(onTable.getMessage()).isEqualTo("表 sample.sales_orders 在数据源里已不存在或结构已变化，请重新同步元数据");
        assertThat(output.getAll()).doesNotContain(leak, "query.executed");
        assertThat(output.getAll().lines().filter(l -> l.contains("query.failed"))).hasSize(4)
                .allMatch(l -> l.contains("error=QUERY_FAILED") && l.contains("statementIndex=4"));
    }

    /** Every statement takes 0.4 seconds, all 6 together 2.4: more than the 1 second for the request. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void allStatementsShareOneTimeout(DatabaseKind kind, CapturedOutput output) {
        Setup setup = new Setup(kind);
        setup.sql = inline(new Object[] {"north", "web", "2026-01-05", 10, "ann"});
        String spec = spec(INLINE, dim(1, 4), dim(2), measure(5, "SUM"), "");
        String sleep = kind == DatabaseKind.POSTGRESQL ? "CAST(pg_sleep(0.4) AS text)" : "SLEEP(0.4)";
        setup.generator = (ir, database) -> {
            RenderedSql sql = new AstSqlGenerator().generate(ir, database);
            return new RenderedSql("SELECT q.* FROM (" + sql.sql() + ") q CROSS JOIN (SELECT " + sleep + " AS z) s"
                    + " WHERE s.z IS NOT NULL", sql.params());
        };
        // Fast enough with time for all of them; also warms up the pool.
        assertThat(setup.run(spec).rows()).hasSize(1);

        setup.timeoutSeconds = 1;
        long started = System.nanoTime();
        ApiException e = setup.failure(spec, Role.VIEWER);

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isBetween(Duration.ofMillis(1000), Duration.ofMillis(2000));
        assertThat(e.code()).isEqualTo(ErrorCode.QUERY_TIMEOUT);
        assertThat(e.getMessage()).isEqualTo("查询超时（1 秒），请缩小范围");
        assertThat(e.details()).isEqualTo(new QueryTimeoutDetails(1));
        assertThat(output.getAll().lines().filter(l -> l.contains("query.failed")).toList()).singleElement().asString()
                .contains("error=QUERY_TIMEOUT").containsPattern("statementIndex=[34]");
    }

    // ---- long text (max_sort_length of MySQL and MariaDB) ------------------------------------------------------------------------

    /** The note column of {@code sample.t437_notes} with {@code columnOptions}; {@code rows} are region, channel, note, amount. */
    static void createNotes(DatabaseKind kind, String columnOptions, List<String> rows) throws SQLException {
        String table = "sample.t437_notes";
        asSuperuser(kind, "DROP TABLE " + table, "CREATE TABLE " + table
                + " (region varchar(20), channel varchar(20), note text " + columnOptions + ", amount int)",
                "INSERT INTO " + table + " VALUES " + String.join(", ", rows));
        if (kind == DatabaseKind.POSTGRESQL) {
            asSuperuser(kind, "GRANT SELECT ON " + table + " TO " + SamplePg.READER);
        }
    }

    static String noteRow(String region, String channel, String note, int amount) {
        return "('" + region + "', '" + channel + "', '" + note + "', " + amount + ")";
    }

    /** Two regions with the same two long notes in three channels each. */
    static void notes(DatabaseKind kind, String columnOptions, String prefix) throws SQLException {
        List<String> rows = new ArrayList<>();
        int amount = 1;
        for (String region : List.of("r0", "r1")) {
            for (String channel : List.of("app", "shop", "web")) {
                for (String note : List.of("x", "y")) {
                    rows.add(noteRow(region, channel, prefix + note, amount));
                    amount *= 2;
                }
            }
        }
        createNotes(kind, columnOptions, rows);
    }

    QueryResult runNotes(DatabaseKind kind, int limit) {
        return runNotes(kind, spec(TABLE, dim(1, 3), dim(2), measure(5, "SUM"), ", \"limit\": " + limit));
    }

    QueryResult runNotes(DatabaseKind kind, String spec) {
        Setup setup = new Setup(kind);
        setup.table = "t437_notes";
        return setup.run(spec);
    }

    static void assertLongText(String what, ThrowingCallable query) {
        ApiException e = catchThrowableOfType(ApiException.class, query);
        assertThat(e).as(what).isNotNull();
        assertThat(e.code()).as(what).isEqualTo(ErrorCode.QUERY_FAILED);
        assertThat(e.getMessage()).as(what).isEqualTo(LONG_TEXT);
        assertThat(e.details()).as(what).isNull();
    }

    /** Only MySQL's {@code utf8mb4_0900_ai_ci}, its default, sorts whole texts; it is not treated differently. */
    static List<String> collations(DatabaseKind kind) {
        String utf8 = "CHARACTER SET utf8mb4 COLLATE utf8mb4_";
        return switch (kind) {
            case POSTGRESQL -> List.of("");
            case MYSQL -> List.of(utf8 + "0900_ai_ci", utf8 + "unicode_ci", utf8 + "general_ci", utf8 + "bin");
            case MARIADB -> List.of(utf8 + "uca1400_ai_ci", utf8 + "unicode_ci", utf8 + "general_ci", "CHARACTER SET utf16");
        };
    }

    /**
     * The notes only differ after 1024 bytes (in the character set that sorting uses). MySQL and MariaDB may then rank two notes
     * alike, or one note differently, or mix the rows of two groups, so that a group cut by the limit looks complete. They are
     * refused whatever the limit; PostgreSQL shows whole groups.
     */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void longTextsAreRefusedExceptOnPostgres(DatabaseKind kind) throws SQLException {
        for (String options : collations(kind)) {
            for (String prefix : List.of("a".repeat(600), "a".repeat(1100), "\u4e2d".repeat(300))) {
                notes(kind, options, prefix);
                List<List<Object>> expected = new ArrayList<>();
                int bit = 0;
                for (String region : List.of("r0", "r1")) {
                    for (String note : List.of("x", "y")) {
                        for (int channel = 0; channel < 3; channel++) {
                            expected.add(row(region, prefix + note, List.of("app", "shop", "web").get(channel),
                                    1L << (bit + 2 * channel + (note.equals("y") ? 1 : 0))));
                        }
                    }
                    bit += 6;
                }
                for (int limit : List.of(1, 2, 3, 4, 7, 11, 100)) {
                    String what = options + " limit " + limit;
                    if (kind == DatabaseKind.POSTGRESQL) {
                        assertThat(runNotes(kind, limit).rows()).as(what)
                                .isEqualTo(expected.subList(0, limit >= 12 ? 12 : limit / 3 * 3));
                    } else {
                        assertLongText(what, () -> runNotes(kind, limit));
                    }
                }
            }
        }
    }

    /**
     * The long notes are all in the second region, after the limit, but sort before the notes of the first one and move their
     * ranks, not by the same number on every level: without the check the totals land on the wrong notes.
     */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void longTextsAfterTheLimitAreRefusedToo(DatabaseKind kind) throws SQLException {
        List<String> rows = new ArrayList<>(List.of(noteRow("r0", "web", "na", 1), noteRow("r0", "web", "nd", 2),
                noteRow("r0", "web", "ng", 4), noteRow("r0", "web", "nj", 8)));
        for (String channel : List.of("app", "shop", "web")) {
            for (String note : List.of("x", "y", "z")) {
                rows.add(noteRow("r1", channel, "m".repeat(600) + note, 16));
            }
        }
        for (String options : collations(kind)) {
            createNotes(kind, options, rows);
            for (int limit : List.of(1, 2, 3, 4)) {
                if (kind == DatabaseKind.POSTGRESQL) {
                    QueryResult result = runNotes(kind, limit);
                    List<List<Object>> cells = List.of(row("r0", "na", "web", 1L), row("r0", "nd", "web", 2L),
                            row("r0", "ng", "web", 4L), row("r0", "nj", "web", 8L)).subList(0, limit);
                    assertThat(result.rows()).isEqualTo(cells);
                    assertThat(totals(result, 2, false).rows()).isEqualTo(
                            cells.stream().map(r -> row(r.get(0), r.get(1), r.get(3))).toList());
                } else {
                    assertLongText(options + " limit " + limit, () -> runNotes(kind, limit));
                }
            }
        }
    }

    /**
     * Two long notes as columns, and a distinct count: MySQL and MariaDB may return each of them many times. That must not be
     * reported as too many columns, although the column totals run first.
     */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void longTextsAsColumnsAreNotCountedAsTooManyColumns(DatabaseKind kind) throws SQLException {
        List<String> rows = IntStream.range(0, 1500)
                .mapToObj(i -> noteRow("r" + i % 7, "c" + i % 11, "a".repeat(600) + (i * i % 13 < 6 ? "x" : "y"), 1)).toList();
        String spec = spec(TABLE, dim(1), dim(3), measure(2, "COUNT_DISTINCT"), "");
        for (String options : collations(kind)) {
            createNotes(kind, options, rows);
            if (kind == DatabaseKind.POSTGRESQL) {
                assertThat(totals(runNotes(kind, spec), 0, true).rows()).hasSize(2);
            } else {
                assertLongText(options, () -> runNotes(kind, spec));
            }
        }
    }

    /** 256 characters of 4 bytes, the longest that every database here sorts as a whole; one more is refused. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void textsUpTo256CharactersWorkEverywhere(DatabaseKind kind) throws SQLException {
        String emoji = "\uD83D\uDE00";
        for (String options : collations(kind)) {
            for (String prefix : List.of(emoji.repeat(255), "\u4e2d".repeat(255), "a".repeat(255))) {
                notes(kind, options, prefix);
                assertThat(runNotes(kind, 100).rows()).as(options).hasSize(12)
                        .extracting(r -> r.get(1)).containsOnly(prefix + "x", prefix + "y");
                assertThat(runNotes(kind, 5).rows()).as(options).hasSize(3);
            }
            notes(kind, options, emoji.repeat(256));
            if (kind == DatabaseKind.POSTGRESQL) {
                assertThat(runNotes(kind, 100).rows()).hasSize(12);
            } else {
                assertLongText(options, () -> runNotes(kind, 100));
            }
        }
    }

    // ---- groups that look the same ------------------------------------------------------------------------------------------------

    static final String SAME_VALUE = "维度里有多个分组显示为同一个值，不能画成透视表。请换一个字段做维度；日期时间字段可以加上时间粒度";

    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void groupsShownAsTheSameValueAreRefused(DatabaseKind kind) throws SQLException {
        String table = "sample.t437_notes";
        String type = kind == DatabaseKind.POSTGRESQL ? "timestamp(6)" : "datetime(6)";
        asSuperuser(kind, "DROP TABLE " + table,
                "CREATE TABLE " + table + " (region varchar(20), moment " + type + ", code bigint, day date, amount int)",
                "INSERT INTO " + table + " VALUES ('a', '2026-01-01 10:00:00.1', 9007199254740992, NULL, 1),"
                        + " ('b', '2026-01-01 10:00:00.2', 9007199254740993, "
                        + (kind == DatabaseKind.POSTGRESQL ? "'infinity'" : "'2026-01-01'") + ", 2)");
        if (kind == DatabaseKind.POSTGRESQL) {
            asSuperuser(kind, "GRANT SELECT ON " + table + " TO " + SamplePg.READER);
        }
        Setup setup = new Setup(kind);
        setup.table = "t437_notes";

        // As rows and as columns: fractions of a second, and integers that are one number in JSON.
        for (String spec : List.of(spec(TABLE, dim(7), "", measure(5, "SUM"), ""),
                spec(TABLE, dim(1), dim(7), measure(5, "SUM"), ""), spec(TABLE, dim(1, 8), "", measure(5, "SUM"), ""),
                spec(TABLE, dim(1), dim(8), measure(5, "SUM"), ""))) {
            assertSameValue(setup.failure(spec, Role.VIEWER));
        }
        String days = spec(TABLE, dim(4), "", measure(5, "SUM"), "");
        if (kind == DatabaseKind.POSTGRESQL) {
            assertSameValue(setup.failure(days, Role.EDITOR));
        } else {
            assertThat(setup.run(days).rows()).hasSize(2);
        }
        // What the message suggests helps.
        assertThat(setup.run(spec(TABLE, "{\"fieldId\": 7, \"timeGrain\": \"DAY\"}", "", measure(5, "SUM"), "")).rows())
                .containsExactly(row(LocalDate.of(2026, 1, 1), 3L));
    }

    static void assertSameValue(ApiException e) {
        assertThat(e.code()).isEqualTo(ErrorCode.QUERY_FAILED);
        assertThat(e.getMessage()).isEqualTo(SAME_VALUE);
        assertThat(e.details()).isNull();
    }

    // ---- timing (PRD §12.1, on demand) ----------------------------------------------------------------------------------------------

    /**
     * Not a test: prints how long a whole request takes on the sample's 10952 orders, from the JSON of the spec to the JSON of
     * the result, with the default options and limit (10000 rows). Run with
     * {@code ./mvnw -B -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test='PivotQueryIT#timing*' -Dpivot.timing=true verify}.
     */
    @EnabledIfSystemProperty(named = "pivot.timing", matches = "true")
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void timing(DatabaseKind kind) {
        int warmUps = 5;
        int runs = 40;
        String columns = "{\"fieldId\": 5, \"timeGrain\": \"QUARTER\"}, {\"fieldId\": 4}";
        String measures = String.join(", ", measure(8, "SUM"), measure(7, "SUM"), measure(6, "COUNT"),
                measure(9, "COUNT_DISTINCT"), measure(7, "AVG"));
        String day = "{\"fieldId\": 5, \"timeGrain\": \"DAY\"}, ";
        Map<String, String> specs = new LinkedHashMap<>();
        specs.put("region, city, product x quarter, channel", spec(ORDERS, dim(1, 2, 3), columns, measures, ""));
        specs.put("most groups: day, city, product x region, channel",
                spec(ORDERS, day + dim(2, 3), dim(1, 4), measures, ""));
        specs.forEach((name, spec) -> {
            double[] millis = new double[runs];
            int bytes = 0;
            QueryResult result = null;
            for (int run = -warmUps; run < runs; run++) {
                long started = System.nanoTime();
                result = new Setup(kind).run(spec);
                bytes = JSON.writeValueAsBytes(result).length;
                if (run >= 0) {
                    millis[run] = (System.nanoTime() - started) / 1e6;
                }
            }
            Arrays.sort(millis);
            System.out.printf("PIVOT-TIMING %s | %s | levels=%d rows=%d truncated=%s KB=%d | p50=%.0f p95=%.0f max=%.0f%n", kind,
                    name, result.totals().size() + 1, result.rowCount(), result.truncated(), bytes / 1024, millis[runs / 2],
                    millis[(int) Math.ceil(runs * 0.95) - 1], millis[runs - 1]);
        });
    }
}
