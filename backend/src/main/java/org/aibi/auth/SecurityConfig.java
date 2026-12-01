package org.aibi.auth;

import java.util.List;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;

import org.aibi.common.error.ErrorResponseWriter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.header.HeaderWriter;
import org.springframework.security.web.header.HeaderWriterFilter;
import org.springframework.security.web.header.writers.CacheControlHeadersWriter;
import org.springframework.security.web.header.writers.ContentSecurityPolicyHeaderWriter;
import org.springframework.security.web.header.writers.HstsHeaderWriter;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy;
import org.springframework.security.web.header.writers.XContentTypeOptionsHeaderWriter;
import org.springframework.security.web.header.writers.XXssProtectionHeaderWriter;
import org.springframework.security.web.header.writers.frameoptions.XFrameOptionsHeaderWriter;
import org.springframework.security.web.header.writers.frameoptions.XFrameOptionsHeaderWriter.XFrameOptionsMode;

/**
 * The security filter chain of 架构 §2.5.2 (Spring Security 7, lambda style only).
 *
 * <p>Only three public paths: {@code GET /api/health}, {@code GET /api/auth/csrf},
 * {@code POST /api/auth/login}. Everything else under {@code /api/**} needs a session; roles are checked
 * per method by the annotations of {@code common.security}. New endpoints never change this class (§5.4).
 */
@Configuration(proxyBeanMethods = false)
@EnableMethodSecurity
public class SecurityConfig {

    /** Backend CSP: it only serves JSON, so stricter than Nginx's page CSP (US-08). */
    static final String CONTENT_SECURITY_POLICY = "default-src 'none'; frame-ancestors 'none'";

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, ErrorResponseWriter errors,
            SessionUserResolver sessionUsers, CookieCsrfTokenRepository csrfTokens) throws Exception {
        List<HeaderWriter> headerWriters = securityHeaderWriters();
        http
            // spa() first: it sets the SPA request handler and a default cookie repository, which the
            // second call replaces. The other order would silently drop the cookie settings (PR of #41).
            .csrf(csrf -> csrf.spa().csrfTokenRepository(csrfTokens))
            .sessionManagement(s -> s.sessionFixation(f -> f.changeSessionId()))
            .formLogin(AbstractHttpConfigurer::disable)
            .httpBasic(AbstractHttpConfigurer::disable)
            // Logout is a controller (#29) so that it can answer 401 when not signed in (PRD §2.1).
            .logout(AbstractHttpConfigurer::disable)
            .requestCache(AbstractHttpConfigurer::disable)
            .headers(h -> {
                h.defaultsDisabled();
                headerWriters.forEach(h::addHeaderWriter);
            })
            // HeaderWriterFilter skips the ERROR dispatch, so error bodies rendered there (exceptions from
            // servlet filters) would go out without the headers.
            .addFilterBefore(new ErrorDispatchHeaderWriterFilter(headerWriters), HeaderWriterFilter.class)
            .authorizeHttpRequests(a -> a
                // The ERROR dispatch renders the JSON error body of a request that already failed; the
                // original request was authorized (or rejected) on its REQUEST dispatch.
                .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                .requestMatchers(HttpMethod.GET, "/api/health", "/api/auth/csrf").permitAll()
                .requestMatchers(HttpMethod.POST, "/api/auth/login").permitAll()
                .requestMatchers("/api/**").authenticated()
                // The backend only serves /api/**.
                .anyRequest().denyAll())
            .exceptionHandling(e -> e
                .authenticationEntryPoint(new JsonAuthenticationEntryPoint(errors))
                .accessDeniedHandler(new JsonAccessDeniedHandler(errors)))
            .addFilterAfter(new UserReloadFilter(sessionUsers), CsrfFilter.class);
        return http.build();
    }

    /**
     * The one CSRF token repository: used by the filter chain and by login / logout ({@code AuthService}),
     * which rotate and clear the token (ADR-004 rules 2, 9).
     */
    @Bean
    CookieCsrfTokenRepository xsrfCookieRepository(
            @Value("${server.servlet.session.cookie.secure:false}") boolean secureCookies) {
        return csrfTokenRepository(secureCookies);
    }

    /**
     * Spring Security's default headers (cache control, nosniff, HSTS on HTTPS, X-XSS-Protection: 0) with
     * the US-08 values: {@code X-Frame-Options: DENY}, {@code Referrer-Policy: same-origin} and the CSP.
     */
    static List<HeaderWriter> securityHeaderWriters() {
        return List.of(
                new CacheControlHeadersWriter(),
                new XContentTypeOptionsHeaderWriter(),
                new HstsHeaderWriter(),
                new XXssProtectionHeaderWriter(),
                new XFrameOptionsHeaderWriter(XFrameOptionsMode.DENY),
                new ReferrerPolicyHeaderWriter(ReferrerPolicy.SAME_ORIGIN),
                new ContentSecurityPolicyHeaderWriter(CONTENT_SECURITY_POLICY));
    }

    /**
     * {@code XSRF-TOKEN} cookie readable by JS (ADR-004 rule 8), {@code Path=/}, {@code SameSite=Lax},
     * {@code Secure} as configured by {@code BI_COOKIE_SECURE} (架构 §2.5.2).
     */
    static CookieCsrfTokenRepository csrfTokenRepository(boolean secure) {
        CookieCsrfTokenRepository repository = CookieCsrfTokenRepository.withHttpOnlyFalse();
        repository.setCookieCustomizer(cookie -> cookie.path("/").sameSite("Lax").secure(secure));
        return repository;
    }

    /** The same header writers, applied on the ERROR dispatch only. */
    static final class ErrorDispatchHeaderWriterFilter extends HeaderWriterFilter {

        ErrorDispatchHeaderWriterFilter(List<HeaderWriter> headerWriters) {
            super(headerWriters);
        }

        @Override
        protected boolean shouldNotFilter(HttpServletRequest request) {
            return request.getDispatcherType() != DispatcherType.ERROR;
        }

        @Override
        protected boolean shouldNotFilterErrorDispatch() {
            return false;
        }
    }
}
