package org.aibi.report;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.TestcontainersConfig;
import org.aibi.common.security.Role;
import org.aibi.support.ApiClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What the {@code Report*IT} share: users, datasources and datasets written past the services (nothing connects to them),
 * requests over real HTTP, and a snapshot of everything a refused request must not change.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfig.class)
abstract class ReportHttp {

    static final JsonMapper JSON = JsonMapper.builder().build();
    static final long MISSING = 999_999_999L;
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    /** Of every name written here; other tests on the same database search by "contains". */
    static final String PREFIX = "t532-";
    private static final String PASSWORD = "Pass-word-1";

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    PasswordEncoder passwords;

    ApiClient admin;
    long adminId;

    /** A dataset with the fields {@code city}, {@code amount} and {@code day}. */
    record Dataset(long id, long city, long amount, long day) {
    }

    /** Everything a refused request must not change. */
    record State(List<Map<String, Object>> reports, List<Map<String, Object>> datasets,
            List<Map<String, Object>> fields, List<Map<String, Object>> visibleUsers, long auditRows) {
    }

    @BeforeEach
    void signIn() throws Exception {
        admin = login(TestcontainersConfig.ADMIN_USERNAME, TestcontainersConfig.ADMIN_PASSWORD);
        adminId = jdbc.sql("SELECT id FROM app_user WHERE username = ?").param(TestcontainersConfig.ADMIN_USERNAME)
                .query(Long.class).single();
    }

    @AfterEach
    void cleanUp() {
        jdbc.sql("ALTER TABLE audit_log DROP CONSTRAINT IF EXISTS ck_test_reject").update();
        jdbc.sql("DELETE FROM report WHERE name LIKE ?").param(PREFIX + "%").update();
        jdbc.sql("DELETE FROM dataset WHERE name LIKE ?").param(PREFIX + "%").update();
        jdbc.sql("DELETE FROM datasource WHERE name LIKE ?").param(PREFIX + "%").update();
        jdbc.sql("DELETE FROM app_user WHERE username LIKE ?").param(PREFIX + "%").update();
    }

    State state() {
        return new State(jdbc.sql("SELECT * FROM report ORDER BY id").query().listOfRows(),
                jdbc.sql("SELECT * FROM report_dataset ORDER BY report_id, dataset_id").query().listOfRows(),
                jdbc.sql("SELECT * FROM report_field_usage ORDER BY report_id, field_id").query().listOfRows(),
                jdbc.sql("SELECT * FROM report_visibility_user ORDER BY report_id, user_id").query().listOfRows(),
                jdbc.sql("SELECT count(*) FROM audit_log WHERE action NOT LIKE 'LOG%'").query(Long.class).single());
    }

    // ---- rows ----------------------------------------------------------------------------------------

    static String uniqueName() {
        return PREFIX + SEQUENCE.incrementAndGet() + "-";
    }

    long insertUser(Role role) {
        return jdbc.sql("""
                INSERT INTO app_user (username, display_name, role, enabled, password_hash, password_changed_at,
                                      created_at, updated_at)
                VALUES (?, 'Somebody', ?, true, ?, now(), now(), now()) RETURNING id""")
                .params(uniqueName(), role.name(), passwords.encode(PASSWORD)).query(Long.class).single();
    }

    long insertDatasource(String accessMode) {
        return jdbc.sql("""
                INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext,
                                        privilege_level, privilege_checked_at, access_mode, owner_id, created_at,
                                        updated_at)
                VALUES (?, 'POSTGRESQL', 'db', 5432, 'shop', 'reader', 'v1:x', 'READ_ONLY', now(), ?, ?, now(), now())
                RETURNING id""").params(uniqueName(), accessMode, adminId).query(Long.class).single();
    }

    void insertGrant(long datasource, long user) {
        jdbc.sql("INSERT INTO datasource_grant VALUES (?, ?, ?, 'admin', now())").params(datasource, user, adminId)
                .update();
    }

    void revokeGrants(long user) {
        jdbc.sql("DELETE FROM datasource_grant WHERE user_id = ?").param(user).update();
    }

    Dataset insertDataset(long datasource) {
        long id = jdbc.sql("""
                INSERT INTO dataset (name, kind, datasource_id, source_schema, source_table, owner_id, created_at,
                                     updated_at)
                VALUES (?, 'TABLE', ?, 'sample', 'orders', ?, now(), now()) RETURNING id""")
                .params(uniqueName(), datasource, adminId).query(Long.class).single();
        List<Long> fields = new ArrayList<>();
        for (String field : List.of("city STRING", "amount DECIMAL", "day DATE")) {
            String[] nameAndType = field.split(" ");
            fields.add(jdbc.sql("""
                    INSERT INTO dataset_field (dataset_id, column_name, ordinal, db_type, data_type, tz_aware,
                                               display_name, role, hidden)
                    VALUES (?, ?, ?, 'x', ?, false, ?, 'DIMENSION', false) RETURNING id""")
                    .params(id, nameAndType[0], fields.size() + 1, nameAndType[1], nameAndType[0])
                    .query(Long.class).single());
        }
        return new Dataset(id, fields.get(0), fields.get(1), fields.get(2));
    }

    /** On a datasource every EDITOR may use. */
    Dataset openDataset() {
        return insertDataset(insertDatasource("ALL_EDITORS"));
    }

    /** Created over the API by the administrator, then handed over; version 0, unpublished. */
    long createReport(String name, Dataset dataset, long ownerId) throws Exception {
        long id = json(admin.send(create(name, template(dataset))), 201).get("id").asLong();
        jdbc.sql("UPDATE report SET owner_id = ? WHERE id = ?").params(ownerId, id).update();
        return id;
    }

    long createReport(Dataset dataset, long ownerId) throws Exception {
        return createReport(uniqueName(), dataset, ownerId);
    }

    /** Straight in the database: no login, no version, no audit row. For the endpoint see {@link #publishReport}. */
    void publish(long report) {
        setVisibility(report, ReportVisibility.ALL_USERS);
    }

    /** As {@link #publish}. */
    void setVisibility(long report, ReportVisibility visibility) {
        jdbc.sql("UPDATE report SET visibility = ? WHERE id = ?").params(visibility.name(), report).update();
    }

    /** As {@link #publish}: puts them on the visibility list. For the endpoint see {@link #saveVisibility}. */
    void insertVisibleUsers(long report, long... users) {
        for (long user : users) {
            jdbc.sql("INSERT INTO report_visibility_user VALUES (?, ?, ?, 'admin', now())")
                    .params(report, user, adminId).update();
        }
    }

    List<Long> visibleUsersOf(long report) {
        return jdbc.sql("SELECT user_id FROM report_visibility_user WHERE report_id = ? ORDER BY user_id").param(report)
                .query(Long.class).list();
    }

    List<Long> datasetsOf(long report) {
        return jdbc.sql("SELECT dataset_id FROM report_dataset WHERE report_id = ? ORDER BY dataset_id").param(report)
                .query(Long.class).list();
    }

    List<Long> fieldsOf(long report) {
        return jdbc.sql("SELECT field_id FROM report_field_usage WHERE report_id = ? ORDER BY field_id").param(report)
                .query(Long.class).list();
    }

    /** Blocks until so many statements of this database wait for a lock. */
    void awaitLockWaiters(int expected) {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(20));
        while (jdbc.sql("""
                SELECT count(*) FROM pg_stat_activity
                 WHERE datname = current_database() AND wait_event_type = 'Lock'""")
                .query(Integer.class).single() < expected) {
            assertThat(Instant.now()).as("requests wait for the lock").isBefore(deadline);
            Thread.onSpinWait();
        }
    }

    // ---- templates -------------------------------------------------------------------------------------

    static Map<String, Object> template(Dataset dataset) {
        return template(dataset, "secret-value");
    }

    /** Uses all three fields: {@code day} in a cell, {@code amount} in a sort key only, {@code city} in the filter only. */
    static Map<String, Object> template(Dataset dataset, String filterValue) {
        return template(dataset.id(), List.of(
                Map.of("id", "c-b1", "row", 1, "column", 2, "content", Map.of("type", "TEXT", "text", "secret-text")),
                Map.of("id", "c-a1", "row", 1, "column", 1, "expand", "DOWN", "content",
                        Map.of("type", "DETAIL", "sourceId", "s1", "fieldId", dataset.day(), "sorts",
                                List.of(Map.of("fieldId", dataset.amount(), "direction", "ASC"))))),
                List.of(Map.of("fieldId", dataset.city(), "operator", "EQ", "values", List.of(filterValue))));
    }

    /** One source, named {@code secret-source}. */
    static Map<String, Object> template(long datasetId, List<?> cells, List<?> filters) {
        return Map.of("templateVersion", 1, "rowCount", 2, "columnCount", 3, "cells", cells, "sources",
                List.of(Map.of("id", "s1", "name", "secret-source", "datasetId", datasetId, "filters", filters)));
    }

    // ---- requests --------------------------------------------------------------------------------------

    HttpRequest.Builder request(String path) {
        return new ApiClient(port).request(path).header("Content-Type", "application/json");
    }

    static HttpRequest.BodyPublisher body(Object body) {
        return HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body));
    }

    HttpRequest.Builder create(String name, Object template) {
        return request("/api/reports").POST(body(Map.of("name", name, "template", template)));
    }

    HttpRequest.Builder update(long report, String name, Object template, long version) {
        return request("/api/reports/" + report)
                .PUT(body(Map.of("name", name, "template", template, "version", version)));
    }

    HttpRequest.Builder delete(long report) {
        return request("/api/reports/" + report).DELETE();
    }

    HttpRequest.Builder get(long report) {
        return request("/api/reports/" + report).GET();
    }

    HttpRequest.Builder getTemplate(long report) {
        return request("/api/reports/" + report + "/template").GET();
    }

    HttpRequest.Builder publishReport(long report, long version) {
        return request("/api/reports/" + report + "/publish").POST(body(Map.of("version", version)));
    }

    HttpRequest.Builder unpublishReport(long report, long version) {
        return request("/api/reports/" + report + "/unpublish").POST(body(Map.of("version", version)));
    }

    HttpRequest.Builder getVisibility(long report) {
        return request("/api/reports/" + report + "/visibility").GET();
    }

    /** {@code PUT /api/reports/{id}/visibility}; {@code userIds} is the complete list. */
    HttpRequest.Builder saveVisibility(long report, ReportVisibility visibility, List<Long> userIds, long version) {
        return request("/api/reports/" + report + "/visibility")
                .PUT(body(Map.of("visibility", visibility.name(), "userIds", userIds, "version", version)));
    }

    static Map<String, Object> with(Map<String, Object> map, String key, Object value) {
        Map<String, Object> changed = new LinkedHashMap<>(map);
        changed.put(key, value);
        return changed;
    }

    ApiClient loginAs(long userId) throws Exception {
        return login(jdbc.sql("SELECT username FROM app_user WHERE id = ?").param(userId).query(String.class).single(),
                PASSWORD);
    }

    /** Each login comes from its own client IP (rate limit). */
    private ApiClient login(String username, String password) throws Exception {
        ApiClient client = new ApiClient(port).withCsrf();
        int n = SEQUENCE.incrementAndGet();
        json(client.send(request("/api/auth/login").header("X-Forwarded-For", "198.53." + n / 250 + "." + (n % 250 + 1))
                .POST(body(Map.of("username", username, "password", password)))), 200);
        return client.withCsrf();
    }

    static JsonNode json(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        return JSON.readTree(response.body());
    }

    static JsonNode assertError(HttpResponse<String> response, int status, String code) {
        JsonNode body = json(response, status);
        assertThat(body.get("code").asString()).as(response.body()).isEqualTo(code);
        return body;
    }

    /** Also that nothing changed. */
    JsonNode assertRefused(ApiClient client, HttpRequest.Builder request, int status, String code) throws Exception {
        State before = state();
        JsonNode body = assertError(client.send(request), status, code);
        assertThat(state()).isEqualTo(before);
        return body;
    }

    static List<Long> ids(JsonNode page) {
        return page.get("items").valueStream().map(item -> item.get("id").asLong()).toList();
    }
}
