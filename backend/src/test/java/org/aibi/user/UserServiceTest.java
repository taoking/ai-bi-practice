package org.aibi.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.aibi.common.audit.AuditRecorder;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.reference.ReferenceRegistry;
import org.aibi.common.reference.ResourceInUseDetails;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.aibi.support.Violations;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * The foreign-key fallback of deleting a user (PRD US-05, US-72, 架构 §2.5.4 delete direction): a resource given to
 * the user after the reference check makes the delete hit {@code fk_*_owner_id}. The race itself cannot be timed in
 * an integration test, so the repository throws what PostgreSQL would (PR #80 review).
 */
class UserServiceTest {

    private static final long TARGET = 7;
    private static final CurrentUser ADMIN = new CurrentUser(1, Role.ADMIN);

    private final UserRepository users = mock(UserRepository.class);
    private final UserQueries queries = mock(UserQueries.class);
    private final AuditRecorder audit = mock(AuditRecorder.class);
    private UserService service;

    @BeforeEach
    void setUp() {
        service = new UserService(users, queries, mock(PasswordEncoder.class), Clock.systemUTC(),
                new ReferenceRegistry(List.of()), audit);
        when(users.findById(TARGET)).thenReturn(Optional.of(new User(TARGET, "viewer7", "Viewer", Role.VIEWER, true,
                "{bcrypt}x", Instant.EPOCH, 0, 3L, Instant.EPOCH, Instant.EPOCH)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"fk_datasource_owner_id", "fk_dataset_owner_id", "fk_chart_owner_id",
        "fk_dashboard_owner_id", "fk_report_owner_id"})
    void foreignKeyViolationOnDeleteIsResourceInUseWithoutList(String constraint) {
        DataIntegrityViolationException fk = Violations.foreignKey(constraint);
        doThrow(fk).when(users).deleteById(TARGET);

        ApiException ex = catchThrowableOfType(ApiException.class, () -> service.delete(TARGET, ADMIN));

        assertThat(ex.code()).isEqualTo(ErrorCode.RESOURCE_IN_USE);
        assertThat(ex.getMessage()).isEqualTo(UserService.IN_USE_MESSAGE);
        assertThat(ex.details()).isSameAs(ResourceInUseDetails.UNKNOWN);
        assertThat(ex.getCause()).isSameAs(fk);
        verifyNoInteractions(audit);
    }

    @Test
    void otherIntegrityViolationOnDeleteIsRethrown() {
        DataIntegrityViolationException check = Violations.of("23514", "ck_something");
        doThrow(check).when(users).deleteById(TARGET);

        assertThatThrownBy(() -> service.delete(TARGET, ADMIN)).isSameAs(check);
    }

    /** A constraint violation of the audit insert must not be reported as a problem of the request (架构 §2.13.2). */
    @Test
    void foreignKeyViolationOfTheAuditInsertIsNotResourceInUse() {
        DataIntegrityViolationException fk = Violations.foreignKey("fk_dataset_owner_id");
        doThrow(fk).when(audit).record(any());

        assertThatThrownBy(() -> service.delete(TARGET, ADMIN)).isSameAs(fk);
        verify(users).deleteById(TARGET);
    }

    @Test
    void duplicateKeyOfTheAuditInsertIsNotDuplicateName() {
        DuplicateKeyException duplicate = new DuplicateKeyException("audit");
        User saved = users.findById(TARGET).orElseThrow();
        when(users.save(any())).thenReturn(saved);
        doThrow(duplicate).when(audit).record(any());

        assertThatThrownBy(() -> service.create(new UserRequests.Create("viewer7", "Viewer", Role.VIEWER, "Pass-word-1")))
                .isSameAs(duplicate);
    }
}
