package org.aibi.query.sql.ast;

import java.util.Objects;

/** Checks shared by the AST nodes that hold an identifier from metadata. */
final class Identifiers {

    private Identifiers() {
    }

    /** Non-empty and without NUL, which neither database allows in a quoted identifier. */
    static void check(String identifier, String what) {
        Objects.requireNonNull(identifier, what);
        if (identifier.isEmpty()) {
            throw new IllegalArgumentException(what + " name must not be empty");
        }
        if (identifier.indexOf('\0') >= 0) {
            throw new IllegalArgumentException(what + " name contains NUL");
        }
    }
}
