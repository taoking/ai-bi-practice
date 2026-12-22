package org.aibi.audit;

import java.time.Clock;
import java.time.temporal.ChronoUnit;

import org.aibi.common.audit.AuditEvent;
import org.aibi.common.audit.AuditOrigin;
import org.aibi.common.audit.AuditRecorder;
import org.aibi.common.error.LogSafeExceptions;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.CurrentUsers;
import org.aibi.common.web.RequestIdFilter;
import org.aibi.user.api.UserDirectory;
import org.aibi.user.api.UserProfile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** {@link AuditRecorder} on the {@code audit_log} table (架构 §2.13.1, §2.13.2). */
@Service
class JdbcAuditRecorder implements AuditRecorder {

    private static final Logger log = LoggerFactory.getLogger(JdbcAuditRecorder.class);

    /**
     * Upper bound of a best-effort write, so that a locked {@code audit_log} does not block login and logout. Spring
     * passes what is left of it to every statement of the transaction as its query timeout. Waiting for a connection
     * comes before it and has the pool's own limit.
     */
    private static final int BEST_EFFORT_TIMEOUT_SECONDS = 3;

    private final AuditQueries queries;
    private final UserDirectory users;
    private final Clock clock;
    private final TransactionTemplate callersTransaction;
    private final TransactionTemplate ownTransaction;

    JdbcAuditRecorder(AuditQueries queries, UserDirectory users, Clock clock, PlatformTransactionManager transactions) {
        this.queries = queries;
        this.users = users;
        this.clock = clock;
        this.callersTransaction = new TransactionTemplate(transactions);
        this.callersTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_MANDATORY);
        this.ownTransaction = new TransactionTemplate(transactions);
        this.ownTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.ownTransaction.setTimeout(BEST_EFFORT_TIMEOUT_SECONDS);
    }

    @Override
    public void record(AuditEvent event) {
        callersTransaction.executeWithoutResult(status -> insert(event));
    }

    @Override
    public void recordBestEffort(AuditEvent event) {
        // Around the whole transaction: getting a connection and the commit can fail as well.
        try {
            ownTransaction.executeWithoutResult(status -> insert(event));
        } catch (RuntimeException e) {
            log.error("audit.write_failed action={} actorId={} targetId={} error={}", event.action(),
                    orDash(actorId(event)), orDash(event.targetId()), e.getClass().getSimpleName(),
                    LogSafeExceptions.redact(e));
        }
    }

    @Override
    public AuditOrigin captureOrigin() {
        String clientIp = clientIp();
        String requestId = MDC.get(RequestIdFilter.MDC_KEY);
        CurrentUser user = CurrentUsers.find().orElse(null);
        if (user == null) {
            return AuditOrigin.system(clientIp, requestId);
        }
        // The user can have been deleted since the request was authenticated; that must not block the write.
        String username = users.findProfile(user.id()).map(UserProfile::username).orElse(null);
        return AuditOrigin.user(user.id(), username, user.role(), clientIp, requestId);
    }

    private void insert(AuditEvent event) {
        AuditOrigin origin = event.origin() != null ? event.origin() : captureOrigin();
        queries.insert(event, origin, clock.instant().truncatedTo(ChronoUnit.MICROS));
    }

    /** Same source as the login rate limit (ADR-004 rule 13); {@code null} when the thread serves no request. */
    private static String clientIp() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
                ? attributes.getRequest().getRemoteAddr() : null;
    }

    /** Without a database lookup, which may be what just failed. */
    private static Long actorId(AuditEvent event) {
        return event.origin() != null ? event.origin().actorId() : CurrentUsers.find().map(CurrentUser::id).orElse(null);
    }

    private static Object orDash(Long id) {
        return id == null ? "-" : id;
    }
}
