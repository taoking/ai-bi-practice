/**
 * Roles, the current user, the four role annotations and the owner check (架构 §2.5.3).
 *
 * <p>Every controller method carries exactly one of {@link org.aibi.common.security.AdminOnly},
 * {@link org.aibi.common.security.EditorOrAdmin}, {@link org.aibi.common.security.AnyRole} or
 * {@link org.aibi.common.security.PublicEndpoint} (ArchUnit rule 6). Owner checks go through
 * {@link org.aibi.common.security.OwnershipGuard} in the service layer.
 */
package org.aibi.common.security;
