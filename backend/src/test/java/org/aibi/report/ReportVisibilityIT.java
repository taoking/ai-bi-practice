package org.aibi.report;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.LongStream;

import org.aibi.common.security.Role;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.support.ApiClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import tools.jackson.databind.JsonNode;

/**
 * {@code GET} and {@code PUT /api/reports/{id}/visibility} over real HTTP, and what they open and close (PRD US-98,
 * 架构 §2.18, 按人可见范围设计 §2.4, §4.2, §5.3). At the same time as other requests: {@link ReportVisibilityConcurrencyIT}.
 */
@ExtendWith(OutputCaptureExtension.class)
class ReportVisibilityIT extends SalesReportHttp {

    private static final ReportVisibility DRAFT = ReportVisibility.UNPUBLISHED;
    private static final ReportVisibility LISTED = ReportVisibility.SPECIFIC_USERS;
    private static final ReportVisibility EVERYBODY = ReportVisibility.ALL_USERS;

    // ---- what the list opens ----------------------------------------------------------------------------

    /**
     * Neither the reader nor the owner has a grant. A draft and a list without the reader get the same answer from every
     * endpoint; being added and removed counts from the next request of the same session on.
     */
    @ParameterizedTest
    @EnumSource(value = Role.class, names = {"EDITOR", "VIEWER"})
    void aReaderSeesResultsWhileOnTheListAndNothingElseEver(Role role, CapturedOutput output) throws Exception {
        SalesDataset sales = sales(DatabaseKind.POSTGRESQL);
        String name = uniqueName();
        long report = json(admin.send(create(name, queried(sales, sales))), 201).get("id").asLong();
        long ownerId = insertUser(Role.EDITOR);
        own(report, ownerId);
        long readerId = insertUser(role);
        ApiClient reader = loginAs(readerId);
        Map<String, HttpRequest.Builder> reads = reads(report);
        Map<String, HttpRequest.Builder> managing = Map.of("template", getTemplate(report),
                "update", update(report, uniqueName(), queried(sales, sales), 0), "delete", delete(report),
                "publish", publishReport(report, 0), "unpublish", unpublishReport(report, 0),
                "read list", getVisibility(report), "save list", saveVisibility(report, EVERYBODY, List.of(), 0));

        Map<String, JsonNode> draftAnswers = new HashMap<>();
        long version = 0;
        // Before anything is published, on a list without them, and after they were removed from it.
        for (String stage : List.of("draft", "unlisted", "removed")) {
            if (stage.equals("unlisted")) {
                json(admin.send(saveVisibility(report, LISTED, List.of(insertUser(role)), version++)), 200);
            } else if (stage.equals("removed")) {
                json(admin.send(saveVisibility(report, LISTED, List.of(readerId), version++)), 200);
                assertServed(reader, report);
                for (HttpRequest.Builder request : managing.values()) {
                    assertRefused(reader, request, 403, "FORBIDDEN");
                }
                assertThat(json(reader.send(get(report)), 200).has("visibleUserCount")).isFalse();
                assertThat(ids(json(reader.send(request("/api/reports?q=" + name).GET()), 200)))
                        .containsExactly(report);
                json(admin.send(saveVisibility(report, LISTED, List.of(), version++)), 200);
            }
            int logStart = output.getAll().length();
            for (Map.Entry<String, HttpRequest.Builder> read : reads.entrySet()) {
                JsonNode error = assertRefused(reader, read.getValue(), 403, "RESOURCE_NOT_VISIBLE");
                assertThat(error.get("message").asString()).isEqualTo("你没有权限查看这份报表");
                assertThat(error.has("details")).isFalse();
                ((tools.jackson.databind.node.ObjectNode) error).remove("requestId");
                assertThat(error).as("%s of %s", read.getKey(), stage)
                        .isEqualTo(draftAnswers.computeIfAbsent(read.getKey(), key -> error));
            }
            for (HttpRequest.Builder request : managing.values()) {
                assertRefused(reader, request, 403, role == Role.VIEWER ? "FORBIDDEN" : "RESOURCE_NOT_VISIBLE");
            }
            JsonNode page = json(reader.send(request("/api/reports?q=" + name).GET()), 200);
            assertThat(page.get("items")).isEmpty();
            assertThat(page.get("total").asInt()).isZero();
            String logged = output.getAll().substring(logStart);
            for (String entry : List.of("-", "REPORT_DATA", "REPORT_EXPORT", "REPORT_PARAMETER_VALUES")) {
                assertThat(logged).contains("resource.visibility_denied resourceType=REPORT resourceId=" + report
                        + " entry=" + entry);
            }
            assertThat(logged).doesNotContain(name);
        }

        // Kept while everybody sees the report, without effect in a draft, and back in force afterwards.
        json(admin.send(saveVisibility(report, LISTED, List.of(readerId), version++)), 200);
        json(admin.send(publishReport(report, version++)), 200);
        assertServed(reader, report);
        json(admin.send(unpublishReport(report, version++)), 200);
        assertRefused(reader, get(report), 403, "RESOURCE_NOT_VISIBLE");
        assertThat(visibleUsersOf(report)).containsExactly(readerId);
        json(admin.send(saveVisibility(report, LISTED, List.of(readerId), version)), 200);
        assertServed(reader, report);
    }

    /** The mistakes in a broken template are for the owner with all grants and for ADMINs only, also on the list. */
    @Test
    void aReaderOnTheListGetsErrorsWithoutDetails() throws Exception {
        SalesDataset sales = sales(DatabaseKind.POSTGRESQL);
        long report = json(admin.send(create(uniqueName(), queried(sales, sales))), 201).get("id").asLong();
        long readerId = insertUser(Role.EDITOR);
        insertGrant(sales.datasourceId(), readerId);
        json(admin.send(saveVisibility(report, LISTED, List.of(readerId), 0)), 200);
        jdbc.sql("UPDATE report SET template = jsonb_set(template, '{cells,0,content,fieldId}', '999999999') WHERE id = ?")
                .param(report).update();
        ApiClient reader = loginAs(readerId);

        for (HttpRequest.Builder request : results(report).values()) {
            JsonNode error = assertRefused(reader, request, 422, "REPORT_INVALID");
            assertThat(error.get("message").asString()).isEqualTo("报表需要所有者处理");
            assertThat(error.has("details")).isFalse();
            assertThat(assertRefused(admin, request, 422, "REPORT_INVALID").has("details")).isTrue();
        }
    }

    // ---- saving ----------------------------------------------------------------------------------------

    @Test
    void savesTheWholeListAndKeepsWhoAddedWhom() throws Exception {
        long ownerId = insertUser(Role.EDITOR);
        ApiClient owner = loginAs(ownerId);
        long report = createReport(openDataset(), ownerId);
        long[] users = {insertUser(Role.VIEWER), insertUser(Role.EDITOR), insertUser(Role.VIEWER)};
        rename(users[0], "c");
        rename(users[1], "B");
        rename(users[2], "a");
        JsonNode created = json(owner.send(getVisibility(report)), 200);
        assertThat(created).isEqualTo(JSON.readTree("{\"visibility\":\"UNPUBLISHED\",\"users\":[],\"version\":0}"));

        JsonNode first = json(admin.send(saveVisibility(report, LISTED, List.of(users[0], users[1]), 0)), 200);

        assertThat(first.propertyNames()).containsExactlyInAnyOrder("visibility", "users", "version");
        assertThat(first.get("version").asLong()).isOne();
        // By username ignoring case, whatever the order of the request.
        assertThat(userIds(first)).containsExactly(users[1], users[0]);
        JsonNode entry = first.at("/users/0");
        assertThat(entry.propertyNames()).containsExactlyInAnyOrder("userId", "username", "displayName", "role",
                "enabled", "grantedById", "grantedByName", "grantedAt");
        assertThat(entry.get("username").asString()).isEqualTo(username(users[1]));
        assertThat(entry.get("displayName").asString()).isEqualTo("Somebody");
        assertThat(entry.get("role").asString()).isEqualTo("EDITOR");
        assertThat(entry.get("enabled").asBoolean()).isTrue();
        assertThat(entry.get("grantedById").asLong()).isEqualTo(adminId);
        assertThat(entry.get("grantedByName").asString()).isEqualTo(username(adminId));
        assertThat(json(owner.send(getVisibility(report)), 200)).isEqualTo(first);

        JsonNode second = json(owner.send(saveVisibility(report, LISTED, List.of(users[2], users[1]), 1)), 200);

        assertThat(userIds(second)).containsExactly(users[2], users[1]);
        assertThat(second.at("/users/1")).as("who stays keeps the snapshot").isEqualTo(entry);
        assertThat(second.at("/users/0/grantedById").asLong()).isEqualTo(ownerId);
        assertThat(second.at("/users/0/grantedByName").asString()).isEqualTo(username(ownerId));
        assertThat(json(admin.send(getVisibility(report)), 200)).isEqualTo(second);

        // The same version as the report itself, which shows what was saved.
        JsonNode detail = json(owner.send(get(report)), 200);
        assertThat(detail.get("version").asLong()).isEqualTo(2);
        assertThat(detail.get("visibleUserCount").asInt()).isEqualTo(2);
        assertThat(detail.get("updatedAt").asString()).isEqualTo(second.at("/users/0/grantedAt").asString());
        json(owner.send(update(report, uniqueName(), json(owner.send(getTemplate(report)), 200).get("template"), 2)),
                200);

        // Saved for the other two as well, where it does not count.
        long version = 3;
        for (ReportVisibility visibility : List.of(EVERYBODY, DRAFT)) {
            JsonNode saved = json(owner.send(saveVisibility(report, visibility, List.of(users[1]), version++)), 200);
            assertThat(saved.get("visibility").asString()).isEqualTo(visibility.name());
            assertThat(userIds(saved)).containsExactly(users[1]);
            assertThat(json(owner.send(getVisibility(report)), 200)).isEqualTo(saved);
        }
    }

    /** Also the same thing again: a new version and an audit row, but no new snapshot. */
    @Test
    void savingWithoutAChangeCountsAsASave() throws Exception {
        long ownerId = insertUser(Role.EDITOR);
        ApiClient owner = loginAs(ownerId);
        long report = createReport(openDataset(), ownerId);
        long listed = insertUser(Role.VIEWER);
        JsonNode first = json(admin.send(saveVisibility(report, LISTED, List.of(listed), 0)), 200);
        String updatedAt = json(owner.send(get(report)), 200).get("updatedAt").asString();

        JsonNode again = json(owner.send(saveVisibility(report, LISTED, List.of(listed), 1)), 200);

        assertThat(again.get("version").asLong()).isEqualTo(2);
        assertThat(again.get("users")).isEqualTo(first.get("users"));
        assertThat(json(owner.send(get(report)), 200).get("updatedAt").asString()).isGreaterThan(updatedAt);
        assertThat(audited(report)).hasSize(2);
        assertThat(audited(report).getLast()).isEqualTo(JSON.readTree("""
                {"visibilityFrom":"SPECIFIC_USERS","visibilityTo":"SPECIFIC_USERS","addedUsers":[],"removedUsers":[],
                 "addedCount":0,"removedCount":0}"""));
    }

    /** By ID, at most 50 of each, but all of them counted. */
    @Test
    void theAuditRowNamesFiftyOfEachAndCountsAll() throws Exception {
        long ownerId = insertUser(Role.EDITOR);
        ApiClient owner = loginAs(ownerId);
        long report = createReport(openDataset(), ownerId);
        List<Long> before = insertUsers(52);
        List<Long> after = insertUsers(53);

        json(owner.send(saveVisibility(report, LISTED, before.reversed(), 0)), 200);
        json(owner.send(saveVisibility(report, EVERYBODY, after.reversed(), 1)), 200);

        JsonNode details = audited(report).getLast();
        assertThat(details.propertyNames()).containsExactlyInAnyOrder("visibilityFrom", "visibilityTo", "addedUsers",
                "removedUsers", "addedCount", "removedCount");
        assertThat(details.get("visibilityFrom").asString()).isEqualTo("SPECIFIC_USERS");
        assertThat(details.get("visibilityTo").asString()).isEqualTo("ALL_USERS");
        assertThat(details.get("addedCount").asInt()).isEqualTo(53);
        assertThat(details.get("removedCount").asInt()).isEqualTo(52);
        for (String key : List.of("addedUsers", "removedUsers")) {
            List<Long> expected = (key.equals("addedUsers") ? after : before).subList(0, 50);
            assertThat(details.get(key).valueStream().map(user -> user.get("id").asLong()))
                    .containsExactlyElementsOf(expected);
            assertThat(details.at("/" + key + "/0")).isEqualTo(JSON.valueToTree(
                    Map.of("id", expected.getFirst().intValue(), "username", username(expected.getFirst()))));
        }
        assertThat(visibleUsersOf(report)).containsExactlyElementsOf(after);
    }

    // ---- who may be on it ------------------------------------------------------------------------------

    @Test
    void onlyEnabledUsersWhoAreNoAdministratorsCanBeAdded() throws Exception {
        long ownerId = insertUser(Role.EDITOR);
        ApiClient owner = loginAs(ownerId);
        long report = createReport(openDataset(), ownerId);
        long viewer = insertUser(Role.VIEWER);
        long disabled = insertUser(Role.VIEWER);
        disable(disabled);

        JsonNode error = assertRefused(owner, saveVisibility(report, LISTED,
                List.of(MISSING, viewer, adminId, disabled), 0), 400, "VALIDATION_FAILED");

        assertThat(fieldErrors(error)).containsExactly("userIds[0] NOT_FOUND 用户不存在",
                "userIds[2] INVALID_VALUE 管理员默认可查看全部资源，无需添加", "userIds[3] INVALID_VALUE 不能添加已停用的用户");
        // The same rules while the list does not count.
        assertThat(fieldErrors(assertRefused(owner, saveVisibility(report, EVERYBODY, List.of(adminId), 0), 400,
                "VALIDATION_FAILED"))).hasSize(1);
        // The owner may be on it, for the day they become a VIEWER.
        assertThat(userIds(json(owner.send(saveVisibility(report, LISTED, List.of(ownerId), 0)), 200)))
                .containsExactly(ownerId);
    }

    /** Disabled or made an ADMIN later: they show as such, may stay, and once removed cannot come back. */
    @Test
    void whoIsOnTheListMayStayWhateverBecomesOfThem() throws Exception {
        long ownerId = insertUser(Role.EDITOR);
        ApiClient owner = loginAs(ownerId);
        long report = createReport(openDataset(), ownerId);
        long disabled = insertUser(Role.VIEWER);
        long promoted = insertUser(Role.EDITOR);
        long newcomer = insertUser(Role.VIEWER);
        json(owner.send(saveVisibility(report, LISTED, List.of(disabled, promoted), 0)), 200);
        disable(disabled);
        jdbc.sql("UPDATE app_user SET role = 'ADMIN' WHERE id = ?").param(promoted).update();

        JsonNode saved = json(owner.send(saveVisibility(report, LISTED, List.of(disabled, newcomer, promoted), 1)), 200);

        assertThat(saved.get("users").valueStream().map(user -> user.get("userId").asLong() + " "
                + user.get("role").asString() + " " + user.get("enabled").asBoolean()))
                .containsExactlyInAnyOrder(disabled + " VIEWER false", promoted + " ADMIN true",
                        newcomer + " VIEWER true");
        assertThat(json(owner.send(get(report)), 200).get("visibleUserCount").asInt()).isEqualTo(3);

        json(owner.send(saveVisibility(report, LISTED, List.of(newcomer), 2)), 200);
        assertThat(audited(report).getLast().get("removedCount").asInt()).isEqualTo(2);
        assertThat(fieldErrors(assertRefused(owner, saveVisibility(report, LISTED, List.of(disabled, promoted), 3), 400,
                "VALIDATION_FAILED"))).hasSize(2);
    }

    @Test
    void malformedRequestsAreRefusedBeforeAnythingIsRead() throws Exception {
        long ownerId = insertUser(Role.EDITOR);
        ApiClient owner = loginAs(ownerId);
        long report = createReport(openDataset(), ownerId);
        List<Long> tooMany = LongStream.rangeClosed(1, 501).boxed().toList();
        Map<String, Object> valid = Map.of("visibility", "ALL_USERS", "userIds", List.of(), "version", 0);

        for (long target : List.of(report, MISSING)) {
            for (String key : valid.keySet()) {
                Map<String, Object> incomplete = new HashMap<>(valid);
                incomplete.remove(key);
                JsonNode error = assertRefused(owner, save(target, incomplete), 400, "VALIDATION_FAILED");
                assertThat(error.at("/fieldErrors/0/field").asString()).isEqualTo(key);
            }
            for (Map.Entry<String, Object> invalid : List.<Map.Entry<String, Object>>of(Map.entry("version", -1),
                    Map.entry("visibility", "PRIVATE"),
                    Map.entry("userIds", "all"), Map.entry("userIds", tooMany),
                    Map.entry("userIds", List.of(0)),
                    Map.entry("userIds", Arrays.asList((Long) null)))) {
                JsonNode error = assertRefused(owner, save(target, with(valid, invalid.getKey(), invalid.getValue())),
                        400, "VALIDATION_FAILED");
                assertThat(error.at("/fieldErrors/0/field").asString()).startsWith(invalid.getKey());
            }
        }
        // 500 are not too many; none of these exists.
        assertThat(assertRefused(owner, saveVisibility(report, LISTED, LongStream.range(MISSING, MISSING + 500).boxed()
                .toList(), 0), 400, "VALIDATION_FAILED").get("fieldErrors")).hasSize(500);
    }

    /** 404, visible, owner, grants, version, duplicates, users: every step hides what comes after it. */
    @Test
    void checksInTheOrderOfTheContract() throws Exception {
        long datasource = insertDatasource("GRANTED");
        long ownerId = insertUser(Role.EDITOR);
        long report = createReport(insertDataset(datasource), ownerId);
        ApiClient owner = loginAs(ownerId);
        ApiClient other = loginAs(insertUser(Role.EDITOR));
        ApiClient viewer = loginAs(insertUser(Role.VIEWER));
        List<Long> wrongTwice = List.of(MISSING, MISSING);
        HttpRequest.Builder everythingWrong = saveVisibility(report, LISTED, wrongTwice, 7);

        assertRefused(new ApiClient(port).withCsrf(), everythingWrong, 401, "UNAUTHENTICATED");
        assertRefused(viewer, saveVisibility(MISSING, LISTED, wrongTwice, 7), 403, "FORBIDDEN");
        assertThat(assertRefused(other, saveVisibility(MISSING, LISTED, wrongTwice, 7), 404, "NOT_FOUND")
                .at("/details/resourceType").asString()).isEqualTo("REPORT");
        assertRefused(other, everythingWrong, 403, "RESOURCE_NOT_VISIBLE");
        publish(report);
        assertRefused(other, everythingWrong, 403, "FORBIDDEN");
        setVisibility(report, DRAFT);
        assertRefused(owner, everythingWrong, 403, "DATASOURCE_NOT_GRANTED");
        insertGrant(datasource, ownerId);
        assertThat(assertRefused(owner, everythingWrong, 409, "VERSION_CONFLICT").at("/details/currentVersion")
                .asLong()).isZero();
        assertThat(fieldErrors(assertRefused(owner, saveVisibility(report, LISTED, wrongTwice, 0), 400,
                "VALIDATION_FAILED"))).containsExactly("userIds[1] DUPLICATE 同一个用户只能出现一次");
        assertThat(fieldErrors(assertRefused(owner, saveVisibility(report, LISTED, List.of(MISSING), 0), 400,
                "VALIDATION_FAILED"))).containsExactly("userIds[0] NOT_FOUND 用户不存在");
    }

    // ---- grants ----------------------------------------------------------------------------------------

    /**
     * 按人可见范围设计 §2.4.2, for an owner who has lost a grant: opening the report to anybody more is refused, everything
     * else goes through. {@code a} is on the list before; {@code b} is not.
     */
    @ParameterizedTest(name = "{0} [a] -> {1} [{2}]: {3}")
    @CsvSource({
            // Publishing, also to nobody.
            "UNPUBLISHED,    SPECIFIC_USERS, '',    refused",
            "UNPUBLISHED,    SPECIFIC_USERS, 'a',   refused",
            "UNPUBLISHED,    ALL_USERS,      'a',   refused",
            "UNPUBLISHED,    UNPUBLISHED,    'a,b', saved",
            "UNPUBLISHED,    UNPUBLISHED,    '',    saved",
            "SPECIFIC_USERS, ALL_USERS,      'a',   refused",
            "SPECIFIC_USERS, ALL_USERS,      '',    refused",
            "SPECIFIC_USERS, SPECIFIC_USERS, 'a,b', refused",
            // Exchanging one for another adds somebody, too.
            "SPECIFIC_USERS, SPECIFIC_USERS, 'b',   refused",
            "SPECIFIC_USERS, SPECIFIC_USERS, 'a',   saved",
            "SPECIFIC_USERS, SPECIFIC_USERS, '',    saved",
            "SPECIFIC_USERS, UNPUBLISHED,    'a,b', saved",
            "ALL_USERS,      ALL_USERS,      'a,b', saved",
            "ALL_USERS,      SPECIFIC_USERS, 'a,b', saved",
            "ALL_USERS,      SPECIFIC_USERS, '',    saved",
            "ALL_USERS,      UNPUBLISHED,    '',    saved"})
    void openingAReportNeedsAllGrants(ReportVisibility from, ReportVisibility to, String userNames, String result)
            throws Exception {
        long ownerId = insertUser(Role.EDITOR);
        long sources = insertDatasource("GRANTED");
        long options = insertDatasource("GRANTED");
        long report = createReport(insertDataset(sources), ownerId);
        // As the save of a template with option values from another dataset leaves it.
        jdbc.sql("INSERT INTO report_dataset (report_id, dataset_id) VALUES (?, ?)")
                .params(report, insertDataset(options).id()).update();
        Map<String, Long> users = Map.of("a", insertUser(Role.VIEWER), "b", insertUser(Role.EDITOR));
        List<Long> userIds = Arrays.stream(userNames.split(",")).filter(users::containsKey).map(users::get).toList();
        setVisibility(report, from);
        insertVisibleUsers(report, users.get("a"));
        ApiClient owner = loginAs(ownerId);
        HttpRequest.Builder save = saveVisibility(report, to, userIds, 0);

        if (result.equals("refused")) {
            // None, only the source, only the option values.
            assertNotGranted(owner, save);
            insertGrant(sources, ownerId);
            assertNotGranted(owner, save);
            revokeGrants(ownerId);
            insertGrant(options, ownerId);
            assertNotGranted(owner, save);
            insertGrant(sources, ownerId);
        }
        JsonNode saved = json(owner.send(save), 200);

        assertThat(saved.get("visibility").asString()).isEqualTo(to.name());
        assertThat(visibleUsersOf(report)).containsExactlyElementsOf(userIds.stream().sorted().toList());
    }

    /** Neither an ADMIN nor a report without datasets is held up. */
    @Test
    void administratorsAndReportsWithoutDatasetsNeedNoGrant() throws Exception {
        long restricted = createReport(insertDataset(insertDatasource("GRANTED")), insertUser(Role.EDITOR));
        json(admin.send(saveVisibility(restricted, EVERYBODY, List.of(), 0)), 200);

        ApiClient editor = loginAs(insertUser(Role.EDITOR));
        long empty = json(editor.send(create(uniqueName(), Map.of("templateVersion", 1, "rowCount", 1, "columnCount", 1,
                "sources", List.of(), "cells", List.of()))), 201).get("id").asLong();
        json(editor.send(saveVisibility(empty, LISTED, List.of(), 0)), 200);
    }

    /**
     * An owner without a grant publishes neither by the shortcut nor by the list, but takes back what is published; the
     * shortcuts keep the list and their own audit actions.
     */
    @Test
    void theShortcutsAndTheListWorkOnTheSameReport() throws Exception {
        long datasource = insertDatasource("GRANTED");
        long ownerId = insertUser(Role.EDITOR);
        insertGrant(datasource, ownerId);
        long report = createReport(insertDataset(datasource), ownerId);
        long listed = insertUser(Role.VIEWER);
        ApiClient owner = loginAs(ownerId);

        json(owner.send(saveVisibility(report, LISTED, List.of(listed), 0)), 200);
        json(owner.send(publishReport(report, 1)), 200);
        revokeGrants(ownerId);
        assertNotGranted(owner, publishReport(report, 2));
        json(owner.send(unpublishReport(report, 2)), 200);
        assertNotGranted(owner, publishReport(report, 3));
        assertNotGranted(owner, saveVisibility(report, LISTED, List.of(listed), 3));
        assertNotGranted(owner, saveVisibility(report, LISTED, List.of(), 3));

        assertThat(visibleUsersOf(report)).containsExactly(listed);
        assertThat(jdbc.sql("SELECT action FROM audit_log WHERE target_type = 'REPORT' AND target_id = ? ORDER BY id")
                .param(report).query(String.class).list()).containsExactly("REPORT_CREATED", "REPORT_VISIBILITY_CHANGED",
                        "REPORT_PUBLISHED", "REPORT_UNPUBLISHED");
    }

    /** Changing the content and changing the visibility use up the same version. */
    @Test
    void aSaveOfTheContentMakesTheVisibilityStaleAndTheOtherWayRound() throws Exception {
        long ownerId = insertUser(Role.EDITOR);
        ApiClient owner = loginAs(ownerId);
        Dataset dataset = openDataset();
        long report = createReport(dataset, ownerId);
        json(owner.send(update(report, uniqueName(), template(dataset), 0)), 200);

        for (HttpRequest.Builder stale : List.of(saveVisibility(report, EVERYBODY, List.of(), 0),
                publishReport(report, 0))) {
            assertThat(assertRefused(owner, stale, 409, "VERSION_CONFLICT").at("/details/currentVersion").asLong())
                    .isOne();
        }
        json(owner.send(saveVisibility(report, LISTED, List.of(), 1)), 200);
        for (HttpRequest.Builder stale : List.of(update(report, uniqueName(), template(dataset), 1),
                unpublishReport(report, 1), saveVisibility(report, DRAFT, List.of(), 1))) {
            assertThat(assertRefused(owner, stale, 409, "VERSION_CONFLICT").at("/details/currentVersion").asLong())
                    .isEqualTo(2);
        }
    }

    /** The rows of the list go with the user and with the report; neither is held up by it. */
    @Test
    void deletedUsersAndReportsTakeTheirRowsWithThem() throws Exception {
        long report = createReport(openDataset(), insertUser(Role.EDITOR));
        long deleted = insertUser(Role.VIEWER);
        long kept = insertUser(Role.VIEWER);
        json(admin.send(saveVisibility(report, LISTED, List.of(deleted, kept), 0)), 200);

        assertThat(admin.send(request("/api/users/" + deleted).DELETE()).statusCode()).isEqualTo(204);
        JsonNode settings = json(admin.send(getVisibility(report)), 200);
        assertThat(userIds(settings)).containsExactly(kept);
        assertThat(settings.get("version").asLong()).isOne();
        assertThat(audited(report)).hasSize(1);

        assertThat(admin.send(delete(report)).statusCode()).isEqualTo(204);
        assertThat(visibleUsersOf(report)).isEmpty();
    }

    // ---- helpers ---------------------------------------------------------------------------------------

    /** One aggregate and one parameter with option values, both of which query. */
    private static Map<String, Object> queried(SalesDataset source, SalesDataset options) {
        return Map.of("templateVersion", 1, "rowCount", 1, "columnCount", 1,
                "parameters", List.of(Map.of("id", "p-region", "name", "区域", "type", "SINGLE_SELECT", "optionSource",
                        Map.of("datasetId", options.datasetId(), "fieldId", options.field("region")))),
                "sources", List.of(Map.of("id", "s1", "name", "订单", "datasetId", source.datasetId())),
                "cells", List.of(Map.of("id", "c1", "row", 1, "column", 1, "content", Map.of("type", "AGGREGATE",
                        "sourceId", "s1", "fieldId", source.field("amount"), "aggregation", "SUM"))));
    }

    /** The endpoints that query, by name. */
    private Map<String, HttpRequest.Builder> results(long report) {
        String path = "/api/reports/" + report;
        Map<String, HttpRequest.Builder> requests = new LinkedHashMap<>();
        requests.put("render", request(path + "/render").POST(body(Map.of())));
        requests.put("export", request(path + "/export").POST(body(Map.of())));
        requests.put("values", request(path + "/parameters/p-region/values").GET());
        return requests;
    }

    private Map<String, HttpRequest.Builder> reads(long report) {
        Map<String, HttpRequest.Builder> requests = results(report);
        requests.put("detail", get(report));
        return requests;
    }

    private void assertServed(ApiClient reader, long report) throws Exception {
        json(reader.send(get(report)), 200);
        Map<String, HttpRequest.Builder> results = results(report);
        assertThat(json(reader.send(results.get("render")), 200).at("/cells/0/value").asDouble()).isPositive();
        HttpResponse<String> file = reader.send(results.get("export"));
        assertThat(file.statusCode()).isEqualTo(200);
        assertThat(file.body()).startsWith("PK");
        assertThat(json(reader.send(results.get("values")), 200).get("values")).isNotEmpty();
    }

    private void assertNotGranted(ApiClient client, HttpRequest.Builder request) throws Exception {
        assertRefused(client, request, 403, "DATASOURCE_NOT_GRANTED");
    }

    private HttpRequest.Builder save(long report, Map<String, ?> body) {
        return request("/api/reports/" + report + "/visibility").PUT(body(body));
    }

    private void own(long report, long ownerId) {
        jdbc.sql("UPDATE report SET owner_id = ? WHERE id = ?").params(ownerId, report).update();
    }

    private void disable(long user) {
        jdbc.sql("UPDATE app_user SET enabled = false WHERE id = ?").param(user).update();
    }

    /** Keeps the prefix, for {@code cleanUp}. */
    private void rename(long user, String suffix) {
        jdbc.sql("UPDATE app_user SET username = ? WHERE id = ?").params(PREFIX + "name-" + suffix, user).update();
    }

    private String username(long user) {
        return jdbc.sql("SELECT username FROM app_user WHERE id = ?").param(user).query(String.class).single();
    }

    /** Ascending. Nobody signs in as them, so they share one meaningless password hash. */
    private List<Long> insertUsers(int count) {
        List<Long> users = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            users.add(jdbc.sql("""
                    INSERT INTO app_user (username, display_name, role, enabled, password_hash, password_changed_at,
                                          created_at, updated_at)
                    VALUES (?, 'Somebody', 'VIEWER', true, 'x', now(), now(), now()) RETURNING id""")
                    .param(uniqueName()).query(Long.class).single());
        }
        return users;
    }

    private List<JsonNode> audited(long report) {
        return jdbc.sql("""
                SELECT details::text FROM audit_log
                 WHERE action = 'REPORT_VISIBILITY_CHANGED' AND target_type = 'REPORT' AND target_id = ? ORDER BY id""")
                .param(report).query(String.class).list().stream().map(JSON::readTree).toList();
    }

    private static List<Long> userIds(JsonNode settings) {
        return settings.get("users").valueStream().map(user -> user.get("userId").asLong()).toList();
    }

    private static List<String> fieldErrors(JsonNode error) {
        return error.get("fieldErrors").valueStream().map(item -> item.get("field").asString() + " "
                + item.get("code").asString() + " " + item.get("message").asString()).toList();
    }
}
