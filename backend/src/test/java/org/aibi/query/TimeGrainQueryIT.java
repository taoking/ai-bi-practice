package org.aibi.query;

import static org.aibi.query.CrossDbAssert.Mode.EXACT;
import static org.aibi.query.CrossDbAssert.Mode.NUMERIC;
import static org.aibi.query.CrossDbAssert.Mode.RELATIVE;
import static org.aibi.query.CrossDbAssert.row;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import org.aibi.TestcontainersConfig;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.common.security.Role;
import org.aibi.common.type.DataType;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.api.DatasourceCatalog;
import org.aibi.datasource.api.DatasourceHandle;
import org.aibi.query.CrossDbAssert.Mode;
import org.aibi.query.exec.QueryExecutor;
import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.Condition;
import org.aibi.query.ir.Projection;
import org.aibi.query.ir.QueryIr;
import org.aibi.query.ir.SortKey;
import org.aibi.query.ir.Source;
import org.aibi.query.ir.TemporalFilters;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.QueryResult;
import org.aibi.query.result.ResultColumn;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.sql.dialect.Dialect;
import org.aibi.query.sql.render.RenderedSql;
import org.aibi.datasource.SampleMariaDb;
import org.aibi.support.SampleMysql;
import org.aibi.support.SamplePg;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * PRD US-23 (time grains) on {@code sample-pg}, {@code sample-mysql} and {@code sample-mariadb} (US-18, account {@code bi_reader}), each saved
 * with the datasource time zone {@code UTC} and {@code Asia/Shanghai}:
 * <ul>
 *   <li>the US-23 boundary dates on literal values and on {@code boundary_rows}: weeks start on Monday, every bucket
 *       is the first day of its interval, as a DATE (ADR-003 rule 7);</li>
 *   <li>{@code order_date} and {@code order_time} by year / quarter / month / week / day agree with
 *       {@code by_year}, {@code by_quarter}, {@code by_month}, {@code by_week}, {@code by_day_focus_week} of
 *       {@code expected.json} on all three databases, in both zones (they have no time zone);</li>
 *   <li>the {@code MONTH} group of ADR-007 T3: the four averages by month;</li>
 *   <li>{@code paid_at} (time-zone aware) truncated by day and month in the datasource zone agrees with
 *       {@code paid_at.by_day} / {@code by_month} (架构 §2.8.2 last item);</li>
 *   <li>the result column is a {@code DATE} with its grain, written as {@code YYYY-MM-DD}.</li>
 * </ul>
 * Together this is the Sprint 2 G3 backend check: the same IR gives the same sample numbers on PG and MySQL,
 * including weeks, months and years.
 */
@SpringBootTest
@Import(TestcontainersConfig.class)
class TimeGrainQueryIT {

    static final String UTC = "UTC";
    static final String SHANGHAI = "Asia/Shanghai";
    static final Source.Table ORDERS = new Source.Table("sample", "sales_orders");
    static final ColumnRef ORDER_ID = SampleExpected.column("order_id");
    static final ColumnRef ORDER_DATE = SampleExpected.column("order_date");
    static final ColumnRef PAID_AT = SampleExpected.column("paid_at");
    static final ColumnRef QUANTITY = SampleExpected.column("quantity");
    static final ColumnRef UNIT_PRICE = SampleExpected.column("unit_price");
    static final ColumnRef DISCOUNT = SampleExpected.column("discount");
    static final ColumnRef AMOUNT = SampleExpected.column("amount");

    /** {@code COUNT(order_id), SUM(quantity), SUM(amount)}: what every {@code by_*} group of expected.json has. */
    static final List<Projection.Measure> SUMS = List.of(new Projection.Measure(ORDER_ID, Aggregation.COUNT),
            new Projection.Measure(QUANTITY, Aggregation.SUM), new Projection.Measure(AMOUNT, Aggregation.SUM));
    /** ADR-007 T3: integer, two decimals, a nullable decimal with a small mean, and the amount. */
    static final List<Projection.Measure> AVERAGES = List.of(new Projection.Measure(QUANTITY, Aggregation.AVG),
            new Projection.Measure(UNIT_PRICE, Aggregation.AVG), new Projection.Measure(DISCOUNT, Aggregation.AVG),
            new Projection.Measure(AMOUNT, Aggregation.AVG));
    static final List<String> AVERAGE_KEYS = List.of("avg_quantity", "avg_unit_price", "avg_discount", "avg_amount");
    /** Bucket, orders, quantity, amount. */
    static final List<Mode> SUMS_MODES = List.of(EXACT, EXACT, EXACT, NUMERIC);

    /** The week the sample data covers every day of, 2025-12-29 (Monday) to 2026-01-04 (Sunday). */
    static final List<String> FOCUS_WEEK = List.of("2025-12-29", "2026-01-04");

    enum Db {
        PG, MYSQL, MARIADB
    }

    /** Datasource ids: {@code [PG UTC, PG Shanghai, MySQL UTC, MySQL Shanghai, MariaDB UTC, MariaDB Shanghai]}. */
    static long[] ids;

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

    @Autowired
    JsonMapper json;

    static long pgApia;
    static long pgLosAngeles;
    static long mysqlLosAngeles;

    @BeforeEach
    void datasources() {
        if (ids == null) {
            pgApia = save("q248-pg-apia", "POSTGRESQL", SamplePg.host(), SamplePg.port(), SamplePg.DATABASE,
                    SamplePg.READER, SamplePg.READER_PASSWORD, "Pacific/Apia");
            pgLosAngeles = save("q248-pg-la", "POSTGRESQL", SamplePg.host(), SamplePg.port(), SamplePg.DATABASE,
                    SamplePg.READER, SamplePg.READER_PASSWORD, "America/Los_Angeles");
            mysqlLosAngeles = save("q248-mysql-la", "MYSQL", SampleMysql.host(), SampleMysql.port(), SampleMysql.DATABASE,
                    SampleMysql.READER, SampleMysql.READER_PASSWORD, "America/Los_Angeles");
            var spec = SampleMariaDb.reader();
            ids = new long[] {
                save("q97-pg-utc", "POSTGRESQL", SamplePg.host(), SamplePg.port(), SamplePg.DATABASE, SamplePg.READER,
                        SamplePg.READER_PASSWORD, UTC),
                save("q97-pg-shanghai", "POSTGRESQL", SamplePg.host(), SamplePg.port(), SamplePg.DATABASE,
                        SamplePg.READER, SamplePg.READER_PASSWORD, SHANGHAI),
                save("q97-mysql-utc", "MYSQL", SampleMysql.host(), SampleMysql.port(), SampleMysql.DATABASE,
                        SampleMysql.READER, SampleMysql.READER_PASSWORD, UTC),
                save("q97-mysql-shanghai", "MYSQL", SampleMysql.host(), SampleMysql.port(), SampleMysql.DATABASE,
                        SampleMysql.READER, SampleMysql.READER_PASSWORD, SHANGHAI),
                save("q97-maria-utc", "MARIADB", spec.host(), spec.port(), spec.database(), spec.username(),
                        spec.password(), UTC),
                save("q97-maria-shanghai", "MARIADB", spec.host(), spec.port(), spec.database(), spec.username(),
                        spec.password(), SHANGHAI)};
        }
    }

    long save(String name, String type, String host, int port, String database, String username, String password,
            String timezone) {
        return jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                                        privilege_level, privilege_checked_at, owner_id, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'READ_ONLY', now(),
                        (SELECT id FROM app_user WHERE username = ?), now(), now())
                RETURNING id""")
                .params(name, type, host, port, database, username, cipher.encrypt(password), timezone,
                        TestcontainersConfig.ADMIN_USERNAME)
                .query(Long.class).single();
    }

    static long id(Db db, String zone) {
        return ids[db.ordinal() * 2 + (zone.equals(UTC) ? 0 : 1)];
    }

    QueryResult run(Db db, String zone, Projection projection, Condition filter, List<SortKey> sorts, int limit) {
        QueryIr ir = new QueryIr(id(db, zone), ORDERS, projection, filter, sorts, limit);
        return queries.run(ir, new QueryContext(1, Role.EDITOR, QueryEntry.CHART_DATA));
    }

    /** Rows of the same IR on all three databases in {@code zone}: {@code [pg, mysql, mariadb]}. */
    List<List<List<Object>>> onAll(String zone, Projection projection, Condition filter, List<SortKey> sorts,
            int limit) {
        return List.of(run(Db.PG, zone, projection, filter, sorts, limit).rows(),
                run(Db.MYSQL, zone, projection, filter, sorts, limit).rows(),
                run(Db.MARIADB, zone, projection, filter, sorts, limit).rows());
    }

    /** Both databases against each other (same rows in the same order) and against {@code expected} (by key). */
    static void assertAllDatabases(String what, List<List<List<Object>>> results, List<List<Object>> expected, int keys,
            List<Mode> modes) {
        CrossDbAssert.assertSameRowsInOrder(what + ": PG vs MySQL", results.get(0), results.get(1), modes);
        CrossDbAssert.assertSameRowsInOrder(what + ": PG vs MariaDB", results.get(0), results.get(2), modes);
        CrossDbAssert.assertSameRows(what + ": PG vs expected.json", expected, results.get(0), keys, modes);
        CrossDbAssert.assertSameRows(what + ": MySQL vs expected.json", expected, results.get(1), keys, modes);
        CrossDbAssert.assertSameRows(what + ": MariaDB vs expected.json", expected, results.get(2), keys, modes);
    }

    static Projection byBucket(ColumnRef column, TimeGrain grain, List<Projection.Measure> measures) {
        return new Projection.Aggregated(List.of(new Projection.Dimension(column, grain)), measures);
    }

    /** An expected.json group as {@code [bucket, orders, quantity, amount, (avg_*...)]}, the bucket a date. */
    static List<Object> expectedRow(JsonNode group, String keyName, boolean withAverages) {
        List<Object> row = new ArrayList<>();
        row.add(LocalDate.parse(group.get(keyName).asString()));
        row.add(group.get("orders").asLong());
        row.add(group.get("quantity").asLong());
        row.add(SampleExpected.decimal(group.get("amount")));
        if (withAverages) {
            AVERAGE_KEYS.forEach(k -> row.add(SampleExpected.decimal(group.get(k))));
        }
        return row;
    }

    static List<List<Object>> expectedGroups(JsonNode groups, String keyName, boolean withAverages) {
        List<List<Object>> rows = new ArrayList<>();
        groups.forEach(g -> rows.add(expectedRow(g, keyName, withAverages)));
        return rows;
    }

    /** The buckets of {@code rows} (first column) are dates in ascending order, without null. */
    static void assertChronological(String what, List<List<Object>> rows) {
        List<LocalDate> buckets = rows.stream().map(r -> (LocalDate) r.getFirst()).toList();
        assertThat(buckets).as(what).doesNotContainNull().isSortedAccordingTo(Comparator.naturalOrder());
    }

    // ---- US-23 boundary dates on literal values ----------------------------------------------------

    /**
     * The dialect's expression on a literal, executed on the real database (ADR-003 rule 7: "要用 US-23 的边界日期在
     * 真实数据库上测过"). {@code DATE '...'} and {@code TIMESTAMP '...'} are standard literals all three databases read.
     */
    @ParameterizedTest(name = "{0}: {1} {2} -> {3}")
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
            // PRD US-23: 2026-01-01 is a Thursday
            "PG    | DATE '2026-01-01'               | WEEK    | 2025-12-29",
            "PG    | DATE '2026-01-01'               | MONTH   | 2026-01-01",
            "PG    | DATE '2026-01-01'               | QUARTER | 2026-01-01",
            "PG    | DATE '2025-12-31'               | YEAR    | 2025-01-01",
            "MYSQL | DATE '2026-01-01'               | WEEK    | 2025-12-29",
            "MYSQL | DATE '2026-01-01'               | MONTH   | 2026-01-01",
            "MYSQL | DATE '2026-01-01'               | QUARTER | 2026-01-01",
            "MYSQL | DATE '2025-12-31'               | YEAR    | 2025-01-01",
            // the rest of the grains and the ends of a week (Monday, Sunday)
            "PG    | DATE '2026-01-01'               | DAY     | 2026-01-01",
            "PG    | DATE '2026-01-01'               | YEAR    | 2026-01-01",
            "PG    | DATE '2025-12-31'               | WEEK    | 2025-12-29",
            "PG    | DATE '2025-12-31'               | MONTH   | 2025-12-01",
            "PG    | DATE '2025-12-31'               | QUARTER | 2025-10-01",
            "PG    | DATE '2025-12-29'               | WEEK    | 2025-12-29",
            "PG    | DATE '2026-01-04'               | WEEK    | 2025-12-29",
            "PG    | DATE '2026-01-05'               | WEEK    | 2026-01-05",
            "PG    | DATE '2024-02-29'               | QUARTER | 2024-01-01",
            "PG    | DATE '2024-08-15'               | QUARTER | 2024-07-01",
            "PG    | TIMESTAMP '2025-12-31 23:59:59' | DAY     | 2025-12-31",
            "PG    | TIMESTAMP '2025-12-31 23:59:59' | WEEK    | 2025-12-29",
            "PG    | TIMESTAMP '2025-12-31 23:59:59' | MONTH   | 2025-12-01",
            "PG    | TIMESTAMP '2025-12-31 23:59:59' | QUARTER | 2025-10-01",
            "PG    | TIMESTAMP '2025-12-31 23:59:59' | YEAR    | 2025-01-01",
            "PG    | TIMESTAMP '2026-01-01 00:00:00' | WEEK    | 2025-12-29",
            "PG    | TIMESTAMP '2026-01-04 23:59:59' | WEEK    | 2025-12-29",
            "MYSQL | DATE '2026-01-01'               | DAY     | 2026-01-01",
            "MYSQL | DATE '2026-01-01'               | YEAR    | 2026-01-01",
            "MYSQL | DATE '2025-12-31'               | WEEK    | 2025-12-29",
            "MYSQL | DATE '2025-12-31'               | MONTH   | 2025-12-01",
            "MYSQL | DATE '2025-12-31'               | QUARTER | 2025-10-01",
            "MYSQL | DATE '2025-12-29'               | WEEK    | 2025-12-29",
            "MYSQL | DATE '2026-01-04'               | WEEK    | 2025-12-29",
            "MYSQL | DATE '2026-01-05'               | WEEK    | 2026-01-05",
            "MYSQL | DATE '2024-02-29'               | QUARTER | 2024-01-01",
            "MYSQL | DATE '2024-08-15'               | QUARTER | 2024-07-01",
            "MYSQL | TIMESTAMP '2025-12-31 23:59:59' | DAY     | 2025-12-31",
            "MYSQL | TIMESTAMP '2025-12-31 23:59:59' | WEEK    | 2025-12-29",
            "MYSQL | TIMESTAMP '2025-12-31 23:59:59' | MONTH   | 2025-12-01",
            "MYSQL | TIMESTAMP '2025-12-31 23:59:59' | QUARTER | 2025-10-01",
            "MYSQL | TIMESTAMP '2025-12-31 23:59:59' | YEAR    | 2025-01-01",
            "MYSQL | TIMESTAMP '2026-01-01 00:00:00' | WEEK    | 2025-12-29",
            "MYSQL | TIMESTAMP '2026-01-04 23:59:59' | WEEK    | 2025-12-29"})
    void literalValuesFallOnTheFirstDayOfTheirInterval(Db db, String literal, TimeGrain grain, String bucket) {
        assertLiteral(db, id(db, SHANGHAI), literal, grain, bucket);
        assertLiteral(db, db == Db.PG ? pgLosAngeles : mysqlLosAngeles, literal, grain, bucket);
    }

    @Test
    void dateSurvivesSkippedDayInApia() {
        assertLiteral(Db.PG, pgApia, "DATE '2011-12-30'", TimeGrain.DAY, "2011-12-30");
    }

    void assertLiteral(Db db, long datasource, String literal, TimeGrain grain, String bucket) {
        Dialect dialect = Dialect.forKind(db == Db.PG ? DatabaseKind.POSTGRESQL : DatabaseKind.MYSQL);
        String sql = "SELECT " + dialect.renderTimeBucket(literal, grain) + " AS b, "
                + dialect.renderTimeBucket("CAST(NULL AS DATE)", grain) + " AS n";
        DatasourceHandle handle = catalog.find(datasource).orElseThrow();
        List<Projection.Output> outputs = new Projection.Detail(List.of(ColumnRef.of("b", DataType.DATE),
                ColumnRef.of("n", DataType.DATE))).outputs();

        List<List<Object>> rows = executor.execute(handle, new RenderedSql(sql, List.of()), outputs, 1,
                Duration.ofSeconds(5), Role.EDITOR, null).rows();

        assertThat(rows).containsExactly(row(LocalDate.parse(bucket), null));
    }

    // ---- US-23 boundary dates in the sample data (boundary_rows) ------------------------------------

    static Stream<Arguments> boundaryCases() {
        return Stream.of(Db.values()).flatMap(db -> Stream.of("order_date", "order_time")
                .flatMap(column -> Stream.of(TimeGrain.values()).map(grain -> Arguments.of(db, column, grain))));
    }

    /** 2025-12-31 23:59:59 and 2026-01-01 00:00:00: {@code boundary_rows.order_date_trunc}. */
    @ParameterizedTest(name = "{0} {1} {2}")
    @MethodSource("boundaryCases")
    void boundaryRowsFallInTheExpectedBuckets(Db db, String column, TimeGrain grain) {
        List<Object> orderIds = new ArrayList<>();
        List<List<Object>> expected = new ArrayList<>();
        for (JsonNode b : SampleExpected.boundaryRows()) {
            orderIds.add(b.get("order_id").asLong());
            String bucket = grain == TimeGrain.DAY ? b.get("order_date").asString()
                    : b.get("order_date_trunc").get(grain.name().toLowerCase(Locale.ROOT)).asString();
            expected.add(row(b.get("order_id").asLong(), LocalDate.parse(bucket)));
        }
        Projection projection = new Projection.Aggregated(List.of(Projection.Dimension.of(ORDER_ID),
                new Projection.Dimension(SampleExpected.column(column), grain)), List.of());

        QueryResult result = run(db, UTC, projection, new Condition.In(ORDER_ID, orderIds, false),
                List.of(SortKey.asc(0)), 10);

        assertThat(expected).hasSize(2);
        CrossDbAssert.assertSameRowsInOrder(db + " " + column + " " + grain, expected, result.rows(),
                List.of(EXACT, EXACT));
    }

    // ---- order_date / order_time by every grain (US-23 with US-22's cross-database check) -----------

    static Stream<Arguments> grainCases() {
        return Stream.of(UTC, SHANGHAI).flatMap(zone -> Stream.of("order_date", "order_time")
                .flatMap(column -> Stream.of(TimeGrain.values()).map(grain -> Arguments.of(grain, column, zone))));
    }

    /**
     * {@code by_year}, {@code by_quarter}, {@code by_month}, {@code by_week} and {@code by_day_focus_week} (the day
     * grain over the focus week only). Neither column has a time zone, so the datasource zone changes nothing.
     */
    @ParameterizedTest(name = "{0} {1} {2}")
    @MethodSource("grainCases")
    void everyGrainMatchesTheExpectedGroupsOnBothDatabases(TimeGrain grain, String column, String zone) {
        String key = switch (grain) {
            case DAY -> "by_day_focus_week";
            case WEEK -> "by_week";
            case MONTH -> "by_month";
            case QUARTER -> "by_quarter";
            case YEAR -> "by_year";
        };
        String keyName = grain == TimeGrain.DAY ? "day" : grain.name().toLowerCase(Locale.ROOT);
        Condition filter = grain == TimeGrain.DAY
                ? TemporalFilters.condition(ORDER_DATE, TemporalFilters.Operator.BETWEEN, FOCUS_WEEK)
                : Condition.none();
        List<List<Object>> expected = expectedGroups(SampleExpected.salesOrders().get(key), keyName, false);

        List<List<List<Object>>> results = onAll(zone, byBucket(SampleExpected.column(column), grain, SUMS), filter,
                List.of(SortKey.asc(0)), 1000);

        assertThat(expected).isNotEmpty();
        assertAllDatabases(key + " on " + column + " in " + zone, results, expected, 1, SUMS_MODES);
        assertChronological(key, results.get(0));
    }

    @Test
    void theGrainsReallyGroupDifferently() {
        JsonNode so = SampleExpected.salesOrders();
        assertThat(so.get("by_year").size()).isEqualTo(3);
        assertThat(so.get("by_quarter").size()).isEqualTo(8);
        assertThat(so.get("by_month").size()).isEqualTo(24);
        assertThat(so.get("by_week").size()).isGreaterThan(100);
        assertThat(so.get("by_day_focus_week").size()).isEqualTo(7);
        assertThat(so.get("by_week").get(0).get("week").asString()).isEqualTo("2024-07-01");
    }

    // ---- ADR-007 T3: the MONTH group ---------------------------------------------------------------

    @Test
    void monthlyAveragesMatchOnBothDatabases() {
        List<Projection.Measure> measures = Stream.concat(SUMS.stream(), AVERAGES.stream()).toList();
        List<Mode> modes = Stream.concat(SUMS_MODES.stream(), Stream.of(RELATIVE, RELATIVE, RELATIVE, RELATIVE)).toList();

        List<List<List<Object>>> results = onAll(UTC, byBucket(ORDER_DATE, TimeGrain.MONTH, measures), Condition.none(),
                List.of(SortKey.asc(0)), 100);

        assertAllDatabases("T3 by_month", results, expectedGroups(SampleExpected.salesOrders().get("by_month"), "month", true), 1,
                modes);
    }

    // ---- paid_at: truncated in the datasource zone (架构 §2.8.2) ------------------------------------

    static Stream<String> zones() {
        return Stream.of(UTC, SHANGHAI);
    }

    /** {@code paid_at.by_day}: the days of {@code paid_at.window} in the datasource zone. */
    @ParameterizedTest
    @MethodSource("zones")
    void paidAtByDayInTheDatasourceZone(String zone) {
        JsonNode paidAt = SampleExpected.salesOrders().get("paid_at");
        List<String> window = List.of(paidAt.get("window").get(0).asString(), paidAt.get("window").get(1).asString());
        Condition inWindow = TemporalFilters.condition(PAID_AT, TemporalFilters.Operator.BETWEEN, window);

        List<List<List<Object>>> results = onAll(zone, byBucket(PAID_AT, TimeGrain.DAY, SUMS), inWindow,
                List.of(SortKey.asc(0)), 100);

        assertAllDatabases("paid_at.by_day " + zone, results, expectedGroups(paidAt.get("by_day").get(zone), "day", false), 1,
                SUMS_MODES);
        assertChronological("paid_at.by_day " + zone, results.get(0));
    }

    /** {@code paid_at.by_month}: every paid order, by month in the datasource zone. */
    @ParameterizedTest
    @MethodSource("zones")
    void paidAtByMonthInTheDatasourceZone(String zone) {
        JsonNode paidAt = SampleExpected.salesOrders().get("paid_at");

        List<List<List<Object>>> results = onAll(zone, byBucket(PAID_AT, TimeGrain.MONTH, SUMS),
                new Condition.IsNull(PAID_AT, true), List.of(SortKey.asc(0)), 100);

        assertAllDatabases("paid_at.by_month " + zone, results, expectedGroups(paidAt.get("by_month").get(zone), "month", false),
                1, SUMS_MODES);
    }

    @Test
    void thePaidAtBucketsReallyDependOnTheZone() {
        JsonNode paidAt = SampleExpected.salesOrders().get("paid_at");
        assertThat(paidAt.get("by_day").get(UTC).equals(paidAt.get("by_day").get(SHANGHAI))).isFalse();
        assertThat(paidAt.get("by_month").get(UTC).equals(paidAt.get("by_month").get(SHANGHAI))).isFalse();
    }

    static Stream<Arguments> nullBucketCases() {
        return Stream.of(TimeGrain.values()).flatMap(grain -> Stream.of(SortKey.Direction.values())
                .map(direction -> Arguments.of(grain, direction)));
    }

    /** Unpaid orders form one {@code null} bucket, last in both directions (US-22) and the same on all three databases. */
    @ParameterizedTest
    @MethodSource("nullBucketCases")
    void theNullBucketIsOneGroupSortedLast(TimeGrain grain, SortKey.Direction direction) {
        JsonNode so = SampleExpected.salesOrders();
        long unpaid = so.get("null_counts").get("paid_at").asLong();
        Projection projection = byBucket(PAID_AT, grain, List.of(new Projection.Measure(ORDER_ID, Aggregation.COUNT)));

        List<List<List<Object>>> results = onAll(SHANGHAI, projection, Condition.none(), List.of(new SortKey(0, direction)),
                1000);

        CrossDbAssert.assertSameRowsInOrder("paid_at by " + grain + " " + direction, results.get(0), results.get(1),
                List.of(EXACT, EXACT));
        CrossDbAssert.assertSameRowsInOrder("paid_at by " + grain + " " + direction, results.get(0), results.get(2),
                List.of(EXACT, EXACT));
        for (List<List<Object>> rows : results) {
            assertThat(rows.getLast()).isEqualTo(row(null, unpaid));
            assertThat(rows.subList(0, rows.size() - 1)).allSatisfy(r -> assertThat(r.get(0)).isInstanceOf(LocalDate.class));
            assertThat(rows.stream().mapToLong(r -> (Long) r.get(1)).sum()).isEqualTo(so.get("totals").get("orders").asLong());
        }
    }

    // ---- the result: a DATE column with its grain, YYYY-MM-DD (ADR-003 rule 7, US-24) ----------------

    @ParameterizedTest
    @EnumSource(Db.class)
    void aBucketIsADateColumnWrittenAsYyyyMmDd(Db db) {
        QueryResult result = run(db, SHANGHAI, byBucket(SampleExpected.column("order_time"), TimeGrain.YEAR, SUMS),
                Condition.none(), List.of(SortKey.asc(0)), 10);
        JsonNode tree = json.readTree(json.writeValueAsString(result));

        ResultColumn bucket = result.columns().getFirst();
        assertThat(bucket.dataType()).isEqualTo(DataType.DATE);
        assertThat(bucket.timeGrain()).isEqualTo(TimeGrain.YEAR);
        assertThat(tree.get("columns").get(0).get("dataType").asString()).isEqualTo("DATE");
        assertThat(tree.get("columns").get(0).get("timeGrain").asString()).isEqualTo("YEAR");
        List<String> cells = new ArrayList<>();
        tree.get("rows").forEach(r -> cells.add(r.get(0).asString()));
        assertThat(cells).containsExactly("2024-01-01", "2025-01-01", "2026-01-01");
    }
}
