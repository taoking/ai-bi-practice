package org.aibi.query.exec;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.aibi.query.ir.KeyAlignment;
import org.aibi.query.result.ReportRows;

/** Puts together what the statements across the sources of a report return (架构 §2.6.7). */
final class KeyMatcher {

    private KeyMatcher() {
    }

    /**
     * @param rules of the members, in their order; {@code null} for one without data, which fits all others
     * @throws org.aibi.common.error.ApiException 422 {@code KEY_COLLATION_MISMATCH} with the first linked source that
     *                                            differs from the owner or, if that has no data, from the first that has
     */
    static void checkRules(KeyAlignment alignment, List<String> rules) {
        String expected = rules.stream().filter(Objects::nonNull).findFirst().orElse(null);
        for (int i = 0; i < rules.size(); i++) {
            if (rules.get(i) != null && !rules.get(i).equals(expected)) {
                throw ExecutionErrors.keyCollationMismatch(alignment.groupKey(), alignment.members().get(i).sourceKey(),
                        null);
            }
        }
    }

    /**
     * Gives the linked sources the numbers of the owner.
     *
     * @param matched the members the statement was about; the others have no data
     * @param result  of {@code KeyAlignmentSql.match}: position in {@code matched}, number in the source, common number
     * @param rows    per source; those of the linked ones are replaced
     * @throws org.aibi.common.error.ApiException 502 {@code QUERY_FAILED} when the groups are not those of the levels; 422
     *                                            {@code KEY_COLLATION_MISMATCH} when two groups of a source became one
     */
    static void align(KeyAlignment alignment, List<KeyAlignment.Member> matched, LevelRows result, ReportRows[] rows) {
        Map<KeyAlignment.Member, List<Long>> numbers = new HashMap<>();
        alignment.members().forEach(member -> numbers.put(member, new ArrayList<>()));
        for (List<Object> row : result.rows()) {
            List<Long> ofMember = numbers.get(matched.get((int) number(row, 0)));
            ofMember.add(number(row, 2));
            // Sorted by them, so they count up.
            if (number(row, 1) != ofMember.size()) {
                throw ExecutionErrors.pivotMismatch();
            }
        }
        String groupKey = alignment.groupKey();
        for (KeyAlignment.Member member : alignment.members()) {
            List<Long> ofMember = numbers.get(member);
            if (result.truncated() || ofMember.size() != rows[member.source()].groupValues().get(groupKey).length) {
                throw ExecutionErrors.pivotMismatch();
            }
            if (new HashSet<>(ofMember).size() < ofMember.size()) {
                KeyAlignment.Member named = member.equals(alignment.owner()) ? alignment.firstLinked() : member;
                throw ExecutionErrors.keyCollationMismatch(groupKey, named.sourceKey(), null);
            }
        }
        Map<Long, Integer> owned = new HashMap<>();
        numbers.get(alignment.owner()).forEach(number -> owned.put(number, owned.size() + 1));
        Object[] ownerValues = rows[alignment.owner().source()].groupValues().get(groupKey);
        for (KeyAlignment.Member linked : alignment.members().subList(1, alignment.members().size())) {
            int[] ownerNumbers = numbers.get(linked).stream().mapToInt(number -> owned.getOrDefault(number, 0)).toArray();
            rows[linked.source()] = rows[linked.source()].renumbered(groupKey, ownerNumbers, ownerValues);
        }
    }

    private static long number(List<Object> row, int column) {
        return ((Number) row.get(column)).longValue();
    }
}
