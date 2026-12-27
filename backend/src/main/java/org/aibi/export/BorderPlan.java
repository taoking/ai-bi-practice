package org.aibi.export;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Which borders each cell of the file gets (架构 §2.16.3). Computed in this order:
 * <ol>
 *   <li>Borders set in the input; those of a merged cell go to every cell along its frame, otherwise Excel leaves out
 *       the right and bottom lines.</li>
 *   <li>Where both neighbors set their common edge, both get the thicker line, or the left / upper one when equally
 *       thick. Different lines would show whichever Excel draws last.</li>
 *   <li>The edge above the first repeated header row also goes to the header cells: as the bottom line of the row
 *       above it would be missing from the second page on.</li>
 *   <li>With grid lines, cells with a background get thin lines on edges that still have none.</li>
 * </ol>
 * Only looks at cells with borders or a background, never at the whole grid.
 */
final class BorderPlan {

    /** About the color of Excel's own grid lines. */
    static final TabularBorder GRID_LINE = new TabularBorder(TabularBorder.Line.THIN, "#D4D4D4");

    private static final int TOP = 0;
    private static final int RIGHT = 1;
    private static final int BOTTOM = 2;
    private static final int LEFT = 3;

    /** Enough for a column number, and for the one after the last. */
    private static final int COLUMN_BITS = 15;

    /** Position to its lines, indexed by {@link #TOP} etc. */
    private final Map<Long, TabularBorder[]> lines = new HashMap<>();
    private long[] cellsToAdd = new long[0];

    private BorderPlan() {
    }

    /** @param cells sorted by row and column */
    static BorderPlan of(TabularSheet sheet, List<TabularCell> cells) {
        BorderPlan plan = new BorderPlan();
        MergeSweep merges = new MergeSweep(sheet.merges());
        for (TabularCell cell : cells) {
            if (cell.style().borders() != null) {
                plan.addDeclared(cell, merges);
            }
        }
        plan.settleSharedEdges();
        TabularPage page = sheet.page();
        if (page != null && page.firstHeaderRow() != null) {
            plan.copyEdgeAboveHeader(page.firstHeaderRow(), sheet.columnCount());
        }
        if (page != null && page.gridLines()) {
            plan.addGridLines(cells, new MergeSweep(sheet.merges()));
        }
        plan.findCellsToAdd(cells);
        return plan;
    }

    /** Borders of a cell, {@code null} if it has none. */
    TabularBorders at(long position) {
        TabularBorder[] sides = lines.get(position);
        return sides == null ? null : new TabularBorders(sides[TOP], sides[RIGHT], sides[BOTTOM], sides[LEFT]);
    }

    /** Positions with borders where the input has no cell, ascending. */
    long[] cellsToAdd() {
        return cellsToAdd;
    }

    /** A row and column (1-based) as one number, in the order cells are written. */
    static long position(int row, int column) {
        return ((long) row << COLUMN_BITS) | column;
    }

    static int row(long position) {
        return (int) (position >> COLUMN_BITS);
    }

    static int column(long position) {
        return (int) (position & ((1 << COLUMN_BITS) - 1));
    }

    private void addDeclared(TabularCell cell, MergeSweep merges) {
        TabularBorders borders = cell.style().borders();
        forEachFrameEdge(cell, merges, (position, side) -> {
            TabularBorder border = switch (side) {
                case TOP -> borders.top();
                case RIGHT -> borders.right();
                case BOTTOM -> borders.bottom();
                default -> borders.left();
            };
            if (border != null) {
                set(position, side, border);
            }
        });
    }

    private void settleSharedEdges() {
        lines.forEach((position, sides) -> {
            settle(sides, RIGHT, lines.get(neighbor(position, RIGHT)), LEFT);
            settle(sides, BOTTOM, lines.get(neighbor(position, BOTTOM)), TOP);
        });
    }

    /** @param first the left or upper cell, which wins a tie */
    private static void settle(TabularBorder[] first, int firstSide, TabularBorder[] second, int secondSide) {
        if (second == null || first[firstSide] == null || second[secondSide] == null) {
            return;
        }
        if (second[secondSide].line().compareTo(first[firstSide].line()) > 0) {
            first[firstSide] = second[secondSide];
        } else {
            second[secondSide] = first[firstSide];
        }
    }

    private void copyEdgeAboveHeader(int headerRow, int columnCount) {
        for (int column = 1; column <= columnCount; column++) {
            TabularBorder above = get(position(headerRow - 1, column), BOTTOM);
            if (above != null) {
                set(position(headerRow, column), TOP, above);
            }
        }
    }

    private void addGridLines(List<TabularCell> cells, MergeSweep merges) {
        for (TabularCell cell : cells) {
            if (cell.style().backgroundColor() == null) {
                continue;
            }
            forEachFrameEdge(cell, merges, (position, side) -> {
                TabularBorder across = get(neighbor(position, side), opposite(side));
                if (get(position, side) == null && (across == null || across.equals(GRID_LINE))) {
                    set(position, side, GRID_LINE);
                }
            });
        }
    }

    private void findCellsToAdd(List<TabularCell> cells) {
        if (lines.isEmpty()) {
            return;
        }
        long[] positions = lines.keySet().stream().mapToLong(Long::longValue).sorted().toArray();
        int kept = 0;
        int next = 0;
        for (long position : positions) {
            while (next < cells.size() && position(cells.get(next)) < position) {
                next++;
            }
            if (next == cells.size() || position(cells.get(next)) != position) {
                positions[kept++] = position;
            }
        }
        cellsToAdd = Arrays.copyOf(positions, kept);
    }

    static long position(TabularCell cell) {
        return position(cell.row(), cell.column());
    }

    private TabularBorder get(long position, int side) {
        TabularBorder[] sides = lines.get(position);
        return sides == null ? null : sides[side];
    }

    private void set(long position, int side, TabularBorder border) {
        lines.computeIfAbsent(position, p -> new TabularBorder[4])[side] = border;
    }

    private static long neighbor(long position, int side) {
        return switch (side) {
            case TOP -> position - (1L << COLUMN_BITS);
            case RIGHT -> position + 1;
            case BOTTOM -> position + (1L << COLUMN_BITS);
            default -> position - 1;
        };
    }

    private static int opposite(int side) {
        return (side + 2) % 4;
    }

    @FunctionalInterface
    private interface EdgeVisitor {
        void visit(long position, int side);
    }

    /** The four edges of a cell, or all of them around its merged region; none for a cell hidden under another. */
    private static void forEachFrameEdge(TabularCell cell, MergeSweep merges, EdgeVisitor visitor) {
        TabularMerge merge = merges.at(cell.row(), cell.column());
        if (merge != null && (merge.firstRow() != cell.row() || merge.firstColumn() != cell.column())) {
            return;
        }
        int lastRow = merge == null ? cell.row() : merge.lastRow();
        int lastColumn = merge == null ? cell.column() : merge.lastColumn();
        for (int column = cell.column(); column <= lastColumn; column++) {
            visitor.visit(position(cell.row(), column), TOP);
            visitor.visit(position(lastRow, column), BOTTOM);
        }
        for (int row = cell.row(); row <= lastRow; row++) {
            visitor.visit(position(row, cell.column()), LEFT);
            visitor.visit(position(row, lastColumn), RIGHT);
        }
    }
}
