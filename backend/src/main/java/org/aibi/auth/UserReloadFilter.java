package org.aibi.auth;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import org.aibi.common.security.CurrentUser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextHolderStrategy;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Rebuilds the request's authentication from the database on every request (ADR-004 rule 7, 架构 §2.5.2).
 * Runs right after {@code CsrfFilter} and before the URL rules.
 *
 * <ol>
 *   <li>No authentication in the session: pass on (URL rules answer 401, or the endpoint is public).</li>
 *   <li>The session holds a {@link SessionPrincipal}: ask {@link SessionUserResolver}.</li>
 *   <li>Rejected, or anything other than a {@code SessionPrincipal}: invalidate the session, clear the
 *       context and pass on as anonymous.</li>
 *   <li>Accepted: put a {@link CurrentUser} with {@code ROLE_<role>} into the context of this request only;
 *       the session keeps the {@code SessionPrincipal} unchanged.</li>
 * </ol>
 *
 * <p>Not a Spring bean on purpose: Boot would also register a bean filter outside the security chain.
 */
public class UserReloadFilter extends OncePerRequestFilter {

    /** MDC key of the signed-in user's ID (PRD §2.9, 架构 §2.10). */
    public static final String MDC_USER_ID = "userId";

    private static final Logger log = LoggerFactory.getLogger(UserReloadFilter.class);

    private final SessionUserResolver resolver;
    private final SecurityContextHolderStrategy contexts = SecurityContextHolder.getContextHolderStrategy();

    public UserReloadFilter(SessionUserResolver resolver) {
        this.resolver = resolver;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication stored = contexts.getContext().getAuthentication();
        if (stored == null || stored instanceof AnonymousAuthenticationToken) {
            chain.doFilter(request, response);
            return;
        }
        Optional<CurrentUser> user = stored.getPrincipal() instanceof SessionPrincipal principal
                ? resolver.resolve(principal)
                : Optional.empty();
        if (user.isEmpty()) {
            revoke(request);
            chain.doFilter(request, response);
            return;
        }
        CurrentUser current = user.get();
        SecurityContext context = contexts.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                current, null, List.of(new SimpleGrantedAuthority(current.role().authority()))));
        contexts.setContext(context);
        MDC.put(MDC_USER_ID, Long.toString(current.id()));
        try {
            chain.doFilter(request, response);
        } finally {
            MDC.remove(MDC_USER_ID);
        }
    }

    private void revoke(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
        contexts.clearContext();
        log.info("session revoked");
    }
}
