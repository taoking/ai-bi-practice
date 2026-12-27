package org.aibi.report.template;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.aibi.common.type.DataType;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.report.template.ReportTemplate.Bound;
import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.ReportTemplate.Group;
import org.aibi.report.template.ReportTemplate.Source;

/**
 * A {@code GROUP} cell that repeats cells of other sources (CR-008 §5.4, 架构 §2.15.10). A link that no cell needs makes none.
 *
 * @param cell   the {@code GROUP} cell
 * @param owner  the source of the cell, which says what groups there are
 * @param linked the other sources with a bound cell under it, one or more, in the order of the template
 */
public record LinkedGroup(Cell cell, Source owner, List<Source> linked) {

    /** By the position of the cell. Every source is taken to have the links it needs, which step 6 checks. */
    public static List<LinkedGroup> of(ReportTemplate template, Parents parents) {
        Map<String, Source> sources = new HashMap<>(template.sources().size() * 2);
        template.sources().forEach(source -> sources.put(source.id(), source));
        Map<String, Set<String>> linkedByGroup = new HashMap<>();
        for (Cell cell : template.cells()) {
            if (cell.content() instanceof Bound bound) {
                for (Cell group : foreignGroups(cell, bound, parents)) {
                    linkedByGroup.computeIfAbsent(group.id(), ignored -> new HashSet<>()).add(bound.sourceId());
                }
            }
        }
        return Parents.orderedCells(template).stream().filter(cell -> linkedByGroup.containsKey(cell.id()))
                .map(cell -> new LinkedGroup(cell, sources.get(((Group) cell.content()).sourceId()),
                        template.sources().stream()
                                .filter(source -> linkedByGroup.get(cell.id()).contains(source.id())).toList()))
                .toList();
    }

    /** The {@code GROUP} anchors of a bound cell that are of another source, in their order. */
    static List<Cell> foreignGroups(Cell cell, Bound bound, Parents parents) {
        return parents.anchors(cell.id()).stream().filter(anchor -> anchor.content() instanceof Group group
                && !group.sourceId().equals(bound.sourceId())).toList();
    }

    public Group group() {
        return (Group) cell.content();
    }

    /** Whether the values are texts. */
    public boolean isText(Map<Long, DatasetLookup.Dataset> datasets) {
        return datasets.get(owner.datasetId()).fields().stream()
                .anyMatch(field -> field.id() == group().fieldId() && field.dataType() == DataType.STRING);
    }

    /** Those of {@link #linked()} in the datasource of the owner: the database matches their groups if they are texts. */
    public List<Source> linkedInSameDatasource(Map<Long, DatasetLookup.Dataset> datasets) {
        long datasource = datasets.get(owner.datasetId()).datasourceId();
        return linked.stream().filter(source -> datasets.get(source.datasetId()).datasourceId() == datasource).toList();
    }

    /** How many queries match texts, one for each group; not in the queries of the sources. */
    public static int alignmentQueries(List<LinkedGroup> groups, Map<Long, DatasetLookup.Dataset> datasets) {
        return (int) groups.stream()
                .filter(group -> group.isText(datasets) && !group.linkedInSameDatasource(datasets).isEmpty()).count();
    }
}
