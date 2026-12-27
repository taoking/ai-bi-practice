package org.aibi.query.sql.ast;

import java.util.List;

/**
 * A statement that tells by which rule the database compares each of {@code keys} (架构 §2.6.7): a row for each, its
 * position (from 0) and a name of the rule. Keys with the same name can be compared with each other; the names mean
 * nothing else, except for {@code Dialect#comparesByType}. {@code null} for a key without rows, where the database can only
 * tell from a row.
 */
public record KeyRules(List<KeyColumn> keys) {

    public KeyRules {
        keys = List.copyOf(keys);
        if (keys.isEmpty()) {
            throw new IllegalArgumentException("no keys");
        }
    }
}
