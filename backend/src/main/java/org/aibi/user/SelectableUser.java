package org.aibi.user;

import org.aibi.common.security.Role;

/** openapi {@code SelectableUser}: only what choosing a person needs, as every EDITOR may read it. Never an ADMIN. */
record SelectableUser(long id, String username, String displayName, Role role) {
}
