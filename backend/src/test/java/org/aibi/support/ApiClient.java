package org.aibi.support;

import java.io.IOException;
import java.net.CookieManager;
import java.net.HttpCookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Optional;

/**
 * Real-HTTP client for integration tests that behaves like the SPA: keeps cookies ({@code BI_SESSION},
 * {@code XSRF-TOKEN}) and copies the CSRF cookie into the {@code X-XSRF-TOKEN} header of non-GET requests.
 */
public final class ApiClient {

    public static final String CSRF_COOKIE = "XSRF-TOKEN";
    public static final String CSRF_HEADER = "X-XSRF-TOKEN";

    private final int port;
    private final CookieManager cookies = new CookieManager();
    private final HttpClient http;

    public ApiClient(int port) {
        this.port = port;
        this.http = HttpClient.newBuilder().cookieHandler(cookies).build();
    }

    /** Fetches a CSRF token: {@code GET /api/auth/csrf}. */
    public ApiClient withCsrf() throws IOException, InterruptedException {
        send(request("/api/auth/csrf").GET());
        return this;
    }

    /** Signs in as a {@link TestSessions} user and fetches a CSRF token. */
    public ApiClient loginAs(long userId) throws IOException, InterruptedException {
        send(request("/api/auth/csrf").header(TestSessions.LOGIN_HEADER, Long.toString(userId)).GET());
        return this;
    }

    public HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
    }

    public Optional<String> cookie(String name) {
        return cookies.getCookieStore().getCookies().stream()
                .filter(c -> c.getName().equals(name)).map(HttpCookie::getValue).findFirst();
    }

    public void removeCookie(String name) {
        cookies.getCookieStore().getCookies().stream().filter(c -> c.getName().equals(name)).toList()
                .forEach(c -> cookies.getCookieStore().remove(null, c));
    }

    /** Sends with cookies; adds {@code X-XSRF-TOKEN} to non-GET requests unless the test set it. */
    public HttpResponse<String> send(HttpRequest.Builder builder) throws IOException, InterruptedException {
        return send(builder, HttpResponse.BodyHandlers.ofString());
    }

    /** {@link #send(HttpRequest.Builder)} for a body that is not text. */
    public <T> HttpResponse<T> send(HttpRequest.Builder builder, HttpResponse.BodyHandler<T> bodyHandler)
            throws IOException, InterruptedException {
        HttpRequest request = builder.build();
        Optional<String> token = cookie(CSRF_COOKIE);
        if (!"GET".equals(request.method()) && token.isPresent() && request.headers().firstValue(CSRF_HEADER).isEmpty()) {
            request = HttpRequest.newBuilder(request, (name, value) -> true).header(CSRF_HEADER, token.get()).build();
        }
        return http.send(request, bodyHandler);
    }

    /** Sends exactly what the builder holds, without adding a CSRF header. */
    public HttpResponse<String> sendRaw(HttpRequest.Builder builder) throws IOException, InterruptedException {
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
