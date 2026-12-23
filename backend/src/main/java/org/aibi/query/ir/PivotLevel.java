package org.aibi.query.ir;

import java.util.Objects;

/**
 * One query of a pivot table (架构 §2.6.5): grouped by the first {@code rowDimensionCount} row dimensions and, if
 * {@code bySeries}, by all column dimensions. {@link PivotLevels} makes them.
 *
 * @param rowDimensionCount as in {@code PivotTotals.rowDimensionCount} of openapi.yaml
 * @param bySeries          as in {@code PivotTotals.bySeries}
 * @param finest            whether this is the level of the cells ({@code QueryResult.rows}), not a total
 * @param ir                what to run; its projection is a {@link Projection.Ranked}
 */
public record PivotLevel(int rowDimensionCount, boolean bySeries, boolean finest, QueryIr ir) {

    public PivotLevel {
        Objects.requireNonNull(ir, "ir");
        if (!(ir.projection() instanceof Projection.Ranked)) {
            throw new IllegalArgumentException("a pivot level needs a ranked projection");
        }
    }

    /**
     * The outputs: the row dimensions, the column dimensions (if {@link #bySeries}), the measures, then the rank of each
     * of those dimensions and, on some databases, how many too long texts they have.
     */
    public Projection.Ranked projection() {
        return (Projection.Ranked) ir.projection();
    }

    /** This is the level that lists the columns: it always runs first and has its own row limit. */
    public boolean isColumnTotals() {
        return rowDimensionCount == 0 && bySeries;
    }
}
