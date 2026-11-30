package org.aibi.common.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.junit.jupiter.api.Test;

/** 架构 §2.5.3 owner check; PRD §2.3 cases 3 and 4. Sprint 1 has no x-owner-check: true operation yet. */
class OwnershipGuardTest {

    private final OwnershipGuard guard = new OwnershipGuard();
    private final OwnedResource ownedBy7 = () -> 7L;

    @Test
    void editorMayModifyOwnResource() {
        assertThatCode(() -> guard.requireCanModify(ownedBy7, new CurrentUser(7, Role.EDITOR))).doesNotThrowAnyException();
    }

    @Test
    void editorMayNotModifySomeoneElsesResource() {
        assertThatThrownBy(() -> guard.requireCanModify(ownedBy7, new CurrentUser(8, Role.EDITOR)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.FORBIDDEN));
    }

    @Test
    void adminMayModifySomeoneElsesResource() {
        assertThatCode(() -> guard.requireCanModify(ownedBy7, new CurrentUser(1, Role.ADMIN))).doesNotThrowAnyException();
    }

    @Test
    void viewerMayNotModifyEvenItsOwnResource() {
        // A resource can stay owned by a user whose role was later lowered to VIEWER.
        assertThat(guard.canModify(ownedBy7, new CurrentUser(7, Role.VIEWER))).isFalse();
        assertThatThrownBy(() -> guard.requireCanModify(ownedBy7, new CurrentUser(7, Role.VIEWER)))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void nullArgumentsAreProgrammingErrors() {
        assertThatThrownBy(() -> guard.canModify(null, new CurrentUser(1, Role.ADMIN))).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> guard.canModify(ownedBy7, null)).isInstanceOf(NullPointerException.class);
    }
}
