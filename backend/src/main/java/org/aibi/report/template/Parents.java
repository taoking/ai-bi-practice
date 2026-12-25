package org.aibi.report.template;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.aibi.report.template.ReportTemplate.Bound;
import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.ReportTemplate.Content;
import org.aibi.report.template.ReportTemplate.Detail;
import org.aibi.report.template.ReportTemplate.Expand;
import org.aibi.report.template.ReportTemplate.Group;
import org.aibi.report.template.ReportTemplate.Parent;
import org.aibi.report.template.ReportTemplate.Text;

/**
 * Resolved left parents, anchors and blocks of a template (openapi {@code ReportTemplate}, CR-008 §3.4, 架构 §2.15.1).
 *
 * <p>Default left parent ({@code AUTO} or absent):
 * <ol>
 *   <li>Nearest cell expanding {@code DOWN} to the left on the same row.</li>
 *   <li>If none and the cell is {@code TEXT}: the resolved left parent of the nearest bound cell to the right on the
 *       same row, unless that parent sits to the right of the text cell ({@code parent.column > text.column}).</li>
 *   <li>Otherwise none ({@code null}).</li>
 * </ol>
 */
public final class Parents {

    static final Comparator<Cell> BY_POSITION = Comparator.comparingInt(Cell::row).thenComparingInt(Cell::column);

    /** The template rows occupied by an expanding cell and every cell under it, inclusive. */
    public record Block(Cell expander, int startRow, int endRow) {

        public boolean contains(int row) {
            return row >= startRow && row <= endRow;
        }
    }

    private final Map<String, Cell> leftParents;
    private final Map<String, List<Cell>> anchors;
    private final Map<String, Block> blocksByExpander;
    private final List<Block> blocks;

    private Parents(Map<String, Cell> leftParents, Map<String, List<Cell>> anchors,
            Map<String, Block> blocksByExpander, List<Block> blocks) {
        this.leftParents = leftParents;
        this.anchors = anchors;
        this.blocksByExpander = blocksByExpander;
        this.blocks = blocks;
    }

    /**
     * Resolves left parents, anchors and blocks for a template that has passed step 5 (no invalid expand direction, no
     * non-expanding left parent, no parent cycle).
     */
    public static Parents resolve(ReportTemplate template) {
        List<Cell> ordered = orderedCells(template);
        Map<String, Cell> byId = indexById(ordered);
        Map<String, Cell> direct = resolveDirectLeftParents(ordered, byId);
        return build(ordered, direct);
    }

    /** Direct left parent of {@code cellId}, or {@code null} when none. */
    public Cell leftParent(String cellId) {
        return leftParents.get(cellId);
    }

    /** Anchors of {@code cellId} from outermost to innermost; includes the cell itself when it expands. */
    public List<Cell> anchors(String cellId) {
        return anchors.getOrDefault(cellId, List.of());
    }

    /** The block of an expanding cell, or {@code null} when {@code cellId} does not expand. */
    public Block block(String cellId) {
        return blocksByExpander.get(cellId);
    }

    /** All blocks in template order (by the expander's row, then column). */
    public List<Block> blocks() {
        return blocks;
    }

    /** Resolved direct left parent IDs by cell ID ({@code null} when none), in template order. */
    public Map<String, String> leftParentIds() {
        Map<String, String> result = new LinkedHashMap<>(leftParents.size() * 2);
        leftParents.forEach((id, parent) -> result.put(id, parent == null ? null : parent.id()));
        return result;
    }

    // ---- package-private building blocks shared with TemplateValidator ------------------------------

    static boolean canExpand(Content content) {
        return content instanceof Group || content instanceof Detail;
    }

    static boolean isValidDownExpander(Cell cell) {
        return cell.expand() == Expand.DOWN && canExpand(cell.content());
    }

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
     * Resolves direct left parents for all cells, including before step 5 finishes.
     *
     * <p>Manual {@code CELL} references are returned verbatim so step 5 can report {@code PARENT_DIRECTION} or
     * {@code PARENT_CYCLE}. Text cells following a bound cell to their right only adopt a valid downward expander that
     * is not to the right of the text cell.
     */
    static Map<String, Cell> resolveDirectLeftParents(List<Cell> ordered, Map<String, Cell> byId) {
        Map<Integer, List<Cell>> byRow = new HashMap<>();
        for (Cell cell : ordered) {
            byRow.computeIfAbsent(cell.row(), ignored -> new ArrayList<>()).add(cell);
        }
        // Pass 1: bound cells (and manual parents on any cell).
        Map<String, Cell> resolved = new LinkedHashMap<>(ordered.size() * 2);
        for (Cell cell : ordered) {
            Parent parent = cell.leftParent();
            if (parent != null && parent.mode() == Parent.Mode.NONE) {
                resolved.put(cell.id(), null);
            } else if (parent != null && parent.mode() == Parent.Mode.CELL) {
                resolved.put(cell.id(), byId.get(parent.cellId()));
            } else {
                // AUTO (or omitted): nearest valid downward expander to the left on the same row.
                resolved.put(cell.id(), nearestLeftDownExpander(cell, byRow.get(cell.row())));
            }
        }
        // Pass 2: AUTO text cells that found nothing to their left follow the nearest bound cell to their right.
        for (Cell cell : ordered) {
            if (!(cell.content() instanceof Text)) {
                continue;
            }
            Parent parent = cell.leftParent();
            boolean auto = parent == null || parent.mode() == Parent.Mode.AUTO;
            if (!auto || resolved.get(cell.id()) != null) {
                continue;
            }
            Cell rightBound = nearestRightBound(cell, byRow.get(cell.row()));
            if (rightBound != null) {
                Cell candidate = resolved.get(rightBound.id());
                if (candidate != null && isValidDownExpander(candidate) && candidate.column() <= cell.column()) {
                    resolved.put(cell.id(), candidate);
                }
            }
        }
        return resolved;
    }

    /** Assumes step 5 passed: every parent is a valid downward expander and there are no cycles. */
    static Parents build(List<Cell> ordered, Map<String, Cell> direct) {
        Map<String, List<Cell>> anchorMap = new HashMap<>(ordered.size() * 2);
        for (Cell cell : ordered) {
            List<Cell> chain = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            seen.add(cell.id());
            if (isValidDownExpander(cell)) {
                chain.add(cell);
            }
            for (Cell p = direct.get(cell.id()); p != null; p = direct.get(p.id())) {
                if (!seen.add(p.id())) {
                    throw new IllegalArgumentException("Parent cycle involving cell " + p.id());
                }
                chain.add(p);
            }
            anchorMap.put(cell.id(), List.copyOf(chain.reversed()));
        }

        Map<String, int[]> spans = new HashMap<>();
        for (Cell cell : ordered) {
            for (Cell anchor : anchorMap.get(cell.id())) {
                int[] span = spans.get(anchor.id());
                if (span == null) {
                    spans.put(anchor.id(), new int[] {cell.row(), cell.row()});
                } else {
                    if (cell.row() < span[0]) {
                        span[0] = cell.row();
                    }
                    if (cell.row() > span[1]) {
                        span[1] = cell.row();
                    }
                }
            }
        }

        Map<String, Block> blocksByExpander = new LinkedHashMap<>();
        List<Block> blocks = new ArrayList<>();
        for (Cell cell : ordered) {
            if (isValidDownExpander(cell)) {
                int[] span = spans.get(cell.id());
                Block block = new Block(cell, span[0], span[1]);
                blocksByExpander.put(cell.id(), block);
                blocks.add(block);
            }
        }
        return new Parents(direct, Map.copyOf(anchorMap), Map.copyOf(blocksByExpander), List.copyOf(blocks));
    }

    private static Cell nearestLeftDownExpander(Cell target, List<Cell> rowCells) {
        Cell nearest = null;
        for (Cell candidate : rowCells) {
            if (candidate.column() >= target.column()) {
                break;
            }
            if (isValidDownExpander(candidate)) {
                nearest = candidate;
            }
        }
        return nearest;
    }

    private static Cell nearestRightBound(Cell target, List<Cell> rowCells) {
        for (Cell candidate : rowCells) {
            if (candidate.column() > target.column() && candidate.content() instanceof Bound) {
                return candidate;
            }
        }
        return null;
    }
}
