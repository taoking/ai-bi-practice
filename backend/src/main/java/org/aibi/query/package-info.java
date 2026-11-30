/**
 * The only module that accesses user data (ADR-002, 架构 §2.6). Public part: {@code QueryService},
 * {@code request}, {@code result}, {@code spec}, {@code spi}. Depends on: common, datasource.api,
 * datasource.pool, datasource.session.
 *
 * <p>Dependency rules are enforced by {@code org.aibi.ArchitectureTest} (架构 §2.3, §2.4).
 */
package org.aibi.query;
