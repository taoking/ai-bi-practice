package org.aibi.report;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.aibi.common.persistence.Paging;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.web.PageQuery;
import org.aibi.common.web.PageResult;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * {@code report} statements outside the aggregate repository (ADR-005 rule 8): the list (without the template), the
 * datasets in use, the current version and the row lock.
 */
@Repository
class ReportQueries {

    private static final String LIST_COLUMNS = """
            id, name, description, visibility, owner_id, version, created_at, updated_at""";

    private final JdbcClient jdbc;

    ReportQueries(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** One row of the list. */
    record SummaryRow(
            long id,
            String name,
            String description,
            ReportVisibility visibility,
            long ownerId,
            long version,
            Instant createdAt,
            Instant updatedAt) {
    }

    /** PRD §2.6, US-97, US-98: only what {@code user} may see; {@code q} matches the name. */
    PageResult<SummaryRow> list(PageQuery query, CurrentUser user) {
        return list(query, null, user);
    }

    /**
     * PRD §2.6, US-97, US-98, CR-008 §7.2: only what {@code user} may see; {@code q} matches the name.
     *
     * @param onDatasets when non-null, only reports referencing at least one of these datasets in {@code report_dataset}
     *                   (sources + parameter optionSources); empty set matches nothing
     */
    PageResult<SummaryRow> list(PageQuery query, Set<Long> onDatasets, CurrentUser user) {
        Paging paging = ReportAccess.onlyVisible(Paging.from("report", LIST_COLUMNS), user)
                .search(query.q(), "name");
        if (onDatasets != null) {
            paging.where("""
                    EXISTS (SELECT 1 FROM report_dataset d
                             WHERE d.report_id = report.id AND d.dataset_id = ANY (?))""",
                    (Object) onDatasets.toArray(Long[]::new));
        }
        return paging.build(query).fetch(jdbc, ReportQueries::summaryRow);
    }

    /** The datasets of the stored template, ascending (架构 §2.15.3). */
    List<Long> findDatasetIds(long reportId) {
        return jdbc.sql("SELECT dataset_id FROM report_dataset WHERE report_id = ? ORDER BY dataset_id")
                .param(reportId).query(Long.class).list();
    }

    /** The current version, empty when the report is gone (for {@code OptimisticLocks}). */
    Optional<Long> findVersion(long id) {
        return jdbc.sql("SELECT version FROM report WHERE id = ?").param(id).query(Long.class).optional();
    }

    /** Locks the row until the transaction ends; does nothing when the report is gone. */
    void lock(long id) {
        jdbc.sql("SELECT id FROM report WHERE id = ? FOR UPDATE").param(id).query(Long.class).optional();
    }

    /** Whether the user is on the report's visibility list, also while the list does not count. */
    boolean isOnVisibilityList(long reportId, long userId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM report_visibility_user WHERE report_id = ? AND user_id = ?)")
                .params(reportId, userId).query(Boolean.class).single();
    }

    /**
     * How many users are on the visibility list of each report, disabled ones and ADMINs too; one statement for all
     * IDs.
     *
     * @return every one of {@code ids}, 0 when its list is empty
     */
    Map<Long, Integer> countVisibleUsers(Collection<Long> ids) {
        Map<Long, Integer> counts = new HashMap<>();
        if (ids.isEmpty()) {
            return counts;
        }
        ids.forEach(id -> counts.put(id, 0));
        jdbc.sql("""
                SELECT report_id, count(*) AS users
                  FROM report_visibility_user
                 WHERE report_id IN (:ids)
                 GROUP BY report_id""")
                .param("ids", ids)
                .query(rs -> {
                    counts.put(rs.getLong("report_id"), rs.getInt("users"));
                });
        return counts;
    }

    private static SummaryRow summaryRow(ResultSet rs, int rowNum) throws SQLException {
        return new SummaryRow(
                rs.getLong("id"),
                rs.getString("name"),
                rs.getString("description"),
                ReportVisibility.valueOf(rs.getString("visibility")),
                rs.getLong("owner_id"),
                rs.getLong("version"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }
}
