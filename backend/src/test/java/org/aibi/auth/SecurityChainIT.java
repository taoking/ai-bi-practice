package org.aibi.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;

import org.aibi.TestcontainersConfig;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.security.AdminOnly;
import org.aibi.common.security.AnyRole;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.EditorOrAdmin;
import org.aibi.common.security.Role;
import org.aibi.common.web.PageQuery;
import org.aibi.common.web.SortField;
import org.aibi.common.web.SortWhitelist;
import org.aibi.support.ApiClient;
import org.aibi.support.TestSessions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The security filter chain over real HTTP (架构 §2.5.1-2.5.3, PRD §2.1-2.3, §2.5, US-08, ADR-004).
 * Sessions come from {@link TestSessions}, so role tests need no users in the database; login itself is
 * covered by {@code AuthFlowIT}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfig.class, TestSessions.Config.class, SecurityChainIT.ProbeConfig.class})
class SecurityChainIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @LocalServerPort
    int port;

    @Autowired
    TestSessions.Users users;

    ApiClient client;

    @BeforeEach
    void newClient() {
        client = new ApiClient(port);
    }

    @AfterEach
    void resetUsers() {
        users.reset();
    }

    // ---- public paths ---------------------------------------------------------------------------

    @Test
    void healthIsPublicAndCarriesTheSecurityHeaders() throws Exception {
        HttpResponse<String> response = client.send(client.request("/api/health").GET());

        assertThat(response.statusCode()).isEqualTo(200);
        assertSecurityHeaders(response);
    }

    /** 架构 §7 待核实: csrf.spa() combined with a customized cookie repository keeps both settings. */
    @Test
    void csrfEndpointWritesAReadableLaxCookieAndNoSession() throws Exception {
        HttpResponse<String> response = client.send(client.request("/api/auth/csrf").GET());

        assertThat(response.statusCode()).isEqualTo(204);
        assertThat(response.body()).isEmpty();
        String cookie = setCookie(response, "XSRF-TOKEN");
        assertThat(cookie).contains("Path=/").containsIgnoringCase("SameSite=Lax")
                .doesNotContainIgnoringCase("HttpOnly").doesNotContainIgnoringCase("Secure");
        assertThat(response.headers().allValues("Set-Cookie")).noneMatch(c -> c.startsWith("BI_SESSION="));
    }

    @Test
    void secondCsrfCallKeepsTheExistingToken() throws Exception {
        client.withCsrf();
        String first = client.cookie(ApiClient.CSRF_COOKIE).orElseThrow();

        HttpResponse<String> again = client.send(client.request("/api/auth/csrf").GET());

        assertThat(again.statusCode()).isEqualTo(204);
        assertThat(client.cookie(ApiClient.CSRF_COOKIE)).hasValue(first);
    }

    @Test
    void loginPathIsPublicButNeedsACsrfToken() throws Exception {
        assertError(client.sendRaw(postJson("/api/auth/login", "{}")), 403, "CSRF_INVALID");

        client.withCsrf();
        // Passes the URL rules (no 401) and reaches body validation.
        assertError(client.send(postJson("/api/auth/login", "{}")), 400, "VALIDATION_FAILED");
    }

    // ---- 401 / CSRF ---------------------------------------------------------------------------

    @Test
    void protectedEndpointWithoutSessionIs401JsonWithoutRedirect() throws Exception {
        HttpResponse<String> response = client.send(client.request("/api/sec-probe/any").GET());

        assertError(response, 401, "UNAUTHENTICATED");
        assertThat(response.headers().firstValue("Location")).isEmpty();
        assertSecurityHeaders(response);
    }

    @Test
    void unknownApiPathWithoutSessionIs401() throws Exception {
        assertError(client.send(client.request("/api/does-not-exist").GET()), 401, "UNAUTHENTICATED");
    }

    /** PRD §2.3 general test: anonymous POST without a token is CSRF_INVALID, not 401 (§2.5 order). */
    @Test
    void anonymousPostWithoutTokenIsCsrfInvalid() throws Exception {
        assertError(client.sendRaw(postJson("/api/sec-probe/admin-body", "{\"name\":\"x\"}")), 403, "CSRF_INVALID");
    }

    @Test
    void wrongTokenIsCsrfInvalidEvenWhenSignedIn() throws Exception {
        client.loginAs(TestSessions.ADMIN);

        HttpResponse<String> response = client.send(postJson("/api/sec-probe/admin-body", "{\"name\":\"x\"}")
                .header(ApiClient.CSRF_HEADER, "not-the-token"));

        assertError(response, 403, "CSRF_INVALID");
    }

    @Test
    void tokenInHeaderButNoCookieIsCsrfInvalid() throws Exception {
        client.loginAs(TestSessions.ADMIN);
        String token = client.cookie(ApiClient.CSRF_COOKIE).orElseThrow();
        client.removeCookie(ApiClient.CSRF_COOKIE);

        HttpResponse<String> response = client.send(postJson("/api/sec-probe/admin-body", "{\"name\":\"x\"}")
                .header(ApiClient.CSRF_HEADER, token));

        assertError(response, 403, "CSRF_INVALID");
    }

    @Test
    void anonymousPostWithValidTokenIs401() throws Exception {
        client.withCsrf();

        assertError(client.send(postJson("/api/sec-probe/admin-body", "{\"name\":\"x\"}")), 401, "UNAUTHENTICATED");
    }

    @Test
    void validTokenFromTheCookieIsAcceptedAsIs() throws Exception {
        client.loginAs(TestSessions.ADMIN);

        HttpResponse<String> response = client.send(postJson("/api/sec-probe/admin-body", "{\"name\":\"x\"}"));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    }

    // ---- outside /api ---------------------------------------------------------------------------

    @Test
    void pathsOutsideApiAreDenied() throws Exception {
        assertError(client.send(client.request("/index.html").GET()), 401, "UNAUTHENTICATED");

        client.loginAs(TestSessions.ADMIN);
        assertError(client.send(client.request("/index.html").GET()), 403, "FORBIDDEN");
        assertError(client.send(client.request("/actuator/health").GET()), 403, "FORBIDDEN");
    }

    // ---- roles (架构 §2.5.3) -------------------------------------------------------------------

    @Test
    void viewerIsForbiddenFromAdminAndEditorEndpoints() throws Exception {
        client.loginAs(TestSessions.VIEWER);

        assertError(client.send(client.request("/api/sec-probe/admin").GET()), 403, "FORBIDDEN");
        assertError(client.send(client.request("/api/sec-probe/editor").GET()), 403, "FORBIDDEN");
        assertThat(client.send(client.request("/api/sec-probe/any").GET()).statusCode()).isEqualTo(200);
    }

    @Test
    void editorReachesEditorButNotAdminEndpoints() throws Exception {
        client.loginAs(TestSessions.EDITOR);

        assertError(client.send(client.request("/api/sec-probe/admin").GET()), 403, "FORBIDDEN");
        assertThat(client.send(client.request("/api/sec-probe/editor").GET()).statusCode()).isEqualTo(200);
    }

    @Test
    void adminReachesEverything() throws Exception {
        client.loginAs(TestSessions.ADMIN);

        for (String path : List.of("/api/sec-probe/admin", "/api/sec-probe/editor", "/api/sec-probe/any")) {
            assertThat(client.send(client.request(path).GET()).statusCode()).as(path).isEqualTo(200);
        }
    }

    @Test
    void currentUserIsTheAuthenticationPrincipal() throws Exception {
        client.loginAs(TestSessions.EDITOR);

        JsonNode me = JSON.readTree(client.send(client.request("/api/sec-probe/any").GET()).body());

        assertThat(me.get("id").asLong()).isEqualTo(TestSessions.EDITOR);
        assertThat(me.get("role").asString()).isEqualTo("EDITOR");
    }

    /** PRD §2.5: request body and list parameters are checked (400) before the role annotation (403). */
    @Test
    void invalidRequestIs400EvenForARoleThatWouldGet403() throws Exception {
        client.loginAs(TestSessions.VIEWER);

        assertError(client.send(postJson("/api/sec-probe/admin-body", "{\"name\":\"\"}")), 400, "VALIDATION_FAILED");
        assertError(client.send(postJson("/api/sec-probe/admin-body", "{\"name\":\"x\"}")), 403, "FORBIDDEN");
        assertError(client.send(client.request("/api/sec-probe/admin-list?size=0").GET()), 400, "VALIDATION_FAILED");
        assertError(client.send(client.request("/api/sec-probe/admin-list?size=10").GET()), 403, "FORBIDDEN");
    }

    // ---- UserReloadFilter (ADR-004 rule 7) ---------------------------------------------------

    @Test
    void sessionCookieIsHttpOnlyLaxAndNamedBiSession() throws Exception {
        HttpResponse<String> response = client.send(client.request("/api/health")
                .header(TestSessions.LOGIN_HEADER, Long.toString(TestSessions.ADMIN)).GET());

        assertThat(setCookie(response, "BI_SESSION")).containsIgnoringCase("HttpOnly")
                .containsIgnoringCase("SameSite=Lax").contains("Path=/");
    }

    @Test
    void roleChangeTakesEffectOnTheNextRequest() throws Exception {
        users.put(7, Role.VIEWER);
        client.loginAs(7);
        assertError(client.send(client.request("/api/sec-probe/admin").GET()), 403, "FORBIDDEN");

        users.put(7, Role.ADMIN);

        assertThat(client.send(client.request("/api/sec-probe/admin").GET()).statusCode()).isEqualTo(200);
    }

    @Test
    void rejectedSessionIsRevokedForGood() throws Exception {
        users.put(8, Role.ADMIN);
        client.loginAs(8);
        assertThat(client.send(client.request("/api/sec-probe/any").GET()).statusCode()).isEqualTo(200);

        users.remove(8);
        assertError(client.send(client.request("/api/sec-probe/any").GET()), 401, "UNAUTHENTICATED");

        // The session was invalidated: bringing the user back does not revive it.
        users.put(8, Role.ADMIN);
        assertError(client.send(client.request("/api/sec-probe/any").GET()), 401, "UNAUTHENTICATED");
    }

    @Test
    void publicEndpointStillWorksWithARevokedSession() throws Exception {
        users.put(9, Role.ADMIN);
        client.loginAs(9);
        users.remove(9);

        assertThat(client.send(client.request("/api/health").GET()).statusCode()).isEqualTo(200);
    }

    // ---- errors raised outside Spring MVC (ERROR dispatch) ---------------------------------------

    @Test
    void filterExceptionOfAnAnonymousRequestIs500JsonNot401() throws Exception {
        HttpResponse<String> response = client.send(client.request("/api/early-probe/throw")
                .header("X-Request-Id", "early-1").GET());

        assertError(response, 500, "INTERNAL_ERROR");
        assertThat(JSON.readTree(response.body()).get("requestId").asString()).isEqualTo("early-1");
    }

    @Test
    void apiExceptionFromAFilterKeepsItsStatusCodeAndHeaders() throws Exception {
        HttpResponse<String> response = client.send(client.request("/api/early-probe/api-exception").GET());

        assertError(response, 429, "LOGIN_RATE_LIMITED");
        assertThat(JSON.readTree(response.body()).get("message").asString()).isEqualTo("请 30 秒后再试");
        assertThat(response.headers().firstValue("Retry-After")).hasValue("30");
    }

    @Test
    void apiExceptionFromAFilterInsideTheSecuredAreaKeepsItsCode() throws Exception {
        client.loginAs(TestSessions.ADMIN);

        assertError(client.send(client.request("/api/late-probe/api-exception").GET()), 401, "UNAUTHENTICATED");
        assertError(client.send(client.request("/api/late-probe/throw").GET()), 500, "INTERNAL_ERROR");
    }

    @Test
    void errorDispatchResponsesCarryTheSecurityHeaders() throws Exception {
        assertSecurityHeaders(client.send(client.request("/api/early-probe/throw").GET()));

        client.loginAs(TestSessions.ADMIN);
        assertSecurityHeaders(client.send(client.request("/api/late-probe/throw").GET()));
    }

    // ---- list parameters and optimistic lock through MVC -------------------------------------

    @Test
    void listParametersDefaultAndValidate() throws Exception {
        client.loginAs(TestSessions.VIEWER);

        JsonNode defaults = JSON.readTree(client.send(client.request("/api/sec-probe/list").GET()).body());
        assertThat(defaults.toString()).isEqualTo(
                "{\"page\":1,\"size\":20,\"sort\":\"updatedAt,DESC\",\"q\":null}");

        HttpResponse<String> invalid = client.send(client.request("/api/sec-probe/list?page=0&size=101&sort=owner,asc").GET());
        assertError(invalid, 400, "VALIDATION_FAILED");
        assertThat(JSON.readTree(invalid.body()).get("fieldErrors").valueStream()
                .map(e -> e.get("field").asString() + ":" + e.get("code").asString()).toList())
                .containsExactly("page:RANGE", "size:RANGE", "sort:INVALID_VALUE");
    }

    @Test
    void untranslatedOptimisticLockFailureIs409() throws Exception {
        client.loginAs(TestSessions.ADMIN);

        assertError(client.send(client.request("/api/sec-probe/conflict").GET()), 409, "VERSION_CONFLICT");
    }

    // ---- helpers ------------------------------------------------------------------------------

    private HttpRequest.Builder postJson(String path, String body) {
        return client.request(path).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
    }

    private static String setCookie(HttpResponse<String> response, String name) {
        return response.headers().allValues("Set-Cookie").stream().filter(c -> c.startsWith(name + "="))
                .findFirst().orElseThrow(() -> new AssertionError("no Set-Cookie for " + name));
    }

    static void assertSecurityHeaders(HttpResponse<String> response) {
        var headers = response.headers();
        assertThat(headers.firstValue("X-Content-Type-Options")).hasValue("nosniff");
        assertThat(headers.firstValue("X-Frame-Options")).hasValue("DENY");
        assertThat(headers.firstValue("Referrer-Policy")).hasValue("same-origin");
        assertThat(headers.firstValue("Content-Security-Policy")).hasValue("default-src 'none'; frame-ancestors 'none'");
    }

    static void assertError(HttpResponse<String> response, int status, String code) throws IOException {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
                type -> assertThat(type).startsWith("application/json"));
        JsonNode json = JSON.readTree(response.body());
        assertThat(json.get("code").asString()).isEqualTo(code);
        assertThat(json.get("message").asString()).isNotBlank();
        assertThat(json.get("requestId").asString())
                .isEqualTo(response.headers().firstValue("X-Request-Id").orElseThrow());
    }

    // ---- probes, only in this test's context ------------------------------------------------

    enum ProbeSort implements SortField {
        NAME("name", "name"), UPDATED_AT("updatedAt", "updated_at");

        private final String apiName;
        private final String column;

        ProbeSort(String apiName, String column) {
            this.apiName = apiName;
            this.column = column;
        }

        @Override
        public String apiName() {
            return apiName;
        }

        @Override
        public String column() {
            return column;
        }
    }

    record ProbeBody(@NotBlank String name) {
    }

    @TestConfiguration(proxyBeanMethods = false)
    @Import(ProbeController.class)
    static class ProbeConfig {

        /** Before Spring Security: its exceptions reach the ERROR dispatch of an anonymous request. */
        @Bean
        FilterRegistrationBean<Filter> earlyProbeFilter() {
            FilterRegistrationBean<Filter> registration = new FilterRegistrationBean<>(probeFilter(
                    new ApiException(ErrorCode.LOGIN_RATE_LIMITED, "请 30 秒后再试", null, Map.of("Retry-After", "30"))));
            registration.addUrlPatterns("/api/early-probe/*");
            registration.setOrder(-102);
            return registration;
        }

        /** After Spring Security (default order): only signed-in requests get here. */
        @Bean
        FilterRegistrationBean<Filter> lateProbeFilter() {
            FilterRegistrationBean<Filter> registration = new FilterRegistrationBean<>(
                    probeFilter(new ApiException(ErrorCode.UNAUTHENTICATED)));
            registration.addUrlPatterns("/api/late-probe/*");
            return registration;
        }

        private static Filter probeFilter(ApiException apiException) {
            return (request, response, chain) -> {
                String uri = ((HttpServletRequest) request).getRequestURI();
                if (uri.endsWith("/api-exception")) {
                    throw apiException;
                }
                throw new IllegalStateException("probe filter failure");
            };
        }
    }

    @RestController
    static class ProbeController {

        @AdminOnly
        @GetMapping("/api/sec-probe/admin")
        Map<String, String> admin() {
            return Map.of("ok", "admin");
        }

        @EditorOrAdmin
        @GetMapping("/api/sec-probe/editor")
        Map<String, String> editor() {
            return Map.of("ok", "editor");
        }

        @AnyRole
        @GetMapping("/api/sec-probe/any")
        CurrentUser any(@AuthenticationPrincipal CurrentUser user) {
            return user;
        }

        @AdminOnly
        @PostMapping(path = "/api/sec-probe/admin-body", consumes = "application/json")
        ProbeBody adminBody(@Valid @RequestBody ProbeBody body) {
            return body;
        }

        @AnyRole
        @GetMapping("/api/sec-probe/list")
        Map<String, Object> list(@SortWhitelist(ProbeSort.class) PageQuery query) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("page", query.page());
            result.put("size", query.size());
            result.put("sort", query.sort().field().apiName() + "," + query.sort().direction());
            result.put("q", query.q());
            return result;
        }

        @AdminOnly
        @GetMapping("/api/sec-probe/admin-list")
        int adminList(@SortWhitelist(ProbeSort.class) PageQuery query) {
            return query.size();
        }

        @AdminOnly
        @GetMapping("/api/sec-probe/conflict")
        void conflict() {
            throw new OptimisticLockingFailureException("concurrent update");
        }
    }
}
