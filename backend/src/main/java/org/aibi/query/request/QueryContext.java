package org.aibi.query.request;

import java.util.Objects;

import org.aibi.common.security.Role;

/**
 * Who runs a query and through which endpoint (架构 §2.2). The policy decides on it (row-level access, CR-001);
 * the role also decides how much of a database error the user sees (架构 §2.6.3).
 */
public record QueryContext(long userId, Role role, QueryEntry entry) {

    public QueryContext {
        Objects.requireNonNull(role, "role");
        Objects.requireNonNull(entry, "entry");
    }
}
