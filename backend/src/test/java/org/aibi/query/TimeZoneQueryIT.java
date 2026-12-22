package org.aibi.query;

import static org.aibi.query.CrossDbAssert.Mode.EXACT;
import static org.aibi.query.CrossDbAssert.Mode.NUMERIC;
import static org.aibi.query.CrossDbAssert.row;
import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import org.aibi.TestcontainersConfig;
import org.aibi.common.crypto.CredentialCipher;
import org.aibi.common.security.Role;
import org.aibi.common.type.DataType;
import org.aibi.datasource.api.DatasourceCatalog;
import org.aibi.datasource.api.DatasourceHandle;
import org.aibi.query.CrossDbAssert.Mode;
import org.aibi.query.exec.ExecutionResult;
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
import org.aibi.query.sql.render.RenderedSql;
import org.aibi.datasource.SampleMariaDb;
import org.aibi.support.SampleMysql;
import org.aibi.support.SamplePg;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * PRD US-24 on {@code sample-pg}, {@code sample-mysql} and {@code sample-mariadb} (US-18, account {@code bi_reader}), each saved twice, with
 * the datasource time zone {@code UTC} and {@code Asia/Shanghai}:
 * <ul>
 *   <li>every query runs with the session time zone of its datasource (MySQL's UTC as {@code +00:00});</li>
 *   <li>{@code paid_at} (PG {@code timestamptz}, MySQL {@code TIMESTAMP}) is read and filtered in that zone and
 *       agrees with {@code expected.json} ({@code boundary_rows}, {@code paid_at.filters});</li>
 *   <li>{@code order_date} and {@code order_time} (no time zone) are not affected by it ({@code boundary_rows},
 *       {@code date_filters} under {@code Asia/Shanghai});</li>
 *   <li>the JSON form of dates, date-times and decimals (数据模型 §4.3, ADR-007 rule 4).</li>
 * </ul>
 * Truncating {@code paid_at} to days and months ({@code paid_at.by_day}, {@code by_month}) and
 * {@code boundary_rows.order_date_trunc} are time grains, in {@code TimeGrainQueryIT} (#97).
 */
@SpringBootTest
@Import(TestcontainersConfig.class)
class TimeZoneQueryIT {

    static final String UTC = "UTC";
    static final String SHANGHAI = "Asia/Shanghai";
    static final Source.Table ORDERS = new Source.Table("sample", "sales_orders");
    static final ColumnRef ORDER_ID = SampleExpected.column("order_id");
    static final ColumnRef ORDER_DATE = SampleExpected.column("order_date");
    static final ColumnRef ORDER_TIME = SampleExpected.column("order_time");
    static final ColumnRef PAID_AT = SampleExpected.column("paid_at");
    static final ColumnRef QUANTITY = SampleExpected.column("quantity");
    static final ColumnRef AMOUNT = SampleExpected.column("amount");
    static final List<Projection.Measure> SUMS = List.of(new Projection.Measure(ORDER_ID, Aggregation.COUNT),
            new Projection.Measure(QUANTITY, Aggregation.SUM), new Projection.Measure(AMOUNT, Aggregation.SUM));
    static final List<Mode> SUMS_MODES = List.of(EXACT, EXACT, NUMERIC);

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

    @BeforeEach
    void datasources() {
        if (ids == null) {
            var spec = SampleMariaDb.reader();
            ids = new long[] {
                save("q96-pg-utc", "POSTGRESQL", SamplePg.host(), SamplePg.port(), SamplePg.DATABASE, SamplePg.READER,
                        SamplePg.READER_PASSWORD, UTC),
                save("q96-pg-shanghai", "POSTGRESQL", SamplePg.host(), SamplePg.port(), SamplePg.DATABASE,
                        SamplePg.READER, SamplePg.READER_PASSWORD, SHANGHAI),
                save("q96-mysql-utc", "MYSQL", SampleMysql.host(), SampleMysql.port(), SampleMysql.DATABASE,
                        SampleMysql.READER, SampleMysql.READER_PASSWORD, UTC),
                save("q96-mysql-shanghai", "MYSQL", SampleMysql.host(), SampleMysql.port(), SampleMysql.DATABASE,
                        SampleMysql.READER, SampleMysql.READER_PASSWORD, SHANGHAI),
                save("q96-maria-utc", "MARIADB", spec.host(), spec.port(), spec.database(), spec.username(),
                        spec.password(), UTC),
                save("q96-maria-shanghai", "MARIADB", spec.host(), spec.port(), spec.database(), spec.username(),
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

    static Stream<Arguments> databasesAndZones() {
        return Stream.of(Db.values()).flatMap(db -> Stream.of(Arguments.of(db, UTC), Arguments.of(db, SHANGHAI)));
    }

    // ---- the session time zone (架构 §2.7.2 step 1) ------------------------------------------------

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("databasesAndZones")
    void theSessionTimeZoneIsTheDatasourceZone(Db db, String zone) {
        DatasourceHandle handle = catalog.find(id(db, zone)).orElseThrow();
        String sql = db == Db.PG ? "SELECT current_setting('TimeZone')" : "SELECT @@session.time_zone";
        List<Projection.Output> one = new Projection.Detail(List.of(ColumnRef.of("tz", DataType.STRING))).outputs();

        ExecutionResult result = executor.execute(handle, new RenderedSql(sql, List.of()), one, 1, Duration.ofSeconds(5),
                Role.EDITOR, null);

        String expected = db != Db.PG && zone.equals(UTC) ? "+00:00" : zone;
        assertThat(result.rows()).containsExactly(List.of(expected));
    }

    // ---- boundary_rows: values in the datasource zone ----------------------------------------------

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("databasesAndZones")
    void boundaryRowsMatchTheExpectedValues(Db db, String zone) {
        List<JsonNode> boundary = SampleExpected.boundaryRows();
        List<Object> orderIds = new ArrayList<>();
        List<List<Object>> expected = new ArrayList<>();
        for (JsonNode b : boundary) {
            orderIds.add(b.get("order_id").asLong());
            JsonNode paidAt = b.get("paid_at").get(zone);
            expected.add(row(b.get("order_id").asLong(), LocalDate.parse(b.get("order_date").asString()),
                    LocalDateTime.parse(b.get("order_time").asString()),
                    paidAt.isNull() ? null : LocalDateTime.parse(paidAt.asString())));
        }

        QueryResult result = run(db, zone, new Projection.Detail(List.of(ORDER_ID, ORDER_DATE, ORDER_TIME, PAID_AT)),
                new Condition.In(ORDER_ID, orderIds, false), List.of(SortKey.asc(0)), 10);

        assertThat(expected).hasSize(2);
        CrossDbAssert.assertSameRowsInOrder(db + " " + zone, expected, result.rows(),
                List.of(EXACT, EXACT, EXACT, EXACT));
    }

    /** The JSON of the same rows: strings without offset, seconds always written (US-24, 数据模型 §4.3). */
    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("databasesAndZones")
    void boundaryRowsAsJson(Db db, String zone) {
        List<Object> orderIds = new ArrayList<>();
        StringBuilder expectedRows = new StringBuilder();
        for (JsonNode b : SampleExpected.boundaryRows()) {
            orderIds.add(b.get("order_id").asLong());
            JsonNode paidAt = b.get("paid_at").get(zone);
            expectedRows.append(expectedRows.isEmpty() ? "" : ",").append("[").append(b.get("order_id").asLong())
                    .append(",\"").append(b.get("order_date").asString()).append("\",\"")
                    .append(b.get("order_time").asString()).append("\",")
                    .append(paidAt.isNull() ? "null" : "\"" + paidAt.asString() + "\"").append("]");
        }

        QueryResult result = run(db, zone, new Projection.Detail(List.of(ORDER_ID, ORDER_DATE, ORDER_TIME, PAID_AT)),
                new Condition.In(ORDER_ID, orderIds, false), List.of(SortKey.asc(0)), 10);
        JsonNode tree = json.readTree(json.writeValueAsString(result));

        assertThat(json.writeValueAsString(tree.get("rows"))).isEqualTo("[" + expectedRows + "]");
        assertThat(tree.get("rowCount").asInt()).isEqualTo(2);
        assertThat(tree.get("truncated").asBoolean()).isFalse();
        assertThat(tree.get("limit").asInt()).isEqualTo(10);
    }

    // ---- order_time and order_date do not move with the zone; paid_at does ------------------------

    @ParameterizedTest
    @EnumSource(Db.class)
    void onlyTimeZoneAwareValuesMoveWithTheDatasourceZone(Db db) {
        Projection detail = new Projection.Detail(List.of(ORDER_ID, ORDER_DATE, ORDER_TIME, PAID_AT));
        Condition paid = new Condition.IsNull(PAID_AT, true);

        List<List<Object>> utc = run(db, UTC, detail, paid, List.of(SortKey.asc(0)), 300).rows();
        List<List<Object>> shanghai = run(db, SHANGHAI, detail, paid, List.of(SortKey.asc(0)), 300).rows();

        assertThat(utc).hasSize(300);
        assertThat(shanghai).hasSize(300);
        for (int i = 0; i < utc.size(); i++) {
            List<Object> u = utc.get(i);
            List<Object> s = shanghai.get(i);
            assertThat(s.subList(0, 3)).as("row %s", u.get(0)).isEqualTo(u.subList(0, 3));
            assertThat(s.get(3)).as("paid_at of %s", u.get(0)).isEqualTo(((LocalDateTime) u.get(3)).plusHours(8));
        }
    }

    @Test
    void allDatabasesReadTheSameValuesInEachZone() {
        Projection detail = new Projection.Detail(List.of(ORDER_ID, ORDER_DATE, ORDER_TIME, PAID_AT));
        for (String zone : List.of(UTC, SHANGHAI)) {
            List<List<Object>> pg = run(Db.PG, zone, detail, Condition.none(), List.of(SortKey.asc(0)), 500).rows();
            List<List<Object>> mysql = run(Db.MYSQL, zone, detail, Condition.none(), List.of(SortKey.asc(0)), 500).rows();

            var maria = run(Db.MARIADB, zone, detail, Condition.none(), List.of(SortKey.asc(0)), 500).rows();
            CrossDbAssert.assertSameRowsInOrder("PG vs MariaDB in " + zone, pg, maria, List.of(EXACT, EXACT, EXACT, EXACT));
            CrossDbAssert.assertSameRowsInOrder("PG vs MySQL in " + zone, pg, mysql, List.of(EXACT, EXACT, EXACT, EXACT));
        }
    }

    // ---- filters: paid_at per zone, order_date / order_time in any zone -----------------------------

    static Stream<Arguments> paidAtFiltersOnEveryDatasource() {
        return SampleExpected.paidAtFilters().stream().flatMap(f -> databasesAndZones()
                .map(a -> Arguments.of(f.get("name").asString(), a.get()[0], a.get()[1], f)));
    }

    @ParameterizedTest(name = "{0} {1} {2}")
    @MethodSource("paidAtFiltersOnEveryDatasource")
    void paidAtFiltersCompareInTheDatasourceZone(String name, Db db, String zone, JsonNode filter) {
        JsonNode expected = filter.get(zone);

        QueryResult result = run(db, zone, new Projection.Aggregated(List.of(), SUMS), SampleExpected.condition(filter),
                List.of(), 1);

        CrossDbAssert.assertSameRowsInOrder(name, List.of(row(expected.get("orders").asLong(),
                expected.get("quantity").asLong(), SampleExpected.decimal(expected.get("amount")))), result.rows(),
                SUMS_MODES);
    }

    @Test
    void thePaidAtFiltersReallyDependOnTheZone() {
        assertThat(SampleExpected.paidAtFilters()).hasSize(4).allSatisfy(f ->
                assertThat(f.get(UTC)).isNotEqualTo(f.get(SHANGHAI)));
    }

    static Stream<Arguments> dateFiltersInShanghai() {
        return SampleExpected.allFilters().stream()
                .filter(f -> SampleExpected.column(f.get("field").asString()).type().isTemporal())
                .flatMap(f -> Stream.of(Db.values()).map(db -> Arguments.of(f.get("name").asString(), db, f)));
    }

    /** The {@code UTC} side of these is in {@code CrossDbQueryIT}; the results must not change with the zone. */
    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("dateFiltersInShanghai")
    void dateFiltersWithoutTimeZoneGiveTheSameTotalsInAnotherZone(String name, Db db, JsonNode filter) {
        QueryResult result = run(db, SHANGHAI, new Projection.Aggregated(List.of(), SUMS),
                SampleExpected.condition(filter), List.of(), 1);

        CrossDbAssert.assertSameRowsInOrder(name, List.of(row(filter.get("orders").asLong(),
                filter.get("quantity").asLong(), SampleExpected.decimal(filter.get("amount")))), result.rows(),
                SUMS_MODES);
    }

    // ---- the ends of the value range ----------------------------------------------------------------

    static Stream<Arguments> extremeDates() {
        return Stream.of(Db.values()).flatMap(db -> Stream.of(ORDER_DATE, ORDER_TIME, PAID_AT)
                .map(c -> Arguments.of(db, c.name())));
    }

    /**
     * {@code 9999-12-31} on a {@code DATETIME} becomes {@code <= 9999-12-31 23:59:59.999999} (or {@code >} it; there
     * is no day after it to write {@code < d+1} with, {@code TemporalFilters}) and {@code 0001-01-01} the other end;
     * all three databases take these bound values (no error) and compare them as dates.
     */
    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("extremeDates")
    void theFirstAndLastDayOfTheValueRangeWork(Db db, String column) {
        ColumnRef c = SampleExpected.column(column);
        long notNull = SampleExpected.salesOrders().get("totals").get("orders").asLong()
                - (column.equals("paid_at") ? SampleExpected.salesOrders().get("null_counts").get("paid_at").asLong() : 0);

        assertThat(count(db, c, TemporalFilters.Operator.EQ, "9999-12-31")).isZero();
        assertThat(count(db, c, TemporalFilters.Operator.GT, "9999-12-31")).isZero();
        assertThat(count(db, c, TemporalFilters.Operator.LTE, "9999-12-31")).isEqualTo(notNull);
        assertThat(count(db, c, TemporalFilters.Operator.GTE, "0001-01-01")).isEqualTo(notNull);
        assertThat(count(db, c, TemporalFilters.Operator.LT, "0001-01-01")).isZero();
    }

    long count(Db db, ColumnRef column, TemporalFilters.Operator operator, String value) {
        QueryResult result = run(db, SHANGHAI, new Projection.Aggregated(List.of(),
                List.of(new Projection.Measure(ORDER_ID, Aggregation.COUNT))),
                TemporalFilters.condition(column, operator, List.of(value)), List.of(), 1);
        return (Long) result.rows().getFirst().getFirst();
    }

    // ---- decimals in plain notation (ADR-007 rule 4) ------------------------------------------------

    /**
     * A tiny average: MySQL returns 30 decimals (ADR-007), PG about 20; both would be {@code 1.234...E-7} with
     * {@code BigDecimal.toString()}. The JSON has the plain digits, trailing zeros kept.
     */
    @ParameterizedTest
    @EnumSource(Db.class)
    void aTinyAverageIsWrittenInPlainNotation(Db db) {
        DatasourceHandle handle = catalog.find(id(db, UTC)).orElseThrow();
        String sql = db == Db.PG ? "SELECT avg(x) AS a FROM (VALUES (0.0000001234::numeric)) AS t(x)"
                : "SELECT AVG(x) AS a FROM (SELECT CAST(0.0000001234 AS DECIMAL(20, 10)) AS x) AS t";
        Projection projection = new Projection.Detail(List.of(ColumnRef.of("a", DataType.DECIMAL)));

        ExecutionResult rows = executor.execute(handle, new RenderedSql(sql, List.of()), projection.outputs(), 1,
                Duration.ofSeconds(5), Role.EDITOR, null);
        BigDecimal value = (BigDecimal) rows.rows().getFirst().getFirst();
        QueryResult result = new QueryResult(List.of(new ResultColumn("c0", projection.outputs().getFirst().kind(), null,
                "a", DataType.DECIMAL, null, null)), rows.rows(), rows.truncated(), 1);
        String text = json.writeValueAsString(result);

        assertThat(value.compareTo(new BigDecimal("0.0000001234"))).isZero();
        assertThat(value.toString()).contains("E-7");
        assertThat(text).contains("\"rows\":[[" + value.toPlainString() + "]]").doesNotContain("E-");
        assertThat(value.toPlainString()).startsWith("0.0000001234");
        if (db == Db.MYSQL) {
            // div_precision_increment = 30: the trailing zeros are kept, not stripped.
            assertThat(value.scale()).isEqualTo(30);
            assertThat(value.toPlainString()).isEqualTo("0.000000123400000000000000000000");
        }
    }
}
