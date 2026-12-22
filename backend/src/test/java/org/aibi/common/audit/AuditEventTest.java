package org.aibi.common.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.aibi.common.security.Role;
import org.junit.jupiter.api.Test;

class AuditEventTest {

    private static final AuditOrigin ORIGIN = AuditOrigin.user(7, "alice", Role.ADMIN, "10.0.0.1", "req-1");

    @Test
    void toStringLeavesOutTheDetails() {
        AuditEvent event = AuditEvent.of(AuditAction.DATASOURCE_UPDATED, AuditTargetType.DATASOURCE, 5, "sales",
                Map.of("secretKey", "secret-value", "changes", Map.of("host", "secret-host"))).withOrigin(ORIGIN);

        assertThat(event.toString())
                .doesNotContain("secretKey", "secret-value", "changes", "secret-host")
                .contains("action=DATASOURCE_UPDATED", "targetType=DATASOURCE", "targetId=5", "targetName=sales",
                        "details=***", "actorId=7", "requestId=req-1");
        assertThat("" + List.of(event)).doesNotContain("secret");
    }

    @Test
    void anEventWithATargetHasNoOriginUntilOneIsGiven() {
        AuditEvent event = AuditEvent.of(AuditAction.CHART_DELETED, AuditTargetType.CHART, 3, "trend",
                Map.of("datasetId", 9L));

        assertThat(event.origin()).isNull();
        assertThat(event.withOrigin(ORIGIN)).isEqualTo(new AuditEvent(AuditAction.CHART_DELETED,
                AuditTargetType.CHART, 3L, "trend", Map.of("datasetId", 9L), ORIGIN));
    }

    @Test
    void anEventWithoutATargetHasNoTargetFields() {
        AuditEvent event = AuditEvent.withoutTarget(AuditAction.LOGOUT, Map.of());

        assertThat(event.targetType()).isNull();
        assertThat(event.targetId()).isNull();
        assertThat(event.targetName()).isNull();
        assertThat(event.details()).isEmpty();
        assertThat(event.toString()).contains("targetType=null", "origin=null");
    }

    @Test
    void aPartialTargetIsRejected() {
        assertThatIllegalArgumentException().isThrownBy(() -> new AuditEvent(AuditAction.USER_DELETED,
                AuditTargetType.USER, 1L, null, Map.of(), null));
        assertThatIllegalArgumentException().isThrownBy(() -> new AuditEvent(AuditAction.USER_DELETED,
                AuditTargetType.USER, null, "bob", Map.of(), null));
        assertThatIllegalArgumentException().isThrownBy(() -> new AuditEvent(AuditAction.USER_DELETED,
                null, 1L, "bob", Map.of(), null));
        assertThatIllegalArgumentException().isThrownBy(() -> AuditEvent.of(AuditAction.USER_DELETED,
                AuditTargetType.USER, 1, null, Map.of()));
        assertThatNullPointerException().isThrownBy(() -> AuditEvent.of(AuditAction.USER_DELETED,
                null, 1, "bob", Map.of()));
    }

    @Test
    void actionAndDetailsAreRequired() {
        assertThatNullPointerException().isThrownBy(() -> AuditEvent.withoutTarget(null, Map.of()));
        assertThatNullPointerException().isThrownBy(() -> AuditEvent.withoutTarget(AuditAction.LOGOUT, null));
    }

    @Test
    void detailsAreAnUnmodifiableCopyInTheGivenOrder() {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("roleTo", "EDITOR");
        source.put("roleFrom", null);
        source.put("changedFields", List.of("role"));
        AuditEvent event = AuditEvent.of(AuditAction.USER_ROLE_CHANGED, AuditTargetType.USER, 1, "bob", source);
        source.put("late", true);

        assertThat(event.details()).containsOnlyKeys("roleTo", "roleFrom", "changedFields");
        assertThat(event.details().keySet()).containsExactly("roleTo", "roleFrom", "changedFields");
        assertThatThrownBy(() -> event.details().put("x", 1)).isInstanceOf(UnsupportedOperationException.class);
    }
}
