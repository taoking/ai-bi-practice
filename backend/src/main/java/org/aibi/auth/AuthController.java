package org.aibi.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;

import org.aibi.common.security.AnyRole;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.PublicEndpoint;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** {@code /api/auth/**} (ADR-004, openapi tag {@code auth}). */
@RestController
public class AuthController {

    private final AuthService auth;

    AuthController(AuthService auth) {
        this.auth = auth;
    }

    /**
     * GET /api/auth/csrf (openapi {@code getCsrfToken}): the token is generated lazily, so reading it here
     * makes Spring Security write the {@code XSRF-TOKEN} cookie (ADR-004 rule 9). An existing valid cookie
     * is kept. The token never goes into the body or the log.
     */
    @PublicEndpoint
    @GetMapping("/api/auth/csrf")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    ResponseEntity<Void> csrf(CsrfToken token) {
        token.getToken();
        return ResponseEntity.noContent().build();
    }

    /** POST /api/auth/login (openapi {@code login}, PRD US-02, US-04). */
    @PublicEndpoint
    @PostMapping(path = "/api/auth/login", consumes = MediaType.APPLICATION_JSON_VALUE)
    CurrentUserResponse login(@Valid @RequestBody LoginRequest body, HttpServletRequest request,
            HttpServletResponse response) {
        return auth.login(body, request, response);
    }

    /** POST /api/auth/logout (openapi {@code logout}, PRD US-03): 204; not signed in → 401 by the URL rules. */
    @AnyRole
    @PostMapping("/api/auth/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    ResponseEntity<Void> logout(HttpServletRequest request, HttpServletResponse response) {
        auth.logout(request, response);
        return ResponseEntity.noContent().build();
    }

    /** GET /api/auth/me (openapi {@code getCurrentUser}, PRD US-03). */
    @AnyRole
    @GetMapping("/api/auth/me")
    CurrentUserResponse me(@AuthenticationPrincipal CurrentUser user) {
        return auth.currentUser(user);
    }
}
