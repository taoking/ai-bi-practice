package org.aibi.datasource.api;

import java.util.Set;

/**
 * Which datasources a user may use, to filter a list ({@link DatasourceAccess#usable}, PRD US-95). Two types, so that
 * "no restriction" cannot be mistaken for "none": an empty {@link Only} means that nothing may be listed.
 */
public sealed interface UsableDatasources {

    /** No restriction (ADMIN). */
    record All() implements UsableDatasources {
    }

    /** Exactly these, possibly none. */
    record Only(Set<Long> ids) implements UsableDatasources {

        public Only {
            ids = Set.copyOf(ids);
        }
    }
}
