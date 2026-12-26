/**
 * Tabular {@code .xlsx} export (架构 §2.16, CR-008 §6.3, ADR-009).
 * Depends on: common only. Only {@code report} may depend on this module in Sprint 2; this is the only module
 * allowed to depend on Apache POI.
 *
 * <p>Dependency rules are enforced by {@code org.aibi.ArchitectureTest} (架构 §2.3, §2.4).
 */
package org.aibi.export;
