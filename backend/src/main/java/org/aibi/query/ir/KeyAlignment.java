package org.aibi.query.ir;

import java.util.List;
import java.util.Objects;

import org.aibi.common.type.DataType;

/**
 * A text group of a report with its field in each of the sources that are matched by it, which only the database can do
 * (架构 §2.6.7).
 *
 * @param members the owner of the group, then the linked sources
 */
public record KeyAlignment(String groupKey, SortKey.Direction direction, List<Member> members) {

    public KeyAlignment {
        Objects.requireNonNull(groupKey, "groupKey");
        Objects.requireNonNull(direction, "direction");
        members = List.copyOf(members);
        if (members.size() < 2) {
            throw new IllegalArgumentException("nothing to align " + groupKey + " with");
        }
    }

    /**
     * @param source    position among the sources of the request
     * @param sourceKey its key
     * @param base      of the source after the policy, see {@link ReportLevels#base}: only its rows count
     */
    public record Member(int source, String sourceKey, QueryIr base, ColumnRef column) {

        public Member {
            Objects.requireNonNull(sourceKey, "sourceKey");
            Objects.requireNonNull(base, "base");
            if (column.type() != DataType.STRING) {
                throw new IllegalArgumentException("only texts need the database to be matched");
            }
        }
    }

    public Member owner() {
        return members.getFirst();
    }

    /** The first linked source: the one to name when it is not known which does not fit. */
    public Member firstLinked() {
        return members.get(1);
    }

    /** The positions of all its sources. */
    public List<Integer> sources() {
        return members.stream().map(Member::source).toList();
    }
}
