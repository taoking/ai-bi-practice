package org.aibi.report.template;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * What a template uses (架构 §2.15.3). The only place that computes it: grants, reference protection, the audit log and
 * the lists all go by these sets. A new way to use a dataset or a field is added here and nowhere else.
 */
public final class TemplateUsage {

    /** A field and the dataset of the source it is used with. */
    public record FieldRef(long datasetId, long fieldId) {
    }

    private TemplateUsage() {
    }

    /** The dataset of every source, also of one no cell uses; ascending. */
    public static SortedSet<Long> datasetIds(ReportTemplate template) {
        return template.sources().stream().map(ReportTemplate.Source::datasetId)
                .collect(Collectors.toCollection(TreeSet::new));
    }

    /** Every {@code fieldId} in the template: of cells, sort keys and filters. */
    public static Set<FieldRef> fields(ReportTemplate template) {
        Map<String, ReportTemplate.Source> sources = template.sources().stream()
                .collect(Collectors.toMap(ReportTemplate.Source::id, Function.identity()));
        Set<FieldRef> fields = new LinkedHashSet<>();
        for (ReportTemplate.Source source : template.sources()) {
            source.filters().forEach(filter -> fields.add(new FieldRef(source.datasetId(), filter.fieldId())));
        }
        for (ReportTemplate.Cell cell : template.cells()) {
            if (cell.content() instanceof ReportTemplate.Bound bound) {
                long datasetId = sources.get(bound.sourceId()).datasetId();
                fields.add(new FieldRef(datasetId, bound.fieldId()));
                if (bound instanceof ReportTemplate.Detail detail) {
                    detail.sorts().forEach(sort -> fields.add(new FieldRef(datasetId, sort.fieldId())));
                }
            }
        }
        return fields;
    }
}
