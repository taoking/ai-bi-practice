package org.aibi.common.security;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks one of the three public endpoints ({@code x-roles: [PUBLIC]}): {@code GET /api/health},
 * {@code GET /api/auth/csrf}, {@code POST /api/auth/login}.
 *
 * <p>Only a marker: access is granted by the URL rules of {@code auth.SecurityConfig}, which list exactly
 * these paths. Putting it on another endpoint does not make that endpoint public; ArchUnit only allows it
 * in the {@code auth} package.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface PublicEndpoint {
}
