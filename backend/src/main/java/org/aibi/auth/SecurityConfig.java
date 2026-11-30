package org.aibi.auth;

import jakarta.servlet.DispatcherType;

import org.aibi.common.error.ErrorResponseWriter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy;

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
            SessionUserResolver sessionUsers,
            @Value("${server.servlet.session.cookie.secure:false}") boolean secureCookies) throws Exception {
        JsonAccessDeniedHandler accessDenied = new JsonAccessDeniedHandler(errors);
        http
            // spa() first: it sets the SPA request handler and a default cookie repository, which the
            // second call replaces. The other order would silently drop the cookie settings (PR #41 notes).
            .csrf(csrf -> csrf.spa().csrfTokenRepository(csrfTokenRepository(secureCookies)))
            .sessionManagement(s -> s.sessionFixation(f -> f.changeSessionId()))
            .formLogin(AbstractHttpConfigurer::disable)
            .httpBasic(AbstractHttpConfigurer::disable)
            // Logout is a controller (#29) so that it can answer 401 when not signed in (PRD §2.1).
            .logout(AbstractHttpConfigurer::disable)
            .requestCache(AbstractHttpConfigurer::disable)
            .headers(h -> h
                .contentTypeOptions(Customizer.withDefaults())
                .frameOptions(f -> f.deny())
                .referrerPolicy(r -> r.policy(ReferrerPolicy.SAME_ORIGIN))
                .contentSecurityPolicy(c -> c.policyDirectives(CONTENT_SECURITY_POLICY)))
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
                .accessDeniedHandler(accessDenied))
            .addFilterAfter(new UserReloadFilter(sessionUsers), CsrfFilter.class);
        return http.build();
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
}
