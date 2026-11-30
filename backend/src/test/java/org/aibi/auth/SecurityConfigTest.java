package org.aibi.auth;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;

/** XSRF-TOKEN cookie attributes (架构 §2.5.2); the default (Secure off) is also checked over HTTP in SecurityChainIT. */
class SecurityConfigTest {

    @Test
    void csrfCookieIsSecureWhenConfigured() {
        Cookie cookie = save(SecurityConfig.csrfTokenRepository(true));

        assertThat(cookie.getSecure()).isTrue();
        assertThat(cookie.isHttpOnly()).isFalse();
        assertThat(cookie.getPath()).isEqualTo("/");
        assertThat(cookie.getAttribute("SameSite")).isEqualTo("Lax");
    }

    @Test
    void csrfCookieIsNotSecureByDefaultEvenOverHttps() {
        MockHttpServletRequest https = new MockHttpServletRequest();
        https.setSecure(true);

        assertThat(save(SecurityConfig.csrfTokenRepository(false), https).getSecure()).isFalse();
    }

    private static Cookie save(CookieCsrfTokenRepository repository) {
        return save(repository, new MockHttpServletRequest());
    }

    private static Cookie save(CookieCsrfTokenRepository repository, MockHttpServletRequest request) {
        MockHttpServletResponse response = new MockHttpServletResponse();
        repository.saveToken(repository.generateToken(request), request, response);
        return response.getCookie("XSRF-TOKEN");
    }
}
