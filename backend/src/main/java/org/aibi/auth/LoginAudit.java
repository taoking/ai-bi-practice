package org.aibi.auth;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import org.aibi.common.audit.AuditAction;
import org.aibi.common.audit.AuditEvent;
import org.aibi.common.audit.AuditOrigin;
import org.aibi.common.audit.AuditRecorder;
import org.aibi.common.audit.AuditTargetType;
import org.aibi.common.error.LogSafeExceptions;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.CurrentUsers;
import org.aibi.user.api.UserProfile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

/**
 * Audit rows of login and logout (PRD US-93, 架构 §2.13.2; keys in openapi {@code AuditLog.details}).
 *
 * <p>Nothing here may make a login or logout fail: {@link AuditRecorder#recordBestEffort} protects the write, this
 * class protects what comes before it (capturing the origin, building the event). Call it outside a transaction.
 *
 * <p>The username as typed is never passed in: people type their password into that field.
 */
@Component
class LoginAudit {

    /** Upper bound of remembered (user, IP) pairs; a pair dropped early costs one more row, nothing else. */
    private static final long MAX_KEYS = 100_000;

    private static final Logger log = LoggerFactory.getLogger(LoginAudit.class);

    private final AuditRecorder recorder;
    private final Clock clock;
    private final Duration window;
    /** When the last row for a disabled account was written. The expiry only frees memory, the stored time decides. */
    private final Cache<DisabledLogin, Instant> disabledLogins;

    LoginAudit(AuditRecorder recorder, LoginProperties properties, Clock clock) {
        this.recorder = recorder;
        this.clock = clock;
        this.window = properties.window();
        this.disabledLogins = Caffeine.newBuilder().maximumSize(MAX_KEYS).expireAfterWrite(window).build();
    }

    /** The actor is the user who just signed in, not whoever the session belonged to before. */
    void succeeded(UserProfile user) {
        build(AuditAction.LOGIN_SUCCEEDED, user.id(), null, here -> AuditEvent
                .withoutTarget(AuditAction.LOGIN_SUCCEEDED, Map.of())
                .withOrigin(AuditOrigin.user(user.id(), user.username(), user.role(), here.clientIp(), here.requestId())))
                .ifPresent(recorder::recordBestEffort);
    }

    /**
     * Wrong password or unknown username. Both write one row, so the response time does not tell them apart (US-04).
     *
     * @param user {@code null} when the username belongs to nobody
     */
    void badCredentials(UserProfile user) {
        failed("BAD_CREDENTIALS", user).ifPresent(recorder::recordBestEffort);
    }

    /**
     * Right password, disabled account. The rate limit does not count these, so only the first one per user and IP in
     * a rate limit window is written; otherwise repeating it would fill the table. The window is taken before the row
     * is written: when that write fails, the row is not made up for within the same window.
     */
    void disabled(UserProfile user, String ip) {
        failed("ACCOUNT_DISABLED", user)
                .filter(event -> firstInWindow(new DisabledLogin(event.targetId(), ip)))
                .ifPresent(recorder::recordBestEffort);
    }

    /**
     * The row of a logout, to be handed to {@link #loggedOut} afterwards. Must be called before the logout handlers:
     * they clear the security context, and with it the actor.
     *
     * @return empty when it could not be built, which is already logged
     */
    Optional<AuditEvent> beforeLogout() {
        return build(AuditAction.LOGOUT, CurrentUsers.find().map(CurrentUser::id).orElse(null), null,
                here -> AuditEvent.withoutTarget(AuditAction.LOGOUT, Map.of()).withOrigin(here));
    }

    void loggedOut(AuditEvent event) {
        recorder.recordBestEffort(event);
    }

    private Optional<AuditEvent> failed(String reason, UserProfile user) {
        boolean known = user != null;
        Long userId = known ? user.id() : null;
        return build(AuditAction.LOGIN_FAILED, null, userId, here -> new AuditEvent(AuditAction.LOGIN_FAILED,
                known ? AuditTargetType.USER : null, userId, known ? user.username() : null,
                Map.of("reason", reason, "userKnown", known),
                // Also when the browser still has a session: whoever failed to sign in is not that user.
                AuditOrigin.anonymous(here.clientIp(), here.requestId())));
    }

    /** Same log line as the recorder's own (架构 §2.10), for a failure before the recorder gets the event. */
    private Optional<AuditEvent> build(AuditAction action, Long actorId, Long targetId,
            Function<AuditOrigin, AuditEvent> event) {
        try {
            return Optional.of(event.apply(recorder.captureOrigin()));
        } catch (RuntimeException e) {
            log.error("audit.write_failed action={} actorId={} targetId={} error={}", action, orDash(actorId),
                    orDash(targetId), e.getClass().getSimpleName(), LogSafeExceptions.redact(e));
            return Optional.empty();
        }
    }

    /** Atomic: of parallel logins exactly one gets {@code true}. Skipped ones do not extend the window. */
    private boolean firstInWindow(DisabledLogin key) {
        Instant now = clock.instant();
        boolean[] first = new boolean[1];
        disabledLogins.asMap().compute(key, (k, last) -> {
            first[0] = last == null || !now.isBefore(last.plus(window));
            return first[0] ? now : last;
        });
        return first[0];
    }

    private static Object orDash(Long id) {
        return id == null ? "-" : id;
    }

    private record DisabledLogin(Long userId, String ip) {
    }
}
