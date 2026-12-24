package org.aibi.datasource.access;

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
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.aibi.common.audit.AuditOrigin;
import org.aibi.common.audit.AuditRecorder;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.common.security.Role;
import org.aibi.datasource.access.DatasourceGrantQueries.StoredAccess;
import org.aibi.datasource.api.DatasourceAccessMode;
import org.aibi.support.Violations;
import org.aibi.user.api.LockedUser;
import org.aibi.user.api.UserDirectory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** What the lock order keeps a real database from producing (架构 §2.5.4, §2.14.5); the rest is in the ITs. */
class DatasourceAccessServiceTest {

    private static final long ID = 11;
    private static final long EDITOR = 21;
    private static final DatasourceAccessUpdateRequest REQUEST = new DatasourceAccessUpdateRequest(
            DatasourceAccessMode.GRANTED, List.of(EDITOR), 3L);

    private final DatasourceGrantQueries queries = mock(DatasourceGrantQueries.class);
    private final UserDirectory users = mock(UserDirectory.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final AuditRecorder audit = mock(AuditRecorder.class);
    private final DatasourceAccessService service = new DatasourceAccessService(queries, users,
            new TransactionTemplate(transactions), Clock.systemUTC(), audit);

    @BeforeEach
    void setUp() {
        when(audit.captureOrigin()).thenReturn(AuditOrigin.user(1, "root", Role.ADMIN, "203.0.113.9", "req-1"));
        when(queries.find(ID)).thenReturn(Optional.of(
                new StoredAccess("orders", DatasourceAccessMode.ALL_EDITORS, 3, Map.of())));
        when(users.lockForGrant(Set.of(EDITOR)))
                .thenReturn(Map.of(EDITOR, new LockedUser(EDITOR, "editor", "Editor", Role.EDITOR, true)));
        when(queries.updateMode(anyLong(), anyLong(), any(), any())).thenReturn(1);
    }

    @Test
    void usersAreLockedBeforeTheDatasourceIsWritten() {
        service.update(ID, REQUEST);

        InOrder order = inOrder(users, queries, audit);
        order.verify(users).lockForGrant(Set.of(EDITOR));
        order.verify(queries).updateMode(anyLong(), anyLong(), any(), any());
        order.verify(queries).insert(anyLong(), any(), anyLong(), any(), any());
        order.verify(audit).record(any());
    }

    @Test
    void userForeignKeyIsAFieldError() {
        doThrow(Violations.foreignKey("fk_datasource_grant_user_id")).when(queries)
                .insert(anyLong(), any(), anyLong(), any(), any());

        ValidationFailedException e = catchThrowableOfType(ValidationFailedException.class,
                () -> service.update(ID, REQUEST));

        assertThat(e.fieldErrors()).extracting(FieldErrorItem::field, FieldErrorItem::code)
                .containsExactly(tuple("userIds", "NOT_FOUND"));
        verify(transactions).rollback(any());
    }

    @Test
    void datasourceForeignKeyIsNotFound() {
        doThrow(Violations.foreignKey("fk_datasource_grant_datasource_id")).when(queries)
                .insert(anyLong(), any(), anyLong(), any(), any());

        ApiException e = catchThrowableOfType(ApiException.class, () -> service.update(ID, REQUEST));

        assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(e.details()).isEqualTo(new NotFoundDetails(NotFoundDetails.ResourceType.DATASOURCE));
        verify(transactions).rollback(any());
    }

    /** Neither other constraints nor those of the audit insert say anything about the request (架构 §2.13.2). */
    @Test
    void otherViolationsAreNotTranslated() {
        DataIntegrityViolationException check = Violations.of("23514", "ck_something");
        doThrow(check).when(queries).insert(anyLong(), any(), anyLong(), any(), any());
        assertThatThrownBy(() -> service.update(ID, REQUEST)).isSameAs(check);

        reset(queries);
        setUp();
        DataIntegrityViolationException ofTheAudit = Violations.foreignKey("fk_datasource_grant_user_id");
        doThrow(ofTheAudit).when(audit).record(any());
        assertThatThrownBy(() -> service.update(ID, REQUEST)).isSameAs(ofTheAudit);
    }

    /** Deleted after the request was authenticated: there is no name to write into the grants. */
    @Test
    void deletedActorIsUnauthenticatedAndSavesNothing() {
        when(audit.captureOrigin()).thenReturn(AuditOrigin.user(1, null, Role.ADMIN, "203.0.113.9", "req-1"));

        ApiException e = catchThrowableOfType(ApiException.class, () -> service.update(ID, REQUEST));

        assertThat(e.code()).isEqualTo(ErrorCode.UNAUTHENTICATED);
        verifyNoInteractions(queries, users, transactions);
        verify(audit, never()).record(any());
    }
}
