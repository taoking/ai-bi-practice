/**
 * What business modules need to write the audit log (架构 §2.13, CR-005): {@link org.aibi.common.audit.AuditRecorder}
 * and the types it takes. Interface and types only; the implementation is in the {@code audit} module, which no
 * module depends on. {@link org.aibi.common.audit.SqlFingerprint} stands in for SQL text that must not be stored.
 */
package org.aibi.common.audit;
