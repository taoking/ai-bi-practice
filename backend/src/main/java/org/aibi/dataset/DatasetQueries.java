package org.aibi.dataset;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.aibi.common.persistence.Paging;
import org.aibi.common.type.DataType;
import org.aibi.common.web.PageQuery;
import org.aibi.common.web.PageResult;
import org.aibi.query.result.Aggregation;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.FieldRole;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * {@code dataset} / {@code dataset_field} statements outside the root repository (ADR-005 rule 8): the list, the
 * fields of a dataset, the current version. Every value is a bound parameter (PRD §2.10).
 */
@Repository
class DatasetQueries {

    private static final String LIST_COLUMNS = """
            id, name, description, kind, datasource_id, source_schema, source_table, owner_id, version, created_at, \
            updated_at, (SELECT count(*) FROM dataset_field f WHERE f.dataset_id = dataset.id) AS field_count""";

    private final JdbcClient jdbc;

    DatasetQueries(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** One row of the list: the root without {@code sql_text}, and the number of fields. */
    record Row(Dataset dataset, long fieldCount) {
    }

    /**
     * PRD §2.6; {@code q} matches the name.
     *
     * @param datasourceId only datasets on this datasource; {@code null} = all
     */
    PageResult<Row> list(PageQuery query, Long datasourceId) {
        Paging paging = Paging.from("dataset", LIST_COLUMNS).search(query.q(), "name");
        if (datasourceId != null) {
            paging.where("datasource_id = ?", datasourceId);
        }
        return paging.build(query).fetch(jdbc, (rs, n) -> new Row(listRow(rs), rs.getLong("field_count")));
    }

    /** The fields of a dataset by ordinal (openapi {@code Dataset.fields}). */
    List<DatasetField> fields(long datasetId) {
        return jdbc.sql("""
                SELECT id, dataset_id, column_name, ordinal, db_type, data_type, tz_aware, display_name, role,
                       default_aggregation, hidden, description
                  FROM dataset_field WHERE dataset_id = ? ORDER BY ordinal, id""")
                .param(datasetId)
                .query(DatasetQueries::field)
                .list();
    }

    /** The current version, empty when the dataset is gone (for {@code OptimisticLocks}). */
    Optional<Long> findVersion(long id) {
        return jdbc.sql("SELECT version FROM dataset WHERE id = ?").param(id).query(Long.class).optional();
    }

    /** Names by ID; one statement for all IDs (ADR-005 rule 10). */
    Map<Long, String> findNames(Collection<Long> ids) {
        Map<Long, String> names = new HashMap<>();
        if (ids.isEmpty()) {
            return names;
        }
        jdbc.sql("SELECT id, name FROM dataset WHERE id IN (:ids)")
                .param("ids", ids)
                .query((rs, n) -> Map.entry(rs.getLong("id"), rs.getString("name")))
                .list()
                .forEach(entry -> names.put(entry.getKey(), entry.getValue()));
        return names;
    }

    /** A chart referencing one or more disappearing dataset fields (fallback until {@code chart.references} lands). */
    record ChartRefRow(long id, String name, long ownerId) {
    }

    /** Chart references for a batch of disappearing dataset fields. */
    record ChartFieldReferences(Set<Long> referencedFieldIds, List<ChartRefRow> charts, long total) {
        static final ChartFieldReferences NONE = new ChartFieldReferences(Set.of(), List.of(), 0);
    }

    /**
     * Queries {@code chart_field_usage} joined with {@code chart} for the given field IDs: returns which field IDs
     * are referenced, the first {@code limit} distinct charts by ID ascending, and the total distinct chart count.
     */
    ChartFieldReferences findChartFieldReferences(Collection<Long> fieldIds, int limit) {
        if (fieldIds.isEmpty()) {
            return ChartFieldReferences.NONE;
        }
        Set<Long> referencedFields = new LinkedHashSet<>(jdbc.sql("""
                SELECT DISTINCT field_id
                  FROM chart_field_usage
                 WHERE field_id IN (:ids)""")
                .param("ids", fieldIds)
                .query(Long.class)
                .list());
        if (referencedFields.isEmpty()) {
            return ChartFieldReferences.NONE;
        }
        long total = jdbc.sql("""
                SELECT count(DISTINCT chart_id)
                  FROM chart_field_usage
                 WHERE field_id IN (:ids)""")
                .param("ids", fieldIds)
                .query(Long.class)
                .single();
        List<ChartRefRow> charts = jdbc.sql("""
                SELECT DISTINCT c.id, c.name, c.owner_id
                  FROM chart_field_usage u
                  JOIN chart c ON c.id = u.chart_id
                 WHERE u.field_id IN (:ids)
                 ORDER BY c.id ASC
                 LIMIT :limit""")
                .param("ids", fieldIds)
                .param("limit", limit)
                .query((rs, n) -> new ChartRefRow(rs.getLong("id"), rs.getString("name"), rs.getLong("owner_id")))
                .list();
        return new ChartFieldReferences(Set.copyOf(referencedFields), charts, total);
    }

    private static Dataset listRow(ResultSet rs) throws SQLException {
        return new Dataset(rs.getLong("id"), rs.getString("name"), rs.getString("description"),
                DatasetKind.valueOf(rs.getString("kind")), rs.getLong("datasource_id"), rs.getString("source_schema"),
                rs.getString("source_table"), null, rs.getLong("owner_id"), rs.getLong("version"),
                instant(rs, "created_at"), instant(rs, "updated_at"));
    }

    private static DatasetField field(ResultSet rs, int rowNum) throws SQLException {
        String aggregation = rs.getString("default_aggregation");
        return new DatasetField(rs.getLong("id"), rs.getLong("dataset_id"), rs.getString("column_name"),
                rs.getInt("ordinal"), rs.getString("db_type"), DataType.valueOf(rs.getString("data_type")),
                rs.getBoolean("tz_aware"), rs.getString("display_name"), FieldRole.valueOf(rs.getString("role")),
                aggregation == null ? null : Aggregation.valueOf(aggregation), rs.getBoolean("hidden"),
                rs.getString("description"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}
