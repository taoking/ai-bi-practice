package org.aibi.auth;

import org.aibi.common.security.PublicEndpoint;
import org.springframework.http.ResponseEntity;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** {@code /api/auth/**} (ADR-004). Login, logout and the current user are added by #29. */
@RestController
public class AuthController {

    /**
     * GET /api/auth/csrf (openapi {@code getCsrfToken}): the token is generated lazily, so reading it here
     * makes Spring Security write the {@code XSRF-TOKEN} cookie (ADR-004 rule 9). An existing valid cookie
     * is kept. The token never goes into the body or the log.
     */
    @PublicEndpoint
    @GetMapping("/api/auth/csrf")
    ResponseEntity<Void> csrf(CsrfToken token) {
        token.getToken();
        return ResponseEntity.noContent().build();
    }
}
