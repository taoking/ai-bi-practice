package org.aibi.report.render;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.aibi.query.result.ReportRows;

/**
 * Groups of a report that a source in another datasource may have as one (架构 §2.15.10). Between datasources texts have to be
 * the same character by character, but a database may group {@code East} and {@code east} together: then all of the data is
 * at one of them and nothing at the other, though nothing is unmatched.
 */
final class SimilarGroups {

    private SimilarGroups() {
    }

    /**
     * Texts of the owner that differ only in case or white space around them, some with data of the linked source and some
     * without. With data at each the source has them apart too; with none at all they are {@link UnmatchedGroups}.
     *
     * @param ownerValues the owner's {@code groupValues} of the group
     * @param linkedRows  of the linked source, with the numbers of the owner
     * @return the spellings that belong together, one element for each such text; all by number
     */
    static List<List<String>> of(String groupKey, Object[] ownerValues, ReportRows linkedRows) {
        Map<String, List<Integer>> spellings = new LinkedHashMap<>();
        for (int i = 0; i < ownerValues.length; i++) {
            if (ownerValues[i] instanceof String text) {
                spellings.computeIfAbsent(folded(text), ignored -> new ArrayList<>()).add(i + 1);
            }
        }
        spellings.values().removeIf(numbers -> numbers.size() < 2);
        if (spellings.isEmpty()) {
            return List.of();
        }
        Set<Integer> matched = new HashSet<>();
        for (ReportRows.LevelRows level : linkedRows.levels()) {
            int position = level.groupKeys().indexOf(groupKey);
            if (position >= 0) {
                level.rows().forEach(row -> matched.add(row.numbers()[position]));
            }
        }
        return spellings.values().stream()
                .filter(numbers -> numbers.stream().anyMatch(matched::contains) && !matched.containsAll(numbers))
                .map(numbers -> numbers.stream().map(number -> (String) ownerValues[number - 1]).toList()).toList();
    }

    /** The same for texts that differ only in case or white space around them. */
    static String folded(String text) {
        return text.strip().toLowerCase(Locale.ROOT);
    }
}
