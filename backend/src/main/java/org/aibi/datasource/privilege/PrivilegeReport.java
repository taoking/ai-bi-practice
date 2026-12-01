package org.aibi.datasource.privilege;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Level and findings of the read-only check (openapi {@code PrivilegeReport}, US-12). At most
 * {@value #MAX_FINDINGS} findings; the level reflects every check, including findings beyond the limit.
 */
public record PrivilegeReport(PrivilegeLevel level, List<PrivilegeFinding> findings) {

    public static final int MAX_FINDINGS = 20;

    public PrivilegeReport {
        Objects.requireNonNull(level, "level");
        findings = List.copyOf(findings.size() > MAX_FINDINGS ? findings.subList(0, MAX_FINDINGS) : findings);
    }

    /** Collects findings while the checks run; the level only ever goes up. */
    static final class Builder {

        private PrivilegeLevel level = PrivilegeLevel.READ_ONLY;
        private final List<PrivilegeFinding> findings = new ArrayList<>();

        void add(PrivilegeLevel findingLevel, PrivilegeFinding.Code code, String message) {
            level = level.max(findingLevel);
            if (findings.size() < MAX_FINDINGS) {
                findings.add(new PrivilegeFinding(code, message));
            }
        }

        /** How many more findings fit; at least 1, because one row is still needed to raise the level. */
        int remaining() {
            return Math.max(1, MAX_FINDINGS - findings.size());
        }

        PrivilegeLevel level() {
            return level;
        }

        PrivilegeReport build() {
            return new PrivilegeReport(level, findings);
        }
    }
}
