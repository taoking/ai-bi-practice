package org.aibi.dataset;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.aibi.common.persistence.Paging;
import org.aibi.common.type.DataType;
import org.aibi.common.web.PageQuery;
import org.aibi.common.web.PageResult;
import org.aibi.datasource.api.UsableDatasources;
import org.aibi.query.result.Aggregation;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.FieldRole;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * {@code dataset} / {@code dataset_field} statements outside the root repository (ADR-005 rule 8): the list, the
 * fields of a dataset, the current version, the row lock. Every value is a bound parameter (PRD §2.10).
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
     * @param usable       only datasets on these datasources, in the rows and in {@code total} (US-95)
     * @param datasourceId only datasets on this datasource; {@code null} = all
     */
    PageResult<Row> list(PageQuery query, UsableDatasources usable, Long datasourceId) {
        Paging paging = Paging.from("dataset", LIST_COLUMNS).search(query.q(), "name");
        switch (usable) {
            case UsableDatasources.All all -> {
                // no condition
            }
            // The array is one parameter, not the list of them.
            case UsableDatasources.Only only ->
                paging.where("datasource_id = ANY (?)", (Object) only.ids().toArray(Long[]::new));
        }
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

    /** Locks the row until the transaction ends; nothing to lock when the dataset is gone. */
    void lock(long id) {
        jdbc.sql("SELECT id FROM dataset WHERE id = ? FOR UPDATE").param(id).query(Long.class).optional();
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

    /** The datasource of a dataset, empty when the dataset does not exist. */
    Optional<Long> findDatasourceId(long id) {
        return jdbc.sql("SELECT datasource_id FROM dataset WHERE id = ?").param(id).query(Long.class).optional();
    }

    /** Which of these datasets exist on one of the usable datasources; one statement for all IDs. */
    Set<Long> findUsable(Collection<Long> ids, UsableDatasources usable) {
        Long[] idArray = ids.toArray(Long[]::new);
        JdbcClient.StatementSpec statement = switch (usable) {
            case UsableDatasources.All all -> jdbc.sql("SELECT id FROM dataset WHERE id = ANY (?)").param(idArray);
            case UsableDatasources.Only only ->
                jdbc.sql("SELECT id FROM dataset WHERE id = ANY (?) AND datasource_id = ANY (?)")
                        .param(idArray).param(only.ids().toArray(Long[]::new));
        };
        return new HashSet<>(statement.query(Long.class).list());
    }

    /** All datasets on a datasource. */
    Set<Long> findIdsByDatasource(long datasourceId) {
        return new HashSet<>(jdbc.sql("SELECT id FROM dataset WHERE datasource_id = ?").param(datasourceId)
                .query(Long.class).list());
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
