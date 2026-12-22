package org.aibi.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import org.aibi.common.audit.AuditAction;
import org.aibi.common.audit.AuditEvent;
import org.aibi.common.audit.AuditOrigin;
import org.aibi.common.audit.AuditTargetType;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.aibi.common.web.RequestIdFilter;
import org.aibi.user.api.UserDirectory;
import org.aibi.user.api.UserProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.MDC;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Where {@code captureOrigin} takes its values from, and failures of {@code recordBestEffort} that a healthy database
 * does not produce. Everything that needs real transactions is in {@link JdbcAuditRecorderIT}.
 */
@ExtendWith(OutputCaptureExtension.class)
class JdbcAuditRecorderTest {

    private static final long USER_ID = 7;

    private final AuditQueries queries = mock(AuditQueries.class);
    private final UserDirectory users = mock(UserDirectory.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final JdbcAuditRecorder recorder =
            new JdbcAuditRecorder(queries, users, Clock.systemUTC(), transactions);

    @AfterEach
    void clearThread() {
        SecurityContextHolder.clearContext();
        RequestContextHolder.resetRequestAttributes();
        MDC.clear();
    }

    // ---- captureOrigin (架构 §2.13.1) --------------------------------------------------------------

    @Test
    void signedInUserInARequest() {
        signIn(Role.EDITOR);
        inRequest("203.0.113.9", "req-1");
        // The role comes from the request's CurrentUser, not from the profile read later.
        when(users.findProfile(USER_ID)).thenReturn(Optional.of(new UserProfile(USER_ID, "alice", "Alice", Role.VIEWER)));

        assertThat(recorder.captureOrigin())
                .isEqualTo(AuditOrigin.user(USER_ID, "alice", Role.EDITOR, "203.0.113.9", "req-1"));
    }

    @Test
    void userDeletedMeanwhileHasNoUsername() {
        signIn(Role.ADMIN);
        inRequest("203.0.113.9", "req-1");
        when(users.findProfile(USER_ID)).thenReturn(Optional.empty());

        assertThat(recorder.captureOrigin())
                .isEqualTo(AuditOrigin.user(USER_ID, null, Role.ADMIN, "203.0.113.9", "req-1"));
    }

    @Test
    void nobodySignedInIsSystemNotAnonymous() {
        inRequest("203.0.113.9", "req-1");

        assertThat(recorder.captureOrigin()).isEqualTo(AuditOrigin.system("203.0.113.9", "req-1"));
        verifyNoInteractions(users);
    }

    @Test
    void outsideARequestThereIsNoIpAndNoRequestId() {
        assertThat(recorder.captureOrigin()).isEqualTo(AuditOrigin.system(null, null));
    }

    @Test
    void anotherThreadDoesNotSeeTheRequest() {
        signIn(Role.ADMIN);
        inRequest("203.0.113.9", "req-1");

        assertThat(CompletableFuture.supplyAsync(recorder::captureOrigin).join())
                .isEqualTo(AuditOrigin.system(null, null));
    }

    // ---- recordBestEffort --------------------------------------------------------------------------

    @Test
    void noConnectionIsLoggedAndSwallowed(CapturedOutput output) {
        when(transactions.getTransaction(any())).thenThrow(new CannotCreateTransactionException("no connection",
                new SQLException("driver text")));

        assertThatCode(() -> recorder.recordBestEffort(AuditEvent
                .of(AuditAction.LOGIN_FAILED, AuditTargetType.USER, 12, "bob", Map.of("reason", "detail-value"))
                .withOrigin(AuditOrigin.anonymous("203.0.113.9", "req-1")))).doesNotThrowAnyException();

        assertThat(output.getAll()).contains("ERROR", "audit.write_failed action=LOGIN_FAILED actorId=- targetId=12"
                + " error=CannotCreateTransactionException")
                .doesNotContain("detail-value", "driver text");
        verify(queries, never()).insert(any(), any(), any());
    }

    @Test
    void failedCommitIsLoggedAndSwallowed(CapturedOutput output) {
        doThrow(new TransactionSystemException("commit failed")).when(transactions).commit(any());

        assertThatCode(() -> recorder.recordBestEffort(AuditEvent.withoutTarget(AuditAction.LOGOUT, Map.of())
                .withOrigin(AuditOrigin.user(USER_ID, "alice", Role.VIEWER, null, null)))).doesNotThrowAnyException();

        assertThat(output.getAll())
                .contains("audit.write_failed action=LOGOUT actorId=7 targetId=- error=TransactionSystemException");
    }

    /** Without an explicit origin the lookup happens inside the call, so it is protected too; the ID is still known. */
    @Test
    void failedUserLookupInsideTheCallIsLoggedAndSwallowed(CapturedOutput output) {
        signIn(Role.ADMIN);
        when(users.findProfile(USER_ID)).thenThrow(new DataAccessResourceFailureException("lookup failed"));

        assertThatCode(() -> recorder.recordBestEffort(AuditEvent.withoutTarget(AuditAction.LOGOUT, Map.of())))
                .doesNotThrowAnyException();

        assertThat(output.getAll()).contains(
                "audit.write_failed action=LOGOUT actorId=7 targetId=- error=DataAccessResourceFailureException");
    }

    /** As documented on the interface: what the caller does before the call is not protected. */
    @Test
    void captureOriginItselfThrows() {
        signIn(Role.ADMIN);
        when(users.findProfile(USER_ID)).thenThrow(new DataAccessResourceFailureException("lookup failed"));

        assertThatThrownBy(recorder::captureOrigin).isInstanceOf(DataAccessResourceFailureException.class);
    }

    @Test
    void detailsAreNotPrinted() {
        assertThat(new AuditDetails(Map.of("host", "detail-value"))).asString().isEqualTo("AuditDetails[***]");
    }

    private static void signIn(Role role) {
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                new CurrentUser(USER_ID, role), null, List.of()));
    }

    private static void inRequest(String ip, String requestId) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr(ip);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        MDC.put(RequestIdFilter.MDC_KEY, requestId);
    }
}
