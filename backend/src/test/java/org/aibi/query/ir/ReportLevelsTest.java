package org.aibi.query.ir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.stream.IntStream;

import org.aibi.common.type.DataType;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.query.plan.AstSqlGenerator;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.request.ReportQuery;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.spec.FilterOperator;
import org.aibi.query.spec.SortDirection;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.query.spi.FieldRole;
import org.aibi.query.sql.dialect.Dialect;
import org.aibi.query.sql.render.RenderedSql;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.node.StringNode;

/** The statements of a report's source (架构 §2.6.7): what each level selects, in which order they run. */
class ReportLevelsTest {

    private static final long CITY = 1;
    private static final long DAY = 2;
    private static final long ORDER = 3;
    private static final long AMOUNT = 4;
    private static final long UNKNOWN = 5;
    private static final int MAX_ROWS = 100;

    private static final DatasetLookup.Dataset DATASET = new DatasetLookup.Dataset(9, 42, DatasetKind.TABLE, "s", "orders",
            null, List.of(field(CITY, "city", DataType.STRING), field(DAY, "day", DataType.DATE),
                    field(ORDER, "id", DataType.INTEGER), field(AMOUNT, "amount", DataType.DECIMAL),
                    field(UNKNOWN, "blob", DataType.UNKNOWN)));

    private static final ReportQuery.Group BY_CITY = new ReportQuery.Group("city", CITY, null, SortDirection.ASC);
    private static final ReportQuery.Group BY_MONTH = new ReportQuery.Group("month", DAY, TimeGrain.MONTH,
            SortDirection.DESC);
    private static final ReportQuery.Measure SUM = new ReportQuery.Measure("sum", AMOUNT, Aggregation.SUM);

    private static DatasetLookup.Field field(long id, String name, DataType type) {
        return new DatasetLookup.Field(id, name, (int) id, type, false, name, FieldRole.DIMENSION, null, false);
    }

    private static ReportQuery request(List<ReportQuery.Group> groups, ReportQuery.Level... levels) {
        return new ReportQuery(QueryEntry.REPORT_PREVIEW, 9, List.of(), groups, List.of(levels), false);
    }

    private static List<ReportLevel> levels(ReportQuery request, DatabaseKind kind) {
        QueryIr base = ReportLevels.base(request, DATASET, new Source.Table("s", "orders"), MAX_ROWS);
        return ReportLevels.of(request, DATASET.fields(), base,
                Dialect.forKind(kind).capabilities().sortsTextPrefix());
    }

    private static String sql(ReportQuery request, DatabaseKind kind) {
        return new AstSqlGenerator().generate(levels(request, kind).getFirst().ir(), kind).sql();
    }

    private static ReportQuery.Detail detail(List<String> groups, List<Long> columns, ReportQuery.Sort... sorts) {
        return new ReportQuery.Detail(groups,
                columns.stream().map(c -> new ReportQuery.Column("c" + c, c)).toList(), List.of(sorts));
    }

    private static ReportQuery.Sort sort(long field, SortDirection direction) {
        return new ReportQuery.Sort(field, direction);
    }

    // ---- SQL -------------------------------------------------------------------------------------------------------

    @Test
    void totalsWithoutGroupsAreOnePlainAggregate() {
        ReportQuery request = request(List.of(), new ReportQuery.Aggregates(List.of(), List.of(SUM)));

        assertThat(sql(request, DatabaseKind.POSTGRESQL))
                .isEqualTo("SELECT SUM(\"amount\") FROM \"s\".\"orders\" LIMIT 101");
    }

    /** The number is in the direction of the group, so that its order is that of the report. */
    @Test
    void groupsAreNumberedInTheirDirection() {
        ReportQuery request = request(List.of(BY_CITY, new ReportQuery.Group("day", DAY, null, SortDirection.DESC)),
                new ReportQuery.Aggregates(List.of("day", "city"), List.of(SUM)));

        assertThat(sql(request, DatabaseKind.POSTGRESQL)).isEqualTo("SELECT \"day\", \"city\", SUM(\"amount\"),"
                + " DENSE_RANK() OVER (ORDER BY \"day\" DESC NULLS LAST), DENSE_RANK() OVER (ORDER BY \"city\" ASC NULLS LAST)"
                + " FROM \"s\".\"orders\" GROUP BY \"day\", \"city\""
                + " ORDER BY \"day\" DESC NULLS LAST, \"city\" ASC NULLS LAST LIMIT 101");
        assertThat(sql(request, DatabaseKind.MYSQL)).isEqualTo("SELECT `day`, `city`, SUM(`amount`),"
                + " DENSE_RANK() OVER (ORDER BY `day` IS NULL, `day` DESC),"
                + " DENSE_RANK() OVER (ORDER BY `city` IS NULL, `city` ASC),"
                + " COUNT(CASE WHEN CHAR_LENGTH(`city`) > 256 THEN 1 END) OVER ()"
                + " FROM `s`.`orders` GROUP BY `day`, `city`"
                + " ORDER BY `day` IS NULL, `day` DESC, `city` IS NULL, `city` ASC LIMIT 101");
        assertThat(sql(request, DatabaseKind.MARIADB)).isEqualTo(sql(request, DatabaseKind.MYSQL));
    }

    /** {@code ANY_VALUE} is for grouped statements only (ADR-003 rule 6). */
    @Test
    void aTimeBucketIsNumberedWithAndWithoutGrouping() {
        String month = "CAST(DATE_FORMAT(`day`, '%Y-%m-01') AS DATE)";
        List<ReportQuery.Group> groups = List.of(BY_MONTH);

        assertThat(sql(request(groups, new ReportQuery.Aggregates(List.of("month"), List.of())), DatabaseKind.MYSQL))
                .isEqualTo("SELECT " + month + ", DENSE_RANK() OVER (ORDER BY ANY_VALUE(" + month + ") IS NULL, " + month
                        + " DESC) FROM `s`.`orders` GROUP BY " + month + " ORDER BY ANY_VALUE(" + month + ") IS NULL, "
                        + month + " DESC LIMIT 101");
        assertThat(sql(request(groups, detail(List.of("month"), List.of(ORDER))), DatabaseKind.MYSQL))
                .isEqualTo("SELECT " + month + ", `id`, DENSE_RANK() OVER (ORDER BY " + month + " IS NULL, " + month
                        + " DESC) FROM `s`.`orders` ORDER BY " + month + " IS NULL, " + month
                        + " DESC, `id` IS NULL, `id` ASC LIMIT 101");
    }

    /** Groups, sort keys, then the columns; a sort field that is not shown is selected after them. */
    @Test
    void rowsAreSortedByGroupsThenSortKeysThenColumns() {
        ReportQuery request = request(List.of(BY_CITY), detail(List.of("city"), List.of(ORDER, AMOUNT, ORDER),
                sort(DAY, SortDirection.DESC), sort(AMOUNT, SortDirection.DESC), sort(AMOUNT, SortDirection.ASC)));

        assertThat(sql(request, DatabaseKind.POSTGRESQL)).isEqualTo("SELECT \"city\", \"id\", \"amount\", \"id\", \"day\","
                + " DENSE_RANK() OVER (ORDER BY \"city\" ASC NULLS LAST) FROM \"s\".\"orders\""
                + " ORDER BY \"city\" ASC NULLS LAST, \"day\" DESC NULLS LAST, \"amount\" DESC NULLS LAST,"
                + " \"id\" ASC NULLS LAST LIMIT 101");
        assertThat(levels(request, DatabaseKind.POSTGRESQL).getFirst().valueCount()).isEqualTo(3);
    }

    @Test
    void aUniqueValueIsGroupedByButNotNumbered() {
        ReportQuery request = request(List.of(BY_CITY), new ReportQuery.UniqueValue(List.of("city"), "v", DAY));

        assertThat(sql(request, DatabaseKind.POSTGRESQL)).isEqualTo("SELECT \"city\", \"day\","
                + " DENSE_RANK() OVER (ORDER BY \"city\" ASC NULLS LAST) FROM \"s\".\"orders\" GROUP BY \"city\", \"day\""
                + " ORDER BY \"city\" ASC NULLS LAST LIMIT 101");
        // The field of the group itself.
        assertThat(sql(request(List.of(BY_CITY), new ReportQuery.UniqueValue(List.of("city"), "v", CITY)),
                DatabaseKind.POSTGRESQL)).contains("SELECT \"city\", \"city\",", "GROUP BY \"city\" ORDER BY");
    }

    // ---- all levels ------------------------------------------------------------------------------------------------

    @Test
    void totalsRunFirstThoseWithFewerGroupsBeforeTheOthersThenRowsThenUniqueValues() {
        List<ReportLevel> levels = levels(request(List.of(BY_CITY, BY_MONTH),
                new ReportQuery.UniqueValue(List.of(), "v0", CITY),
                detail(List.of("city"), List.of(ORDER)),
                new ReportQuery.Aggregates(List.of("city", "month"), List.of(SUM)),
                new ReportQuery.UniqueValue(List.of("city"), "v1", DAY),
                new ReportQuery.Aggregates(List.of("month"), List.of(SUM)),
                detail(List.of(), List.of(ORDER)),
                new ReportQuery.Aggregates(List.of("city"), List.of()),
                new ReportQuery.Aggregates(List.of(), List.of(SUM))), DatabaseKind.POSTGRESQL);

        assertThat(levels).extracting(ReportLevel::index).containsExactly(7, 4, 6, 2, 1, 5, 0, 3);
    }

    /** What the policy adds reaches every level: they are made from the IR it returned. */
    @Test
    void everyLevelHasTheSourceFilterAndLimitOfTheBase() {
        ReportQuery request = new ReportQuery(QueryEntry.REPORT_PREVIEW, 9,
                List.of(new ReportQuery.Filter(CITY, FilterOperator.NE, List.of(StringNode.valueOf("nowhere")), "f0"),
                        new ReportQuery.Filter(DAY, FilterOperator.EQ, List.of(StringNode.valueOf("2026-06-01")), "f1"),
                        new ReportQuery.Filter(AMOUNT, FilterOperator.IS_NOT_NULL, List.of(), "f2")),
                List.of(BY_CITY), List.of(new ReportQuery.Aggregates(List.of(), List.of(SUM)),
                        detail(List.of("city"), List.of(ORDER)),
                        new ReportQuery.UniqueValue(List.of("city"), "v", DAY)), false);
        QueryIr base = ReportLevels.base(request, DATASET, new Source.Table("s", "orders"), MAX_ROWS)
                .withAddedFilter(new Condition.Compare(ColumnRef.of("tenant", DataType.STRING), Condition.Operator.EQ, "t1"));

        List<ReportLevel> levels = ReportLevels.of(request, DATASET.fields(), base, false);

        assertThat(levels).hasSize(3).allSatisfy(level -> {
            RenderedSql sql = new AstSqlGenerator().generate(level.ir(), DatabaseKind.POSTGRESQL);
            assertThat(sql.params()).startsWith("nowhere").endsWith("t1");
            assertThat(sql.sql()).contains("\"amount\" IS NOT NULL", "\"tenant\" = ?").endsWith(" LIMIT 101");
            assertThat(level.ir().source()).isEqualTo(new Source.Table("s", "orders"));
        });
    }

    @Test
    void longTextsAreCountedForTextGroupsOnlyWhereTheDatabaseNeedsIt() {
        ReportQuery request = request(List.of(BY_CITY, BY_MONTH), detail(List.of("month", "city"), List.of(CITY)));

        for (DatabaseKind kind : DatabaseKind.values()) {
            Projection.Numbered projection = levels(request, kind).getFirst().projection();
            assertThat(projection.outputs()).extracting(Projection.Output::key)
                    .startsWith("g0", "g1", "c0", "n0", "n1").hasSize(kind == DatabaseKind.POSTGRESQL ? 5 : 6);
            assertThat(projection.textGroups()).isEqualTo(kind == DatabaseKind.POSTGRESQL ? List.of() : List.of(1));
            assertThat(projection.firstLongTextOutput()).isEqualTo(5);
        }
    }

    // ---- requests that a checked template does not make -----------------------------------------------------------------

    @Test
    void requestsThatMakeNoSenseAreRefused() {
        ReportQuery.Aggregates byCity = new ReportQuery.Aggregates(List.of("city"), List.of(SUM));
        for (ReportQuery bad : List.of(
                request(List.of()),
                request(List.of(BY_CITY), new ReportQuery.Aggregates(List.of("nope"), List.of(SUM))),
                request(List.of(BY_CITY, BY_CITY), byCity),
                request(List.of(BY_CITY, BY_MONTH), byCity),
                request(List.of(BY_CITY), new ReportQuery.Aggregates(List.of("city", "city"), List.of(SUM))),
                request(List.of(), new ReportQuery.Aggregates(List.of(), List.of())),
                request(List.of(), new ReportQuery.Aggregates(List.of(), List.of(
                        new ReportQuery.Measure("m", CITY, Aggregation.SUM)))),
                request(List.of(), detail(List.of(), List.of())),
                request(List.of(), detail(List.of(), List.of(99L))),
                request(List.of(), detail(List.of(), List.of(UNKNOWN))),
                request(List.of(), detail(List.of(), List.of(ORDER), sort(UNKNOWN, SortDirection.ASC))),
                request(List.of(), new ReportQuery.UniqueValue(List.of(), "v", UNKNOWN)),
                request(List.of(new ReportQuery.Group("g", UNKNOWN, null, SortDirection.ASC)),
                        new ReportQuery.Aggregates(List.of("g"), List.of())),
                request(List.of(new ReportQuery.Group("g", CITY, TimeGrain.DAY, SortDirection.ASC)),
                        new ReportQuery.Aggregates(List.of("g"), List.of())))) {
            assertThatThrownBy(() -> levels(bad, DatabaseKind.POSTGRESQL)).as(bad.toString())
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (QueryEntry entry : QueryEntry.values()) {
            if (entry != QueryEntry.REPORT_PREVIEW && entry != QueryEntry.REPORT_DATA
                    && entry != QueryEntry.REPORT_EXPORT) {
                assertThatThrownBy(() -> new ReportQuery(entry, 9, List.of(), List.of(), List.of(), false))
                        .isInstanceOf(IllegalArgumentException.class);
            }
        }
    }

    /** The caller checks them with {@code QueryService.checkFilters}; the message does not hold the value. */
    @Test
    void uncheckedFiltersAreABug() {
        ReportQuery request = new ReportQuery(QueryEntry.REPORT_PREVIEW, 9,
                List.of(new ReportQuery.Filter(AMOUNT, FilterOperator.EQ, List.of(StringNode.valueOf("SECRET")), "f0")),
                List.of(), List.of(detail(List.of(), List.of(ORDER))), false);

        assertThatThrownBy(() -> ReportLevels.base(request, DATASET, new Source.Table("s", "orders"), MAX_ROWS))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("f0.values[0]")
                .hasMessageNotContaining("SECRET");
    }

    @Test
    void levelsKeepTheirPositionInTheRequest() {
        ReportQuery.Level[] details = IntStream.range(0, 30).mapToObj(i -> detail(List.of(), List.of(ORDER)))
                .toArray(ReportQuery.Level[]::new);

        assertThat(levels(request(List.of(), details), DatabaseKind.POSTGRESQL)).extracting(ReportLevel::index)
                .containsExactlyElementsOf(IntStream.range(0, 30).boxed().toList());
    }
}
