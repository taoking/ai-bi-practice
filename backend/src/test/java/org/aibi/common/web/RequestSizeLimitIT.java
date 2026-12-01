package org.aibi.common.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.net.CookieManager;
import java.net.HttpCookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.TestcontainersConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Request body limit over real HTTP with the default {@code BI_MAX_REQUEST_BYTES} of 1 MB (PRD §2.4,
 * 架构 §2.5.2 ②, #60). The bodies go to {@code POST /api/auth/login}: a body that passes the limit is parsed
 * and answered 401 {@code BAD_CREDENTIALS}, one that does not is 413 {@code PAYLOAD_TOO_LARGE}. Nginx allows
 * 2 MB, so everything between 1 and 2 MB depends on this filter.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfig.class)
class RequestSizeLimitIT {

    private static final int LIMIT = 1_048_576;
    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    @LocalServerPort
    int port;

    private final CookieManager cookies = new CookieManager();
    private HttpClient http;
    private String csrfToken;

    @BeforeEach
    void fetchCsrfToken() throws Exception {
        http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).cookieHandler(cookies).build();
        http.send(HttpRequest.newBuilder(uri("/api/auth/csrf")).GET().build(), HttpResponse.BodyHandlers.discarding());
        csrfToken = cookies.getCookieStore().getCookies().stream().filter(c -> c.getName().equals("XSRF-TOKEN"))
                .map(HttpCookie::getValue).findFirst().orElseThrow();
    }

    @Test
    void bodyOfExactlyTheLimitIsAccepted() throws Exception {
        HttpResponse<String> response = send(HttpRequest.BodyPublishers.ofByteArray(loginBody(LIMIT)), true);

        assertError(response, 401, "BAD_CREDENTIALS");
    }

    @Test
    void oneByteOverTheLimitIs413() throws Exception {
        HttpResponse<String> response = send(HttpRequest.BodyPublishers.ofByteArray(loginBody(LIMIT + 1)), true);

        assertError(response, 413, "PAYLOAD_TOO_LARGE");
    }

    /** Refused before CSRF and authentication: no token, no session, still a JSON 413. */
    @Test
    void oversizedBodyIs413EvenWithoutCsrfTokenOrSession() throws Exception {
        HttpResponse<String> response = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build().send(
                HttpRequest.newBuilder(uri("/api/users")).header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(loginBody(LIMIT + 1))).build(),
                HttpResponse.BodyHandlers.ofString());

        assertError(response, 413, "PAYLOAD_TOO_LARGE");
    }

    @Test
    void chunkedBodyWithinTheLimitIsAccepted() throws Exception {
        byte[] body = loginBody(LIMIT);

        HttpResponse<String> response = send(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(body)), true);

        assertError(response, 401, "BAD_CREDENTIALS");
    }

    /** 架构 §2.5.2: chunked 1.5 MB without Content-Length is 413, found while Jackson reads the stream. */
    @Test
    void chunkedBodyOverTheLimitIs413() throws Exception {
        byte[] body = loginBody(LIMIT + LIMIT / 2);

        HttpResponse<String> response = send(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(body)), true);

        assertError(response, 413, "PAYLOAD_TOO_LARGE");
    }

    @Test
    void chunkedBodyOneByteOverTheLimitIs413() throws Exception {
        byte[] body = loginBody(LIMIT + 1);

        HttpResponse<String> response = send(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(body)), true);

        assertError(response, 413, "PAYLOAD_TOO_LARGE");
    }

    private HttpResponse<String> send(HttpRequest.BodyPublisher body, boolean withCsrf) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri("/api/auth/login"))
                .header("Content-Type", "application/json")
                // A fresh client IP per request keeps the login rate limit out of the way.
                .header("X-Forwarded-For", "203.0.113." + (SEQUENCE.incrementAndGet() % 250 + 1))
                .POST(body);
        if (withCsrf) {
            request.header("X-XSRF-TOKEN", csrfToken);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** A valid login JSON of exactly {@code size} bytes: unknown user, padded by an ignored field. */
    private static byte[] loginBody(int size) {
        String head = "{\"username\":\"nobody" + SEQUENCE.incrementAndGet() + "\",\"password\":\"Wrong-pass-1\",\"pad\":\"";
        String tail = "\"}";
        String json = head + "a".repeat(size - head.length() - tail.length()) + tail;
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        assertThat(bytes).hasSize(size);
        return bytes;
    }

    private static void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
                type -> assertThat(type).startsWith("application/json"));
        JsonNode json = JsonMapper.builder().build().readTree(response.body());
        assertThat(json.get("code").asString()).isEqualTo(code);
        assertThat(json.get("requestId").asString()).isEqualTo(response.headers().firstValue("X-Request-Id").orElseThrow());
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }
}
