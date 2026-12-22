package org.aibi.common.audit;

/** Writes the audit log (架构 §2.13). Implemented by the {@code audit} module; business modules inject this interface. */
public interface AuditRecorder {

    /** Joins the caller's transaction (Propagation.MANDATORY); a failure rolls the operation back. */
    void record(AuditEvent event);

    /**
     * Own transaction (REQUIRES_NEW); a failure is logged as audit.write_failed and swallowed. Only for
     * {@code auth} and {@code datasource.metadata}; every other write uses {@link #record}.
     */
    void recordBestEffort(AuditEvent event);

    /**
     * Actor, client IP and request ID of the current thread's request; actor SYSTEM when nobody is signed in.
     * Work handed to a background thread must capture this before the hand-over.
     */
    AuditOrigin captureOrigin();
}
