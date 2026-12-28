package org.aibi.support;

import java.util.List;

import org.aibi.common.security.ResourceVisibility;
import org.aibi.common.security.Role;

/**
 * Who sees which chart or dashboard (按人可见范围设计 §2.2), every combination once. Each of the two modules holds its
 * {@code canSee} against them in a unit test, and its list and endpoints in an integration test, so that SQL and Java
 * cannot differ.
 *
 * @param owner  the reader created the resource
 * @param onList the reader is on its visibility list
 */
public record VisibilityCase(Role role, boolean owner, boolean onList, ResourceVisibility visibility, boolean visible) {

    public static final List<VisibilityCase> ALL = """
            ADMIN  other unlisted ALL_USERS      visible
            ADMIN  other listed   ALL_USERS      visible
            ADMIN  owner unlisted ALL_USERS      visible
            ADMIN  owner listed   ALL_USERS      visible
            ADMIN  other unlisted SPECIFIC_USERS visible
            ADMIN  other listed   SPECIFIC_USERS visible
            ADMIN  owner unlisted SPECIFIC_USERS visible
            ADMIN  owner listed   SPECIFIC_USERS visible
            EDITOR other unlisted ALL_USERS      visible
            EDITOR other listed   ALL_USERS      visible
            EDITOR owner unlisted ALL_USERS      visible
            EDITOR owner listed   ALL_USERS      visible
            EDITOR other unlisted SPECIFIC_USERS hidden
            EDITOR other listed   SPECIFIC_USERS visible
            EDITOR owner unlisted SPECIFIC_USERS visible
            EDITOR owner listed   SPECIFIC_USERS visible
            VIEWER other unlisted ALL_USERS      visible
            VIEWER other listed   ALL_USERS      visible
            VIEWER owner unlisted ALL_USERS      visible
            VIEWER owner listed   ALL_USERS      visible
            VIEWER other unlisted SPECIFIC_USERS hidden
            VIEWER other listed   SPECIFIC_USERS visible
            VIEWER owner unlisted SPECIFIC_USERS hidden
            VIEWER owner listed   SPECIFIC_USERS visible
            """.lines().map(VisibilityCase::parse).toList();

    public static List<VisibilityCase> of(Role role) {
        return ALL.stream().filter(c -> c.role == role).toList();
    }

    private static VisibilityCase parse(String line) {
        String[] words = line.split(" +");
        return new VisibilityCase(Role.valueOf(words[0]), words[1].equals("owner"), words[2].equals("listed"),
                ResourceVisibility.valueOf(words[3]), words[4].equals("visible"));
    }
}
