package org.aibi.auth;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.aibi.common.audit.AuditEvent;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.time.ServerTimeZone;
import org.aibi.user.api.LoginCheck;
import org.aibi.user.api.UserDirectory;
import org.aibi.user.api.UserProfile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextHolderStrategy;
import org.springframework.security.web.authentication.logout.CookieClearingLogoutHandler;
import org.springframework.security.web.authentication.logout.LogoutHandler;
import org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler;
import org.springframework.security.web.authentication.session.ChangeSessionIdAuthenticationStrategy;
import org.springframework.security.web.authentication.session.CompositeSessionAuthenticationStrategy;
import org.springframework.security.web.authentication.session.SessionAuthenticationStrategy;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfAuthenticationStrategy;
import org.springframework.security.web.csrf.CsrfLogoutHandler;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.stereotype.Service;

/**
 * Login, logout and the current user (ADR-004 rules 1, 2, 6; 架构 §2.5.2 "登录", "登出").
 *
 * <p>The login is a JSON endpoint, so Spring Security's form login machinery does not run: this class calls
 * the {@link AuthenticationManager}, then applies the session authentication strategies itself (new session
 * ID against session fixation, new CSRF token) and saves the security context explicitly. The session only
 * holds a {@link SessionPrincipal}; {@link UserReloadFilter} turns it into the current user on each request.
 */
@Service
class AuthService {

    static final String ACCOUNT_DISABLED_MESSAGE = "账号已禁用，请联系管理员";

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    private final UserDirectory users;
    private final LoginRateLimiter rateLimiter;
    private final LoginAudit audit;
    private final Clock clock;
    private final ServerTimeZone serverTimeZone;
    private final AuthenticationManager authenticationManager;
    private final SessionAuthenticationStrategy sessionStrategy;
    private final SecurityContextRepository contextRepository = new HttpSessionSecurityContextRepository();
    private final SecurityContextHolderStrategy contexts = SecurityContextHolder.getContextHolderStrategy();
    private final List<LogoutHandler> logoutHandlers;

    AuthService(UserDirectory users, LoginRateLimiter rateLimiter, LoginAudit audit, CsrfTokenRepository csrfTokens,
            Clock clock, ServerTimeZone serverTimeZone,
            @Value("${server.servlet.session.cookie.name}") String sessionCookieName,
            @Value("${server.servlet.session.cookie.secure:false}") boolean secureCookies) {
        this.users = users;
        this.rateLimiter = rateLimiter;
        this.audit = audit;
        this.clock = clock;
        this.serverTimeZone = serverTimeZone;
        this.authenticationManager = new ProviderManager(new DirectoryAuthenticationProvider(users));
        this.sessionStrategy = new CompositeSessionAuthenticationStrategy(List.of(
                new ChangeSessionIdAuthenticationStrategy(),
                new CsrfAuthenticationStrategy(csrfTokens)));
        this.logoutHandlers = List.of(
                new CsrfLogoutHandler(csrfTokens),
                new SecurityContextLogoutHandler(),
                new CookieClearingLogoutHandler(clearingCookie(sessionCookieName, secureCookies)));
    }

    /**
     * {@code POST /api/auth/login} after CSRF and body validation (openapi {@code login}, steps 2-5).
     *
     * @throws ApiException 429 {@code LOGIN_RATE_LIMITED}, 401 {@code BAD_CREDENTIALS}, 403 {@code ACCOUNT_DISABLED}
     */
    CurrentUserResponse login(LoginRequest body, HttpServletRequest request, HttpServletResponse response) {
        // The real client address: Nginx overwrites X-Forwarded-For and Tomcat's RemoteIpValve only trusts it
        // from the configured internal proxies (ADR-004 rule 13).
        String ip = request.getRemoteAddr();
        // Check and reserve in one step, before the password check: parallel requests cannot pass the check
        // together and then all be counted afterwards (US-04).
        LoginRateLimiter.Attempt attempt = rateLimiter.begin(body.username(), ip);
        if (!attempt.granted()) {
            long seconds = attempt.retryAfterSeconds();
            log.info("auth.login_rate_limited ip={} retryAfterSeconds={}", ip, seconds);
            throw new ApiException(ErrorCode.LOGIN_RATE_LIMITED, null, new RateLimitedDetails(seconds),
                    Map.of(HttpHeaders.RETRY_AFTER, Long.toString(seconds)));
        }

        LoginCheck.Accepted accepted;
        try {
            Authentication result = authenticationManager.authenticate(
                    UsernamePasswordAuthenticationToken.unauthenticated(body.username(), body.password()));
            accepted = (LoginCheck.Accepted) result.getPrincipal();
            rateLimiter.succeeded(attempt);
        } catch (AccountDisabledException e) {
            // The password was right: not a guess, so not counted.
            rateLimiter.abandoned(attempt);
            log.info("auth.login_failed reason=account_disabled ip={}", ip);
            audit.disabled(e.user, ip);
            throw new ApiException(ErrorCode.ACCOUNT_DISABLED, ACCOUNT_DISABLED_MESSAGE);
        } catch (AuthenticationException e) {
            rateLimiter.failed(attempt);
            log.info("auth.login_failed reason=bad_credentials ip={}", ip);
            audit.badCredentials(e instanceof WrongCredentialsException wrong ? wrong.user : null);
            throw new ApiException(ErrorCode.BAD_CREDENTIALS);
        } finally {
            // Any other outcome (database error): give the slots back. No-op after one of the calls above.
            rateLimiter.abandoned(attempt);
        }

        // The epoch read together with the password hash, never a later read: a disable committed in between
        // must revoke this session (架构 §2.5.2 login step 5).
        SessionPrincipal principal = new SessionPrincipal(accepted.user().id(), clock.instant(), accepted.sessionEpoch());
        Authentication authentication = UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of());
        sessionStrategy.onAuthentication(authentication, request, response);
        SecurityContext context = contexts.createEmptyContext();
        context.setAuthentication(authentication);
        contexts.setContext(context);
        contextRepository.saveContext(context, request, response);
        log.info("auth.login_succeeded userId={} ip={}", principal.userId(), ip);
        audit.succeeded(accepted.user());
        return CurrentUserResponse.of(accepted.user(), serverTimeZone);
    }

    /** {@code POST /api/auth/logout}: invalidates the session, clears the session and CSRF cookies. */
    void logout(HttpServletRequest request, HttpServletResponse response) {
        Authentication authentication = contexts.getContext().getAuthentication();
        String userId = authentication != null && authentication.getPrincipal() instanceof CurrentUser user
                ? Long.toString(user.id()) : "-";
        // Before the handlers: they clear the security context.
        Optional<AuditEvent> auditEvent = audit.beforeLogout();
        logoutHandlers.forEach(handler -> handler.logout(request, response, authentication));
        log.info("auth.logout userId={}", userId);
        auditEvent.ifPresent(audit::loggedOut);
    }

    /** {@code GET /api/auth/me}: the profile with the role from the database. */
    CurrentUserResponse currentUser(CurrentUser user) {
        return users.findProfile(user.id()).map(profile -> CurrentUserResponse.of(profile, serverTimeZone))
                // Deleted between UserReloadFilter and this read.
                .orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
    }

    /** Same name, path and flags as the session cookie, so the browser replaces and drops it. */
    private static Cookie clearingCookie(String name, boolean secure) {
        Cookie cookie = new Cookie(name, null);
        cookie.setPath("/");
        cookie.setMaxAge(0);
        cookie.setHttpOnly(true);
        cookie.setSecure(secure);
        cookie.setAttribute("SameSite", "Lax");
        return cookie;
    }

    /** Carries the user of {@link LoginCheck.Disabled} to the audit log, and nowhere else. */
    private static final class AccountDisabledException extends DisabledException {

        private final transient UserProfile user;

        AccountDisabledException(UserProfile user) {
            super("account disabled");
            this.user = user;
        }
    }

    /** Carries the user of {@link LoginCheck.BadCredentials}, {@code null} when unknown, to the audit log only. */
    private static final class WrongCredentialsException extends BadCredentialsException {

        private final transient UserProfile user;

        WrongCredentialsException(UserProfile user) {
            super("bad credentials");
            this.user = user;
        }
    }

    /** Adapts {@link UserDirectory#checkLogin} to Spring Security's {@link AuthenticationManager}. */
    static final class DirectoryAuthenticationProvider implements AuthenticationProvider {

        private final UserDirectory users;

        DirectoryAuthenticationProvider(UserDirectory users) {
            this.users = users;
        }

        @Override
        public Authentication authenticate(Authentication authentication) {
            LoginCheck check = users.checkLogin(authentication.getName(), String.valueOf(authentication.getCredentials()));
            return switch (check) {
                case LoginCheck.Accepted accepted -> UsernamePasswordAuthenticationToken.authenticated(accepted, null, List.of());
                case LoginCheck.Disabled disabled -> throw new AccountDisabledException(disabled.user());
                case LoginCheck.BadCredentials bad -> throw new WrongCredentialsException(bad.user());
            };
        }

        @Override
        public boolean supports(Class<?> authentication) {
            return UsernamePasswordAuthenticationToken.class.isAssignableFrom(authentication);
        }
    }
}
