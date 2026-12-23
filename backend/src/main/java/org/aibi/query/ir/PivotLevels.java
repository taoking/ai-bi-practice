package org.aibi.query.ir;

import java.util.ArrayList;
import java.util.List;

import org.aibi.query.spec.ChartSpec;

/**
 * The queries of a pivot table (PRD US-53, 架构 §2.6.5): one per level of subtotals, at most 8. They are all derived from
 * the finest level after {@code QueryPolicy} has rewritten it, by leaving out dimensions, so whatever the policy added to
 * the filter applies to every level.
 */
public final class PivotLevels {

    /** Most columns a pivot table shows, measures included, totals not (openapi.yaml {@code PivotChartSpec}). */
    public static final int MAX_COLUMNS = 200;

    private PivotLevels() {
    }

    /**
     * The levels in execution order: the column totals (if there are column dimensions, whatever the options: they list
     * the columns), the finest level, then the others from more to fewer row dimensions, split by column first.
     * Which of the others there are depends on the options, see openapi.yaml {@code PivotOptions}.
     *
     * <p>Every level keeps the limit of {@code finest}, except the column totals: {@value #MAX_COLUMNS} / measures,
     * rounded down, whatever the spec's limit and {@code BI_QUERY_MAX_ROWS}. A truncated result there means too many
     * columns.
     *
     * @param pivot          the validated spec {@code finest} was made from
     * @param finest         the IR of {@link SpecToIr}, after the policy
     * @param countLongTexts whether every level also counts texts too long to be ranked, see {@link Projection.Ranked}
     * @throws IllegalArgumentException when the dimensions, measures or sorts of {@code finest} are not those
     *                                  {@link SpecToIr} makes for {@code pivot}
     */
    public static List<PivotLevel> of(ChartSpec.Pivot pivot, QueryIr finest, boolean countLongTexts) {
        int rows = pivot.dimensions().size();
        boolean hasColumns = !pivot.series().isEmpty();
        checkShape(pivot, finest);

        ChartSpec.PivotOptions options = pivot.options();
        boolean rowTotals = options == null || isOn(options.showRowTotals());
        boolean columnTotals = options == null || isOn(options.showColumnTotals());
        boolean grandTotal = options == null || isOn(options.showGrandTotal());
        boolean subtotals = options == null || isOn(options.showSubtotals());

        List<PivotLevel> levels = new ArrayList<>();
        if (hasColumns) {
            levels.add(level(finest, countLongTexts, rows, 0, true, MAX_COLUMNS / pivot.measures().size()));
        }
        levels.add(level(finest, countLongTexts, rows, rows, hasColumns, finest.limit()));
        if (hasColumns && rowTotals) {
            levels.add(level(finest, countLongTexts, rows, rows, false, finest.limit()));
        }
        if (subtotals) {
            for (int k = rows - 1; k > 0; k--) {
                if (hasColumns) {
                    levels.add(level(finest, countLongTexts, rows, k, true, finest.limit()));
                }
                if (!hasColumns || rowTotals) {
                    levels.add(level(finest, countLongTexts, rows, k, false, finest.limit()));
                }
            }
        }
        // With column dimensions it is the corner where the row totals and the column totals meet; without, the last row.
        if (hasColumns ? rowTotals && columnTotals && grandTotal : columnTotals) {
            levels.add(level(finest, countLongTexts, rows, 0, false, finest.limit()));
        }
        return List.copyOf(levels);
    }

    /** Options are on unless turned off (openapi.yaml {@code PivotOptions}). */
    private static boolean isOn(Boolean option) {
        return option == null || option;
    }

    private static void checkShape(ChartSpec.Pivot pivot, QueryIr finest) {
        int dimensions = pivot.dimensions().size() + pivot.series().size();
        if (!(finest.projection() instanceof Projection.Aggregated projection)
                || projection.dimensions().size() != dimensions
                || projection.measures().size() != pivot.measures().size()) {
            throw new IllegalArgumentException("the projection is not the pivot table's");
        }
        boolean sortedByEveryDimension = finest.sorts().size() == dimensions;
        for (int i = 0; sortedByEveryDimension && i < dimensions; i++) {
            sortedByEveryDimension = finest.sorts().get(i).output() == i;
        }
        if (!sortedByEveryDimension) {
            throw new IllegalArgumentException("a pivot table is sorted by all of its dimensions in order");
        }
    }

    /**
     * @param countLongTexts    as in {@link #of}
     * @param rows              row dimensions of {@code finest}; its other dimensions are the column dimensions
     * @param rowDimensionCount how many of them to keep
     */
    private static PivotLevel level(QueryIr finest, boolean countLongTexts, int rows, int rowDimensionCount, boolean bySeries,
            int limit) {
        Projection.Aggregated all = (Projection.Aggregated) finest.projection();
        List<Projection.Dimension> dimensions = new ArrayList<>();
        List<SortKey> sorts = new ArrayList<>();
        for (int i = 0; i < all.dimensions().size(); i++) {
            if (i < rows ? i < rowDimensionCount : bySeries) {
                sorts.add(new SortKey(dimensions.size(), finest.sorts().get(i).direction()));
                dimensions.add(all.dimensions().get(i));
            }
        }
        boolean isFinest = dimensions.size() == all.dimensions().size();
        Projection projection = new Projection.Ranked(new Projection.Aggregated(dimensions, all.measures()), countLongTexts);
        return new PivotLevel(rowDimensionCount, bySeries, isFinest, new QueryIr(finest.datasourceId(), finest.source(),
                projection, finest.filter(), sorts, limit, finest.metric()));
    }
}
