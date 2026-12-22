/**
 * Audit log (架构 §2.13, CR-005): the only module that reads or writes the {@code audit_log} table. Business modules
 * use the interface in {@code common.audit}; no module may depend on this one.
 * Depends on: common, user.api.
 *
 * <p>Dependency rules are enforced by {@code org.aibi.ArchitectureTest} (架构 §2.3, §2.4).
 */
package org.aibi.audit;
