package org.aibi.report.render;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import org.aibi.common.error.ApiException;
import org.aibi.report.template.Axis;
import org.aibi.report.template.Parents;
import org.aibi.report.template.Parents.Block;
import org.aibi.report.template.ReportTemplate;
import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.ReportTemplate.Detail;

/**
 * Where the cells of a template go along one {@link Axis} (架构 §2.15.5). Rows and columns do not depend on each other;
 * {@link ReportLayout} combines them. "Line" is a row or a column, of the template or of the result.
 *
 * <p>The template is a tree of scopes: the whole of it, and the block of each expanding cell. A scope is laid out once
 * for every copy of its expander: a line in none of its blocks takes one result line, the blocks taking the same lines (a
 * <em>segment</em>) start together, each with its copies one after the other. A cell of the scope in the lines of a
 * segment is one of:
 * <ul>
 *   <li><em>stretched</em> over the segment, the automatic merging;</li>
 *   <li>merged by the user, with the whole segment in it: it goes from the first to the last of its lines;</li>
 *   <li>otherwise <em>routed</em> into the first copy of the nearest block, to where its own line(s) are there.</li>
 * </ul>
 */
final class AxisLayout {

    private static final int[] NONE = new int[0];

    private final Axis axis;
    private final Scope root;
    /** By cell ID; a cell without one is in no block of its own scope. */
    private final Map<String, List<Segment>> segmentsByCell = new HashMap<>();
    /** IDs of the cells merged automatically along this axis. */
    private final Set<String> stretched = new HashSet<>();

    private AxisLayout(Axis axis, ReportTemplate template, Parents parents) {
        this.axis = axis;
        this.root = scope(null, 1, axis == Axis.ROWS ? template.rowCount() : template.columnCount(), template.cells(),
                parents);
    }

    /** Both axes: what is merged automatically along one depends on the other. */
    static Map<Axis, AxisLayout> of(ReportTemplate template, Parents parents) {
        AxisLayout rows = new AxisLayout(Axis.ROWS, template, parents);
        AxisLayout columns = new AxisLayout(Axis.COLUMNS, template, parents);
        rows.stretchCells(rows.root, parents);
        columns.stretchCells(columns.root, parents);
        keepDiagonalCellsApart(rows, columns);
        return Map.of(Axis.ROWS, rows, Axis.COLUMNS, columns);
    }

    /**
     * One copy of a cell along the axis.
     *
     * @param start        first result line, from 1
     * @param groupNumbers of the {@code GROUP} anchors along the axis, from outermost to innermost
     * @param detailId     the {@code DETAIL} anchor, {@code null} without one, as is {@code detailRow}
     * @param ordinals     which copy of each anchor along the axis it belongs to, from outermost to innermost, counted from
     *                     0 over the whole report: rows of a detail may be alike in everything else
     */
    record Slot(int start, int size, int[] groupNumbers, String detailId, Object[] detailRow, int[] ordinals) {
    }

    /**
     * @param size          number of result lines
     * @param slots         by cell ID, in result order; a cell without a copy is absent
     * @param templateLines the template line each result line comes from. Of several blocks in a segment the first one
     *                      that reaches the line counts
     */
    record Placement(int size, Map<String, List<Slot>> slots, int[] templateLines) {

        List<Slot> slotsOf(String cellId) {
            return slots.getOrDefault(cellId, List.of());
        }
    }

    /**
     * Number of result lines, without keeping anything.
     *
     * @throws ApiException {@code tooLarge}, as soon as there are more than {@code limit}
     */
    int measure(LayoutData data, int limit, Supplier<ApiException> tooLarge) {
        return new Walk(data, limit, tooLarge, null, null).run();
    }

    /** @param size from {@link #measure} */
    Placement place(LayoutData data, int size) {
        Map<String, List<Slot>> slots = new HashMap<>();
        int[] templateLines = new int[size];
        Supplier<ApiException> impossible = () -> {
            throw new IllegalStateException("More than the " + size + " lines measured along " + axis);
        };
        int placed = new Walk(data, size, impossible, slots, templateLines).run();
        if (placed != size) {
            throw new IllegalStateException("Measured " + size + " lines but placed " + placed + " along " + axis);
        }
        return new Placement(size, slots, templateLines);
    }

    // ---- scopes and segments of the template -------------------------------------------------------

    /** The whole template or the block of an expanding cell. Compared by identity, as is {@link Segment}. */
    private static final class Scope {

        /** {@code null} for the whole template. */
        final Cell expander;
        final int first;
        final int last;
        /** Of this scope itself, not of the blocks in it; with the expander. */
        final List<Cell> cells;
        final List<Segment> segments;

        Scope(Cell expander, int first, int last, List<Cell> cells, List<Segment> segments) {
            this.expander = expander;
            this.first = first;
            this.last = last;
            this.cells = cells;
            this.segments = segments;
        }

        Segment segmentAt(int line) {
            for (Segment segment : segments) {
                if (segment.first == line) {
                    return segment;
                }
            }
            return null;
        }
    }

    /** Blocks of a scope that take the same template lines. */
    private static final class Segment {

        final int first;
        final int last;
        /** By the position of the expander across the axis. */
        final List<Scope> blocks;

        Segment(int first, int last, List<Scope> blocks) {
            this.first = first;
            this.last = last;
            this.blocks = blocks;
        }
    }

    private Scope scope(Cell expander, int first, int last, List<Cell> allCells, Parents parents) {
        String id = expander == null ? null : expander.id();
        List<Cell> cells = allCells.stream().filter(cell -> cell == expander
                || !axis.expands(cell) && isChild(parents.parent(axis, cell.id()), id)).toList();

        Map<Integer, List<Block>> blocksByFirst = new HashMap<>();
        for (Block block : parents.blocks(axis)) {
            if (isChild(parents.parent(axis, block.expander().id()), id)) {
                blocksByFirst.computeIfAbsent(block.first(), ignored -> new ArrayList<>()).add(block);
            }
        }
        List<Segment> segments = new ArrayList<>(blocksByFirst.size());
        for (List<Block> blocks : blocksByFirst.values()) {
            segments.add(new Segment(blocks.getFirst().first(), blocks.getFirst().last(), blocks.stream()
                    .sorted(Comparator.comparingInt((Block block) -> axis.other().first(block.expander())))
                    .map(block -> scope(block.expander(), block.first(), block.last(), allCells, parents)).toList()));
        }
        segments.sort(Comparator.comparingInt(segment -> segment.first));
        for (Cell cell : cells) {
            List<Segment> around = segments.stream()
                    .filter(segment -> axis.first(cell) <= segment.last && axis.last(cell) >= segment.first).toList();
            if (!around.isEmpty()) {
                segmentsByCell.put(cell.id(), around);
            }
        }
        return new Scope(expander, first, last, cells, List.copyOf(segments));
    }

    private static boolean isChild(Cell parent, String scopeId) {
        return parent == null ? scopeId == null : parent.id().equals(scopeId);
    }

    // ---- automatic merging -------------------------------------------------------------------------

    /**
     * A cell is stretched when no other cell of its scope in the segment may get the same line across the axis. Never a
     * cell the user merged, nor a text without an anchor along the axis: it appears once, not for the whole block.
     */
    private void stretchCells(Scope scope, Parents parents) {
        for (Segment segment : scope.segments) {
            List<Cell> cells = scope.cells.stream().filter(cell -> isIn(cell, segment)).toList();
            for (Cell cell : cells) {
                if (!cell.manuallyMerged() && !parents.anchors(axis, cell.id()).isEmpty() && cells.stream()
                        .noneMatch(other -> other != cell && parents.mayShareLine(axis.other(), cell, other))) {
                    stretched.add(cell.id());
                }
            }
            segment.blocks.forEach(block -> stretchCells(block, parents));
        }
    }

    /**
     * Two cells on a diagonal, in different rows and columns but the same segment of both axes: stretched along both,
     * they would cover each other. Neither is stretched then, as no two cells of a result may overlap (openapi
     * {@code ReportResult.cells}).
     */
    private static void keepDiagonalCellsApart(AxisLayout rows, AxisLayout columns) {
        if (rows.stretched.isEmpty() || columns.stretched.isEmpty()) {
            return;
        }
        Set<String> apart = new HashSet<>();
        rows.collectDiagonalCells(rows.root, columns, apart);
        rows.stretched.removeAll(apart);
        columns.stretched.removeAll(apart);
    }

    private void collectDiagonalCells(Scope scope, AxisLayout across, Set<String> diagonal) {
        for (Segment segment : scope.segments) {
            List<Cell> cells = scope.cells.stream().filter(cell -> isIn(cell, segment)).toList();
            for (int i = 0; i < cells.size(); i++) {
                for (int j = i + 1; j < cells.size(); j++) {
                    String one = cells.get(i).id();
                    String other = cells.get(j).id();
                    if ((stretched.contains(one) || stretched.contains(other))
                            && (across.stretched.contains(one) || across.stretched.contains(other))
                            && across.shareSegment(one, other)) {
                        diagonal.add(one);
                        diagonal.add(other);
                    }
                }
            }
            segment.blocks.forEach(block -> collectDiagonalCells(block, across, diagonal));
        }
    }

    private boolean shareSegment(String one, String other) {
        List<Segment> ofOther = segmentsByCell.getOrDefault(other, List.of());
        return segmentsByCell.getOrDefault(one, List.of()).stream().anyMatch(ofOther::contains);
    }

    private boolean isIn(Cell cell, Segment segment) {
        return segmentsByCell.getOrDefault(cell.id(), List.of()).contains(segment);
    }

    // ---- result lines ------------------------------------------------------------------------------

    /** The copy of a scope that its cells take their values from. */
    private record Copy(int[] groupNumbers, String detailId, Object[] detailRow, int[] ordinals) {
    }

    /** A cell of an outer scope on its way into the first copy of a block, with its own copy. */
    private record Routed(Cell cell, Copy copy) {
    }

    private final class Walk {

        private final LayoutData data;
        private final int limit;
        private final Supplier<ApiException> tooLarge;
        /** {@code null} when only measuring, as is {@code templateLines}. */
        private final Map<String, List<Slot>> slots;
        private final int[] templateLines;
        /** By the ID of the expander, how many copies of its block there have been. */
        private final Map<String, Integer> copyCounts = new HashMap<>();

        Walk(LayoutData data, int limit, Supplier<ApiException> tooLarge, Map<String, List<Slot>> slots,
                int[] templateLines) {
            this.data = data;
            this.limit = limit;
            this.tooLarge = tooLarge;
            this.slots = slots;
            this.templateLines = templateLines;
        }

        int run() {
            return walk(root, 1, new Copy(NONE, null, null, NONE), List.of()) - 1;
        }

        /** Lays out one copy of a scope from result line {@code start} on; returns the line after it. */
        private int walk(Scope scope, int start, Copy copy, List<Routed> routedHere) {
            // Result lines where a template line begins and ends. Unused for lines inside a segment.
            int[] begins = new int[scope.last - scope.first + 1];
            int[] ends = new int[begins.length];
            int next = start;
            int line = scope.first;
            while (line <= scope.last) {
                Segment segment = scope.segmentAt(line);
                int last = segment == null ? line : segment.last;
                begins[line - scope.first] = next;
                int after = segment == null ? checked(next + 1) : walk(scope, segment, next, copy, routedHere);
                noteTemplateLines(next, after, line, last);
                next = after;
                ends[last - scope.first] = next - 1;
                line = last + 1;
            }
            if (slots != null) {
                for (Cell cell : scope.cells) {
                    if (!stretched.contains(cell.id()) && !isRouted(cell, scope)) {
                        addByLines(cell, copy, scope, begins, ends);
                    }
                }
                for (Routed routed : routedHere) {
                    if (!isRouted(routed.cell, scope)) {
                        addByLines(routed.cell, routed.copy, scope, begins, ends);
                    }
                }
            }
            return next;
        }

        private void addByLines(Cell cell, Copy copy, Scope scope, int[] begins, int[] ends) {
            int start = begins[axis.first(cell) - scope.first];
            add(cell, start, ends[axis.last(cell) - scope.first] - start + 1, copy);
        }

        private int walk(Scope scope, Segment segment, int start, Copy copy, List<Routed> routedHere) {
            Map<Scope, List<Routed>> routedByBlock = new HashMap<>();
            for (Cell cell : scope.cells) {
                if (!stretched.contains(cell.id()) && isRouted(cell, segment)) {
                    routedByBlock.computeIfAbsent(nearestBlock(segment, cell), ignored -> new ArrayList<>())
                            .add(new Routed(cell, copy));
                }
            }
            for (Routed routed : routedHere) {
                if (isRouted(routed.cell, segment)) {
                    routedByBlock.computeIfAbsent(nearestBlock(segment, routed.cell), ignored -> new ArrayList<>())
                            .add(routed);
                }
            }

            int next = start + 1;
            for (Scope block : segment.blocks) {
                next = Math.max(next, walkCopies(block, start, copy, routedByBlock.getOrDefault(block, List.of())));
            }
            checked(next);
            for (Cell cell : scope.cells) {
                if (slots != null && stretched.contains(cell.id()) && isIn(cell, segment)) {
                    add(cell, start, next - start, copy);
                }
            }
            return next;
        }

        /** All copies of a block, one after the other. Without a value: one empty line, or enough for what is routed. */
        private int walkCopies(Scope block, int start, Copy outer, List<Routed> routed) {
            String id = block.expander.id();
            int next = start;
            if (block.expander.content() instanceof Detail) {
                for (Object[] row : data.detailRows(id, outer.groupNumbers)) {
                    next = walk(block, next, new Copy(outer.groupNumbers, id, row, nextOrdinals(id, outer)),
                            next == start ? routed : List.of());
                }
            } else {
                for (int number : data.groupChildren(id, outer.groupNumbers)) {
                    int[] numbers = Arrays.copyOf(outer.groupNumbers, outer.groupNumbers.length + 1);
                    numbers[numbers.length - 1] = number;
                    next = walk(block, next, new Copy(numbers, null, null, nextOrdinals(id, outer)),
                            next == start ? routed : List.of());
                }
            }
            if (next > start) {
                return next;
            }
            next = start + 1;
            for (Routed r : routed) {
                int first = start + axis.first(r.cell) - block.first;
                int size = axis.last(r.cell) - axis.first(r.cell) + 1;
                add(r.cell, first, size, r.copy);
                next = Math.max(next, first + size);
            }
            return checked(next);
        }

        private int[] nextOrdinals(String expanderId, Copy outer) {
            int[] ordinals = Arrays.copyOf(outer.ordinals, outer.ordinals.length + 1);
            ordinals[outer.ordinals.length] = copyCounts.merge(expanderId, 1, Integer::sum) - 1;
            return ordinals;
        }

        /** @param after the first result line not taken; so the sum never grows far beyond the limit */
        private int checked(int after) {
            if (after - 1 > limit) {
                throw tooLarge.get();
            }
            return after;
        }

        private void add(Cell cell, int start, int size, Copy copy) {
            if (slots != null) {
                slots.computeIfAbsent(cell.id(), ignored -> new ArrayList<>())
                        .add(new Slot(start, size, copy.groupNumbers, copy.detailId, copy.detailRow, copy.ordinals));
            }
        }

        /** What the blocks inside have not noted yet. */
        private void noteTemplateLines(int start, int after, int firstLine, int lastLine) {
            for (int i = start; templateLines != null && i < after; i++) {
                if (templateLines[i - 1] == 0) {
                    templateLines[i - 1] = Math.min(firstLine + i - start, lastLine);
                }
            }
        }
    }

    private boolean isRouted(Cell cell, Scope scope) {
        for (Segment segment : scope.segments) {
            if (isRouted(cell, segment)) {
                return true;
            }
        }
        return false;
    }

    /** For a cell that is not stretched. */
    private boolean isRouted(Cell cell, Segment segment) {
        int first = axis.first(cell);
        int last = axis.last(cell);
        return first >= segment.first && last <= segment.last
                && !(cell.manuallyMerged() && first == segment.first && last == segment.last);
    }

    /**
     * The nearest one before the cell across the axis (left of it for rows), otherwise the nearest one after it. A cell in
     * the lines of a segment never covers an expander of it, that is {@code CELLS_OVERLAP}.
     */
    private Scope nearestBlock(Segment segment, Cell cell) {
        Scope nearest = segment.blocks.getFirst();
        for (Scope block : segment.blocks) {
            if (axis.other().first(block.expander) < axis.other().first(cell)) {
                nearest = block;
            }
        }
        return nearest;
    }
}
