package org.aibi.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.ZoneId;
import java.util.Optional;

import jakarta.servlet.http.HttpSession;

import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.aibi.common.time.ServerTimeZone;
import org.aibi.support.MutableClock;
import org.aibi.user.api.AuthInfo;
import org.aibi.user.api.LoginCheck;
import org.aibi.user.api.UserDirectory;
import org.aibi.user.api.UserProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;

/** ADR-004 rule 7 with the #22 revision: the session check, and the login/disable race of 架构 §2.5.2. */
class DirectorySessionUserResolverTest {

    private final UserDirectory users = mock(UserDirectory.class);
    private final DirectorySessionUserResolver resolver = new DirectorySessionUserResolver(users);

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void sameEpochAndEnabledGivesTheUserWithTheRoleFromTheDatabase() {
        when(users.findAuthInfo(7)).thenReturn(Optional.of(new AuthInfo(7, Role.VIEWER, true, 3)));

        assertThat(resolver.resolve(principal(7, 3))).contains(new CurrentUser(7, Role.VIEWER));
    }

    @Test
    void missingUserIsRevoked() {
        when(users.findAuthInfo(7)).thenReturn(Optional.empty());

        assertThat(resolver.resolve(principal(7, 0))).isEmpty();
    }

    @Test
    void disabledUserIsRevoked() {
        when(users.findAuthInfo(7)).thenReturn(Optional.of(new AuthInfo(7, Role.ADMIN, false, 0)));

        assertThat(resolver.resolve(principal(7, 0))).isEmpty();
    }

    /** Disabled and enabled again (or password reset): enabled, but the epoch moved on. */
    @Test
    void differentEpochIsRevokedEvenWhenEnabled() {
        when(users.findAuthInfo(7)).thenReturn(Optional.of(new AuthInfo(7, Role.ADMIN, true, 1)));

        assertThat(resolver.resolve(principal(7, 0))).isEmpty();
    }

    /**
     * 架构 §2.5.2: the login thread reads enabled = true and epoch 0, then a disable commits (epoch 1) before the
     * session is stored. The session must carry epoch 0 from the login read, so its next request is revoked.
     */
    @Test
    void loginRacingADisableYieldsARevokedSession() {
        UserProfile profile = new UserProfile(7, "alice", "Alice", Role.EDITOR);
        when(users.checkLogin(anyString(), anyString())).thenReturn(new LoginCheck.Accepted(profile, 0));
        // What any later read sees: the disable has committed.
        when(users.findAuthInfo(7)).thenReturn(Optional.of(new AuthInfo(7, Role.EDITOR, false, 1)));
        LoginProperties limits = new LoginProperties(5, 20, 15);
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T08:00:00Z"));
        AuthService auth = new AuthService(users, new LoginRateLimiter(limits, clock),
                new LoginAudit(new RecordingAuditRecorder(), limits, clock), SecurityConfig.csrfTokenRepository(false),
                clock, new ServerTimeZone(ZoneId.of("Asia/Shanghai")), "BI_SESSION", false);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/auth/login");

        CurrentUserResponse response = auth.login(new LoginRequest("alice", "Alice-pass-1"), request, new MockHttpServletResponse());

        assertThat(response).isEqualTo(new CurrentUserResponse(7, "alice", "Alice", Role.EDITOR, "Asia/Shanghai"));
        SessionPrincipal stored = storedPrincipal(request.getSession(false));
        assertThat(stored.userId()).isEqualTo(7);
        assertThat(stored.sessionEpoch()).isZero();
        assertThat(stored.authenticatedAt()).isEqualTo(Instant.parse("2026-12-01T08:00:00Z"));
        assertThat(resolver.resolve(stored)).isEmpty();
    }

    private static SessionPrincipal storedPrincipal(HttpSession session) {
        assertThat(session).isNotNull();
        SecurityContext context = (SecurityContext) session.getAttribute(
                HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
        assertThat(context.getAuthentication().getAuthorities()).as("no role in the session").isEmpty();
        return (SessionPrincipal) context.getAuthentication().getPrincipal();
    }

    private static SessionPrincipal principal(long id, long epoch) {
        return new SessionPrincipal(id, Instant.parse("2026-12-01T08:00:00Z"), epoch);
    }
}
