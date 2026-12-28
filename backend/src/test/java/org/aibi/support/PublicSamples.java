package org.aibi.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Opens a chart or dashboard a test has just created to everybody, for samples that somebody other than the owner or an
 * ADMIN uses. Tests of the default, of restricted resources, or with only the owner or an ADMIN do not need it.
 *
 * <p>Nothing is sent when the response of the create says {@code ALL_USERS} already, so the version, {@code updatedAt}
 * and the audit log stay as the create left them. Open the charts before they are placed on a dashboard.
 */
public final class PublicSamples {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private PublicSamples() {
    }

    /**
     * @param manager the owner with a grant for the datasource, or an ADMIN
     * @param created the body of {@code POST /api/charts}
     * @return the chart as it is now; its {@code version} is the one for the next change
     */
    public static JsonNode publicChart(ApiClient manager, JsonNode created) throws Exception {
        return open(manager, "/api/charts/", created);
    }

    /**
     * @param manager the owner with a grant for the datasources of the filters, or an ADMIN
     * @param created the body of {@code POST /api/dashboards}
     * @return the dashboard as it is now; its {@code version} is the one for the next change
     */
    public static JsonNode publicDashboard(ApiClient manager, JsonNode created) throws Exception {
        return open(manager, "/api/dashboards/", created);
    }

    private static JsonNode open(ApiClient manager, String path, JsonNode created) throws Exception {
        if ("ALL_USERS".equals(created.required("visibility").asString())) {
            return created;
        }
        String resource = path + created.required("id").asLong();
        ok(manager, manager.request(resource + "/visibility").header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of("visibility", "ALL_USERS",
                        "userIds", List.of(), "version", created.required("version").asLong())))));
        return ok(manager, manager.request(resource).GET());
    }

    private static JsonNode ok(ApiClient client, HttpRequest.Builder request) throws Exception {
        HttpResponse<String> response = client.send(request.timeout(Duration.ofSeconds(30)));
        assertThat(response.statusCode()).as("%s %s: %s", response.request().method(), response.request().uri(),
                response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }
}
