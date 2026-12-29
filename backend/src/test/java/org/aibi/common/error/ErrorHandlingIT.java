package org.aibi.common.error;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;

import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import org.aibi.TestcontainersConfig;
import org.aibi.common.web.RequestIdFilter;
import org.aibi.support.ApiClient;
import org.aibi.support.TestSessions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.stereotype.Service;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.NoHandlerFoundException;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * End-to-end error handling over real HTTP (PRD §2.4, 架构 §2.5.4): every error path renders
 * {@link ErrorBody} with the request ID of the {@code X-Request-Id} header.
 *
 * <p>Requests are sent as a signed-in ADMIN with a CSRF token ({@link TestSessions}), so they get past the
 * security chain; the chain's own errors are covered by {@code auth.SecurityChainIT}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
@Import({TestcontainersConfig.class, TestSessions.Config.class, ErrorHandlingIT.ProbeConfig.class})
class ErrorHandlingIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    @LocalServerPort
    int port;

    @Autowired
    MockMvc mvc;

    ApiClient client;

    @BeforeEach
    void signIn() throws Exception {
        client = new ApiClient(port).loginAs(TestSessions.ADMIN);
    }

    // ---- request ID -------------------------------------------------------------------------

    @Test
    void reusesAValidIncomingRequestIdInHeaderAndBody() throws Exception {
        Reply reply = send(get("/api/nope").header("X-Request-Id", "client-req-42"));

        assertThat(reply.requestIdHeader()).isEqualTo("client-req-42");
        assertThat(reply.json().get("requestId").asString()).isEqualTo("client-req-42");
    }

    @Test
    void replacesAnInvalidIncomingRequestId() throws Exception {
        Reply reply = send(get("/api/nope").header("X-Request-Id", "has space"));

        assertThat(reply.requestIdHeader()).matches("[0-9a-f]{32}");
        assertThat(reply.json().get("requestId").asString()).isEqualTo(reply.requestIdHeader());
    }

    @Test
    void successfulResponsesCarryARequestIdToo() throws Exception {
        Reply reply = send(get("/api/probe/ok"));

        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.requestIdHeader()).matches("[0-9a-f]{32}");
    }

    // ---- 404 / 405 / 415 ----------------------------------------------------------------------

    @Test
    void unknownApiPathIs404WithResourceTypeApi() throws Exception {
        Reply reply = send(get("/api/does-not-exist"));

        assertErrorBody(reply, 404, "NOT_FOUND");
        assertThat(reply.json().at("/details/resourceType").asString()).isEqualTo("API");
        assertThat(reply.json().has("fieldErrors")).isFalse();
    }

    /**
     * 架构 §7: with {@code spring.web.resources.add-mappings=false} there is no catch-all resource
     * handler, so Spring Framework 7 raises {@code NoHandlerFoundException}, not {@code NoResourceFoundException}.
     */
    @Test
    void unknownPathRaisesNoHandlerFoundException() throws Exception {
        var result = mvc.perform(MockMvcRequestBuilders.get("/api/does-not-exist")
                .session(TestSessions.session(TestSessions.ADMIN))).andReturn();

        assertThat(result.getResolvedException()).isInstanceOf(NoHandlerFoundException.class);
        assertThat(result.getResponse().getStatus()).isEqualTo(404);
    }

    /** The backend only serves /api/** (架构 §2.5.2): other paths are denied, still as JSON. */
    @Test
    void pathOutsideApiIsDeniedAsJson() throws Exception {
        assertErrorBody(send(get("/index.html")), 403, "FORBIDDEN");
    }

    @Test
    void errorBodyIsJsonEvenWhenTheClientOnlyAcceptsHtml() throws Exception {
        Reply reply = send(get("/api/does-not-exist").header("Accept", "text/html"));

        assertErrorBody(reply, 404, "NOT_FOUND");
    }

    @Test
    void wrongMethodIs405WithAllowHeader() throws Exception {
        Reply reply = send(request("/api/probe/body").DELETE());

        assertErrorBody(reply, 405, "METHOD_NOT_ALLOWED");
        assertThat(reply.response().headers().firstValue("Allow")).hasValue("POST");
    }

    @Test
    void nonJsonContentTypeIs415() throws Exception {
        Reply reply = send(request("/api/probe/body")
                .header("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofString("name=x")));

        assertErrorBody(reply, 415, "UNSUPPORTED_MEDIA_TYPE");
        assertThat(reply.json().get("message").asString()).isEqualTo("不支持请求的 Content-Type");
    }

    // ---- 400 ----------------------------------------------------------------------------------

    @Test
    void malformedJsonIsBadRequest() throws Exception {
        Reply reply = send(postJson("/api/probe/body", "{\"name\": "));

        assertErrorBody(reply, 400, "BAD_REQUEST");
        assertThat(reply.json().has("fieldErrors")).isFalse();
    }

    @Test
    void missingBodyIsBadRequest() throws Exception {
        assertErrorBody(send(postJson("/api/probe/body", "")), 400, "BAD_REQUEST");
    }

    @Test
    void jsonValueOfTheWrongTypeIsValidationFailedWithItsJsonPath() throws Exception {
        Reply reply = send(postJson("/api/probe/body",
                "{\"name\":\"a\",\"items\":[{\"value\":\"x\"},{\"value\":{\"nested\":1}}]}"));

        assertErrorBody(reply, 400, "VALIDATION_FAILED");
        assertThat(fieldErrors(reply)).containsExactly(
                Map.of("field", "items[1].value", "code", "INVALID_VALUE", "message", "取值不合法"));
    }

    @Test
    void beanValidationErrorsAreListedPerJsonPath() throws Exception {
        Reply reply = send(postJson("/api/probe/body",
                "{\"name\":\" \",\"items\":[{\"value\":\"ok\"},{\"value\":\"\"}],\"count\":0}")
                .header("Accept-Language", "en"));

        assertErrorBody(reply, 400, "VALIDATION_FAILED");
        assertThat(reply.json().get("message").asString()).isEqualTo("请求参数校验未通过");
        List<Map<String, String>> errors = fieldErrors(reply);
        assertThat(errors).extracting(e -> e.get("field") + ":" + e.get("code"))
                .containsExactlyInAnyOrder("name:REQUIRED", "items[1].value:REQUIRED", "count:RANGE");
        // Messages stay Chinese whatever Accept-Language says (spring.web.locale-resolver=fixed).
        assertThat(errors).allSatisfy(e -> assertThat(e.get("message")).containsPattern("\\p{IsHan}"));
    }

    @Test
    void constrainedRequestParameterIsValidationFailedNamedAfterTheParameter() throws Exception {
        Reply reply = send(get("/api/probe/param?size=0"));

        assertErrorBody(reply, 400, "VALIDATION_FAILED");
        assertThat(fieldErrors(reply)).extracting(e -> e.get("field") + ":" + e.get("code"))
                .containsExactly("size:RANGE");
    }

    @Test
    void missingRequestParameterIsBadRequest() throws Exception {
        assertErrorBody(send(get("/api/probe/param")), 400, "BAD_REQUEST");
    }

    @Test
    void nonNumericPathIdIsBadRequest() throws Exception {
        assertErrorBody(send(get("/api/probe/items/abc")), 400, "BAD_REQUEST");
    }

    @Test
    void serviceMethodValidationIsValidationFailedWithJsonPathOfTheBody() throws Exception {
        Reply reply = send(get("/api/probe/service"));

        assertErrorBody(reply, 400, "VALIDATION_FAILED");
        assertThat(fieldErrors(reply)).extracting(e -> e.get("field") + ":" + e.get("code"))
                .containsExactlyInAnyOrder("items[0].value:REQUIRED", "name:REQUIRED");
    }

    // ---- ApiException -------------------------------------------------------------------------

    @Test
    void apiExceptionUsesItsCodeStatusAndDetails() throws Exception {
        Reply reply = send(get("/api/probe/conflict"));

        assertErrorBody(reply, 409, "VERSION_CONFLICT");
        assertThat(reply.json().get("message").asString()).isEqualTo("该内容已被其他人修改");
        assertThat(reply.json().at("/details/currentVersion").asInt()).isEqualTo(3);
    }

    @Test
    void apiExceptionCanOverrideMessageAndAddHeaders() throws Exception {
        Reply reply = send(get("/api/probe/rate-limited"));

        assertErrorBody(reply, 429, "LOGIN_RATE_LIMITED");
        assertThat(reply.json().get("message").asString()).isEqualTo("请 120 秒后再试");
        assertThat(reply.response().headers().firstValue("Retry-After")).hasValue("120");
    }

    // ---- 500 ----------------------------------------------------------------------------------

    @Test
    void unexpectedExceptionIs500WithFixedMessageAndNoInternals() throws Exception {
        Reply reply = send(get("/api/probe/boom"));

        assertErrorBody(reply, 500, "INTERNAL_ERROR");
        assertThat(reply.json().get("message").asString()).isEqualTo("服务器内部错误");
        assertThat(reply.body()).doesNotContain("jdbc:", "secret", "IllegalStateException", "at org.");
    }

    /** 架构 §2.10 / §7: Boot 4.1 ECS output puts MDC entries such as requestId at the top level of each line. */
    @Test
    void errorLogLineIsStructuredJsonWithTheRequestId(CapturedOutput output) throws Exception {
        send(get("/api/probe/boom").header("X-Request-Id", "log-req-7"));

        JsonNode line = output.getAll().lines()
                .filter(l -> l.startsWith("{") && l.contains("\"log-req-7\""))
                .map(JSON::readTree)
                .filter(json -> "unexpected error".equals(json.path("message").asString()))
                .findFirst().orElseThrow();
        assertThat(line.get("requestId").asString()).isEqualTo("log-req-7");
        assertThat(line.at("/log/level").asString()).isEqualTo("ERROR");
        assertThat(line.at("/log/logger").asString()).isEqualTo(GlobalExceptionHandler.class.getName());
        assertThat(line.has("@timestamp")).isTrue();
        assertThat(line.at("/service/name").asString()).isEqualTo("bi-backend");
        // The stack trace belongs in the log, and only there.
        assertThat(line.at("/error/stack_trace").asString()).contains("IllegalStateException");
    }

    @Test
    void internalErrorNeverUsesACustomMessage() throws Exception {
        Reply reply = send(get("/api/probe/internal-with-message"));

        assertErrorBody(reply, 500, "INTERNAL_ERROR");
        assertThat(reply.json().get("message").asString()).isEqualTo("服务器内部错误");
    }

    // ---- errors outside Spring MVC (servlet filters) ------------------------------------------

    @Test
    void exceptionThrownByAFilterIs500ErrorBodyWithTheSameRequestId() throws Exception {
        Reply reply = send(get("/api/filter-probe/throw").header("X-Request-Id", "filter-req-1"));

        assertErrorBody(reply, 500, "INTERNAL_ERROR");
        assertThat(reply.requestIdHeader()).isEqualTo("filter-req-1");
        assertThat(reply.json().get("requestId").asString()).isEqualTo("filter-req-1");
        assertThat(reply.body()).doesNotContain("filter secret");
    }

    @Test
    void sendErrorFromAFilterIsMappedToItsErrorCode() throws Exception {
        assertErrorBody(send(get("/api/filter-probe/forbidden")), 403, "FORBIDDEN");
    }

    /** Only the ERROR dispatch may reach the error controller; a direct request is outside /api/**. */
    @Test
    void requestingTheErrorPathDirectlyIsDenied() throws Exception {
        assertErrorBody(send(get("/error")), 403, "FORBIDDEN");
    }

    // ---- helpers ------------------------------------------------------------------------------

    private static void assertErrorBody(Reply reply, int status, String code) {
        assertThat(reply.status()).as(reply.body()).isEqualTo(status);
        assertThat(reply.response().headers().firstValue("Content-Type")).hasValueSatisfying(
                type -> assertThat(type).startsWith("application/json"));
        JsonNode json = reply.json();
        assertThat(json.get("code").asString()).isEqualTo(code);
        assertThat(json.get("message").asString()).isNotBlank();
        assertThat(json.get("requestId").asString()).isEqualTo(reply.requestIdHeader()).isNotBlank();
    }

    private static List<Map<String, String>> fieldErrors(Reply reply) {
        return JSON.convertValue(reply.json().get("fieldErrors"),
                JSON.getTypeFactory().constructCollectionType(List.class,
                        JSON.getTypeFactory().constructMapType(Map.class, String.class, String.class)));
    }

    private HttpRequest.Builder request(String path) {
        return client.request(path);
    }

    private HttpRequest.Builder get(String path) {
        return request(path).GET();
    }

    private HttpRequest.Builder postJson(String path, String body) {
        return request(path).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
    }

    private Reply send(HttpRequest.Builder builder) throws IOException, InterruptedException {
        return new Reply(client.send(builder));
    }

    record Reply(HttpResponse<String> response) {
        int status() {
            return response.statusCode();
        }

        String body() {
            return response.body();
        }

        JsonNode json() {
            return JSON.readTree(response.body());
        }

        String requestIdHeader() {
            return response.headers().firstValue(RequestIdFilter.HEADER).orElse(null);
        }
    }

    // ---- probe endpoints, only in this test's context -----------------------------------------

    record ProbeItem(@NotBlank String value) {
    }

    record ProbeBody(@NotBlank String name, @Size(max = 3) List<@Valid ProbeItem> items, @Min(1) Integer count) {
    }

    @TestConfiguration(proxyBeanMethods = false)
    @Import({ProbeController.class, ProbeService.class})
    static class ProbeConfig {

        @Bean
        FilterRegistrationBean<Filter> failingFilter() {
            Filter filter = (request, response, chain) -> {
                String uri = ((jakarta.servlet.http.HttpServletRequest) request).getRequestURI();
                if (uri.endsWith("/throw")) {
                    throw new IllegalStateException("filter secret");
                }
                ((HttpServletResponse) response).sendError(403);
            };
            FilterRegistrationBean<Filter> registration = new FilterRegistrationBean<>(filter);
            registration.addUrlPatterns("/api/filter-probe/*");
            return registration;
        }
    }

    @Validated
    @Service
    static class ProbeService {

        void save(@Valid ProbeBody body) {
        }
    }

    @RestController
    static class ProbeController {

        @Autowired
        ProbeService service;

        @GetMapping("/api/probe/ok")
        Map<String, String> ok() {
            return Map.of("status", "ok");
        }

        @PostMapping(path = "/api/probe/body", consumes = "application/json")
        ProbeBody body(@Valid @RequestBody ProbeBody body) {
            return body;
        }

        @GetMapping("/api/probe/param")
        int param(@RequestParam @Min(1) int size) {
            return size;
        }

        @GetMapping("/api/probe/items/{id}")
        long item(@PathVariable long id) {
            return id;
        }

        @GetMapping("/api/probe/service")
        void service() {
            service.save(new ProbeBody("", List.of(new ProbeItem(" ")), 1));
        }

        @GetMapping("/api/probe/conflict")
        void conflict() {
            throw new ApiException(ErrorCode.VERSION_CONFLICT, null, Map.of("currentVersion", 3));
        }

        @GetMapping("/api/probe/rate-limited")
        void rateLimited() {
            throw new ApiException(ErrorCode.LOGIN_RATE_LIMITED, "请 120 秒后再试", null, Map.of("Retry-After", "120"));
        }

        @GetMapping("/api/probe/boom")
        void boom() {
            throw new IllegalStateException("secret jdbc:postgresql://metadb/bi");
        }

        @GetMapping("/api/probe/internal-with-message")
        void internalWithMessage() {
            throw new ApiException(ErrorCode.INTERNAL_ERROR, "secret internal detail");
        }
    }
}
