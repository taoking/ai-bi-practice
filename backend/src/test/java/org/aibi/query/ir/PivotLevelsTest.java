package org.aibi.query.ir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import org.aibi.common.type.DataType;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.spec.ChartSpec;
import org.aibi.query.spec.ChartType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Which levels a pivot table has, in which order, and what each of them queries (架构 §2.6.5). */
class PivotLevelsTest {

    static final Condition FILTER = new Condition.IsNull(ColumnRef.of("f", DataType.STRING), true);
    static final int LIMIT = 500;

    static ChartSpec.Pivot pivot(int rows, int columns, int measures, ChartSpec.PivotOptions options) {
        return new ChartSpec.Pivot(1, ChartType.PIVOT, 1, dimensions(1, rows),
                IntStream.range(0, measures).mapToObj(i -> new ChartSpec.Measure(20 + i, Aggregation.SUM)).toList(),
                dimensions(11, columns), List.of(), List.of(), null, options);
    }

    static List<ChartSpec.Dimension> dimensions(int firstId, int count) {
        return IntStream.range(0, count).mapToObj(i -> new ChartSpec.Dimension(firstId + i, null)).toList();
    }

    static ColumnRef column(String name) {
        return ColumnRef.of(name, DataType.STRING);
    }

    /** Dimensions row0.., col0.., every second one descending. */
    static QueryIr finest(int rows, int columns, int measures) {
        List<Projection.Dimension> dimensions = new ArrayList<>();
        IntStream.range(0, rows).forEach(i -> dimensions.add(Projection.Dimension.of(column("row" + i))));
        IntStream.range(0, columns).forEach(i -> dimensions.add(Projection.Dimension.of(column("col" + i))));
        List<SortKey> sorts = IntStream.range(0, rows + columns)
                .mapToObj(i -> i % 2 == 0 ? SortKey.asc(i) : SortKey.desc(i)).toList();
        return new QueryIr(7, new Source.Table("s", "t"), new Projection.Aggregated(dimensions, IntStream
                .range(0, measures).mapToObj(i -> new Projection.Measure(column("m" + i), Aggregation.COUNT)).toList()),
                FILTER, sorts, LIMIT);
    }

    static List<PivotLevel> levels(int rows, int columns, ChartSpec.PivotOptions options) {
        return PivotLevels.of(pivot(rows, columns, 1, options), finest(rows, columns, 1), false);
    }

    /** {@code 0+} is the column totals: 0 row dimensions, split by column. {@code *} marks the finest level. */
    static String names(List<PivotLevel> levels) {
        return String.join(" ", levels.stream()
                .map(l -> l.rowDimensionCount() + (l.bySeries() ? "+" : "-") + (l.finest() ? "*" : "")).toList());
    }

    static ChartSpec.PivotOptions options(Boolean rows, Boolean columns, Boolean grand, Boolean subtotals) {
        return new ChartSpec.PivotOptions(rows, columns, grand, subtotals, null);
    }

    @ParameterizedTest
    @CsvSource({
            "3, 2, 0+ 3+* 3- 2+ 2- 1+ 1- 0-",
            "3, 1, 0+ 3+* 3- 2+ 2- 1+ 1- 0-",
            "2, 2, 0+ 2+* 2- 1+ 1- 0-",
            "1, 1, 0+ 1+* 1- 0-",
            "3, 0, 3-* 2- 1- 0-",
            "1, 0, 1-* 0-"})
    void allLevelsInExecutionOrder(int rows, int columns, String expected) {
        assertThat(names(levels(rows, columns, null))).isEqualTo(expected);
        assertThat(names(levels(rows, columns, options(null, null, null, null)))).isEqualTo(expected);
        assertThat(names(levels(rows, columns, options(true, true, true, true)))).isEqualTo(expected);
    }

    /** The table of openapi.yaml {@code PivotOptions}: the options turned off, one or more at a time. */
    @ParameterizedTest
    @CsvSource({
            // rowTotals, columnTotals, grandTotal, subtotals
            "2, 1, false, true, true, true, 0+ 2+* 1+",
            "2, 1, true, false, true, true, 0+ 2+* 2- 1+ 1-",
            "2, 1, true, true, false, true, 0+ 2+* 2- 1+ 1-",
            "2, 1, true, true, true, false, 0+ 2+* 2- 0-",
            "2, 1, false, false, false, false, 0+ 2+*",
            "2, 0, false, true, true, true, 2-* 1- 0-",
            "2, 0, true, false, true, true, 2-* 1-",
            "2, 0, true, true, false, true, 2-* 1- 0-",
            "2, 0, true, true, true, false, 2-* 0-",
            "2, 0, false, false, false, false, 2-*"})
    void optionsDecideWhichLevelsAreQueried(int rows, int columns, boolean rowTotals, boolean columnTotals,
            boolean grandTotal, boolean subtotals, String expected) {
        assertThat(names(levels(rows, columns, options(rowTotals, columnTotals, grandTotal, subtotals))))
                .isEqualTo(expected);
    }

    @Test
    void everyLevelKeepsItsDimensionsWithTheirDirectionAndTheSourceAndFilter() {
        List<PivotLevel> levels = levels(3, 2, null);

        assertThat(levels).allSatisfy(l -> {
            assertThat(l.ir().datasourceId()).isEqualTo(7);
            assertThat(l.ir().source()).isEqualTo(new Source.Table("s", "t"));
            assertThat(l.ir().filter()).isEqualTo(FILTER);
            assertThat(l.projection().aggregated().measures()).hasSize(1);
        });
        // Directions of row0..row2, col0, col1: ASC DESC ASC DESC ASC.
        assertThat(levels).extracting(l -> describe(l.ir())).containsExactly(
                "col0 DESC, col1 ASC",
                "row0 ASC, row1 DESC, row2 ASC, col0 DESC, col1 ASC",
                "row0 ASC, row1 DESC, row2 ASC",
                "row0 ASC, row1 DESC, col0 DESC, col1 ASC",
                "row0 ASC, row1 DESC",
                "row0 ASC, col0 DESC, col1 ASC",
                "row0 ASC",
                "");
    }

    /** The sort keys by column name; there is exactly one per dimension of the level, in order. */
    static String describe(QueryIr ir) {
        Projection.Aggregated projection = ((Projection.Ranked) ir.projection()).aggregated();
        assertThat(ir.sorts()).extracting(SortKey::output)
                .isEqualTo(IntStream.range(0, projection.dimensions().size()).boxed().toList());
        return String.join(", ", ir.sorts().stream()
                .map(s -> projection.outputs().get(s.output()).column().name() + " " + s.direction()).toList());
    }

    @Test
    void ranksFollowTheMeasuresOnePerDimension() {
        PivotLevel subtotal = PivotLevels.of(pivot(2, 1, 2, null), finest(2, 1, 2), false).stream()
                .filter(l -> l.rowDimensionCount() == 1 && l.bySeries()).findFirst().orElseThrow();
        Projection.Ranked projection = subtotal.projection();

        assertThat(projection.outputs()).extracting(Projection.Output::key).containsExactly("d0", "d1", "m0", "m1", "r0", "r1");
        assertThat(projection.outputs().subList(4, 6)).allSatisfy(o -> assertThat(o.type()).isEqualTo(DataType.INTEGER));
        assertThat(projection.valueCount()).isEqualTo(4);
        assertThat(projection.rankOutput(0)).isEqualTo(4);
        assertThat(projection.rankOutput(1)).isEqualTo(5);
        assertThatThrownBy(() -> projection.rankOutput(2)).isInstanceOf(IndexOutOfBoundsException.class);
    }

    /** Only for texts; what comes before does not move. */
    @Test
    void countsOfLongTextsFollowTheRanksOnEveryLevel() {
        ChartSpec.Pivot pivot = pivot(2, 1, 1, null);
        QueryIr texts = finest(2, 1, 1);
        Projection.Aggregated all = (Projection.Aggregated) texts.projection();
        List<Projection.Dimension> dimensions = new ArrayList<>(all.dimensions());
        dimensions.set(1, new Projection.Dimension(ColumnRef.of("day", DataType.DATE), TimeGrain.MONTH));
        QueryIr finest = with(texts, new Projection.Aggregated(dimensions, all.measures()), texts.sorts());

        assertThat(PivotLevels.of(pivot, finest, true)).extracting(l -> String.join(" ", l.projection().outputs().stream()
                .map(Projection.Output::key).toList())).containsExactly("d0 m0 r0 l0", "d0 d1 d2 m0 r0 r1 r2 l0 l2",
                "d0 d1 m0 r0 r1 l0", "d0 d1 m0 r0 r1 l0 l1", "d0 m0 r0 l0", "m0");
        assertThat(PivotLevels.of(pivot, finest, true)).allSatisfy(l -> {
            Projection.Ranked projection = l.projection();
            assertThat(projection.outputs().subList(projection.firstLongTextOutput(), projection.outputs().size()))
                    .hasSameSizeAs(projection.textDimensions())
                    .allSatisfy(o -> assertThat(o.type()).isEqualTo(DataType.INTEGER));
        });
        assertThat(PivotLevels.of(pivot, finest, false)).allSatisfy(l ->
                assertThat(l.projection().outputs()).hasSize(l.projection().firstLongTextOutput()));
    }

    @ParameterizedTest
    @CsvSource({"1, 200", "2, 100", "3, 66", "4, 50", "5, 40"})
    void onlyTheColumnTotalsHaveTheirOwnLimit(int measures, int expected) {
        List<PivotLevel> levels = PivotLevels.of(pivot(2, 1, measures, null), finest(2, 1, measures), false);

        assertThat(levels.getFirst().isColumnTotals()).isTrue();
        assertThat(levels.getFirst().ir().limit()).isEqualTo(expected);
        assertThat(levels.subList(1, levels.size())).allSatisfy(l -> {
            assertThat(l.isColumnTotals()).isFalse();
            assertThat(l.ir().limit()).isEqualTo(LIMIT);
        });
    }

    @Test
    void anIrThatDoesNotFitThePivotIsRejected() {
        ChartSpec.Pivot pivot = pivot(2, 1, 1, null);
        QueryIr good = finest(2, 1, 1);

        for (QueryIr bad : List.of(finest(2, 2, 1), finest(1, 1, 1), finest(2, 1, 2),
                with(good, new Projection.Detail(List.of(column("a"), column("b"), column("c"), column("d"))), good.sorts()),
                with(good, good.projection(), good.sorts().subList(0, 2)),
                with(good, good.projection(), good.sorts().reversed()))) {
            assertThatThrownBy(() -> PivotLevels.of(pivot, bad, false)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new PivotLevel(2, true, true, good)).isInstanceOf(IllegalArgumentException.class);
    }

    static QueryIr with(QueryIr ir, Projection projection, List<SortKey> sorts) {
        return new QueryIr(ir.datasourceId(), ir.source(), projection, ir.filter(), sorts, ir.limit());
    }
}
