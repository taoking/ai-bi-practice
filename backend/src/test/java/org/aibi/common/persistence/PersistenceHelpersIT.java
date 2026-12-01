package org.aibi.common.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.NotFoundDetails;
import org.aibi.common.error.VersionConflictDetails;
import org.aibi.common.error.VersionConflictException;
import org.aibi.common.web.PageQuery;
import org.aibi.common.web.PageResult;
import org.aibi.common.web.SortField;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** {@link Paging} and {@link OptimisticLocks} on postgres:18.7 (PRD §2.6, §2.7; ADR-005 rules 5 and 8). */
class PersistenceHelpersIT {

    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:18.7");
    static JdbcClient jdbc;

    enum ItemSort implements SortField {
        NAME("name", "name"), UPDATED_AT("updatedAt", "updated_at");

        private final String apiName;
        private final String column;

        ItemSort(String apiName, String column) {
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

    record Item(long id, String name) {
    }

    @BeforeAll
    static void start() {
        DB.start();
        jdbc = JdbcClient.create(new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword()));
    }

    @AfterAll
    static void stop() {
        DB.stop();
    }

    @BeforeEach
    void seed() {
        jdbc.sql("DROP TABLE IF EXISTS item").update();
        jdbc.sql("""
                CREATE TABLE item (
                  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                  name text NOT NULL,
                  owner_id bigint NOT NULL DEFAULT 1,
                  updated_at timestamptz NOT NULL DEFAULT '2026-11-30T00:00:00Z',
                  version bigint NOT NULL DEFAULT 0)""").update();
        for (String name : List.of("same", "50% off", "500 units", "a_b", "axb", "C:\\path", "Cx",
                "销售 Sales", "SALES report", "same", "same")) {
            jdbc.sql("INSERT INTO item (name) VALUES (?)").param(name).update();
        }
    }

    // ---- search (PRD §2.6) -----------------------------------------------------------------------

    @Test
    void percentMatchesLiterally() {
        assertThat(names(search("50%"))).containsExactly("50% off");
    }

    @Test
    void underscoreMatchesLiterally() {
        assertThat(names(search("_"))).containsExactly("a_b");
    }

    @Test
    void backslashMatchesLiterally() {
        assertThat(names(search("\\"))).containsExactly("C:\\path");
    }

    @Test
    void searchIsCaseInsensitiveContains() {
        assertThat(names(search("sales"))).containsExactlyInAnyOrder("销售 Sales", "SALES report");
        assertThat(search("sales").total()).isEqualTo(2);
    }

    @Test
    void extraConditionsAndSearchCombine() {
        jdbc.sql("UPDATE item SET owner_id = 2 WHERE name = 'SALES report'").update();

        PageResult<Item> page = Paging.from("item", "id, name").where("owner_id = ?", 1L).search("sales", "name")
                .build(query(1, 20, ItemSort.NAME, PageQuery.Direction.ASC, "sales")).fetch(jdbc, this::row);

        assertThat(names(page)).containsExactly("销售 Sales");
        assertThat(page.total()).isEqualTo(1);
    }

    // ---- paging and sorting ---------------------------------------------------------------------

    @Test
    void equalSortValuesAreOrderedByIdSoPagesAreStable() {
        List<Long> sameIds = jdbc.sql("SELECT id FROM item WHERE name = 'same' ORDER BY id").query(Long.class).list();

        List<Long> seen = new ArrayList<>();
        for (int page = 1; page <= 6; page++) {
            PageResult<Item> result = Paging.from("item", "id, name")
                    .build(query(page, 2, ItemSort.UPDATED_AT, PageQuery.Direction.DESC, null)).fetch(jdbc, this::row);
            result.items().forEach(item -> seen.add(item.id()));
            assertThat(result.total()).isEqualTo(11);
        }

        // All rows share updated_at, so the order is by id, without gaps or repeats across pages.
        assertThat(seen).hasSize(11).doesNotHaveDuplicates().isSorted();
        assertThat(seen).containsSubsequence(sameIds);
    }

    @Test
    void sortByNameDescending() {
        PageResult<Item> result = Paging.from("item", "id, name")
                .build(query(1, 3, ItemSort.NAME, PageQuery.Direction.DESC, null)).fetch(jdbc, this::row);

        List<String> all = jdbc.sql("SELECT name FROM item ORDER BY name DESC, id").query(String.class).list();
        assertThat(names(result)).containsExactlyElementsOf(all.subList(0, 3));
        assertThat(result.page()).isEqualTo(1);
        assertThat(result.size()).isEqualTo(3);
    }

    @Test
    void pagePastTheEndIsEmptyWithTheRealTotal() {
        PageResult<Item> result = Paging.from("item", "id, name")
                .build(query(99, 20, ItemSort.NAME, PageQuery.Direction.ASC, null)).fetch(jdbc, this::row);

        assertThat(result.items()).isEmpty();
        assertThat(result.total()).isEqualTo(11);
        assertThat(result.page()).isEqualTo(99);
    }

    // ---- optimistic lock (PRD §2.7) ------------------------------------------------------------

    @Test
    void updateWithTheCurrentVersionSucceedsAndIncrements() {
        long id = idOf("axb");

        OptimisticLocks.requireUpdated(rename(id, "renamed", 0), () -> version(id), NotFoundDetails.ResourceType.CHART);

        assertThat(version(id)).contains(1L);
    }

    @Test
    void staleVersionIsAConflictWithTheCurrentVersion() {
        long id = idOf("axb");
        rename(id, "first", 0);

        assertThatThrownBy(() -> OptimisticLocks.requireUpdated(rename(id, "second", 0), () -> version(id),
                NotFoundDetails.ResourceType.CHART))
                .isInstanceOfSatisfying(VersionConflictException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.VERSION_CONFLICT);
                    assertThat(e.details()).isEqualTo(new VersionConflictDetails(1));
                });
        assertThat(jdbc.sql("SELECT name FROM item WHERE id = ?").param(id).query(String.class).single()).isEqualTo("first");
    }

    @Test
    void deletedRowIsNotFound() {
        long id = idOf("axb");
        jdbc.sql("DELETE FROM item WHERE id = ?").param(id).update();

        assertThatThrownBy(() -> OptimisticLocks.requireUpdated(rename(id, "x", 0), () -> version(id),
                NotFoundDetails.ResourceType.CHART))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND);
                    assertThat(e.details()).isEqualTo(new NotFoundDetails(NotFoundDetails.ResourceType.CHART));
                });
    }

    /** PRD §2.7: two requests with the same version at the same time, exactly one wins. */
    @Test
    void concurrentUpdatesWithTheSameVersionExactlyOneWins() throws Exception {
        long id = idOf("axb");
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            List<CompletableFuture<String>> results = new ArrayList<>();
            for (String name : List.of("left", "right")) {
                results.add(CompletableFuture.supplyAsync(() -> {
                    try {
                        start.await();
                        OptimisticLocks.requireUpdated(rename(id, name, 0), () -> version(id),
                                NotFoundDetails.ResourceType.CHART);
                        return "ok";
                    } catch (VersionConflictException e) {
                        return "409:" + e.currentVersion();
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                }, pool));
            }
            start.countDown();
            assertThat(results.stream().map(CompletableFuture::join).toList()).containsExactlyInAnyOrder("ok", "409:1");
        }
    }

    // ---- helpers ----------------------------------------------------------------------------------

    private PageResult<Item> search(String q) {
        return Paging.from("item", "id, name").search(q, "name")
                .build(query(1, 20, ItemSort.NAME, PageQuery.Direction.ASC, q)).fetch(jdbc, this::row);
    }

    private static PageQuery query(int page, int size, ItemSort sort, PageQuery.Direction direction, String q) {
        return new PageQuery(page, size, new PageQuery.Sort(sort, direction), q);
    }

    private Item row(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new Item(rs.getLong("id"), rs.getString("name"));
    }

    private static List<String> names(PageResult<Item> page) {
        return page.items().stream().map(Item::name).toList();
    }

    private static long idOf(String name) {
        return jdbc.sql("SELECT id FROM item WHERE name = ?").param(name).query(Long.class).single();
    }

    private static int rename(long id, String name, long version) {
        return jdbc.sql("UPDATE item SET name = ?, version = version + 1 WHERE id = ? AND version = ?")
                .params(name, id, version).update();
    }

    private static Optional<Long> version(long id) {
        return jdbc.sql("SELECT version FROM item WHERE id = ?").param(id).query(Long.class).optional();
    }
}
