package org.aibi.common.audit;

/** Writes the audit log (架构 §2.13). Implemented by the {@code audit} module; business modules inject this interface. */
public interface AuditRecorder {

    /** Joins the caller's transaction (Propagation.MANDATORY); a failure rolls the operation back. */
    void record(AuditEvent event);

    /**
     * Own transaction (REQUIRES_NEW); a failure is logged as audit.write_failed and swallowed. Only for login and
     * logout in {@code auth}, and for the row that ends a failed sync in {@code datasource.metadata}; the start and
     * the successful end of a sync, and every other write, use {@link #record}.
     *
     * <p>Call it outside a transaction. Inside one it needs a second metadata database connection while the caller
     * holds the first; when the pool is exhausted, it waits until the connection timeout and the row is lost.
     *
     * <p>Once it has a connection, the write is given up after 3 seconds, for example when {@code audit_log} is
     * locked: the row is lost like in any other failure. Waiting for the connection is not part of the 3 seconds.
     *
     * <p>Only this call is protected. Exceptions from {@link #captureOrigin} or from building the {@link AuditEvent}
     * are thrown in the caller, which must handle them itself if they must not affect the operation.
     */
    void recordBestEffort(AuditEvent event);

    /**
     * Actor, client IP and request ID of the current thread's request; actor SYSTEM when nobody is signed in.
     * Work handed to a background thread must capture this before the hand-over.
     */
    AuditOrigin captureOrigin();
}
