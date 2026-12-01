package org.aibi.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.reference.ReferenceRegistry;
import org.aibi.common.reference.ResourceInUseDetails;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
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
    private UserService service;

    @BeforeEach
    void setUp() {
        service = new UserService(users, queries, mock(PasswordEncoder.class), Clock.systemUTC(),
                new ReferenceRegistry(List.of()));
        when(users.findById(TARGET)).thenReturn(Optional.of(new User(TARGET, "viewer7", "Viewer", Role.VIEWER, true,
                "{bcrypt}x", Instant.EPOCH, 0, 3L, Instant.EPOCH, Instant.EPOCH)));
    }

    @Test
    void foreignKeyViolationOnDeleteIsResourceInUseWithoutList() {
        DataIntegrityViolationException fk = violation("23503");
        doThrow(fk).when(users).deleteById(TARGET);

        ApiException ex = catchThrowableOfType(ApiException.class, () -> service.delete(TARGET, ADMIN));

        assertThat(ex.code()).isEqualTo(ErrorCode.RESOURCE_IN_USE);
        assertThat(ex.getMessage()).isEqualTo(UserService.IN_USE_MESSAGE);
        assertThat(ex.details()).isSameAs(ResourceInUseDetails.UNKNOWN);
        assertThat(ex.getCause()).isSameAs(fk);
    }

    @Test
    void otherIntegrityViolationOnDeleteIsRethrown() {
        DataIntegrityViolationException check = violation("23514");
        doThrow(check).when(users).deleteById(TARGET);

        assertThatThrownBy(() -> service.delete(TARGET, ADMIN)).isSameAs(check);
    }

    /** As Spring translates it: the driver's SQLException with its SQLState is the cause. */
    static DataIntegrityViolationException violation(String sqlState) {
        return new DataIntegrityViolationException("violation", new SQLException("violation", sqlState));
    }
}
