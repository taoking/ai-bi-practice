package org.aibi.report;

import java.util.List;

import org.aibi.common.security.Role;

/**
 * Who sees which report (按人可见范围设计 §2.2), every combination once. {@link ReportAccessTest} holds {@code canSee} against
 * them, {@link ReportIT} the list and the detail and {@link ReportReferencesIT} the reference lists, so that SQL and Java
 * cannot differ.
 *
 * @param owner  the reader created the report
 * @param onList the reader is on its visibility list
 */
record VisibilityCase(Role role, boolean owner, boolean onList, ReportVisibility visibility, boolean visible) {

    static final List<VisibilityCase> ALL = """
            ADMIN  other unlisted UNPUBLISHED    visible
            ADMIN  other listed   UNPUBLISHED    visible
            ADMIN  owner unlisted UNPUBLISHED    visible
            ADMIN  owner listed   UNPUBLISHED    visible
            ADMIN  other unlisted ALL_USERS      visible
            ADMIN  other listed   ALL_USERS      visible
            ADMIN  owner unlisted ALL_USERS      visible
            ADMIN  owner listed   ALL_USERS      visible
            ADMIN  other unlisted SPECIFIC_USERS visible
            ADMIN  other listed   SPECIFIC_USERS visible
            ADMIN  owner unlisted SPECIFIC_USERS visible
            ADMIN  owner listed   SPECIFIC_USERS visible
            EDITOR other unlisted UNPUBLISHED    hidden
            EDITOR other listed   UNPUBLISHED    hidden
            EDITOR owner unlisted UNPUBLISHED    visible
            EDITOR owner listed   UNPUBLISHED    visible
            EDITOR other unlisted ALL_USERS      visible
            EDITOR other listed   ALL_USERS      visible
            EDITOR owner unlisted ALL_USERS      visible
            EDITOR owner listed   ALL_USERS      visible
            EDITOR other unlisted SPECIFIC_USERS hidden
            EDITOR other listed   SPECIFIC_USERS visible
            EDITOR owner unlisted SPECIFIC_USERS visible
            EDITOR owner listed   SPECIFIC_USERS visible
            VIEWER other unlisted UNPUBLISHED    hidden
            VIEWER other listed   UNPUBLISHED    hidden
            VIEWER owner unlisted UNPUBLISHED    hidden
            VIEWER owner listed   UNPUBLISHED    hidden
            VIEWER other unlisted ALL_USERS      visible
            VIEWER other listed   ALL_USERS      visible
            VIEWER owner unlisted ALL_USERS      visible
            VIEWER owner listed   ALL_USERS      visible
            VIEWER other unlisted SPECIFIC_USERS hidden
            VIEWER other listed   SPECIFIC_USERS visible
            VIEWER owner unlisted SPECIFIC_USERS hidden
            VIEWER owner listed   SPECIFIC_USERS visible
            """.lines().map(VisibilityCase::parse).toList();

    static List<VisibilityCase> all() {
        return ALL;
    }

    static List<VisibilityCase> of(Role role) {
        return ALL.stream().filter(c -> c.role == role).toList();
    }

    private static VisibilityCase parse(String line) {
        String[] words = line.split(" +");
        return new VisibilityCase(Role.valueOf(words[0]), words[1].equals("owner"), words[2].equals("listed"),
                ReportVisibility.valueOf(words[3]), words[4].equals("visible"));
    }
}
