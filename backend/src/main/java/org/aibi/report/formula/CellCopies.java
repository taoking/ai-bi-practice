package org.aibi.report.formula;

import org.aibi.report.template.Axis;

/** The copies of one cell in the result, in result order: one for each of its row copies in each of its column copies. */
public interface CellCopies {

    /** How many there are along the axis. */
    int count(Axis axis);

    /**
     * Which copy of each of its anchors along the axis one of them belongs to, from outermost to innermost, counted from 0
     * over the whole report. For a cell with anchors the last of them is {@code index} itself.
     */
    int[] ordinals(Axis axis, int index);

    /** As fetched, not rounded; {@code null} for empty. Not asked of a formula. */
    Object value(int row, int column);
}
