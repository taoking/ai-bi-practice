package org.aibi.support;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;

import org.aibi.auth.SessionPrincipal;
import org.aibi.auth.SessionUserResolver;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;

/**
 * Signed-in sessions for tests until #29 adds login. The session holds a {@link SessionPrincipal} exactly
 * as login will store it, so the real {@code UserReloadFilter} and URL rules run; only the user lookup is
 * replaced by {@link Users}.
 *
 * <ul>
 *   <li>Real HTTP: send header {@value #LOGIN_HEADER}{@code : <userId>} once ({@link ApiClient#loginAs});
 *       a filter in front of Spring Security stores the principal in a new session.</li>
 *   <li>MockMvc: {@code .session(TestSessions.session(1))}.</li>
 * </ul>
 * Default users: 1 ADMIN, 2 EDITOR, 3 VIEWER.
 */
public final class TestSessions {

    public static final String LOGIN_HEADER = "X-Test-Login";
    public static final long ADMIN = 1;
    public static final long EDITOR = 2;
    public static final long VIEWER = 3;

    private TestSessions() {
    }

    public static MockHttpSession session(long userId) {
        MockHttpSession session = new MockHttpSession();
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, context(userId));
        return session;
    }

    static SecurityContextImpl context(long userId) {
        return new SecurityContextImpl(UsernamePasswordAuthenticationToken.authenticated(
                new SessionPrincipal(userId, Instant.now(), 0), null, List.of()));
    }

    /** Stand-in for #29's resolver: a mutable user table. Unknown IDs are revoked sessions. */
    public static class Users implements SessionUserResolver {

        private final Map<Long, Role> roles = new ConcurrentHashMap<>();

        public Users() {
            reset();
        }

        public final void reset() {
            roles.clear();
            roles.putAll(Map.of(ADMIN, Role.ADMIN, EDITOR, Role.EDITOR, VIEWER, Role.VIEWER));
        }

        public void put(long id, Role role) {
            roles.put(id, role);
        }

        public void remove(long id) {
            roles.remove(id);
        }

        @Override
        public Optional<CurrentUser> resolve(SessionPrincipal principal) {
            return Optional.ofNullable(roles.get(principal.userId())).map(role -> new CurrentUser(principal.userId(), role));
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    public static class Config {

        @Bean
        @Primary
        Users testSessionUsers() {
            return new Users();
        }

        /** Runs before Spring Security (order -100) so the stored session is loaded by the same request. */
        @Bean
        FilterRegistrationBean<Filter> testLoginFilter() {
            Filter filter = (request, response, chain) -> {
                String id = ((HttpServletRequest) request).getHeader(LOGIN_HEADER);
                if (id != null) {
                    ((HttpServletRequest) request).getSession(true).setAttribute(
                            HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, context(Long.parseLong(id)));
                }
                chain.doFilter(request, response);
            };
            FilterRegistrationBean<Filter> registration = new FilterRegistrationBean<>(filter);
            registration.setOrder(-101);
            return registration;
        }
    }
}
