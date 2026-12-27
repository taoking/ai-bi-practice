package org.aibi.report.template;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.ReportTemplate.Source;
import org.aibi.report.template.ReportTemplate.SourceLink;

/**
 * Where the cells and links of a template were before {@link TemplateNormalizer} sorted them: the {@code path} of a problem
 * is that of the template as sent.
 *
 * @param cells cell ID → index in {@code cells}
 * @param links source ID → cell ID → index in the {@code links} of the source
 */
public record SentPositions(Map<String, Integer> cells, Map<String, Map<String, Integer>> links) {

    public SentPositions {
        cells = Map.copyOf(cells);
        links = Map.copyOf(links);
    }

    /** @param template from {@link TemplateParser#parse}, or one whose order is that of the paths */
    public static SentPositions of(ReportTemplate template) {
        Map<String, Integer> cells = new HashMap<>(template.cells().size() * 2);
        for (Cell cell : template.cells()) {
            cells.put(cell.id(), cells.size());
        }
        Map<String, Map<String, Integer>> links = new HashMap<>(template.sources().size() * 2);
        for (Source source : template.sources()) {
            List<SourceLink> ofSource = source.links();
            Map<String, Integer> positions = new HashMap<>(ofSource.size() * 2);
            for (SourceLink link : ofSource) {
                positions.put(link.cellId(), positions.size());
            }
            links.put(source.id(), Map.copyOf(positions));
        }
        return new SentPositions(cells, links);
    }

    int link(Source source, SourceLink link) {
        return links.get(source.id()).get(link.cellId());
    }
}
