package org.aibi.common.security;

import java.util.Collection;
import java.util.Collections;
import java.util.Objects;
import java.util.SortedSet;
import java.util.TreeSet;

/**
 * The visibility of a chart, dashboard or report together with its saved list of users, as input of
 * {@link VisibilityChange}. The list only counts for {@link Audience#SPECIFIC_USERS}; the others keep it for later.
 *
 * <p>Create it with the factory method that matches the resource's own enum. {@code report.ReportVisibility} has all
 * three, {@link ResourceVisibility} no {@code UNPUBLISHED}.
 *
 * @param userIds the list, ascending and without duplicates; may be empty
 */
public record VisibilityScope(Audience audience, SortedSet<Long> userIds) {

    /** Who sees the resource besides its EDITOR owner and ADMINs. */
    public enum Audience {
        /** Nobody: a report that is not published. */
        UNPUBLISHED,
        /** The users on the list. */
        SPECIFIC_USERS,
        /** Everybody who is signed in. */
        ALL_USERS
    }

    public VisibilityScope {
        // Without it, VisibilityChange would take a missing audience for one that does not expand.
        Objects.requireNonNull(audience, "audience");
        userIds = Collections.unmodifiableSortedSet(new TreeSet<>(userIds));
    }

    public static VisibilityScope unpublished(Collection<Long> userIds) {
        return new VisibilityScope(Audience.UNPUBLISHED, new TreeSet<>(userIds));
    }

    public static VisibilityScope specificUsers(Collection<Long> userIds) {
        return new VisibilityScope(Audience.SPECIFIC_USERS, new TreeSet<>(userIds));
    }

    public static VisibilityScope allUsers(Collection<Long> userIds) {
        return new VisibilityScope(Audience.ALL_USERS, new TreeSet<>(userIds));
    }

    /** For charts and dashboards. */
    public static VisibilityScope of(ResourceVisibility visibility, Collection<Long> userIds) {
        return switch (visibility) {
            case ALL_USERS -> allUsers(userIds);
            case SPECIFIC_USERS -> specificUsers(userIds);
        };
    }
}
