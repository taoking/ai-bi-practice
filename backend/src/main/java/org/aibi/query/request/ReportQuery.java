package org.aibi.query.request;

import java.util.List;
import java.util.Objects;

import org.aibi.query.result.Aggregation;
import org.aibi.query.result.ReportRows;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.spec.FilterOperator;
import org.aibi.query.spec.SortDirection;

import tools.jackson.databind.JsonNode;

/**
 * Everything a report needs from one source (架构 §2.6.7): plain data without cells or layout. The {@code report} module
 * turns a template into it; a {@code key} is a cell ID, which this module only hands back.
 *
 * @param filters       ANDed, and applied to every level; checked with {@code QueryService.checkFilters}
 * @param groups        the grouping fields that {@code groupKeys} refer to
 * @param levels        one query each
 * @param genericErrors database and SQL check errors read as for a VIEWER, whatever the role
 */
public record ReportQuery(QueryEntry entry, long datasetId, List<Filter> filters, List<Group> groups,
        List<Level> levels, boolean genericErrors) {

    public ReportQuery {
        Objects.requireNonNull(entry, "entry");
        if (entry != QueryEntry.REPORT_PREVIEW && entry != QueryEntry.REPORT_DATA
                && entry != QueryEntry.REPORT_EXPORT) {
            throw new IllegalArgumentException("ReportQuery does not support entry " + entry);
        }
        filters = List.copyOf(filters);
        groups = List.copyOf(groups);
        levels = List.copyOf(levels);
    }

    /**
     * A condition on the rows of the source.
     *
     * @param values as in the template, not checked yet
     * @param path   where the condition is in the template, such as {@code sources[0].filters[1]}
     */
    public record Filter(long fieldId, FilterOperator operator, List<JsonNode> values, String path) {

        public Filter {
            Objects.requireNonNull(operator, "operator");
            Objects.requireNonNull(path, "path");
            values = List.copyOf(values);
        }

        /** Leaves the values out: they must not reach logs or exception messages (PRD §2.9). */
        @Override
        public String toString() {
            return "Filter[fieldId=" + fieldId + ", operator=" + operator + ", values=" + values.size() + ", path="
                    + path + "]";
        }
    }

    /**
     * A grouping field.
     *
     * @param grain     {@code null} for none
     * @param direction also the order of the numbers of its groups; nulls are last either way
     */
    public record Group(String key, long fieldId, TimeGrain grain, SortDirection direction) {

        public Group {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(direction, "direction");
        }
    }

    /** What one query reads, for every combination of the groups it names. */
    public sealed interface Level {

        /** Keys of {@link ReportQuery#groups()}, outermost first; may be empty. */
        List<String> groupKeys();
    }

    /**
     * Totals per combination.
     *
     * @param measures may be empty: only the combinations
     */
    public record Aggregates(List<String> groupKeys, List<Measure> measures) implements Level {

        public Aggregates {
            groupKeys = List.copyOf(groupKeys);
            measures = List.copyOf(measures);
        }
    }

    /** The rows of the source themselves. */
    public record Detail(List<String> groupKeys, List<Column> columns, List<Sort> sorts) implements Level {

        public Detail {
            groupKeys = List.copyOf(groupKeys);
            columns = List.copyOf(columns);
            sorts = List.copyOf(sorts);
        }
    }

    /**
     * The only value a field has per combination.
     *
     * @param markNotUnique what to do about a combination with more than one value: {@code false} fails with 422
     *                      {@code VALUE_NOT_UNIQUE}; {@code true} returns it {@link ReportRows.Row#notUnique() marked}, for
     *                      a level that names a group of another source, since the report may not show it
     */
    public record UniqueValue(List<String> groupKeys, String key, long fieldId, boolean markNotUnique) implements Level {

        public UniqueValue {
            groupKeys = List.copyOf(groupKeys);
            Objects.requireNonNull(key, "key");
        }

        public UniqueValue(List<String> groupKeys, String key, long fieldId) {
            this(groupKeys, key, fieldId, false);
        }
    }

    public record Measure(String key, long fieldId, Aggregation aggregation) {

        public Measure {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(aggregation, "aggregation");
        }
    }

    public record Column(String key, long fieldId) {

        public Column {
            Objects.requireNonNull(key, "key");
        }
    }

    public record Sort(long fieldId, SortDirection direction) {

        public Sort {
            Objects.requireNonNull(direction, "direction");
        }
    }
}
