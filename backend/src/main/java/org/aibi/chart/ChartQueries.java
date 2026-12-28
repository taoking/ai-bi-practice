package org.aibi.chart;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.aibi.chart.api.ChartSnapshot;
import org.aibi.chart.api.ChartSummary;
import org.aibi.common.persistence.Paging;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.OwnedResource;
import org.aibi.common.security.ResourceVisibility;
import org.aibi.common.web.PageQuery;
import org.aibi.common.web.PageResult;
import org.aibi.query.spec.ChartType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import tools.jackson.databind.json.JsonMapper;

/**
 * {@code chart} statements outside the aggregate repository (ADR-005 rule 8): the list (omitting {@code spec} JSONB),
 * the current version and the row lock. Every value is a bound parameter (PRD §2.10).
 */
@Repository
class ChartQueries {

    private static final String LIST_COLUMNS = """
            id, name, description, chart_type, dataset_id, visibility, owner_id, version, created_at, updated_at""";

    private final JdbcClient jdbc;
    private final JsonMapper json;

    ChartQueries(JdbcClient jdbc, JsonMapper json) {
        this.json = json;
        this.jdbc = jdbc;
    }

    /** One row of the list without {@code spec}. */
    record SummaryRow(
            long id,
            String name,
            String description,
            ChartType chartType,
            long datasetId,
            ResourceVisibility visibility,
            long ownerId,
            long version,
            Instant createdAt,
            Instant updatedAt) implements OwnedResource {
    }

    /**
     * PRD §2.6, US-70, US-98: only what {@code user} may see; {@code q} matches the name.
     *
     * @param datasetId only charts using this dataset; {@code null} = all
     * @param chartType only charts of this type; {@code null} = all
     * @param onDatasets only charts using one of these datasets, so none when it is empty; {@code null} = all
     */
    PageResult<SummaryRow> list(PageQuery query, Long datasetId, ChartType chartType, Set<Long> onDatasets,
            CurrentUser user) {
        Paging paging = ChartAccess.onlyVisible(Paging.from("chart", LIST_COLUMNS), user).search(query.q(), "name");
        if (datasetId != null) {
            paging.where("dataset_id = ?", datasetId);
        }
        if (chartType != null) {
            paging.where("chart_type = ?", chartType.name());
        }
        if (onDatasets != null) {
            // The array is one parameter, not the list of them.
            paging.where("dataset_id = ANY (?)", (Object) onDatasets.toArray(Long[]::new));
        }
        return paging.build(query).fetch(jdbc, ChartQueries::summaryRow);
    }

    /** The current version, empty when the chart is gone (for {@code OptimisticLocks}). */
    Optional<Long> findVersion(long id) {
        return jdbc.sql("SELECT version FROM chart WHERE id = ?").param(id).query(Long.class).optional();
    }

    /** Locks the row until the transaction ends; does nothing when the chart is gone. */
    void lock(long id) {
        jdbc.sql("SELECT id FROM chart WHERE id = ? FOR UPDATE").param(id).query(Long.class).optional();
    }

    /** Whether the user is on the chart's visibility list, also while the list does not count. */
    boolean isOnVisibilityList(long chartId, long userId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM chart_visibility_user WHERE chart_id = ? AND user_id = ?)")
                .params(chartId, userId).query(Boolean.class).single();
    }

    /** Those of the charts that {@code user} may see; one statement for all IDs. */
    Set<Long> findVisibleIds(CurrentUser user, Collection<Long> ids) {
        ChartAccess.Condition visible = ChartAccess.visibleTo(user);
        List<Object> params = new ArrayList<>();
        params.add(ids.toArray(Long[]::new));
        params.addAll(visible.params());
        return new HashSet<>(jdbc.sql("SELECT id FROM chart WHERE id = ANY (?) AND (" + visible.sql() + ")")
                .params(params).query(Long.class).list());
    }

    /** Batch summary lookup without {@code spec} JSONB, one query for all IDs (ADR-005 rule 10). */
    Map<Long, ChartSummary> findSummaries(Collection<Long> ids) {
        Map<Long, ChartSummary> summaries = new HashMap<>();
        if (ids.isEmpty()) {
            return summaries;
        }
        jdbc.sql("""
                SELECT id, name, chart_type, dataset_id, visibility, owner_id
                  FROM chart
                 WHERE id IN (:ids)""")
                .param("ids", ids)
                .query((rs, n) -> new ChartSummary(
                        rs.getLong("id"),
                        rs.getString("name"),
                        ChartType.valueOf(rs.getString("chart_type")),
                        rs.getLong("dataset_id"),
                        visibility(rs),
                        rs.getLong("owner_id")))
                .list()
                .forEach(s -> summaries.put(s.id(), s));
        return summaries;
    }

    /** Batch snapshot lookup with normalised {@code spec} JSON, one query for all IDs (ADR-005 rule 10). */
    Map<Long, ChartSnapshot> findSnapshots(Collection<Long> ids) {
        Map<Long, ChartSnapshot> snapshots = new HashMap<>();
        if (ids.isEmpty()) {
            return snapshots;
        }
        jdbc.sql("""
                SELECT id, name, chart_type, dataset_id, visibility, owner_id, spec::text AS spec
                  FROM chart
                 WHERE id IN (:ids)""")
                .param("ids", ids)
                .query((rs, n) -> new ChartSnapshot(
                        rs.getLong("id"),
                        rs.getString("name"),
                        ChartType.valueOf(rs.getString("chart_type")),
                        rs.getLong("dataset_id"),
                        visibility(rs),
                        rs.getLong("owner_id"),
                        json.readTree(rs.getString("spec"))))
                .list()
                .forEach(s -> snapshots.put(s.id(), s));
        return snapshots;
    }

    /** All charts using one of these datasets; one statement for all IDs. */
    Set<Long> findIdsByDatasets(Collection<Long> datasetIds) {
        return new HashSet<>(jdbc.sql("SELECT id FROM chart WHERE dataset_id = ANY (?)")
                .param(datasetIds.toArray(Long[]::new)).query(Long.class).list());
    }

    /**
     * How many users are on the visibility list of each chart, disabled ones and ADMINs too; one statement for all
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
                SELECT chart_id, count(*) AS users
                  FROM chart_visibility_user
                 WHERE chart_id IN (:ids)
                 GROUP BY chart_id""")
                .param("ids", ids)
                .query(rs -> {
                    counts.put(rs.getLong("chart_id"), rs.getInt("users"));
                });
        return counts;
    }

    private static ResourceVisibility visibility(ResultSet rs) throws SQLException {
        return ResourceVisibility.valueOf(rs.getString("visibility"));
    }

    private static SummaryRow summaryRow(ResultSet rs, int rowNum) throws SQLException {
        return new SummaryRow(
                rs.getLong("id"),
                rs.getString("name"),
                rs.getString("description"),
                ChartType.valueOf(rs.getString("chart_type")),
                rs.getLong("dataset_id"),
                visibility(rs),
                rs.getLong("owner_id"),
                rs.getLong("version"),
                instant(rs, "created_at"),
                instant(rs, "updated_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}
