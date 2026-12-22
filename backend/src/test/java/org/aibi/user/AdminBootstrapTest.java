package org.aibi.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Map;

import org.aibi.common.audit.AuditAction;
import org.aibi.common.audit.AuditEvent;
import org.aibi.common.audit.AuditRecorder;
import org.aibi.common.audit.AuditTargetType;
import org.aibi.common.security.Role;
import org.aibi.support.MutableClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * PRD US-01 decisions of {@link AdminBootstrap}. {@code AdminBootstrapIT} shows that a failure here really
 * stops the application.
 */
@ExtendWith(OutputCaptureExtension.class)
class AdminBootstrapTest {

    private static final String PASSWORD = "Admin-pass-1";

    private final UserRepository users = mock(UserRepository.class);
    private final PasswordEncoder passwords = PasswordEncoderFactories.createDelegatingPasswordEncoder();
    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-01T08:00:00.123456789Z"));
    private final AuditRecorder audit = mock(AuditRecorder.class);

    @Test
    void emptyTableCreatesAnEnabledAdminWithABcryptHash() {
        when(users.count()).thenReturn(0L);
        when(users.save(any())).thenAnswer(call -> withId(call.getArgument(0), 7));

        bootstrap("Admin", PASSWORD).afterSingletonsInstantiated();

        ArgumentCaptor<User> saved = ArgumentCaptor.forClass(User.class);
        verify(users).save(saved.capture());
        User admin = saved.getValue();
        assertThat(admin.id()).isNull();
        assertThat(admin.username()).isEqualTo("Admin");
        assertThat(admin.displayName()).isEqualTo("Admin");
        assertThat(admin.role()).isEqualTo(Role.ADMIN);
        assertThat(admin.enabled()).isTrue();
        assertThat(admin.sessionEpoch()).isZero();
        assertThat(admin.version()).isNull();
        assertThat(admin.passwordHash()).startsWith("{bcrypt}");
        assertThat(passwords.matches(PASSWORD, admin.passwordHash())).isTrue();
        // Truncated to microseconds, the precision of timestamptz (数据模型 §2 rule 2).
        assertThat(admin.createdAt()).isEqualTo(Instant.parse("2026-12-01T08:00:00.123456Z"))
                .isEqualTo(admin.updatedAt()).isEqualTo(admin.passwordChangedAt());
        verify(audit).record(AuditEvent.of(AuditAction.USER_CREATED, AuditTargetType.USER, 7, "Admin",
                Map.of("role", "ADMIN", "bootstrap", true)));
    }

    @Test
    void existingUsersMeanTheVariablesAreIgnored() {
        when(users.count()).thenReturn(1L);

        bootstrap("other", "Other-pass-2").afterSingletonsInstantiated();
        // Not even checked: missing or invalid values do not matter once users exist.
        bootstrap(null, "short").afterSingletonsInstantiated();

        verify(users, never()).save(any());
        verifyNoInteractions(audit);
    }

    @ParameterizedTest
    @CsvSource(nullValues = "NULL", value = {
        "NULL,   Admin-pass-1, 缺少环境变量 BI_ADMIN_USERNAME",
        "'  ',   Admin-pass-1, 缺少环境变量 BI_ADMIN_USERNAME",
        "admin,  NULL,         缺少环境变量 BI_ADMIN_PASSWORD",
        "admin,  '',           缺少环境变量 BI_ADMIN_PASSWORD",
        "ad,     Admin-pass-1, BI_ADMIN_USERNAME 不合规",
        "adm in, Admin-pass-1, BI_ADMIN_USERNAME 不合规",
        "admin,  short1,       BI_ADMIN_PASSWORD 不合规",
        "admin,  onlyletters,  BI_ADMIN_PASSWORD 不合规",
    })
    void missingOrInvalidVariableFailsAndNamesIt(String username, String password, String expected) {
        when(users.count()).thenReturn(0L);

        Throwable failure = catchThrowable(() -> bootstrap(username, password).afterSingletonsInstantiated());

        assertThat(failure).isInstanceOf(AdminBootstrap.AdminBootstrapException.class).hasMessageContaining(expected);
        verify(users, never()).save(any());
        verifyNoInteractions(audit);
    }

    @Test
    void bothMissingNamesBoth() {
        when(users.count()).thenReturn(0L);

        assertThat(catchThrowable(() -> bootstrap(null, null).afterSingletonsInstantiated()))
                .hasMessageContainingAll("BI_ADMIN_USERNAME", "BI_ADMIN_PASSWORD");
    }

    @Test
    void invalidPasswordIsNeverLogged(CapturedOutput output) {
        when(users.count()).thenReturn(0L);

        Throwable failure = catchThrowable(() -> bootstrap("admin", "Weakpassword").afterSingletonsInstantiated());

        assertThat(failure).hasMessageContaining("BI_ADMIN_PASSWORD").hasMessageNotContaining("Weakpassword");
        assertThat(output.getAll()).contains("BI_ADMIN_PASSWORD").doesNotContain("Weakpassword");
    }

    private AdminBootstrap bootstrap(String username, String password) {
        return new AdminBootstrap(users, passwords, new AdminBootstrapProperties(username, password), clock, audit,
                new TransactionTemplate(mock(PlatformTransactionManager.class)));
    }

    /** What the repository returns after the insert. */
    private static User withId(User user, long id) {
        return new User(id, user.username(), user.displayName(), user.role(), user.enabled(), user.passwordHash(),
                user.passwordChangedAt(), user.sessionEpoch(), 0L, user.createdAt(), user.updatedAt());
    }
}
