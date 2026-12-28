package org.aibi.common.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.common.security.VisibilityUserIds.Candidate;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

/** 按人可见范围设计 §4.2.1: what a saved visibility list may contain, with the position of each error. */
class VisibilityUserIdsTest {

    private static final Map<Long, Candidate> USERS = Map.of(
            1L, new Candidate(Role.VIEWER, true), 2L, new Candidate(Role.EDITOR, true),
            3L, new Candidate(Role.ADMIN, true), 4L, new Candidate(Role.VIEWER, false),
            5L, new Candidate(Role.ADMIN, false));

    @Test
    void everyRepetitionIsReported() {
        VisibilityUserIds.requireUnique(List.of());
        VisibilityUserIds.requireUnique(List.of(3L, 1L, 2L));

        assertErrors(() -> VisibilityUserIds.requireUnique(List.of(7L, 8L, 7L, 7L, 8L)),
                new FieldErrorItem("userIds[2]", "DUPLICATE", "同一个用户只能出现一次"),
                new FieldErrorItem("userIds[3]", "DUPLICATE", "同一个用户只能出现一次"),
                new FieldErrorItem("userIds[4]", "DUPLICATE", "同一个用户只能出现一次"));
    }

    @Test
    void onlyEnabledUsersWhoAreNoAdminsCanBeAdded() {
        VisibilityUserIds.requireSelectable(List.of(), Set.of(3L), USERS::get);
        VisibilityUserIds.requireSelectable(List.of(1L, 2L), Set.of(), USERS::get);

        assertErrors(() -> VisibilityUserIds.requireSelectable(List.of(1L, 3L, 9L, 4L, 5L), Set.of(), USERS::get),
                new FieldErrorItem("userIds[1]", "INVALID_VALUE", "管理员默认可查看全部资源，无需添加"),
                new FieldErrorItem("userIds[2]", "NOT_FOUND", "用户不存在"),
                new FieldErrorItem("userIds[3]", "INVALID_VALUE", "不能添加已停用的用户"),
                new FieldErrorItem("userIds[4]", "INVALID_VALUE", "管理员默认可查看全部资源，无需添加"));
    }

    @Test
    void whoeverIsListedMayStayUnlessDeleted() {
        Set<Long> listed = Set.of(3L, 4L, 5L, 9L);

        VisibilityUserIds.requireSelectable(List.of(5L, 4L, 3L), listed, USERS::get);
        assertErrors(() -> VisibilityUserIds.requireSelectable(List.of(3L, 9L), listed, USERS::get),
                new FieldErrorItem("userIds[1]", "NOT_FOUND", "用户不存在"));
    }

    private static void assertErrors(ThrowingCallable call, FieldErrorItem... errors) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ValidationFailedException.class,
                e -> assertThat(e.fieldErrors()).containsExactly(errors));
    }
}
