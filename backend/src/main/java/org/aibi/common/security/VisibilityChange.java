package org.aibi.common.security;

import java.util.Collection;
import java.util.Collections;
import java.util.SortedSet;
import java.util.TreeSet;

import org.aibi.common.security.VisibilityScope.Audience;

/**
 * What saving a new visibility changes (按人可见范围设计 §2.4.2, §3.3). Only compares: checking roles, owners, grants and
 * whether the users exist is up to the caller.
 *
 * @param addedUserIds   on the new list only, ascending; also when the list does not count for the new visibility
 * @param removedUserIds on the old list only, ascending. Users deleted since the old list was read are still in it:
 *                       keep only the locked ones before writing the audit log
 * @param expands        an EDITOR needs grants for the datasources behind the resource
 */
public record VisibilityChange(SortedSet<Long> addedUserIds, SortedSet<Long> removedUserIds, boolean expands) {

    public static VisibilityChange between(VisibilityScope before, VisibilityScope after) {
        SortedSet<Long> added = minus(after.userIds(), before.userIds());
        return new VisibilityChange(added, minus(before.userIds(), after.userIds()),
                expands(before.audience(), after.audience(), !added.isEmpty()));
    }

    /**
     * Publishing always expands, even for an empty list: it lifts the grant check on every later read of the report.
     * Users added while everybody could see the resource, or while nobody can, gain nothing by it.
     */
    private static boolean expands(Audience before, Audience after, boolean usersAdded) {
        return switch (before) {
            case UNPUBLISHED -> after != Audience.UNPUBLISHED;
            case SPECIFIC_USERS -> after == Audience.ALL_USERS || after == Audience.SPECIFIC_USERS && usersAdded;
            case ALL_USERS -> false;
        };
    }

    private static SortedSet<Long> minus(Collection<Long> ids, Collection<Long> others) {
        SortedSet<Long> rest = new TreeSet<>(ids);
        others.forEach(rest::remove);
        return Collections.unmodifiableSortedSet(rest);
    }
}
