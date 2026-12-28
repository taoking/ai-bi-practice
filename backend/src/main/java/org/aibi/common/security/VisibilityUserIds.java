package org.aibi.common.security;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.LongFunction;

import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.ValidationFailedException;

/**
 * Business checks of {@code userIds} when the visibility of a chart, dashboard or report is saved (openapi
 * {@code VisibilityUserIds}, 按人可见范围设计 §4.2.1). Each reports all its errors at once, as {@code userIds[i]}.
 */
public final class VisibilityUserIds {

    /** Users on one list. */
    public static final int MAX = 500;

    private static final String DUPLICATE = "DUPLICATE";
    private static final String NOT_FOUND = "NOT_FOUND";

    /** What decides whether a user can be put on a list. */
    public record Candidate(Role role, boolean enabled) {
    }

    private VisibilityUserIds() {
    }

    /**
     * Pass the list as it was sent: {@link VisibilityScope} has no duplicates any more.
     *
     * @throws ValidationFailedException {@code DUPLICATE}
     */
    public static void requireUnique(List<Long> userIds) {
        Set<Long> seen = new HashSet<>();
        List<FieldErrorItem> errors = new ArrayList<>();
        for (int i = 0; i < userIds.size(); i++) {
            if (!seen.add(userIds.get(i))) {
                errors.add(error(i, DUPLICATE, "同一个用户只能出现一次"));
            }
        }
        requireNone(errors);
    }

    /**
     * Whoever is on the list already may stay, also as an ADMIN or disabled.
     *
     * @param listed     who is on the saved list, whether or not it counts
     * @param candidates the locked users by ID, {@code null} for one that does not exist
     * @throws ValidationFailedException {@code NOT_FOUND}, or {@code INVALID_VALUE} for a new ADMIN or disabled user
     */
    public static void requireSelectable(List<Long> userIds, Set<Long> listed, LongFunction<Candidate> candidates) {
        List<FieldErrorItem> errors = new ArrayList<>();
        for (int i = 0; i < userIds.size(); i++) {
            Candidate user = candidates.apply(userIds.get(i));
            if (user == null) {
                errors.add(error(i, NOT_FOUND, "用户不存在"));
            } else if (listed.contains(userIds.get(i))) {
                continue;
            } else if (user.role() == Role.ADMIN) {
                errors.add(error(i, FieldErrorItem.INVALID_VALUE, "管理员默认可查看全部资源，无需添加"));
            } else if (!user.enabled()) {
                errors.add(error(i, FieldErrorItem.INVALID_VALUE, "不能添加已停用的用户"));
            }
        }
        requireNone(errors);
    }

    private static FieldErrorItem error(int index, String code, String message) {
        return new FieldErrorItem("userIds[" + index + "]", code, message);
    }

    private static void requireNone(List<FieldErrorItem> errors) {
        if (!errors.isEmpty()) {
            throw new ValidationFailedException(errors);
        }
    }
}
