/**
 * Cell-level reports (架构 §2.15, CR-008). No module may depend on this one.
 * Depends on: common, user.api, dataset.api, the public part of query, export.
 *
 * <p>Dependency rules are enforced by {@code org.aibi.ArchitectureTest} (架构 §2.3, §2.4).
 */
package org.aibi.report;
