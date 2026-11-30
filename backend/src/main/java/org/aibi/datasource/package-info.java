/**
 * Datasource aggregate, connections, read-only checks and metadata sync (架构 §2.2).
 * Public part: {@code datasource.api}; {@code pool} and {@code session} are reserved for the query
 * module and a few internal callers (架构 §2.4 rule 2). Depends on: common, user.api.
 *
 * <p>Dependency rules are enforced by {@code org.aibi.ArchitectureTest} (架构 §2.3, §2.4).
 */
package org.aibi.datasource;
