package org.aibi.user.api;

import java.util.Objects;

import org.aibi.common.security.Role;

/**
 * The columns {@code id, role, enabled, session_epoch} of {@code app_user} (数据模型 §3.1), read on every
 * request to decide whether a session is still valid.
 */
public record AuthInfo(long id, Role role, boolean enabled, long sessionEpoch) {

    public AuthInfo {
        Objects.requireNonNull(role, "role");
    }
}
