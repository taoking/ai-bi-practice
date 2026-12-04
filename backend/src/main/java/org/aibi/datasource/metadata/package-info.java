/**
 * Metadata sync and the table tree (PRD US-16, 架构 §2.7.4, 数据模型 §3.3-§3.5, §4): reads schemas, tables, views and
 * columns of a datasource over a pooled connection inside {@code ReadOnlySession} and keeps them in the metadata
 * database. The sync state is system-written and never changes the datasource's {@code version} or
 * {@code updatedAt} (PRD §2.7).
 */
package org.aibi.datasource.metadata;
