package org.aibi.auth;

import static org.aibi.auth.AuthFlowIT.assertCleared;
import static org.aibi.auth.AuthFlowIT.setCookie;
import static org.aibi.auth.SecurityChainIT.assertError;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;

import org.aibi.TestcontainersConfig;
import org.apache.catalina.Context;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Import;

import tools.jackson.databind.json.JsonMapper;

/**
 * Non-default settings of 架构 §4.1 reach the running server (PR #59 review, PRD US-02, US-03, US-04):
 * {@code BI_COOKIE_SECURE=true} puts {@code Secure} on the session and {@code XSRF-TOKEN} cookies the login
 * and logout responses write; {@code BI_SESSION_IDLE_MINUTES} sets the session timeout;
 * {@code BI_TRUSTED_PROXIES} decides whose {@code X-Forwarded-For} counts.
 *
 * <p>The cookie jar of {@code ApiClient} does not send {@code Secure} cookies over plain HTTP, so this test
 * carries cookies by hand.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "BI_COOKIE_SECURE=true",
    "BI_SESSION_IDLE_MINUTES=5",
    // Localhost is not a trusted proxy here, so X-Forwarded-For from the test is ignored.
    "BI_TRUSTED_PROXIES=10.0.0.0/8"})
@Import(TestcontainersConfig.class)
class AuthConfigIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpClient http = HttpClient.newHttpClient();

    @LocalServerPort
    int port;

    @Autowired
    ServletWebServerApplicationContext context;

    @Test
    void secureFlagIsOnEveryCookieOfCsrfLoginAndLogout() throws Exception {
        HttpResponse<String> csrf = send(request("/api/auth/csrf").GET());
        String csrfCookie = setCookie(csrf, "XSRF-TOKEN");
        assertThat(csrfCookie).containsIgnoringCase("Secure");
        String token = cookieValue(csrfCookie);

        HttpResponse<String> login = send(request("/api/auth/login")
                .header("Cookie", "XSRF-TOKEN=" + token).header("X-XSRF-TOKEN", token)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of(
                        "username", TestcontainersConfig.ADMIN_USERNAME,
                        "password", TestcontainersConfig.ADMIN_PASSWORD)))));

        assertThat(login.statusCode()).as(login.body()).isEqualTo(200);
        String sessionCookie = setCookie(login, "BI_SESSION");
        assertThat(sessionCookie).containsIgnoringCase("Secure").containsIgnoringCase("HttpOnly")
                .containsIgnoringCase("SameSite=Lax").contains("Path=/");
        assertThat(setCookie(login, "XSRF-TOKEN")).containsIgnoringCase("Secure");

        String session = cookieValue(sessionCookie);
        HttpResponse<String> newCsrf = send(request("/api/auth/csrf").header("Cookie", "BI_SESSION=" + session).GET());
        String newToken = cookieValue(setCookie(newCsrf, "XSRF-TOKEN"));
        HttpResponse<String> logout = send(request("/api/auth/logout")
                .header("Cookie", "BI_SESSION=" + session + "; XSRF-TOKEN=" + newToken)
                .header("X-XSRF-TOKEN", newToken).POST(HttpRequest.BodyPublishers.noBody()));

        assertThat(logout.statusCode()).as(logout.body()).isEqualTo(204);
        assertThat(assertCleared(setCookie(logout, "BI_SESSION"))).containsIgnoringCase("Secure");
        assertThat(assertCleared(setCookie(logout, "XSRF-TOKEN"))).containsIgnoringCase("Secure");
    }

    @Test
    void sessionIdleTimeoutComesFromTheVariable() throws Exception {
        String session = cookieValue(setCookie(signIn(), "BI_SESSION"));

        Context tomcatContext = (Context) ((TomcatWebServer) context.getWebServer()).getTomcat().getHost().findChildren()[0];

        assertThat(tomcatContext.getManager().findSession(session).getMaxInactiveInterval()).isEqualTo(5 * 60);
    }

    /**
     * From an address outside BI_TRUSTED_PROXIES, X-Forwarded-For is ignored: changing it on every attempt
     * does not escape the count, which lands on the real connection address.
     */
    @Test
    void forwardedForFromAnUntrustedAddressIsIgnored() throws Exception {
        String username = "nobody-untrusted";
        for (int i = 1; i <= 5; i++) {
            assertError(login(username, "Wrong-pass-1", "203.0.113." + i), 401, "BAD_CREDENTIALS");
        }

        assertError(login(username, "Wrong-pass-1", "203.0.113.99"), 429, "LOGIN_RATE_LIMITED");
    }

    private HttpResponse<String> signIn() throws Exception {
        HttpResponse<String> response = login(TestcontainersConfig.ADMIN_USERNAME, TestcontainersConfig.ADMIN_PASSWORD, "10.9.9.9");
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return response;
    }

    private HttpResponse<String> login(String username, String password, String forwardedFor) throws Exception {
        String token = cookieValue(setCookie(send(request("/api/auth/csrf").GET()), "XSRF-TOKEN"));
        return send(request("/api/auth/login")
                .header("Cookie", "XSRF-TOKEN=" + token).header("X-XSRF-TOKEN", token)
                .header("X-Forwarded-For", forwardedFor)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of(
                        "username", username, "password", password)))));
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String cookieValue(String setCookie) {
        return setCookie.substring(setCookie.indexOf('=') + 1, setCookie.indexOf(';'));
    }
}
