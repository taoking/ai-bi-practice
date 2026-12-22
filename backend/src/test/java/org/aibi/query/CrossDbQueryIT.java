package org.aibi.query;

import static org.aibi.query.CrossDbAssert.Mode.EXACT;
import static org.aibi.query.CrossDbAssert.Mode.NUMERIC;
import static org.aibi.query.CrossDbAssert.Mode.RELATIVE;
import static org.aibi.query.CrossDbAssert.row;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import tools.jackson.databind.JsonNode;

import org.aibi.TestcontainersConfig;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.security.Role;
import org.aibi.common.type.DataType;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.api.DatasourceCatalog;
import org.aibi.datasource.api.DatasourceHandle;
import org.aibi.query.CrossDbAssert.Mode;
import org.aibi.query.exec.QueryExecutor;
import org.aibi.query.exec.QueryFailedDetails;
import org.aibi.query.exec.QueryTimeoutDetails;
import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.Condition;
import org.aibi.query.ir.Projection;
import org.aibi.query.ir.QueryIr;
import org.aibi.query.ir.SortKey;
import org.aibi.query.ir.Source;
import org.aibi.query.plan.IrSamples;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.QueryResult;
import org.aibi.query.sql.render.RenderedSql;
import org.aibi.datasource.SampleMariaDb;
import org.aibi.support.SampleMysql;
import org.aibi.support.SamplePg;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * PRD US-22 / US-24, ADR-007 T3～T5: the same IR through {@link QueryService} on {@code sample-pg},
 * {@code sample-mysql} and {@code sample-mariadb} (US-18, account {@code bi_reader}) gives the same result, and all agree with
 * {@code sample-data/expected/expected.json}. Values are compared with {@link CrossDbAssert}, the mode of each
 * column given here.
 *
 * <p>Not here: the session time zone, {@code paid_at} and {@code boundary_rows} ({@code TimeZoneQueryIT}, #96), the
 * {@code MONTH} group of T3 and the other time grains ({@code TimeGrainQueryIT}, #97). ADR-007 T1 / T2 are in {@code MysqlExecutionGuardIT} and
 * {@code MysqlConnectionIT}.
 */
@SpringBootTest
@Import(TestcontainersConfig.class)
class CrossDbQueryIT {

    static final Source.Table ORDERS = new Source.Table("sample", "sales_orders");
    static final ColumnRef ORDER_ID = SampleExpected.column("order_id");
    static final ColumnRef QUANTITY = SampleExpected.column("quantity");
    static final ColumnRef UNIT_PRICE = SampleExpected.column("unit_price");
    static final ColumnRef DISCOUNT = SampleExpected.column("discount");
    static final ColumnRef AMOUNT = SampleExpected.column("amount");
    static final ColumnRef REGION = SampleExpected.column("region");
    static final ColumnRef CITY = SampleExpected.column("city");
    static final ColumnRef PRODUCT_NAME = SampleExpected.column("product_name");

    /** {@code COUNT(order_id), SUM(quantity), SUM(amount)}: what every {@code by_*} group of expected.json has. */
    static final List<Projection.Measure> SUMS = List.of(new Projection.Measure(ORDER_ID, Aggregation.COUNT),
            new Projection.Measure(QUANTITY, Aggregation.SUM), new Projection.Measure(AMOUNT, Aggregation.SUM));
    /** T3: the four averages of ADR-007, integer, two decimals and a nullable decimal with a small mean. */
    static final List<Projection.Measure> AVERAGES = List.of(new Projection.Measure(QUANTITY, Aggregation.AVG),
            new Projection.Measure(UNIT_PRICE, Aggregation.AVG), new Projection.Measure(DISCOUNT, Aggregation.AVG),
            new Projection.Measure(AMOUNT, Aggregation.AVG));
    static final List<Mode> SUMS_MODES = List.of(EXACT, EXACT, NUMERIC);
    static final List<Mode> AVERAGES_MODES = List.of(RELATIVE, RELATIVE, RELATIVE, RELATIVE);
    static final List<String> AVERAGE_KEYS = List.of("avg_quantity", "avg_unit_price", "avg_discount", "avg_amount");

    /** Datasource of IRs built once for all three databases; {@link #run} puts the real one in. */
    static final long PLACEHOLDER = Long.MAX_VALUE;

    enum Db {
        PG, MYSQL, MARIADB
    }

    static Long pg;
    static Long mysql;
    static Long maria;

    @Autowired
    QueryService queries;

    @Autowired
    QueryExecutor executor;

    @Autowired
    DatasourceCatalog catalog;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    CredentialCipher cipher;

    @BeforeEach
    void datasources() {
        if (pg == null) {
            pg = save("q95-pg", "POSTGRESQL", SamplePg.host(), SamplePg.port(), SamplePg.DATABASE, SamplePg.READER,
                    SamplePg.READER_PASSWORD);
            mysql = save("q95-mysql", "MYSQL", SampleMysql.host(), SampleMysql.port(), SampleMysql.DATABASE,
                    SampleMysql.READER, SampleMysql.READER_PASSWORD);
            var spec = SampleMariaDb.reader();
            maria = save("q95-maria", "MARIADB", spec.host(), spec.port(), spec.database(), spec.username(),
                    spec.password());
        }
    }

    long save(String name, String type, String host, int port, String database, String username, String password) {
        return jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'UTC', 'READ_ONLY', now(),
                        (SELECT id FROM app_user WHERE username = ?), now(), now())
                RETURNING id""")
                .params(name, type, host, port, database, username, cipher.encrypt(password),
                        TestcontainersConfig.ADMIN_USERNAME)
                .query(Long.class).single();
    }

    static long id(Db db) {
        return switch (db) {
            case PG -> pg;
            case MYSQL -> mysql;
            case MARIADB -> maria;
        };
    }

    QueryResult run(Db db, QueryIr ir) {
        return run(db, ir, Role.EDITOR);
    }

    QueryResult run(Db db, QueryIr ir, Role role) {
        QueryIr onDb = new QueryIr(id(db), ir.source(), ir.projection(), ir.filter(), ir.sorts(), ir.limit());
        return queries.run(onDb, new QueryContext(1, role, QueryEntry.CHART_DATA));
    }

    /** Rows of {@code ir} on all three databases: {@code [pg, mysql, mariadb]}. */
    List<List<List<Object>>> onAll(QueryIr ir) {
        return List.of(run(Db.PG, ir).rows(), run(Db.MYSQL, ir).rows(), run(Db.MARIADB, ir).rows());
    }

    static QueryIr aggregated(List<ColumnRef> dimensions, List<Projection.Measure> measures, Condition filter,
            List<SortKey> sorts, int limit) {
        return new QueryIr(PLACEHOLDER, ORDERS, new Projection.Aggregated(dimensions.stream().map(Projection.Dimension::of).toList(),
                measures), filter, sorts, limit);
    }

    static List<Projection.Measure> concat(List<Projection.Measure> a, List<Projection.Measure> b) {
        return Stream.concat(a.stream(), b.stream()).toList();
    }

    static List<Mode> modes(List<Mode> keys, List<Mode> a, List<Mode> b) {
        return Stream.of(keys, a, b).flatMap(List::stream).toList();
    }

    /** Asserts all three databases against each other and against {@code expected}. */
    static void assertAllDatabases(String what, List<List<List<Object>>> results, List<List<Object>> expected, int keys,
            List<Mode> modes) {
        CrossDbAssert.assertSameRows(what + ": PG vs MySQL", results.get(0), results.get(1), keys, modes);
        CrossDbAssert.assertSameRows(what + ": PG vs MariaDB", results.get(0), results.get(2), keys, modes);
        CrossDbAssert.assertSameRows(what + ": PG vs expected.json", expected, results.get(0), keys, modes);
        CrossDbAssert.assertSameRows(what + ": MySQL vs expected.json", expected, results.get(1), keys, modes);
        CrossDbAssert.assertSameRows(what + ": MariaDB vs expected.json", expected, results.get(2), keys, modes);
    }

    /** An expected.json group as {@code [key..., orders, quantity, amount, (avg_*...)]}. */
    static List<Object> expectedRow(JsonNode group, List<String> keyNames, boolean withAverages) {
        List<Object> row = new ArrayList<>();
        keyNames.forEach(k -> row.add(SampleExpected.string(group.get(k))));
        row.add(group.get("orders").asLong());
        row.add(group.get("quantity").asLong());
        row.add(SampleExpected.decimal(group.get("amount")));
        if (withAverages) {
            AVERAGE_KEYS.forEach(k -> row.add(SampleExpected.decimal(group.get(k))));
        }
        return row;
    }

    static List<List<Object>> expectedGroups(String key, String keyName, boolean withAverages) {
        List<List<Object>> rows = new ArrayList<>();
        SampleExpected.salesOrders().get(key).forEach(g -> rows.add(expectedRow(g, List.of(keyName), withAverages)));
        return rows;
    }

    // ---- totals and averages without a dimension (T3, T4) ----------------------------------------

    @Test
    void totalsAndAveragesWithoutADimension() {
        QueryIr ir = aggregated(List.of(), concat(SUMS, AVERAGES), Condition.none(), List.of(), 1);

        List<Object> expected = expectedRow(SampleExpected.salesOrders().get("totals"), List.of(), true);
        assertAllDatabases("totals", onAll(ir), List.of(expected), 0, modes(List.of(), SUMS_MODES, AVERAGES_MODES));
    }

    // ---- grouped (T3, T4 by region; the other dimensions without averages) -------------------------

    @Test
    void byRegionWithAverages() {
        QueryIr ir = aggregated(List.of(REGION), concat(SUMS, AVERAGES), Condition.none(), List.of(), 100);

        assertAllDatabases("by_region", onAll(ir), expectedGroups("by_region", "region", true), 1,
                modes(List.of(EXACT), SUMS_MODES, AVERAGES_MODES));
    }

    static Stream<String[]> groupings() {
        return Stream.of(new String[] {"by_channel", "channel"}, new String[] {"by_category", "category"},
                new String[] {"by_product", "product_code"});
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("groupings")
    void byOtherDimensions(String key, String column) {
        QueryIr ir = aggregated(List.of(SampleExpected.column(column)), SUMS, Condition.none(), List.of(), 100);

        assertAllDatabases(key, onAll(ir), expectedGroups(key, column, false), 1, modes(List.of(EXACT), SUMS_MODES, List.of()));
    }

    // ---- NULL counts --------------------------------------------------------------------------------

    @Test
    void nullCountsOfEveryNullableColumn() {
        JsonNode nullCounts = SampleExpected.salesOrders().get("null_counts");
        List<String> columns = new ArrayList<>();
        nullCounts.properties().forEach(e -> columns.add(e.getKey()));
        assertThat(columns).contains("paid_at", "city", "channel", "discount", "备注 note");

        for (String column : columns) {
            QueryIr ir = aggregated(List.of(), List.of(new Projection.Measure(ORDER_ID, Aggregation.COUNT)),
                    new Condition.IsNull(SampleExpected.column(column), false), List.of(), 1);
            assertAllDatabases("null count of " + column, onAll(ir), List.of(row(nullCounts.get(column).asLong())), 0,
                    List.of(EXACT));
        }
    }

    // ---- filters and date_filters of expected.json (US-21, US-24) ---------------------------------

    static List<JsonNode> allFilters() {
        return SampleExpected.allFilters();
    }

    @ParameterizedTest(name = "{index} {0}")
    @MethodSource("allFilters")
    void filtersMatchOnBothDatabases(JsonNode filter) {
        QueryIr ir = aggregated(List.of(), SUMS, SampleExpected.condition(filter), List.of(), 1);

        assertAllDatabases(filter.get("name").asString(), onAll(ir), List.of(expectedRow(filter, List.of(), false)), 0,
                SUMS_MODES);
    }

    // ---- T5: sorting by an average ------------------------------------------------------------------

    @Test
    void sortingByAnAverageGivesTheSameTopRows() {
        QueryIr ir = aggregated(List.of(REGION), List.of(new Projection.Measure(QUANTITY, Aggregation.AVG)),
                Condition.none(), List.of(SortKey.desc(1)), 3);
        List<List<Object>> expected = new ArrayList<>();
        SampleExpected.salesOrders().get("by_region").forEach(g -> expected.add(
                row(g.get("region").asString(), SampleExpected.decimal(g.get("avg_quantity")))));
        expected.sort(Comparator.comparing((List<Object> r) -> (BigDecimal) r.get(1)).reversed());

        List<List<List<Object>>> results = onAll(ir);

        List<Mode> modes = List.of(EXACT, RELATIVE);
        CrossDbAssert.assertSameRowsInOrder("top 3 by AVG(quantity): PG vs MySQL", results.get(0), results.get(1), modes);
        CrossDbAssert.assertSameRowsInOrder("top 3 by AVG(quantity): PG vs MariaDB", results.get(0), results.get(2), modes);
        CrossDbAssert.assertSameRowsInOrder("top 3 by AVG(quantity): vs expected.json", expected.subList(0, 3),
                results.get(1), modes);
        CrossDbAssert.assertSameRowsInOrder("top 3 by AVG(quantity): vs expected.json", expected.subList(0, 3),
                results.get(2), modes);
        assertThat(run(Db.MYSQL, ir).truncated()).isTrue();
        assertThat(run(Db.MARIADB, ir).truncated()).isTrue();
    }

    // ---- nulls last in both directions (US-22, PR #105 review) -------------------------------------

    @ParameterizedTest
    @EnumSource(SortKey.Direction.class)
    void nullDecimalsSortLastAndTheRowOrderIsTheSame(SortKey.Direction direction) {
        JsonNode so = SampleExpected.salesOrders();
        int nonNull = so.get("totals").get("orders").asInt() - so.get("null_counts").get("discount").asInt();
        // A unique order: discount, then order_id; seven rows into the nulls.
        QueryIr ir = new QueryIr(PLACEHOLDER, ORDERS, new Projection.Detail(List.of(DISCOUNT, ORDER_ID)), Condition.none(),
                List.of(new SortKey(0, direction), SortKey.asc(1)), nonNull + 7);

        List<List<List<Object>>> results = onAll(ir);

        CrossDbAssert.assertSameRowsInOrder("discount " + direction, results.get(0), results.get(1), List.of(NUMERIC, EXACT));
        CrossDbAssert.assertSameRowsInOrder("discount " + direction, results.get(0), results.get(2), List.of(NUMERIC, EXACT));
        for (List<List<Object>> rows : results) {
            assertThat(rows).hasSize(nonNull + 7);
            assertThat(rows.subList(0, nonNull)).allSatisfy(r -> assertThat(r.get(0)).isNotNull());
            assertThat(rows.subList(nonNull, rows.size())).allSatisfy(r -> assertThat(r.get(0)).isNull());
        }
    }

    /**
     * Chinese strings do not sort the same across databases (sample-data/README.md "已知差异"), so for {@code city} only the
     * place of the nulls and the groups themselves are compared, not the order of the other rows.
     */
    @ParameterizedTest
    @EnumSource(SortKey.Direction.class)
    void nullStringsSortLastOnAll(SortKey.Direction direction) {
        QueryIr ir = aggregated(List.of(CITY), List.of(new Projection.Measure(ORDER_ID, Aggregation.COUNT)),
                Condition.none(), List.of(new SortKey(0, direction)), 1000);
        long nulls = SampleExpected.salesOrders().get("null_counts").get("city").asLong();

        List<List<List<Object>>> results = onAll(ir);

        CrossDbAssert.assertSameRows("city " + direction, results.get(0), results.get(1), 1, List.of(EXACT, EXACT));
        CrossDbAssert.assertSameRows("city " + direction, results.get(0), results.get(2), 1, List.of(EXACT, EXACT));
        for (List<List<Object>> rows : results) {
            assertThat(rows.getLast()).isEqualTo(row(null, nulls));
            assertThat(rows.subList(0, rows.size() - 1)).allSatisfy(r -> assertThat(r.get(0)).isNotNull());
        }
    }

    // ---- MySQL: every sample IR runs; contains and injection (PR #105 review) -----------------------

    static List<String> samplesOnTheSampleSchema() {
        return IrSamples.names().stream().filter(n -> !n.equals("identifier-quoting")).toList();
    }

    @ParameterizedTest
    @MethodSource("samplesOnTheSampleSchema")
    void everySampleIrRunsOnMysqlFamily(String name) {
        assertSample(IrSamples.load(name, mysql, DatabaseKind.MYSQL));
        assertSample(IrSamples.load(name, maria, DatabaseKind.MARIADB));
    }

    void assertSample(QueryIr ir) {

        QueryResult result = queries.run(ir, new QueryContext(1, Role.EDITOR, QueryEntry.CHART_DATA));

        if (ir.projection() instanceof Projection.AllColumns) {
            assertThat(result.columns()).isNotEmpty();
        } else {
            assertThat(result.columns()).hasSize(ir.projection().outputs().size());
        }
        assertThat(result.rowCount()).isLessThanOrEqualTo(ir.limit());
    }

    @Test
    void oddIdentifiersIncludingBackticksOnlyNameThingsThatDoNotExistOnMysql() {
        long before = mysqlOrders();
        QueryIr ir = IrSamples.load("identifier-quoting", mysql);

        // bi_reader may read only `sample`, so MySQL checks the privilege on the odd name before its existence.
        assertThatThrownBy(() -> queries.run(ir, new QueryContext(1, Role.EDITOR, QueryEntry.CHART_DATA)))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.QUERY_FAILED);
                    assertThat(e.getMessage()).contains("for table 'order` table'").doesNotContain("bi_reader");
                    assertThat(e.details()).isEqualTo(new QueryFailedDetails("1142"));
                });
        assertThat(mysqlOrders()).isEqualTo(before);
    }

    @Test
    void containsMatchesWildcardsAndTheEscapeCharacterLiterallyOnMysql() {
        assertThat(productsContaining("50%")).containsExactly("50% 折扣券");
        assertThat(productsContaining("%")).containsExactlyInAnyOrder("100%_纯棉 T恤", "50% 折扣券");
        assertThat(productsContaining("_")).containsExactlyInAnyOrder("100%_纯棉 T恤", "snake_case 贴纸");
        assertThat(productsContaining("snake_case")).containsExactly("snake_case 贴纸");
        assertThat(productsContaining("!")).isEmpty();
        assertThat(productsContaining("MOUSE")).containsExactly("Mouse \"Swift\"");
        assertThat(productsContaining("c:\\DATA")).containsExactly("路径 C:\\data 收纳盒");
        assertThat(productsContaining("o'brien")).containsExactly("O'Brien 咖啡杯");
        assertThat(productsContaining("`")).isEmpty();
    }

    List<String> productsContaining(String text) {
        QueryIr ir = aggregated(List.of(PRODUCT_NAME), List.of(), new Condition.Contains(PRODUCT_NAME, text),
                List.of(SortKey.asc(0)), 100);
        return run(Db.MYSQL, ir).rows().stream().map(r -> (String) r.get(0)).toList();
    }

    @Test
    void hostileValuesOnlyMatchThemselvesOnMysql() {
        long before = mysqlOrders();

        for (String hostile : List.of("' OR 1=1 --", "\"; DROP TABLE x; --", "'; DELETE FROM sample.feedback; --",
                "华东' OR '1'='1", "\\' OR 1=1 #", "` OR 1=1 #", "`); DROP TABLE x; --", "?", "$1")) {
            assertThat(count(new Condition.Compare(REGION, Condition.Operator.EQ, hostile))).as("EQ %s", hostile).isZero();
            assertThat(count(new Condition.Contains(PRODUCT_NAME, hostile))).as("CONTAINS %s", hostile).isZero();
            assertThat(count(new Condition.In(REGION, List.of(hostile, "nowhere"), false))).as("IN %s", hostile).isZero();
        }
        assertThat(queries.run(IrSamples.load("injection-values", mysql),
                new QueryContext(1, Role.EDITOR, QueryEntry.CHART_DATA)).rows()).containsExactly(List.of(0L));
        assertThat(mysqlOrders()).isEqualTo(before);
    }

    long count(Condition filter) {
        QueryIr ir = aggregated(List.of(), List.of(new Projection.Measure(ORDER_ID, Aggregation.COUNT)), filter,
                List.of(), 1);
        return (Long) run(Db.MYSQL, ir).rows().getFirst().getFirst();
    }

    // ---- error mapping on the real databases (架构 §2.6.3) ------------------------------------------

    @ParameterizedTest
    @EnumSource(Db.class)
    void aMissingTableIsQueryFailedWithTheDatabaseTextForEditorsAndTheFixedTextForViewers(Db db) {
        Source.Table missing = new Source.Table("sample", "no_such_table_95");
        QueryIr ir = new QueryIr(PLACEHOLDER, missing, new Projection.Detail(List.of(ORDER_ID)), Condition.none(), List.of(), 1);
        String host = db == Db.PG ? SamplePg.host()
                : db == Db.MARIADB ? SampleMariaDb.reader().host() : SampleMysql.host();

        assertThatThrownBy(() -> run(db, ir, Role.EDITOR)).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.code()).isEqualTo(ErrorCode.QUERY_FAILED);
            assertThat(e.getMessage()).contains("no_such_table_95").doesNotContain("jdbc:", host + ":", "bi_reader");
            assertThat(e.details()).isEqualTo(new QueryFailedDetails(db == Db.PG ? "42P01" : "1146"));
        });
        assertThatThrownBy(() -> run(db, ir, Role.VIEWER)).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.code()).isEqualTo(ErrorCode.QUERY_FAILED);
            assertThat(e.getMessage()).isEqualTo("图表取数失败，请联系图表所有者");
            assertThat(e.details()).isNull();
        });
    }

    // ---- timeout: canceled on the server (US-26, PR #113 review) ------------------------------------

    /**
     * The slow view sleeps about 5 seconds (US-18). With a 2-second timeout the statement must be visible while it
     * runs (so the probe works), end with {@code QUERY_TIMEOUT}, and be gone from the server right afterwards,
     * well before the 5 seconds are up. The clock starts when the statement is first seen running, so building the
     * pool and the first connection do not count (PR #123 review).
     */
    @ParameterizedTest
    @EnumSource(Db.class)
    void aTimedOutStatementIsNoLongerRunningOnTheServer(Db db) throws Exception {
        String marker = "t95_cancel_probe_" + db.name().toLowerCase();
        DatasourceHandle handle = catalog.find(id(db)).orElseThrow();
        List<Projection.Output> count = new Projection.Detail(List.of(ColumnRef.of(marker, DataType.INTEGER))).outputs();
        RenderedSql sql = new RenderedSql("SELECT count(*) AS " + marker + " FROM sample.slow_view", List.of());

        CompletableFuture<Throwable> outcome = CompletableFuture.supplyAsync(() -> {
            try {
                executor.execute(handle, sql, count, 1, Duration.ofSeconds(2), Role.EDITOR, null);
                return null;
            } catch (Throwable t) {
                return t;
            }
        });
        OptionalLong firstSeen = waitUntilRunning(db, marker, Duration.ofSeconds(5));
        assertThat(firstSeen).as("statement seen running").isPresent();
        long seen = firstSeen.getAsLong();
        Throwable failure = outcome.get(10, TimeUnit.SECONDS);

        assertThat(failure).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.code()).isEqualTo(ErrorCode.QUERY_TIMEOUT);
            assertThat(e.details()).isEqualTo(new QueryTimeoutDetails(2));
        });
        assertThat(running(db, marker)).isZero();
        assertThat(Duration.ofNanos(System.nanoTime() - seen)).isLessThan(Duration.ofMillis(4500));
    }

    /** {@link System#nanoTime()} when the statement was first seen running; empty if it was not seen in time. */
    OptionalLong waitUntilRunning(Db db, String marker, Duration within) throws SQLException, InterruptedException {
        long deadline = System.nanoTime() + within.toNanos();
        while (System.nanoTime() < deadline) {
            if (running(db, marker) > 0) {
                return OptionalLong.of(System.nanoTime());
            }
            Thread.sleep(50);
        }
        return OptionalLong.empty();
    }

    /** Statements other than this probe that are executing and contain {@code marker}, seen by the superuser. */
    static long running(Db db, String marker) throws SQLException {
        String probe = db == Db.PG
                ? "SELECT count(*) FROM pg_stat_activity WHERE state = 'active' AND pid <> pg_backend_pid()"
                        + " AND query LIKE '%" + marker + "%'"
                : "SELECT count(*) FROM information_schema.PROCESSLIST WHERE COMMAND = 'Query' AND ID <> CONNECTION_ID()"
                        + " AND INFO LIKE '%" + marker + "%'";
        try (Connection c = db == Db.PG ? SamplePg.raw(SamplePg.SUPERUSER, SamplePg.SUPERUSER_PASSWORD)
                : db == Db.MARIADB ? SampleMariaDb.admin()
                : SampleMysql.raw(SampleMysql.SUPERUSER, SampleMysql.SUPERUSER_PASSWORD);
                Statement s = c.createStatement(); ResultSet rs = s.executeQuery(probe)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    // ---- helpers ------------------------------------------------------------------------------------

    static long mysqlOrders() {
        try (Connection c = SampleMysql.raw(SampleMysql.SUPERUSER, SampleMysql.SUPERUSER_PASSWORD);
                Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT count(*) FROM sample.sales_orders")) {
            rs.next();
            return rs.getLong(1);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }
}
