package org.aibi.auth;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.aibi.common.audit.AuditEvent;
import org.aibi.common.audit.AuditOrigin;
import org.aibi.common.audit.AuditRecorder;
import org.aibi.common.security.CurrentUsers;

/** Keeps the events of {@code recordBestEffort}; {@code captureOrigin} reads the security context like the real one. */
final class RecordingAuditRecorder implements AuditRecorder {

    static final String IP = "203.0.113.68";
    static final String REQUEST_ID = "req-68";

    final List<AuditEvent> events = new CopyOnWriteArrayList<>();
    /** Thrown by {@link #captureOrigin} when set. */
    volatile RuntimeException captureFailure;
    /** Returned by {@link #captureOrigin} instead of an origin, to make building the event fail. */
    volatile boolean captureNull;

    @Override
    public void record(AuditEvent event) {
        throw new AssertionError("login and logout have no transaction to join");
    }

    @Override
    public void recordBestEffort(AuditEvent event) {
        events.add(event);
    }

    @Override
    public AuditOrigin captureOrigin() {
        if (captureFailure != null) {
            throw captureFailure;
        }
        if (captureNull) {
            return null;
        }
        return CurrentUsers.find().map(user -> AuditOrigin.user(user.id(), "user" + user.id(), user.role(), IP, REQUEST_ID))
                .orElseGet(() -> AuditOrigin.system(IP, REQUEST_ID));
    }
}
