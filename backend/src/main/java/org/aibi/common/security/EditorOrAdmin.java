package org.aibi.common.security;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import org.springframework.security.access.prepost.PreAuthorize;

/**
 * Endpoint for ADMIN and EDITOR ({@code x-roles: [ADMIN, EDITOR]}). VIEWER gets 403 {@code FORBIDDEN}
 * (架构 §2.5.3). Each endpoint carries exactly one role annotation.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@PreAuthorize("hasAnyRole('ADMIN','EDITOR')")
public @interface EditorOrAdmin {
}
