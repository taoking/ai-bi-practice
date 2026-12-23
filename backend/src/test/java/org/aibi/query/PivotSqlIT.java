package org.aibi.query;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.math.MathContext;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.IntStream;

import org.aibi.common.type.DataType;
import org.aibi.datasource.SampleMariaDb;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.connect.ConnectionSpec;
import org.aibi.datasource.session.ReadOnlySession;
import org.aibi.query.exec.JdbcResultMapper;
import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.Condition;
import org.aibi.query.ir.PivotLevel;
import org.aibi.query.ir.PivotLevels;
import org.aibi.query.ir.Projection;
import org.aibi.query.ir.QueryIr;
import org.aibi.query.ir.SortKey;
import org.aibi.query.ir.Source;
import org.aibi.query.plan.AstSqlGenerator;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.spec.ChartSpec;
import org.aibi.query.spec.ChartType;
import org.aibi.query.sql.dialect.Dialect;
import org.aibi.query.sql.render.RenderedSql;
import org.aibi.query.sqlguard.SqlGuard;
import org.aibi.support.SampleMysql;
import org.aibi.support.SamplePg;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * The statements of a pivot table (架构 §2.6.5) on the sample PostgreSQL, MySQL and MariaDB: every level runs, and rows of
 * two levels belong together exactly when the ranks of the dimensions they share are equal.
 *
 * <p>Statements run in one {@link ReadOnlySession#withMetadataSnapshot} on a connection set up like a pooled one. Matching,
 * truncation and {@code QueryResult} are the pivot runner's, not tested here.
 */
class PivotSqlIT {

    static final Source ORDERS = new Source.Table("sample", "sales_orders");
    static final Projection.Dimension REGION = Projection.Dimension.of(SampleExpected.column("region"));
    static final Projection.Dimension CITY = Projection.Dimension.of(SampleExpected.column("city"));
    static final Projection.Dimension PRODUCT = Projection.Dimension.of(SampleExpected.column("product_code"));
    static final Projection.Dimension CUSTOMER = Projection.Dimension.of(SampleExpected.column("customer_name"));
    static final Projection.Dimension CHANNEL = Projection.Dimension.of(SampleExpected.column("channel"));
    static final ColumnRef ORDER_DATE = SampleExpected.column("order_date");
    static final Projection.Dimension YEAR = new Projection.Dimension(ORDER_DATE, TimeGrain.YEAR);
    static final Projection.Dimension QUARTER = new Projection.Dimension(ORDER_DATE, TimeGrain.QUARTER);
    static final ColumnRef AMOUNT = SampleExpected.column("amount");
    static final ColumnRef QUANTITY = SampleExpected.column("quantity");
    static final List<Projection.Measure> MEASURES = List.of(new Projection.Measure(AMOUNT, Aggregation.SUM),
            new Projection.Measure(QUANTITY, Aggregation.SUM),
            new Projection.Measure(SampleExpected.column("order_id"), Aggregation.COUNT),
            new Projection.Measure(CUSTOMER.column(), Aggregation.COUNT_DISTINCT),
            new Projection.Measure(QUANTITY, Aggregation.AVG));

    final AstSqlGenerator generator = new AstSqlGenerator();
    final JdbcResultMapper mapper = new JdbcResultMapper();

    /** A level with the rows its statement returned, the extra row of the limit included. */
    record LevelRows(PivotLevel level, List<List<Object>> rows) {

        List<Object> ranks(List<Object> row) {
            return row.subList(level.projection().valueCount(), level.projection().firstLongTextOutput());
        }
    }

    // ---- setup -------------------------------------------------------------------------------------

    static ConnectionSpec reader(DatabaseKind kind) {
        return switch (kind) {
            case POSTGRESQL -> SamplePg.spec(SamplePg.READER, SamplePg.READER_PASSWORD);
            case MYSQL -> SampleMysql.spec(SampleMysql.READER, SampleMysql.READER_PASSWORD);
            case MARIADB -> SampleMariaDb.reader();
        };
    }

    <T> T inSession(DatabaseKind kind, ReadOnlySession.SqlWork<T> work) throws SQLException {
        // Works for every kind, despite the name of the class: the driver and session settings of a pooled connection.
        try (Connection connection = SampleMariaDb.open(reader(kind))) {
            connection.setAutoCommit(false);
            return ReadOnlySession.withMetadataSnapshot(connection, kind, Duration.ofSeconds(30), ZoneId.of("UTC"), work);
        }
    }

    static List<PivotLevel> levels(DatabaseKind kind, Source source, List<Projection.Dimension> rows,
            List<Projection.Dimension> columns, List<Projection.Measure> measures, Condition filter, List<SortKey.Direction> directions, int limit) {
        List<Projection.Dimension> all = new ArrayList<>(rows);
        all.addAll(columns);
        List<SortKey> sorts = IntStream.range(0, all.size()).mapToObj(i -> new SortKey(i, directions.get(i))).toList();
        // Only the numbers of dimensions and measures and the options matter to PivotLevels.
        ChartSpec.Pivot pivot = new ChartSpec.Pivot(1, ChartType.PIVOT, 1,
                rows.stream().map(d -> new ChartSpec.Dimension(1, null)).toList(),
                measures.stream().map(m -> new ChartSpec.Measure(1, m.aggregation())).toList(),
                columns.stream().map(d -> new ChartSpec.Dimension(1, null)).toList(), List.of(), List.of(), null, null);
        return PivotLevels.of(pivot, new QueryIr(1, source, new Projection.Aggregated(all, measures), filter, sorts, limit),
                Dialect.forKind(kind).capabilities().sortsTextPrefix());
    }

    static List<SortKey.Direction> ascending(int count) {
        return Collections.nCopies(count, SortKey.Direction.ASC);
    }

    List<LevelRows> run(DatabaseKind kind, List<PivotLevel> levels) throws SQLException {
        return inSession(kind, connection -> {
            List<LevelRows> results = new ArrayList<>();
            for (PivotLevel level : levels) {
                results.add(new LevelRows(level, read(connection, kind, level.ir())));
            }
            return results;
        });
    }

    List<List<Object>> read(Connection connection, DatabaseKind kind, QueryIr ir) throws SQLException {
        RenderedSql sql = generator.generate(ir, kind);
        List<Projection.Output> outputs = ir.projection().outputs();
        try (PreparedStatement statement = ReadOnlySession.prepare(connection, sql.sql(), Duration.ofSeconds(30))) {
            for (int i = 0; i < sql.params().size(); i++) {
                statement.setObject(i + 1, sql.params().get(i));
            }
            try (ResultSet rs = statement.executeQuery()) {
                List<List<Object>> rows = new ArrayList<>();
                while (rs.next()) {
                    List<Object> row = new ArrayList<>(outputs.size());
                    for (int i = 0; i < outputs.size(); i++) {
                        row.add(mapper.read(rs, i + 1, outputs.get(i), kind, ZoneId.of("UTC")));
                    }
                    rows.add(row);
                }
                return rows;
            }
        }
    }

    // ---- matching by ranks ---------------------------------------------------------------------------

    static LevelRows finest(List<LevelRows> results) {
        return results.stream().filter(r -> r.level().finest()).findFirst().orElseThrow();
    }

    /** Which dimensions of the finest level (positions) this level has. */
    static List<Integer> shared(PivotLevel level, int rowDimensions, int dimensions) {
        return IntStream.range(0, dimensions)
                .filter(i -> i < rowDimensions ? i < level.rowDimensionCount() : level.bySeries()).boxed().toList();
    }

    /**
     * Each level has exactly the groups that the cells form by the shared ranks, one row each, and its measure number
     * {@code measure} is the sum over those cells.
     */
    static void assertLevelsAddUpByRank(List<LevelRows> results, int rowDimensions, int measure) {
        LevelRows cells = finest(results);
        int dimensions = cells.level().projection().aggregated().dimensions().size();
        for (LevelRows result : results) {
            List<Integer> shared = shared(result.level(), rowDimensions, dimensions);
            Map<List<Object>, BigDecimal> fromCells = new HashMap<>();
            for (List<Object> cell : cells.rows()) {
                List<Object> ranks = cells.ranks(cell);
                fromCells.merge(shared.stream().map(ranks::get).toList(), number(cell.get(dimensions + measure)),
                        BigDecimal::add);
            }
            Map<List<Object>, BigDecimal> actual = new HashMap<>();
            for (List<Object> row : result.rows()) {
                assertThat(actual.put(List.copyOf(result.ranks(row)), number(row.get(shared.size() + measure))))
                        .as("one row per rank combination").isNull();
            }
            String name = result.level().rowDimensionCount() + "/" + result.level().bySeries();
            assertThat(actual.keySet()).as(name).isEqualTo(fromCells.keySet());
            actual.forEach((ranks, sum) -> assertThat(sum).as(name + " " + ranks).isEqualByComparingTo(fromCells.get(ranks)));
        }
    }

    static BigDecimal number(Object value) {
        return new BigDecimal(value.toString());
    }

    // ---- all levels on the sample table ----------------------------------------------------------------

    /** 3 row and 2 column dimensions with nulls (city, channel), a time grain and mixed directions: 8 statements. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void everyLevelHasTheRightNumbersOrderAndRanks(DatabaseKind kind) throws SQLException {
        SortKey.Direction asc = SortKey.Direction.ASC;
        SortKey.Direction desc = SortKey.Direction.DESC;
        List<SortKey.Direction> directions = List.of(asc, desc, desc, desc, asc);
        List<LevelRows> results = run(kind, levels(kind, ORDERS, List.of(REGION, CITY, PRODUCT), List.of(YEAR, CHANNEL),
                MEASURES, Condition.none(), directions, 100_000));
        List<List<Object>> orders = inSession(kind, c -> read(c, kind, new QueryIr(1, ORDERS, new Projection.Detail(
                List.of(REGION.column(), CITY.column(), PRODUCT.column(), ORDER_DATE, CHANNEL.column(), AMOUNT, QUANTITY,
                        CUSTOMER.column())), Condition.none(), List.of(), 100_000)));

        assertThat(results).hasSize(8);
        assertThat(orders).hasSize(SampleExpected.salesOrders().get("totals").get("orders").asInt());
        assertLevelsAddUpByRank(results, 3, 2);
        List<Map<Object, Object>> valueByRank = IntStream.range(0, 5).<Map<Object, Object>>mapToObj(i -> new HashMap<>()).toList();
        for (LevelRows result : results) {
            List<Integer> shared = shared(result.level(), 3, 5);
            assertMeasures(result, shared, orders);
            for (List<Object> row : result.rows()) {
                for (int d = 0; d < shared.size(); d++) {
                    // The sample has no two spellings of a value, so a rank stands for the same value everywhere.
                    Object rank = result.ranks(row).get(d);
                    Map<Object, Object> values = valueByRank.get(shared.get(d));
                    String value = String.valueOf(row.get(d));
                    values.putIfAbsent(rank, value);
                    assertThat(values.get(rank)).isEqualTo(value);
                }
            }
            assertSortedByRanks(result, shared.stream().map(directions::get).toList());
            assertNoLongTexts(kind, result, shared);
        }
        // Different values have different ranks, from 1 without gaps; the null has the last one.
        for (Map<Object, Object> values : valueByRank) {
            assertThat(new HashSet<>(values.values())).hasSameSizeAs(values.keySet());
            assertThat(values.keySet()).contains(1L, (long) values.size());
        }
        assertThat(valueByRank.get(1).get((long) valueByRank.get(1).size())).isEqualTo("null");
        assertThat(valueByRank.get(4).get((long) valueByRank.get(4).size())).isEqualTo("null");
    }

    /** SUM, COUNT, COUNT DISTINCT and AVG of every group, computed here from the single orders. */
    static void assertMeasures(LevelRows result, List<Integer> shared, List<List<Object>> orders) {
        Map<List<Object>, List<List<Object>>> groups = new HashMap<>();
        for (List<Object> order : orders) {
            List<Object> key = new ArrayList<>();
            shared.forEach(d -> key.add(d == 3 ? ((LocalDate) order.get(3)).withDayOfYear(1) : order.get(d)));
            groups.computeIfAbsent(key, k -> new ArrayList<>()).add(order);
        }
        assertThat(result.rows()).hasSameSizeAs(groups.keySet());
        for (List<Object> row : result.rows()) {
            int n = shared.size();
            List<List<Object>> group = groups.get(new ArrayList<>(row.subList(0, n)));
            assertThat(group).as("group of %s", row).isNotNull();
            BigDecimal quantity = sum(group, o -> o.get(6));
            assertThat(number(row.get(n))).isEqualByComparingTo(sum(group, o -> o.get(5)));
            assertThat(number(row.get(n + 1))).isEqualByComparingTo(quantity);
            assertThat(row.get(n + 2)).isEqualTo((long) group.size());
            Set<Object> customers = new HashSet<>();
            group.forEach(o -> customers.add(o.get(7)));
            assertThat(row.get(n + 3)).isEqualTo((long) customers.size());
            assertThat(number(row.get(n + 4)).subtract(quantity.divide(BigDecimal.valueOf(group.size()), MathContext.DECIMAL64)).abs())
                    .isLessThan(new BigDecimal("1e-9"));
        }
    }

    /** After the ranks, on MySQL and MariaDB: one count per text dimension. The sample has no long texts. */
    static void assertNoLongTexts(DatabaseKind kind, LevelRows result, List<Integer> shared) {
        long texts = kind == DatabaseKind.POSTGRESQL ? 0 : shared.stream().filter(d -> d != 3).count();
        int first = result.level().projection().firstLongTextOutput();
        assertThat(result.rows()).allSatisfy(row -> assertThat(row.subList(first, row.size())).hasSize((int) texts)
                .allMatch(count -> count.equals(0L)));
    }

    static BigDecimal sum(List<List<Object>> rows, Function<List<Object>, Object> value) {
        return rows.stream().map(r -> number(value.apply(r))).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /** Rows come sorted by the ranks in the given directions, except that null values are last in both. */
    static void assertSortedByRanks(LevelRows result, List<SortKey.Direction> directions) {
        for (int i = 1; i < result.rows().size(); i++) {
            List<Object> before = result.rows().get(i - 1);
            List<Object> after = result.rows().get(i);
            int comparison = 0;
            for (int d = 0; d < directions.size() && comparison == 0; d++) {
                comparison = Boolean.compare(before.get(d) == null, after.get(d) == null);
                if (comparison == 0) {
                    comparison = Long.compare((Long) result.ranks(before).get(d), (Long) result.ranks(after).get(d));
                    comparison = directions.get(d) == SortKey.Direction.ASC ? comparison : -comparison;
                }
            }
            assertThat(comparison).as("%s before %s", before, after).isNegative();
        }
    }

    // ---- spellings, nulls and time grains, from a SQL dataset ---------------------------------------------

    /** Three spellings of two regions, nulls in every dimension, dates around bucket bounds. */
    static Source mixedSpellings(DatabaseKind kind) {
        String[][] rows = {{"east", "x", "2025-12-29"}, {"East", "Y", "2026-01-04"}, {"EAST", "y", "2026-01-05"},
                {"west", "X", "2025-12-31"}, {"West", null, "2026-01-01"}, {null, "x", "2026-03-31"},
                {"east", null, null}, {null, null, "2026-04-01"}, {"West", "Y", "2026-04-01"}, {"east", "X", "2026-01-04"}};
        StringBuilder sql = new StringBuilder();
        int amount = 1;
        for (String[] row : rows) {
            sql.append(sql.isEmpty() ? "SELECT " : " UNION ALL SELECT ")
                    .append(text(row[0])).append(" AS region, ").append(text(row[1])).append(" AS kind, CAST(")
                    .append(text(row[2])).append(" AS date) AS day, ").append(amount).append(" AS amount");
            amount *= 2;
        }
        return new Source.SqlDataset(new SqlGuard().validate(sql.toString(), kind));
    }

    static String text(String value) {
        return value == null ? "NULL" : "'" + value + "'";
    }

    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void ranksMatchWhateverSpellingAStatementReturns(DatabaseKind kind) throws SQLException {
        Source source = mixedSpellings(kind);
        Projection.Dimension region = Projection.Dimension.of(ColumnRef.of("region", DataType.STRING));
        Projection.Dimension text = Projection.Dimension.of(ColumnRef.of("kind", DataType.STRING));
        ColumnRef day = ColumnRef.of("day", DataType.DATE);
        List<Projection.Measure> sum = List.of(new Projection.Measure(ColumnRef.of("amount", DataType.INTEGER), Aggregation.SUM));

        for (TimeGrain grain : TimeGrain.values()) {
            Projection.Dimension bucket = new Projection.Dimension(day, grain);
            List<LevelRows> results = run(kind, levels(kind, source, List.of(region, bucket), List.of(text), sum,
                    Condition.none(), ascending(3), 1000));

            assertThat(results).hasSize(6);
            assertLevelsAddUpByRank(results, 2, 0);
            LevelRows byRegion = results.stream().filter(r -> r.level().rowDimensionCount() == 1 && !r.level().bySeries())
                    .findFirst().orElseThrow();
            // Powers of two: the sums tell which rows are in a group. MySQL and MariaDB ignore case, PostgreSQL does not.
            List<Object> sums = byRegion.rows().stream().map(r -> r.get(1)).toList();
            if (kind == DatabaseKind.POSTGRESQL) {
                assertThat(sums).hasSize(6).endsWith(32L + 128L);
            } else {
                assertThat(sums).containsExactly(1L + 2 + 4 + 64 + 512, 8L + 16 + 256, 32L + 128);
            }
        }
    }

    // ---- limits and empty results --------------------------------------------------------------------------

    /** The window functions run before LIMIT: a truncated statement has the same ranks as the full one. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void theLimitDoesNotChangeTheRanks(DatabaseKind kind) throws SQLException {
        List<SortKey.Direction> directions = List.of(SortKey.Direction.DESC, SortKey.Direction.ASC, SortKey.Direction.DESC);
        List<LevelRows> full = run(kind, levels(kind, ORDERS, List.of(REGION, CITY), List.of(QUARTER), MEASURES,
                Condition.none(), directions, 100_000));
        List<LevelRows> limited = run(kind, levels(kind, ORDERS, List.of(REGION, CITY), List.of(QUARTER), MEASURES,
                Condition.none(), directions, 7));

        for (int i = 0; i < full.size(); i++) {
            List<List<Object>> rows = full.get(i).rows();
            boolean columnTotals = full.get(i).level().isColumnTotals();
            assertThat(limited.get(i).rows()).isEqualTo(columnTotals ? rows : rows.subList(0, Math.min(rows.size(), 8)));
        }
        assertThat(finest(full).rows()).hasSizeGreaterThan(8);
        // The column totals are complete although there are more columns than the spec's limit.
        assertThat(limited.getFirst().rows()).hasSize(8);
    }

    /** With 5 measures 40 columns are allowed; one more row tells that there are too many. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void columnTotalsReadOneRowMoreThanTheColumnsAllowed(DatabaseKind kind) throws SQLException {
        List<LevelRows> results = run(kind, levels(kind, ORDERS, List.of(REGION), List.of(PRODUCT, QUARTER), MEASURES,
                Condition.none(), ascending(3), 5));

        assertThat(results.getFirst().level().isColumnTotals()).isTrue();
        assertThat(results.getFirst().rows()).hasSize(41);
    }

    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void withoutDataOnlyTheGrandTotalHasARow(DatabaseKind kind) throws SQLException {
        Condition nothing = new Condition.Compare(REGION.column(), Condition.Operator.EQ, "no such region");

        for (LevelRows result : run(kind, levels(kind, ORDERS, List.of(REGION, CITY), List.of(CHANNEL), MEASURES, nothing,
                ascending(3), 100))) {
            boolean grandTotal = result.level().rowDimensionCount() == 0 && !result.level().bySeries();
            assertThat(result.rows()).isEqualTo(grandTotal ? List.of(Arrays.asList(null, null, 0L, 0L, null)) : List.of());
        }
    }

    // ---- timing (on demand) ----------------------------------------------------------------------------------

    /**
     * Not a test: prints how long the statements take, one by one in one session, rows read. Run with
     * {@code ./mvnw -B -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test='PivotSqlIT#timing*' -Dpivot.timing=true verify}.
     */
    @EnabledIfSystemProperty(named = "pivot.timing", matches = "true")
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void timing(DatabaseKind kind) throws SQLException {
        int warmUps = 5;
        int runs = 30;
        Projection.Dimension day = new Projection.Dimension(ORDER_DATE, TimeGrain.DAY);
        Map<String, List<Projection.Dimension>> configurations = new LinkedHashMap<>();
        configurations.put("1 row: region", List.of(REGION));
        configurations.put("2 rows: region, city", List.of(REGION, CITY));
        configurations.put("3 rows: region, city, product", List.of(REGION, CITY, PRODUCT));
        configurations.put("3 rows, most groups: day, city, product", List.of(day, CITY, PRODUCT));
        for (Map.Entry<String, List<Projection.Dimension>> configuration : configurations.entrySet()) {
            List<PivotLevel> levels = levels(kind, ORDERS, configuration.getValue(), List.of(QUARTER, CHANNEL), MEASURES,
                    Condition.none(), ascending(configuration.getValue().size() + 2), 10_000);
            double[][] millis = new double[levels.size() + 1][runs];
            int[] rows = new int[levels.size()];
            for (int run = -warmUps; run < runs; run++) {
                int r = run;
                inSession(kind, connection -> {
                    long started = System.nanoTime();
                    for (int i = 0; i < levels.size(); i++) {
                        long statement = System.nanoTime();
                        rows[i] = read(connection, kind, levels.get(i).ir()).size();
                        if (r >= 0) {
                            millis[i][r] = (System.nanoTime() - statement) / 1e6;
                        }
                    }
                    if (r >= 0) {
                        millis[levels.size()][r] = (System.nanoTime() - started) / 1e6;
                    }
                    return null;
                });
            }
            StringBuilder line = new StringBuilder("PIVOT-TIMING " + kind + " | " + configuration.getKey());
            for (int i = 0; i <= levels.size(); i++) {
                Arrays.sort(millis[i]);
                String name = i == levels.size() ? "ALL " + levels.size() : "(" + levels.get(i).rowDimensionCount() + ","
                        + levels.get(i).bySeries() + ") rows=" + rows[i];
                line.append(" | %s p50=%.1f p95=%.1f".formatted(name, millis[i][runs / 2], millis[i][(int) Math.ceil(runs * 0.95) - 1]));
            }
            System.out.println(line);
        }
    }
}
