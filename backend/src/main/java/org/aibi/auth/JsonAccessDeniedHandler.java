package org.aibi.auth;

import java.io.IOException;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.ErrorResponseWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.csrf.CsrfException;

/**
 * 403 as JSON from the security filter chain (架构 §2.5.2): a missing or wrong CSRF token is
 * {@code CSRF_INVALID} (the frontend fetches a new token and retries once, PRD §2.2); anything else is
 * {@code FORBIDDEN}.
 */
class JsonAccessDeniedHandler implements AccessDeniedHandler {

    private static final Logger log = LoggerFactory.getLogger(JsonAccessDeniedHandler.class);

    private final ErrorResponseWriter writer;

    JsonAccessDeniedHandler(ErrorResponseWriter writer) {
        this.writer = writer;
    }

    @Override
    public void handle(HttpServletRequest request, HttpServletResponse response, AccessDeniedException ex)
            throws IOException {
        // The exception message never contains the token values, but keep it at debug anyway.
        log.debug("access denied: {}", ex.getClass().getSimpleName());
        writer.write(request, response, ex instanceof CsrfException ? ErrorCode.CSRF_INVALID : ErrorCode.FORBIDDEN);
    }
}
