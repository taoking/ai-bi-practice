package org.aibi.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Both answers a create can give, whatever the current default of the application is. */
class PublicSamplesTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final List<String> requests = Collections.synchronizedList(new ArrayList<>());
    private int saveStatus = 200;
    private HttpServer server;
    private ApiClient client;

    @BeforeEach
    void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            boolean save = exchange.getRequestMethod().equals("PUT");
            requests.add((exchange.getRequestMethod() + " " + exchange.getRequestURI() + " " + body).strip());
            byte[] response = """
                    {"id": 7, "visibility": "ALL_USERS", "version": 4}""".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(save ? saveStatus : 200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        client = new ApiClient(server.getAddress().getPort());
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void sendsNothingWhenItIsPublicAlready() throws Exception {
        JsonNode created = created("ALL_USERS");

        assertThat(PublicSamples.publicChart(client, created)).isSameAs(created);
        assertThat(PublicSamples.publicDashboard(client, created)).isSameAs(created);
        assertThat(requests).isEmpty();
    }

    @Test
    void opensARestrictedOneWithItsVersionAndReturnsTheNewVersion() throws Exception {
        JsonNode chart = PublicSamples.publicChart(client, created("SPECIFIC_USERS"));
        JsonNode dashboard = PublicSamples.publicDashboard(client, created("SPECIFIC_USERS"));

        assertThat(List.of(chart, dashboard)).allSatisfy(opened -> {
            assertThat(opened.get("visibility").asString()).isEqualTo("ALL_USERS");
            assertThat(opened.get("version").asLong()).isEqualTo(4);
        });
        assertThat(requests).hasSize(4);
        assertSave(requests.get(0), "/api/charts/7/visibility");
        assertThat(requests.get(1)).isEqualTo("GET /api/charts/7");
        assertSave(requests.get(2), "/api/dashboards/7/visibility");
        assertThat(requests.get(3)).isEqualTo("GET /api/dashboards/7");
    }

    @Test
    void failsWhenItCannotBeOpened() {
        saveStatus = 403;

        assertThatThrownBy(() -> PublicSamples.publicChart(client, created("SPECIFIC_USERS")))
                .isInstanceOf(AssertionError.class).hasMessageContaining("/api/charts/7/visibility");
        assertThat(requests).hasSize(1);
    }

    @Test
    void failsWithoutAVisibilityInTheResponse() {
        assertThatThrownBy(() -> PublicSamples.publicChart(client, JSON.readTree("{\"id\": 7, \"version\": 3}")))
                .hasMessageContaining("visibility");
        assertThat(requests).isEmpty();
    }

    private static void assertSave(String request, String path) {
        String prefix = "PUT " + path + " ";
        assertThat(request).startsWith(prefix);
        assertThat(JSON.readTree(request.substring(prefix.length()))).isEqualTo(JSON.readTree("""
                {"visibility": "ALL_USERS", "userIds": [], "version": 3}"""));
    }

    private static JsonNode created(String visibility) {
        return JSON.readTree("{\"id\": 7, \"visibility\": \"" + visibility + "\", \"version\": 3}");
    }
}
