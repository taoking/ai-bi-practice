package org.aibi.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextImpl;

/** ADR-004 rule 7 / 架构 §2.5.2 steps 1, 4, 5. The real decision (step 3) is #29's resolver. */
class UserReloadFilterTest {

    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private final MockHttpSession session = new MockHttpSession();
    private final AtomicReference<Authentication> seenByChain = new AtomicReference<>();
    private final AtomicReference<String> mdcSeenByChain = new AtomicReference<>();

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void anonymousRequestPassesUntouchedWithoutCallingTheResolver() throws Exception {
        run(principal -> {
            throw new AssertionError("resolver must not be called");
        });

        assertThat(seenByChain.get()).isNull();
        assertThat(session.isInvalid()).isFalse();
    }

    @Test
    void anonymousTokenPassesUntouched() throws Exception {
        var anonymous = new AnonymousAuthenticationToken("k", "anonymousUser", AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS"));
        SecurityContextHolder.getContext().setAuthentication(anonymous);

        run(principal -> Optional.empty());

        assertThat(seenByChain.get()).isSameAs(anonymous);
    }

    @Test
    void acceptedSessionBecomesTheCurrentUserWithTheRoleFromTheDatabase() throws Exception {
        SecurityContext stored = storeSession(new SessionPrincipal(7, Instant.parse("2026-11-30T08:00:00Z"), 3));

        run(principal -> {
            assertThat(principal.userId()).isEqualTo(7);
            assertThat(principal.sessionEpoch()).isEqualTo(3);
            return Optional.of(new CurrentUser(7, Role.EDITOR));
        });

        assertThat(seenByChain.get().getPrincipal()).isEqualTo(new CurrentUser(7, Role.EDITOR));
        assertThat(seenByChain.get().getAuthorities()).extracting(GrantedAuthority::getAuthority).containsExactly("ROLE_EDITOR");
        assertThat(seenByChain.get().isAuthenticated()).isTrue();
        assertThat(mdcSeenByChain.get()).isEqualTo("7");
        assertThat(MDC.get(UserReloadFilter.MDC_USER_ID)).isNull();
        // Not written back: the session keeps the SessionPrincipal without a role.
        assertThat(stored.getAuthentication().getPrincipal()).isInstanceOf(SessionPrincipal.class);
        assertThat(session.isInvalid()).isFalse();
    }

    @Test
    void rejectedSessionIsInvalidatedAndTheRequestContinuesAnonymously() throws Exception {
        storeSession(new SessionPrincipal(7, Instant.now(), 1));

        run(principal -> Optional.empty());

        assertThat(seenByChain.get()).isNull();
        assertThat(session.isInvalid()).isTrue();
    }

    @Test
    void anyOtherPrincipalIsNotTrusted() throws Exception {
        request.setSession(session);
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated("admin", null, AuthorityUtils.createAuthorityList("ROLE_ADMIN")));

        run(principal -> {
            throw new AssertionError("resolver must not be called");
        });

        assertThat(seenByChain.get()).isNull();
        assertThat(session.isInvalid()).isTrue();
    }

    private SecurityContext storeSession(SessionPrincipal principal) {
        request.setSession(session);
        SecurityContext stored = new SecurityContextImpl(UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of()));
        // What SecurityContextHolderFilter does with the context loaded from the session.
        SecurityContextHolder.setContext(stored);
        return stored;
    }

    private void run(SessionUserResolver resolver) throws Exception {
        MockFilterChain chain = new MockFilterChain() {
            @Override
            public void doFilter(jakarta.servlet.ServletRequest req, jakarta.servlet.ServletResponse res) {
                seenByChain.set(SecurityContextHolder.getContext().getAuthentication());
                mdcSeenByChain.set(MDC.get(UserReloadFilter.MDC_USER_ID));
            }
        };
        new UserReloadFilter(resolver).doFilter(request, new MockHttpServletResponse(), chain);
    }
}
