package org.aibi.common.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.stream.LongStream;

import org.aibi.common.security.ResourceVisibility;
import org.junit.jupiter.api.Test;

/** The six keys of openapi {@code AuditLog.details} for {@code *_VISIBILITY_CHANGED} (按人可见范围设计 §4.5). */
class VisibilityAuditTest {

    @Test
    void allKeysAreThereWhenNothingChanged() {
        AuditEvent event = VisibilityAudit.changed(AuditAction.CHART_VISIBILITY_CHANGED, AuditTargetType.CHART, 7, "图表",
                ResourceVisibility.ALL_USERS, ResourceVisibility.ALL_USERS, users(1, 0), users(1, 0));

        assertThat(event).isEqualTo(AuditEvent.of(AuditAction.CHART_VISIBILITY_CHANGED, AuditTargetType.CHART, 7, "图表",
                Map.of("visibilityFrom", "ALL_USERS", "visibilityTo", "ALL_USERS", "addedUsers", List.of(),
                        "removedUsers", List.of(), "addedCount", 0, "removedCount", 0)));
        assertThat(event.details()).hasSize(6);
    }

    /** By ID, and the count tells how many there really are. */
    @Test
    void atMostFiftyUsersAreListedOnEachSide() {
        Map<String, Object> details = VisibilityAudit.changed(AuditAction.DASHBOARD_VISIBILITY_CHANGED,
                AuditTargetType.DASHBOARD, 7, "看板", ResourceVisibility.SPECIFIC_USERS, ResourceVisibility.ALL_USERS,
                users(100, 51), users(1, 50)).details();

        assertThat(details).containsEntry("addedCount", 51).containsEntry("removedCount", 50)
                .containsEntry("addedUsers", listed(100, 50)).containsEntry("removedUsers", listed(1, 50));
    }

    private static SortedMap<Long, String> users(long first, int count) {
        SortedMap<Long, String> users = new TreeMap<>();
        // Later IDs first: the order comes from the map.
        for (long id = first + count - 1; id >= first; id--) {
            users.put(id, "u" + id);
        }
        return users;
    }

    private static List<Map<String, Object>> listed(long first, int count) {
        return LongStream.range(first, first + count)
                .mapToObj(id -> Map.<String, Object>of("id", id, "username", "u" + id)).toList();
    }
}
