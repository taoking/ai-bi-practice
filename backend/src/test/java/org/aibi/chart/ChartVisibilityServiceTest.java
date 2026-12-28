package org.aibi.chart;

import static org.aibi.common.security.ResourceVisibility.ALL_USERS;
import static org.aibi.common.security.ResourceVisibility.SPECIFIC_USERS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

import org.aibi.chart.ChartVisibilityRepository.Member;
import org.aibi.chart.ChartVisibilityRepository.StoredVisibility;
import org.aibi.common.audit.AuditOrigin;
import org.aibi.common.audit.AuditRecorder;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.common.error.VersionConflictException;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.OwnershipGuard;
import org.aibi.common.security.ResourceVisibility;
import org.aibi.common.security.ResourceVisibilityUpdateRequest;
import org.aibi.common.security.Role;
import org.aibi.dataset.api.DatasetDirectory;
import org.aibi.support.Violations;
import org.aibi.user.api.LockedUser;
import org.aibi.user.api.UserDirectory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/** The order in which a save checks, locks and writes (按人可见范围设计 §3.3). The rest is in the integration tests. */
class ChartVisibilityServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-28T10:00:00Z");
    private static final CurrentUser OWNER = new CurrentUser(10L, Role.EDITOR);

    private final ChartVisibilityRepository visibilities = mock(ChartVisibilityRepository.class);
    private final ChartQueries queries = mock(ChartQueries.class);
    private final DatasetDirectory datasets = mock(DatasetDirectory.class);
    private final UserDirectory users = mock(UserDirectory.class);
    private final TransactionTemplate transactions = mock(TransactionTemplate.class);
    private final AuditRecorder audit = mock(AuditRecorder.class);
    private final ChartVisibilityService service = new ChartVisibilityService(visibilities, queries, datasets, users,
            new OwnershipGuard(), transactions, Clock.fixed(NOW, ZoneOffset.UTC), audit);

    @BeforeEach
    void setUp() {
        when(transactions.execute(any())).thenAnswer(call ->
                call.<TransactionCallback<?>>getArgument(0).doInTransaction(null));
        when(audit.captureOrigin()).thenReturn(AuditOrigin.user(10L, "owner", Role.EDITOR, "198.51.100.1", "r1"));
        when(visibilities.updateVisibility(anyLong(), anyLong(), any(), any())).thenReturn(1);
        when(users.lockForGrant(any())).thenAnswer(call -> {
            Map<Long, LockedUser> locked = new TreeMap<>();
            for (long id : call.<Iterable<Long>>getArgument(0)) {
                locked.put(id, new LockedUser(id, "u" + id, "Somebody", Role.VIEWER, true));
            }
            return locked;
        });
        stored(SPECIFIC_USERS, 1L, 2L);
    }

    @Test
    void locksOldAndNewUsersTogetherBeforeTheChartAndWritesOnlyTheDifference() {
        service.update(7L, request(SPECIFIC_USERS, 3L, 2L, 3L), OWNER);

        InOrder order = inOrder(datasets, users, visibilities, audit);
        order.verify(datasets).requireUsable(OWNER, 30L);
        order.verify(users).lockForGrant(Set.of(1L, 2L, 3L));
        order.verify(visibilities).updateVisibility(7L, 3L, SPECIFIC_USERS, NOW);
        order.verify(visibilities).deleteMembers(7L, Set.of(1L));
        order.verify(visibilities).insertMembers(7L, Set.of(3L), 10L, "owner", NOW);
        order.verify(audit).record(any());
        verify(users).lockForGrant(any());
    }

    @Test
    void anAdminOrASaveThatOpensNothingNeedsNoGrant() {
        service.update(7L, request(SPECIFIC_USERS, 3L, 1L), OWNER);
        service.update(7L, request(ALL_USERS, 3L), new CurrentUser(1L, Role.ADMIN));

        verifyNoInteractions(datasets);
    }

    @Test
    void refusesBeforeAnyUserIsLocked() {
        when(visibilities.find(8L)).thenReturn(Optional.empty());
        assertRefused(8L, request(SPECIFIC_USERS, 3L), OWNER, ErrorCode.NOT_FOUND);
        // On the list, off it, and the owner who is an EDITOR no more (the endpoint refuses VIEWERs before).
        assertRefused(7L, request(ALL_USERS, 3L), new CurrentUser(1L, Role.EDITOR), ErrorCode.FORBIDDEN);
        assertRefused(7L, request(ALL_USERS, 3L), new CurrentUser(11L, Role.EDITOR), ErrorCode.RESOURCE_NOT_VISIBLE);
        assertRefused(7L, request(ALL_USERS, 3L), new CurrentUser(10L, Role.VIEWER), ErrorCode.RESOURCE_NOT_VISIBLE);
        assertThatThrownBy(() -> service.update(7L, request(SPECIFIC_USERS, 2L, 1L, 1L), OWNER))
                .isInstanceOf(VersionConflictException.class);
        assertThatThrownBy(() -> service.update(7L, request(SPECIFIC_USERS, 3L, 1L, 1L), OWNER))
                .isInstanceOf(ValidationFailedException.class);
        doThrow(new ApiException(ErrorCode.DATASOURCE_NOT_GRANTED)).when(datasets).requireUsable(OWNER, 30L);
        assertRefused(7L, request(ALL_USERS, 2L), OWNER, ErrorCode.DATASOURCE_NOT_GRANTED);

        verifyNoInteractions(users);
        verifyNothingWritten();
    }

    /** Deleted since the request was authenticated: there is no name to write into the list (架构 §2.5.4). */
    @Test
    void anOperatorWhoIsGoneIsNotSignedIn() {
        when(audit.captureOrigin()).thenReturn(AuditOrigin.user(10L, null, Role.EDITOR, "198.51.100.1", "r1"));

        assertRefused(7L, request(SPECIFIC_USERS, 3L, 1L), OWNER, ErrorCode.UNAUTHENTICATED);
        verifyNoInteractions(visibilities, users);
    }

    @Test
    void aChartChangedOrDeletedMeanwhileKeepsItsList() {
        when(visibilities.updateVisibility(anyLong(), anyLong(), any(), any())).thenReturn(0);
        when(queries.findVersion(7L)).thenReturn(Optional.of(4L));
        assertThatThrownBy(() -> service.update(7L, request(SPECIFIC_USERS, 3L, 1L), OWNER))
                .isInstanceOf(VersionConflictException.class);
        when(queries.findVersion(7L)).thenReturn(Optional.empty());
        assertRefused(7L, request(SPECIFIC_USERS, 3L, 1L), OWNER, ErrorCode.NOT_FOUND);

        verify(visibilities, never()).deleteMembers(anyLong(), any());
        verify(audit, never()).record(any());
    }

    /** The locks make both impossible; if they did not, the answer would still be one of the contract. */
    @Test
    void aMissingUserOrChartIsTranslated() {
        doThrow(Violations.inBatch("23503", "fk_chart_visibility_user_user_id")).when(visibilities)
                .insertMembers(anyLong(), any(), anyLong(), any(), any());
        assertThatThrownBy(() -> service.update(7L, request(SPECIFIC_USERS, 3L, 3L), OWNER))
                .isInstanceOfSatisfying(ValidationFailedException.class, e -> assertThat(e.fieldErrors())
                        .containsExactly(new FieldErrorItem("userIds", "NOT_FOUND", "用户不存在")));

        doThrow(Violations.foreignKey("fk_chart_visibility_user_chart_id")).when(visibilities)
                .insertMembers(anyLong(), any(), anyLong(), any(), any());
        assertThatThrownBy(() -> service.update(7L, request(SPECIFIC_USERS, 3L, 3L), OWNER))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.details())
                        .isEqualTo(new NotFoundDetails(NotFoundDetails.ResourceType.CHART)));
        verify(audit, never()).record(any());
    }

    private void stored(ResourceVisibility visibility, long... members) {
        TreeMap<Long, Member> list = new TreeMap<>();
        for (long id : members) {
            list.put(id, new Member(id, 99L, "former", NOW));
        }
        when(visibilities.find(7L)).thenReturn(Optional.of(new StoredVisibility("图表", 30L, visibility, 10L, 3L,
                list)));
    }

    private void assertRefused(long id, ResourceVisibilityUpdateRequest request, CurrentUser user, ErrorCode code) {
        assertThatThrownBy(() -> service.update(id, request, user)).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo(code));
    }

    private void verifyNothingWritten() {
        verify(visibilities, never()).updateVisibility(anyLong(), anyLong(), any(), any());
        verify(visibilities, never()).deleteMembers(eq(7L), any());
        verify(audit, never()).record(any());
    }

    private static ResourceVisibilityUpdateRequest request(ResourceVisibility visibility, long version, Long... userIds) {
        return new ResourceVisibilityUpdateRequest(visibility, List.of(userIds), version);
    }
}
