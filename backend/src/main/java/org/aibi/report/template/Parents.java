package org.aibi.report.template;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.ReportTemplate.Detail;
import org.aibi.report.template.ReportTemplate.Parent;
import org.aibi.report.template.ReportTemplate.Text;
import org.aibi.report.template.ReportTemplate.Value;

/**
 * Resolved left and up parents, anchors and blocks of a template (openapi {@code ReportTemplate}, CR-008 §3.4, 架构
 * §2.15.1). A manually merged cell counts as its top left corner when looking for a parent, with all it covers in a block.
 *
 * <p>Default left parent ({@code AUTO} or absent); the up parent is the same with rows and columns swapped:
 * <ol>
 *   <li>None for a cell expanding {@code RIGHT}. (No up parent for a cell expanding {@code DOWN} or a {@code VALUE} below
 *       a {@code DETAIL}.)</li>
 *   <li>Nearest cell expanding {@code DOWN} to the left on the same row.</li>
 *   <li>If none and the cell is {@code TEXT}: the resolved left parent of the nearest bound cell or formula to the
 *       right on the same row, unless that parent sits to the right of the text cell.</li>
 *   <li>Otherwise none ({@code null}).</li>
 * </ol>
 */
public final class Parents {

    static final Comparator<Cell> BY_POSITION = Comparator.comparingInt(Cell::row).thenComparingInt(Cell::column);

    /**
     * The template rows (columns) occupied by a cell expanding {@code DOWN} ({@code RIGHT}) and every cell under it.
     *
     * @param last inclusive
     */
    public record Block(Cell expander, int first, int last) {

        public boolean overlaps(int from, int to) {
            return from <= last && to >= first;
        }

        public boolean contains(int from, int to) {
            return from >= first && to <= last;
        }

        public boolean isWithin(int from, int to) {
            return first >= from && last <= to;
        }

        private boolean sameLines(Block other) {
            return first == other.first && last == other.last;
        }
    }

    /** What is known along one axis; the maps by cell ID. */
    private record Lines(Map<String, Cell> direct, Map<String, List<Cell>> anchors, Map<String, Block> blockByExpander,
            List<Block> blocks) {
    }

    private final Map<Axis, Lines> byAxis;
    private final Map<String, List<Cell>> anchors;

    private Parents(Map<Axis, Lines> byAxis, Map<String, List<Cell>> anchors) {
        this.byAxis = byAxis;
        this.anchors = anchors;
    }

    /**
     * Resolves parents, anchors and blocks for a template that has passed step 5 (no invalid expand direction, no parent
     * that does not expand that way, no parent cycle).
     */
    public static Parents resolve(ReportTemplate template) {
        List<Cell> ordered = orderedCells(template);
        return build(ordered, resolveDirect(ordered, indexById(ordered)));
    }

    /** Direct left parent of {@code cellId}, or {@code null} when none. */
    public Cell leftParent(String cellId) {
        return parent(Axis.ROWS, cellId);
    }

    /** Direct up parent of {@code cellId}, or {@code null} when none. */
    public Cell upParent(String cellId) {
        return parent(Axis.COLUMNS, cellId);
    }

    /** Direct parent of {@code cellId} along {@code axis}, or {@code null} when none. */
    public Cell parent(Axis axis, String cellId) {
        return byAxis.get(axis).direct().get(cellId);
    }

    /**
     * All anchors of {@code cellId}: along the left parents from outermost to innermost, then along the up parents; the
     * cell itself when it expands.
     */
    public List<Cell> anchors(String cellId) {
        return anchors.getOrDefault(cellId, List.of());
    }

    /** The anchors of {@code cellId} along one axis, from outermost to innermost. */
    public List<Cell> anchors(Axis axis, String cellId) {
        return byAxis.get(axis).anchors().getOrDefault(cellId, List.of());
    }

    /** The block of a cell expanding along {@code axis}, or {@code null} when it does not. */
    public Block block(Axis axis, String cellId) {
        return byAxis.get(axis).blockByExpander().get(cellId);
    }

    /** All blocks along {@code axis} in template order (by the expander's row, then column). */
    public List<Block> blocks(Axis axis) {
        return byAxis.get(axis).blocks();
    }

    /**
     * Whether a copy of one cell may get the same result row (column) as a copy of the other, before any merging (openapi
     * {@code CELLS_OVERLAP}). Without their common outer anchors, look at the first anchor left of each:
     * <ul>
     *   <li>none has one: when their template rows intersect;</li>
     *   <li>both have one, two blocks side by side: when the blocks take the same rows;</li>
     *   <li>only one has: when the rows of the other cell intersect with the block.</li>
     * </ul>
     */
    public boolean mayShareLine(Axis axis, Cell one, Cell other) {
        List<Cell> anchorsOfOne = anchors(axis, one.id());
        List<Cell> anchorsOfOther = anchors(axis, other.id());
        int common = 0;
        while (common < anchorsOfOne.size() && common < anchorsOfOther.size()
                && anchorsOfOne.get(common).id().equals(anchorsOfOther.get(common).id())) {
            common++;
        }
        Block blockOfOne = common < anchorsOfOne.size() ? block(axis, anchorsOfOne.get(common).id()) : null;
        Block blockOfOther = common < anchorsOfOther.size() ? block(axis, anchorsOfOther.get(common).id()) : null;
        if (blockOfOne != null && blockOfOther != null) {
            return blockOfOne.sameLines(blockOfOther);
        }
        if (blockOfOne != null) {
            return blockOfOne.overlaps(axis.first(other), axis.last(other));
        }
        if (blockOfOther != null) {
            return blockOfOther.overlaps(axis.first(one), axis.last(one));
        }
        return axis.first(one) <= axis.last(other) && axis.first(other) <= axis.last(one);
    }

    // ---- package-private building blocks shared with TemplateValidator ------------------------------

    static List<Cell> orderedCells(ReportTemplate template) {
        return template.cells().stream().sorted(BY_POSITION).toList();
    }

    static Map<String, Cell> indexById(List<Cell> cells) {
        Map<String, Cell> byId = new HashMap<>(cells.size() * 2);
        for (Cell cell : cells) {
            byId.put(cell.id(), cell);
        }
        return byId;
    }

    /**
     * Resolves direct parents for all cells, including before step 5 finishes: manual {@code CELL} references are returned
     * verbatim so step 5 can report {@code CROSS_PARENT}, {@code PARENT_DIRECTION} or {@code PARENT_CYCLE}.
     */
    static Map<Axis, Map<String, Cell>> resolveDirect(List<Cell> ordered, Map<String, Cell> byId) {
        Map<Axis, Map<String, Cell>> direct = new EnumMap<>(Axis.class);
        Map<String, Cell> left = resolveDirect(Axis.ROWS, ordered, byId, Set.of());
        direct.put(Axis.ROWS, left);
        Set<String> valuesUnderDetail = new HashSet<>();
        for (Cell cell : ordered) {
            if (cell.content() instanceof Value && firstDetailAncestor(cell, left) != null) {
                valuesUnderDetail.add(cell.id());
            }
        }
        direct.put(Axis.COLUMNS, resolveDirect(Axis.COLUMNS, ordered, byId, valuesUnderDetail));
        return direct;
    }

    /** @param withoutDefault cells whose {@code AUTO} parent is none, besides those expanding along the other axis */
    private static Map<String, Cell> resolveDirect(Axis axis, List<Cell> ordered, Map<String, Cell> byId,
            Set<String> withoutDefault) {
        // The cells of one row (column), in the order of their columns (rows).
        Map<Integer, List<Cell>> byLine = new HashMap<>();
        for (Cell cell : ordered) {
            byLine.computeIfAbsent(axis.first(cell), ignored -> new ArrayList<>()).add(cell);
        }
        // Pass 1: every cell but for the second rule for texts.
        Map<String, Cell> resolved = new LinkedHashMap<>(ordered.size() * 2);
        for (Cell cell : ordered) {
            Parent parent = axis.declaredParent(cell);
            if (parent != null && parent.mode() == Parent.Mode.CELL) {
                resolved.put(cell.id(), byId.get(parent.cellId()));
            } else if (parent != null && parent.mode() == Parent.Mode.NONE
                    || cell.expand() == axis.other().expand() || withoutDefault.contains(cell.id())) {
                resolved.put(cell.id(), null);
            } else {
                resolved.put(cell.id(), nearestExpanderBefore(axis, cell, byLine.get(axis.first(cell))));
            }
        }
        // Pass 2: texts that found nothing before them follow the nearest bound cell or formula after them.
        for (Cell cell : ordered) {
            Parent parent = axis.declaredParent(cell);
            boolean auto = parent == null || parent.mode() == Parent.Mode.AUTO;
            if (!auto || !(cell.content() instanceof Text) || resolved.get(cell.id()) != null) {
                continue;
            }
            Cell after = nearestValueAfter(axis, cell, byLine.get(axis.first(cell)));
            Cell candidate = after == null ? null : resolved.get(after.id());
            if (candidate != null && axis.expands(candidate)
                    && axis.other().first(candidate) <= axis.other().first(cell)) {
                resolved.put(cell.id(), candidate);
            }
        }
        return resolved;
    }

    /** The first {@code DETAIL} above {@code start} along its left parents, itself not counted; {@code null} when none. */
    static Cell firstDetailAncestor(Cell start, Map<String, Cell> directLeftParents) {
        Set<String> visited = new HashSet<>();
        visited.add(start.id());
        Cell cursor = directLeftParents.get(start.id());
        while (cursor != null && Axis.ROWS.expands(cursor) && visited.add(cursor.id())) {
            if (cursor.content() instanceof Detail) {
                return cursor;
            }
            cursor = directLeftParents.get(cursor.id());
        }
        return null;
    }

    /** Assumes step 5 passed: every parent expands along its axis and there are no cycles. */
    static Parents build(List<Cell> ordered, Map<Axis, Map<String, Cell>> direct) {
        Map<Axis, Lines> byAxis = new EnumMap<>(Axis.class);
        for (Axis axis : Axis.values()) {
            byAxis.put(axis, buildLines(axis, ordered, direct.get(axis)));
        }
        Map<String, List<Cell>> anchors = new HashMap<>(ordered.size() * 2);
        for (Cell cell : ordered) {
            List<Cell> all = new ArrayList<>(byAxis.get(Axis.ROWS).anchors().get(cell.id()));
            all.addAll(byAxis.get(Axis.COLUMNS).anchors().get(cell.id()));
            anchors.put(cell.id(), List.copyOf(all));
        }
        return new Parents(byAxis, Map.copyOf(anchors));
    }

    private static Lines buildLines(Axis axis, List<Cell> ordered, Map<String, Cell> direct) {
        Map<String, List<Cell>> anchors = new HashMap<>(ordered.size() * 2);
        Map<String, int[]> spans = new HashMap<>();
        for (Cell cell : ordered) {
            List<Cell> chain = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            seen.add(cell.id());
            if (axis.expands(cell)) {
                chain.add(cell);
            }
            for (Cell p = direct.get(cell.id()); p != null; p = direct.get(p.id())) {
                if (!seen.add(p.id())) {
                    throw new IllegalArgumentException("Parent cycle involving cell " + p.id());
                }
                chain.add(p);
            }
            anchors.put(cell.id(), List.copyOf(chain.reversed()));
            for (Cell anchor : chain) {
                int[] span = spans.computeIfAbsent(anchor.id(),
                        ignored -> new int[] {Integer.MAX_VALUE, Integer.MIN_VALUE});
                span[0] = Math.min(span[0], axis.first(cell));
                span[1] = Math.max(span[1], axis.last(cell));
            }
        }

        Map<String, Block> blockByExpander = new HashMap<>();
        List<Block> blocks = new ArrayList<>();
        for (Cell cell : ordered) {
            if (axis.expands(cell)) {
                int[] span = spans.get(cell.id());
                Block block = new Block(cell, span[0], span[1]);
                blockByExpander.put(cell.id(), block);
                blocks.add(block);
            }
        }
        return new Lines(direct, Map.copyOf(anchors), Map.copyOf(blockByExpander), List.copyOf(blocks));
    }

    private static Cell nearestExpanderBefore(Axis axis, Cell target, List<Cell> line) {
        Cell nearest = null;
        for (Cell candidate : line) {
            if (axis.other().first(candidate) >= axis.other().first(target)) {
                break;
            }
            if (axis.expands(candidate)) {
                nearest = candidate;
            }
        }
        return nearest;
    }

    /** The nearest cell after {@code target} that is no text. */
    private static Cell nearestValueAfter(Axis axis, Cell target, List<Cell> line) {
        for (Cell candidate : line) {
            if (axis.other().first(candidate) > axis.other().first(target) && !(candidate.content() instanceof Text)) {
                return candidate;
            }
        }
        return null;
    }
}
