package org.aibi.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.aibi.common.audit.AuditAction;
import org.aibi.common.audit.AuditEvent;
import org.aibi.common.audit.AuditOrigin;
import org.aibi.common.audit.AuditTargetType;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.aibi.common.time.ServerTimeZone;
import org.aibi.support.MutableClock;
import org.aibi.user.api.LoginCheck;
import org.aibi.user.api.UserDirectory;
import org.aibi.user.api.UserProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * Audit events of {@link AuthService} without HTTP and database: the window for disabled accounts, and what happens
 * when the origin cannot be captured or the event cannot be built (架构 §2.13.2). The rows are in {@code AuthAuditIT}.
 */
@ExtendWith(OutputCaptureExtension.class)
class LoginAuditTest {

    private static final String IP = "198.51.100.7";
    private static final String TYPED = "Typed-into-username";
    private static final UserProfile ALICE = new UserProfile(7, "Alice", "Alice Wang", Role.EDITOR);
    private static final UserProfile BOB = new UserProfile(8, "bob", "Bob", Role.VIEWER);

    private static final ServerTimeZone TIME_ZONE = new ServerTimeZone(ZoneId.of("Asia/Shanghai"));

    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-01T08:00:00Z"));
    private final UserDirectory users = Mockito.mock(UserDirectory.class);
    private final RecordingAuditRecorder recorder = new RecordingAuditRecorder();
    private final LoginProperties limits = new LoginProperties(3, 100, 10);
    private final AuthService auth = new AuthService(users, new LoginRateLimiter(limits, clock),
            new LoginAudit(recorder, limits, clock), SecurityConfig.csrfTokenRepository(false), clock, TIME_ZONE,
            "BI_SESSION", false);

    @BeforeEach
    @AfterEach
    void signedOut() {
        SecurityContextHolder.clearContext();
    }

    // ---- events ------------------------------------------------------------------------------------

    /** A second login on a session of somebody else: the actor is the new user. */
    @Test
    void successIsRecordedForTheUserWhoSignedIn() {
        signedInAs(BOB);
        answer(new LoginCheck.Accepted(ALICE, 0));

        login(IP);

        assertThat(recorder.events).containsExactly(AuditEvent.withoutTarget(AuditAction.LOGIN_SUCCEEDED, Map.of())
                .withOrigin(AuditOrigin.user(7, "Alice", Role.EDITOR, RecordingAuditRecorder.IP,
                        RecordingAuditRecorder.REQUEST_ID)));
    }

    /** The failed attempt is anonymous even when the browser still has a session. */
    @Test
    void failureIsAnonymousAndNamesOnlyAKnownUser() {
        signedInAs(BOB);
        answer(new LoginCheck.BadCredentials(ALICE));
        assertThat(loginError(IP)).isEqualTo(ErrorCode.BAD_CREDENTIALS);
        answer(new LoginCheck.BadCredentials(null));
        assertThat(loginError(IP)).isEqualTo(ErrorCode.BAD_CREDENTIALS);

        AuditOrigin anonymous = AuditOrigin.anonymous(RecordingAuditRecorder.IP, RecordingAuditRecorder.REQUEST_ID);
        assertThat(recorder.events).containsExactly(
                AuditEvent.of(AuditAction.LOGIN_FAILED, AuditTargetType.USER, 7, "Alice",
                        Map.of("reason", "BAD_CREDENTIALS", "userKnown", true)).withOrigin(anonymous),
                AuditEvent.withoutTarget(AuditAction.LOGIN_FAILED,
                        Map.of("reason", "BAD_CREDENTIALS", "userKnown", false)).withOrigin(anonymous));
    }

    @Test
    void databaseErrorDuringTheCheckIsNotAFailedLogin() {
        Mockito.when(users.checkLogin(Mockito.any(), Mockito.any()))
                .thenThrow(new DataAccessResourceFailureException("down"));

        catchThrowableOfType(DataAccessResourceFailureException.class, () -> login(IP));

        assertThat(recorder.events).isEmpty();
    }

    /** The actor is taken before the handlers clear the security context; the row is written after them. */
    @Test
    void logoutIsRecordedForTheUserWhoSignedOut() {
        signedInAs(ALICE);

        auth.logout(request(IP), new MockHttpServletResponse());

        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        assertThat(recorder.events).containsExactly(AuditEvent.withoutTarget(AuditAction.LOGOUT, Map.of())
                .withOrigin(AuditOrigin.user(7, "user7", Role.EDITOR, RecordingAuditRecorder.IP,
                        RecordingAuditRecorder.REQUEST_ID)));
    }

    // ---- disabled accounts: one row per user, IP and window ----------------------------------------

    @Test
    void repeatedDisabledLoginIsRecordedOncePerWindow() {
        answer(new LoginCheck.Disabled(ALICE));

        assertThat(loginError(IP)).isEqualTo(ErrorCode.ACCOUNT_DISABLED);
        clock.advance(Duration.ofMinutes(9));
        assertThat(loginError(IP)).isEqualTo(ErrorCode.ACCOUNT_DISABLED);
        clock.advance(Duration.ofSeconds(59));
        assertThat(loginError(IP)).isEqualTo(ErrorCode.ACCOUNT_DISABLED);
        assertThat(recorder.events).hasSize(1).first().satisfies(event -> {
            assertThat(event.details()).isEqualTo(Map.of("reason", "ACCOUNT_DISABLED", "userKnown", true));
            assertThat(event.targetName()).isEqualTo("Alice");
        });

        // Ten minutes after the recorded one: the skipped ones did not extend the window.
        clock.advance(Duration.ofSeconds(1));
        assertThat(loginError(IP)).isEqualTo(ErrorCode.ACCOUNT_DISABLED);
        assertThat(loginError(IP)).isEqualTo(ErrorCode.ACCOUNT_DISABLED);
        assertThat(recorder.events).hasSize(2);
    }

    @Test
    void otherUserAndOtherIpHaveTheirOwnWindow() {
        answer(new LoginCheck.Disabled(ALICE));
        loginError(IP);
        loginError("198.51.100.8");
        answer(new LoginCheck.Disabled(BOB));
        loginError(IP);
        loginError(IP);

        assertThat(recorder.events).extracting(AuditEvent::targetId).containsExactly(7L, 7L, 8L);
    }

    /** The window is for the disabled answer only: wrong passwords are limited by the rate limit. */
    @Test
    void wrongPasswordsForADisabledAccountAreAllRecorded() {
        answer(new LoginCheck.Disabled(ALICE));
        loginError(IP);
        answer(new LoginCheck.BadCredentials(ALICE));
        loginError(IP);
        loginError(IP);

        assertThat(recorder.events).extracting(event -> event.details().get("reason"))
                .containsExactly("ACCOUNT_DISABLED", "BAD_CREDENTIALS", "BAD_CREDENTIALS");
    }

    @Test
    void parallelDisabledLoginsLeaveOneRow() throws Exception {
        int threads = 20;
        LoginAudit audit = new LoginAudit(recorder, limits, clock);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> results = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    audit.disabled(ALICE, IP);
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> result : results) {
                result.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(recorder.events).hasSize(1);
    }

    // ---- capturing the origin or building the event fails ------------------------------------------

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void loginSucceedsWithoutItsRow(boolean captureThrows, CapturedOutput output) {
        breakAudit(captureThrows);
        answer(new LoginCheck.Accepted(ALICE, 0));
        MockHttpServletRequest request = request(IP);

        CurrentUserResponse response = auth.login(new LoginRequest(TYPED, "x"), request, new MockHttpServletResponse());

        assertThat(response).isEqualTo(CurrentUserResponse.of(ALICE, TIME_ZONE));
        assertThat(request.getSession(false).getAttribute("SPRING_SECURITY_CONTEXT")).isNotNull();
        assertWriteFailed(output, "LOGIN_SUCCEEDED", "7", "-", captureThrows);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void failedLoginsAnswerAndCountTheSame(boolean captureThrows, CapturedOutput output) {
        breakAudit(captureThrows);

        answer(new LoginCheck.Disabled(ALICE));
        assertThat(loginError(IP)).isEqualTo(ErrorCode.ACCOUNT_DISABLED);
        assertWriteFailed(output, "LOGIN_FAILED", "-", "7", captureThrows);

        answer(new LoginCheck.BadCredentials(null));
        for (int i = 0; i < 3; i++) {
            assertThat(loginError(IP)).isEqualTo(ErrorCode.BAD_CREDENTIALS);
        }
        assertThat(loginError(IP)).isEqualTo(ErrorCode.LOGIN_RATE_LIMITED);
        assertWriteFailed(output, "LOGIN_FAILED", "-", "-", captureThrows);
        assertThat(output.getAll()).doesNotContain(TYPED);
    }

    @Test
    void disabledLoginThatCouldNotBeBuiltDoesNotUseUpTheWindow() {
        answer(new LoginCheck.Disabled(ALICE));
        breakAudit(true);
        loginError(IP);
        recorder.captureFailure = null;

        loginError(IP);

        assertThat(recorder.events).hasSize(1);
    }

    @Test
    void logoutSucceedsWithoutItsRow(CapturedOutput output) {
        breakAudit(true);
        signedInAs(ALICE);
        MockHttpServletRequest request = request(IP);
        MockHttpSession session = (MockHttpSession) request.getSession(true);

        auth.logout(request, new MockHttpServletResponse());

        assertThat(session.isInvalid()).isTrue();
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        assertThat(output.getAll()).contains("auth.logout userId=7");
        assertWriteFailed(output, "LOGOUT", "7", "-", true);
    }

    // ---- helpers -----------------------------------------------------------------------------------

    private void breakAudit(boolean captureThrows) {
        if (captureThrows) {
            // Reading the actor's name is a database access; its message can carry row data.
            recorder.captureFailure = new DataAccessResourceFailureException("row-data-in-message");
        } else {
            recorder.captureNull = true;
        }
    }

    private void assertWriteFailed(CapturedOutput output, String action, String actorId, String targetId,
            boolean captureThrows) {
        assertThat(recorder.events).isEmpty();
        assertThat(output.getAll().lines().filter(line -> line.contains("audit.write_failed")))
                .anySatisfy(line -> assertThat(line).contains("ERROR").contains("audit.write_failed action=" + action
                        + " actorId=" + actorId + " targetId=" + targetId + " error="
                        + (captureThrows ? "DataAccessResourceFailureException" : "NullPointerException")));
        assertThat(output.getAll()).doesNotContain("row-data-in-message");
    }

    private void answer(LoginCheck check) {
        Mockito.when(users.checkLogin(Mockito.any(), Mockito.any())).thenReturn(check);
    }

    private static void signedInAs(UserProfile user) {
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                new CurrentUser(user.id(), user.role()), null, List.of()));
    }

    private void login(String ip) {
        auth.login(new LoginRequest(TYPED, "x"), request(ip), new MockHttpServletResponse());
    }

    private ErrorCode loginError(String ip) {
        return Optional.ofNullable(catchThrowableOfType(ApiException.class, () -> login(ip))).orElseThrow().code();
    }

    private static MockHttpServletRequest request(String ip) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/auth/login");
        request.setRemoteAddr(ip);
        return request;
    }
}
