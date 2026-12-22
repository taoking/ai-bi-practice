package org.aibi.common.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import org.aibi.common.security.Role;
import org.junit.jupiter.api.Test;

class AuditOriginTest {

    @Test
    void factoriesSetTheActorType() {
        assertThat(AuditOrigin.user(7, "alice", Role.EDITOR, "10.0.0.1", "req-1")).isEqualTo(
                new AuditOrigin(AuditActorType.USER, 7L, "alice", Role.EDITOR, "10.0.0.1", "req-1"));
        assertThat(AuditOrigin.system(null, null)).isEqualTo(
                new AuditOrigin(AuditActorType.SYSTEM, null, null, null, null, null));
        assertThat(AuditOrigin.anonymous("10.0.0.1", "req-1")).isEqualTo(
                new AuditOrigin(AuditActorType.ANONYMOUS, null, null, null, "10.0.0.1", "req-1"));
    }

    /** 数据模型 §3.13: the user may be deleted meanwhile, which must not block the write. */
    @Test
    void aUserMayHaveNoUsername() {
        assertThat(AuditOrigin.user(7, null, Role.ADMIN, null, null).actorUsername()).isNull();
    }

    @Test
    void aUserNeedsAnIdAndARole() {
        assertThatNullPointerException().isThrownBy(() ->
                new AuditOrigin(AuditActorType.USER, null, "alice", Role.ADMIN, null, null));
        assertThatNullPointerException().isThrownBy(() -> AuditOrigin.user(7, "alice", null, null, null));
        assertThatNullPointerException().isThrownBy(() -> new AuditOrigin(null, null, null, null, null, null));
    }

    @Test
    void otherActorsHaveNoUserFields() {
        assertThatIllegalArgumentException().isThrownBy(() ->
                new AuditOrigin(AuditActorType.SYSTEM, 7L, null, null, null, null));
        assertThatIllegalArgumentException().isThrownBy(() ->
                new AuditOrigin(AuditActorType.ANONYMOUS, null, "alice", null, null, null));
        assertThatIllegalArgumentException().isThrownBy(() ->
                new AuditOrigin(AuditActorType.SYSTEM, null, null, Role.ADMIN, null, null));
    }
}
