package org.aibi.query.request;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Everything a report needs from the sources in one datasource (架构 §2.6.7). A group that repeats cells of several
 * sources has the same {@code key} in the {@code groups} of each.
 *
 * <p>What can be told from the request alone is checked here; that the datasets are in one datasource and the fields of
 * an alignment have one type, {@code QueryService} checks. All of it is the caller's mistake, not the user's.
 *
 * @param sources    one or more, all of the same entry, run in this order
 * @param alignments at most one per group key
 */
public record ReportSourcesQuery(List<SourceQuery> sources, List<Alignment> alignments, ReportTimeBudget budget) {

    public ReportSourcesQuery {
        sources = List.copyOf(sources);
        alignments = List.copyOf(alignments);
        Objects.requireNonNull(budget, "budget");
        if (sources.isEmpty()) {
            throw new IllegalArgumentException("no sources");
        }
        Map<String, ReportQuery> queries = new HashMap<>();
        for (SourceQuery source : sources) {
            if (queries.put(source.key(), source.query()) != null) {
                throw new IllegalArgumentException("duplicate source " + source.key());
            }
            if (source.query().entry() != sources.getFirst().query().entry()) {
                throw new IllegalArgumentException("sources of different entries");
            }
        }
        Set<String> aligned = new HashSet<>();
        for (Alignment alignment : alignments) {
            if (!aligned.add(alignment.groupKey())) {
                throw new IllegalArgumentException("duplicate alignment of " + alignment.groupKey());
            }
            ReportQuery.Group owned = group(queries, alignment.ownerKey(), alignment.groupKey());
            for (String linkedKey : alignment.linkedKeys()) {
                ReportQuery.Group linked = group(queries, linkedKey, alignment.groupKey());
                if (linked.grain() != owned.grain() || linked.direction() != owned.direction()) {
                    throw new IllegalArgumentException("group " + alignment.groupKey() + " of source " + linkedKey
                            + " has another grain or direction than its owner's");
                }
                if (queries.get(linkedKey).levels().stream().anyMatch(level -> level instanceof ReportQuery.UniqueValue unique
                        && !unique.markNotUnique() && unique.groupKeys().contains(alignment.groupKey()))) {
                    throw new IllegalArgumentException("source " + linkedKey + " has a unique value by the linked group "
                            + alignment.groupKey() + " that would fail for groups the report does not show");
                }
            }
        }
    }

    private static ReportQuery.Group group(Map<String, ReportQuery> queries, String sourceKey, String groupKey) {
        ReportQuery query = queries.get(sourceKey);
        if (query == null) {
            throw new IllegalArgumentException("no source " + sourceKey);
        }
        return query.groups().stream().filter(group -> group.key().equals(groupKey)).findFirst().orElseThrow(
                () -> new IllegalArgumentException("source " + sourceKey + " has no group " + groupKey));
    }

    /** @param key source ID of the template, only handed back */
    public record SourceQuery(String key, ReportQuery query) {

        public SourceQuery {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(query, "query");
        }
    }

    /**
     * The groups of {@code groupKey} in the linked sources get the numbers they have in the owner; those it does not
     * have come after them. A {@link ReportQuery.UniqueValue} of a linked source by this group must be
     * {@link ReportQuery.UniqueValue#markNotUnique() marked} instead of failing.
     *
     * @param linkedKeys one or more, without the owner
     */
    public record Alignment(String groupKey, String ownerKey, List<String> linkedKeys) {

        public Alignment {
            Objects.requireNonNull(groupKey, "groupKey");
            Objects.requireNonNull(ownerKey, "ownerKey");
            linkedKeys = List.copyOf(linkedKeys);
            if (linkedKeys.isEmpty()) {
                throw new IllegalArgumentException("no linked sources for " + groupKey);
            }
            if (linkedKeys.contains(ownerKey) || new HashSet<>(linkedKeys).size() < linkedKeys.size()) {
                throw new IllegalArgumentException("duplicate source in the alignment of " + groupKey);
            }
        }
    }
}
