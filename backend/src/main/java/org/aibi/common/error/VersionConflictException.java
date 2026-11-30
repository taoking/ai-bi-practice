package org.aibi.common.error;

import java.util.Map;

/**
 * 409 {@code VERSION_CONFLICT} with {@code details.currentVersion} (PRD §2.7, 架构 §2.5.6).
 * Usually thrown through {@code common.persistence.OptimisticLocks}, which looks up the current version.
 */
public class VersionConflictException extends ApiException {

    private final long currentVersion;

    public VersionConflictException(long currentVersion) {
        this(currentVersion, null);
    }

    public VersionConflictException(long currentVersion, Throwable cause) {
        super(ErrorCode.VERSION_CONFLICT, null, new VersionConflictDetails(currentVersion), Map.of(), cause);
        this.currentVersion = currentVersion;
    }

    public long currentVersion() {
        return currentVersion;
    }
}
