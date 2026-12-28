package org.aibi.report;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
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
import java.util.TreeSet;

import org.aibi.common.audit.AuditEvent;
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
import org.aibi.common.security.Role;
import org.aibi.dataset.api.DatasetDirectory;
import org.aibi.report.ReportVisibilityRepository.ListedUser;
import org.aibi.report.ReportVisibilityRepository.StoredVisibility;
import org.aibi.support.Violations;
import org.aibi.user.api.LockedUser;
import org.aibi.user.api.UserDirectory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** What cannot be timed or what the lock order keeps from happening (架构 §2.5.4, §2.18.2); the rest is in the ITs. */
class ReportVisibilityServiceTest {

    private static final long ID = 11;
    private static final CurrentUser OWNER = new CurrentUser(2, Role.EDITOR);
    private static final long KEPT = 21;
    private static final long REMOVED = 22;
    private static final long ADDED = 23;
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-28T00:00:00.123456789Z"), ZoneOffset.UTC);
    private static final ReportRequests.VisibilityUpdate REQUEST = new ReportRequests.VisibilityUpdate(
            ReportVisibility.SPECIFIC_USERS, List.of(ADDED, KEPT), 3L);

    private final ReportVisibilityRepository repository = mock(ReportVisibilityRepository.class);
    private final ReportQueries queries = mock(ReportQueries.class);
    private final DatasetDirectory datasets = mock(DatasetDirectory.class);
    private final UserDirectory users = mock(UserDirectory.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final AuditRecorder audit = mock(AuditRecorder.class);
    private final ReportVisibilityService service = new ReportVisibilityService(repository, queries, datasets, users,
            new OwnershipGuard(), new TransactionTemplate(transactions), CLOCK, audit);

    @BeforeEach
    void setUp() {
        when(audit.captureOrigin()).thenReturn(AuditOrigin.user(2, "owner", Role.EDITOR, "203.0.113.9", "req-1"));
        when(repository.find(ID)).thenReturn(Optional.of(new StoredVisibility("Sales", ReportVisibility.SPECIFIC_USERS,
                OWNER.id(), 3, Map.of(KEPT, listed(KEPT), REMOVED, listed(REMOVED)))));
        when(queries.findDatasetIds(ID)).thenReturn(List.of(5L, 6L));
        when(users.lockForGrant(Set.of(KEPT, REMOVED, ADDED))).thenReturn(
                Map.of(KEPT, user(KEPT), REMOVED, user(REMOVED), ADDED, user(ADDED)));
        when(repository.updateVisibility(anyLong(), anyLong(), any(), any())).thenReturn(1);
    }

    private static ListedUser listed(long id) {
        return new ListedUser(id, 1, "root", Instant.EPOCH);
    }

    private static LockedUser user(long id) {
        return new LockedUser(id, "u" + id, "User", Role.VIEWER, true);
    }

    @Test
    void grantsAreCheckedFirstAndUsersLockedBeforeTheReportIsWritten() {
        ReportVisibilitySettings saved = service.update(ID, REQUEST, OWNER);

        Instant now = Instant.parse("2026-12-28T00:00:00.123456Z");
        InOrder order = inOrder(repository, datasets, users, audit, transactions);
        order.verify(audit).captureOrigin();
        order.verify(transactions).getTransaction(any());
        order.verify(repository).find(ID);
        order.verify(datasets).requireUsable(OWNER, 5);
        order.verify(datasets).requireUsable(OWNER, 6);
        order.verify(users).lockForGrant(Set.of(KEPT, REMOVED, ADDED));
        order.verify(repository).updateVisibility(ID, 3, ReportVisibility.SPECIFIC_USERS, now);
        order.verify(repository).delete(ID, new TreeSet<>(Set.of(REMOVED)));
        order.verify(repository).insert(ID, new TreeSet<>(Set.of(ADDED)), 2, "owner", now);
        order.verify(audit).record(any());
        order.verify(transactions).commit(any());
        assertThat(saved.version()).isEqualTo(4);
        assertThat(saved.users()).extracting(ReportVisibilitySettings.User::userId,
                ReportVisibilitySettings.User::grantedByName, ReportVisibilitySettings.User::grantedAt)
                .containsExactly(tuple(KEPT, "root", Instant.EPOCH), tuple(ADDED, "owner", now));
    }

    /** Their row went with them: the save neither removes it nor says so. */
    @Test
    void aRemovedUserDeletedBeforeTheLockIsLeftOut() {
        when(users.lockForGrant(Set.of(KEPT, REMOVED, ADDED))).thenReturn(Map.of(KEPT, user(KEPT), ADDED, user(ADDED)));

        service.update(ID, REQUEST, OWNER);

        verify(repository).delete(ID, new TreeSet<>());
        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit).record(event.capture());
        assertThat(event.getValue().details()).containsEntry("removedCount", 0).containsEntry("removedUsers", List.of())
                .containsEntry("addedCount", 1);
    }

    /** Saved or deleted after the version check: nothing of this request stays. */
    @Test
    void aReportThatMovedOnIsAConflictAndADeletedOneNotFound() {
        when(repository.updateVisibility(anyLong(), anyLong(), any(), any())).thenReturn(0);
        when(queries.findVersion(ID)).thenReturn(Optional.of(4L), Optional.empty());

        VersionConflictException conflict = catchThrowableOfType(VersionConflictException.class,
                () -> service.update(ID, REQUEST, OWNER));
        assertThat(conflict.details()).extracting("currentVersion").isEqualTo(4L);
        assertThat(refused().details()).isEqualTo(new NotFoundDetails(NotFoundDetails.ResourceType.REPORT));

        verify(repository, never()).delete(anyLong(), any());
        verify(repository, never()).insert(anyLong(), any(), anyLong(), any(), any());
        verify(audit, never()).record(any());
    }

    @Test
    void foreignKeysOfTheListAreTranslatedAndNothingElse() {
        doThrow(Violations.foreignKey("fk_report_visibility_user_user_id")).when(repository)
                .insert(anyLong(), any(), anyLong(), any(), any());
        ValidationFailedException user = catchThrowableOfType(ValidationFailedException.class,
                () -> service.update(ID, REQUEST, OWNER));
        assertThat(user.fieldErrors()).extracting(FieldErrorItem::field, FieldErrorItem::code)
                .containsExactly(tuple("userIds", "NOT_FOUND"));
        verify(transactions).rollback(any());

        doThrow(Violations.foreignKey("fk_report_visibility_user_report_id")).when(repository)
                .insert(anyLong(), any(), anyLong(), any(), any());
        assertThat(refused().code()).isEqualTo(ErrorCode.NOT_FOUND);

        DataIntegrityViolationException check = Violations.of("23514", "ck_something");
        doThrow(check).when(repository).insert(anyLong(), any(), anyLong(), any(), any());
        assertThatThrownBy(() -> service.update(ID, REQUEST, OWNER)).isSameAs(check);
    }

    /** Deleted after the request was authenticated: there is no name to write into the list. */
    @Test
    void aDeletedActorIsUnauthenticatedAndSavesNothing() {
        when(audit.captureOrigin()).thenReturn(AuditOrigin.user(2, null, Role.EDITOR, "203.0.113.9", "req-1"));

        assertThat(refused().code()).isEqualTo(ErrorCode.UNAUTHENTICATED);
        verifyNoInteractions(repository, users, datasets, transactions);
    }

    private ApiException refused() {
        ApiException refused = catchThrowableOfType(ApiException.class, () -> service.update(ID, REQUEST, OWNER));
        assertThat(refused).isNotNull();
        return refused;
    }
}
