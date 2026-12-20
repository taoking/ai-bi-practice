package org.aibi.datasource.metadata;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.api.DatasourceHandle;
import org.aibi.datasource.pool.DatasourcePoolRegistry;
import org.aibi.datasource.session.ReadOnlySession;
import org.springframework.stereotype.Component;

/**
 * Reads tables, views and columns of a datasource (架构 §2.7.4) over a pooled connection, inside
 * {@link ReadOnlySession} like every other statement against a datasource. Two statements in one read-only
 * transaction: the tables (one more than the limit, to see whether there are more) and their columns.
 *
 * <p>Scope (PRD US-16, US-15): PG reads every schema but {@code pg_catalog}, {@code information_schema},
 * {@code pg_toast} and the temporary schemas; MySQL reads the configured database only. Both list only what the
 * account can read, and PG lists a partitioned table without its partitions. Order is by schema and
 * name in code point order, the same on both databases and in the metadata database ({@code COLLATE "C"}), so the
 * first N tables are the same set whichever side sorts.
 */
@Component
public class SourceMetadataReader {

    /**
     * The first N relations shown in the tree (数据模型 §3.4): tables, partitioned tables (the parent only; partitions
     * are left out), foreign tables, views and materialized views, and only those the current account can read:
     * SELECT on the relation and USAGE on its schema (without USAGE, SELECT alone does not let it read). MySQL's
     * {@code information_schema} likewise lists only tables the account has privileges on. {@link #PG_TABLES} and
     * {@link #PG_COLUMNS} share this statement, filter, order and limit included, so both pick the same N relations.
     */
    private static final String PG_RELATIONS = """
            SELECT c.oid, n.nspname, c.relname, c.relkind
              FROM pg_class c
              JOIN pg_namespace n ON n.oid = c.relnamespace
             WHERE c.relkind IN ('r', 'p', 'f', 'v', 'm')
               AND NOT c.relispartition
               AND n.nspname NOT IN ('pg_catalog', 'information_schema', 'pg_toast')
               AND n.nspname NOT LIKE 'pg\\_temp\\_%' ESCAPE '\\'
               AND n.nspname NOT LIKE 'pg\\_toast\\_temp\\_%' ESCAPE '\\'
               AND has_schema_privilege(n.oid, 'USAGE')
               AND has_table_privilege(c.oid, 'SELECT')
             ORDER BY n.nspname, c.relname
             LIMIT ?""";

    private static final String PG_TABLES = PG_RELATIONS;

    /**
     * Columns of the first N relations. Domains are resolved to their base type, through domains over domains
     * (数据模型 §4.1); {@code name} columns sort in C order, the type's default collation.
     */
    private static final String PG_COLUMNS = "WITH RECURSIVE t AS (\n" + PG_RELATIONS + """

            ), dom (oid, base, depth) AS (
                SELECT oid, typbasetype, 1 FROM pg_type WHERE typtype = 'd'
                UNION ALL
                SELECT dom.oid, b.typbasetype, dom.depth + 1
                  FROM dom JOIN pg_type b ON b.oid = dom.base
                 WHERE b.typtype = 'd' AND dom.depth < 32
            ), dom_base AS (
                SELECT DISTINCT ON (oid) oid, base FROM dom ORDER BY oid, depth DESC
            )
            SELECT t.nspname, t.relname, a.attname, a.attnum, format_type(a.atttypid, a.atttypmod) AS db_type,
                   et.typname, et.typtype, et.typcategory, NOT a.attnotnull AS nullable
              FROM t
              JOIN pg_attribute a ON a.attrelid = t.oid
              LEFT JOIN dom_base d ON d.oid = a.atttypid
              JOIN pg_type et ON et.oid = COALESCE(d.base, a.atttypid)
             WHERE a.attnum > 0 AND NOT a.attisdropped
             ORDER BY t.nspname, t.relname, a.attnum""";

    /**
     * The first N tables and views of the configured database, in binary order (= code point order for utf8mb3, the
     * same as PG's C order). {@link #MYSQL_TABLES} and {@link #MYSQL_COLUMNS} share it, so the column statement only
     * reads the columns of those N tables, not of the whole database (Connector/J holds a whole result set in memory
     * unless cursor fetch is on).
     */
    private static final String MYSQL_RELATIONS = """
            SELECT TABLE_NAME, TABLE_TYPE
              FROM information_schema.TABLES
             WHERE TABLE_SCHEMA = ? AND TABLE_TYPE IN ('BASE TABLE', 'VIEW')
             ORDER BY CAST(TABLE_NAME AS BINARY)
             LIMIT ?""";

    private static final String MYSQL_TABLES = MYSQL_RELATIONS;

    private static final String MYSQL_COLUMNS = "SELECT c.TABLE_NAME, c.COLUMN_NAME, c.ORDINAL_POSITION, c.DATA_TYPE,"
            + " c.COLUMN_TYPE, c.IS_NULLABLE\n  FROM (\n" + MYSQL_RELATIONS + """

                   ) t
              JOIN information_schema.COLUMNS c ON c.TABLE_SCHEMA = ? AND c.TABLE_NAME = t.TABLE_NAME
             ORDER BY CAST(c.TABLE_NAME AS BINARY), c.ORDINAL_POSITION""";

    private final DatasourcePoolRegistry pools;

    public SourceMetadataReader(DatasourcePoolRegistry pools) {
        this.pools = pools;
    }

    /**
     * Reads at most {@code maxTables} tables and views with their columns.
     *
     * @throws SQLException a connection or statement failed, or the deadline passed
     *                      ({@link java.sql.SQLTimeoutException})
     * @throws org.aibi.common.error.ApiException 404 when the datasource is gone
     * @throws org.aibi.common.crypto.CredentialDecryptException when a pool is needed and the stored password cannot
     *         be decrypted
     */
    MetadataSnapshot read(DatasourceHandle datasource, int maxTables, Deadline deadline) throws SQLException {
        deadline.require();
        try (Connection connection = pools.borrow(datasource.id())) {
            return ReadOnlySession.withMetadataSnapshot(connection, datasource.kind(), deadline.require(),
                    datasource.timezone(), c -> datasource.kind().isMysqlFamily()
                            ? readMysql(c, datasource.kind(), datasource.identity().database(), maxTables, deadline)
                            : readPostgres(c, maxTables, deadline));
        }
    }

    private static MetadataSnapshot readPostgres(Connection connection, int maxTables, Deadline deadline)
            throws SQLException {
        Map<Key, TableBuilder> tables = new LinkedHashMap<>();
        boolean truncated = false;
        try (PreparedStatement statement = ReadOnlySession.prepare(connection, PG_TABLES, deadline.require())) {
            statement.setInt(1, maxTables + 1);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    if (tables.size() == maxTables) {
                        truncated = true;
                        break;
                    }
                    String relkind = rs.getString("relkind");
                    TableType type = "v".equals(relkind) || "m".equals(relkind) ? TableType.VIEW : TableType.TABLE;
                    Key key = new Key(rs.getString("nspname"), rs.getString("relname"));
                    tables.put(key, new TableBuilder(key, type));
                }
            }
        }
        try (PreparedStatement statement = ReadOnlySession.prepare(connection, PG_COLUMNS, deadline.require())) {
            statement.setInt(1, maxTables);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    TableBuilder table = tables.get(new Key(rs.getString("nspname"), rs.getString("relname")));
                    if (table == null) {
                        continue; // created between the two statements
                    }
                    TypeMapper.MappedType mapped = TypeMapper.postgres(rs.getString("typname"),
                            firstChar(rs.getString("typtype")), firstChar(rs.getString("typcategory")));
                    table.columns.add(new MetadataSnapshot.Column(rs.getString("attname"), rs.getInt("attnum"),
                            rs.getString("db_type"), mapped.dataType(), mapped.tzAware(), rs.getBoolean("nullable")));
                }
            }
        }
        deadline.require();
        return snapshot(tables, truncated);
    }

    private static MetadataSnapshot readMysql(Connection connection, DatabaseKind kind, String database, int maxTables,
            Deadline deadline) throws SQLException {
        Map<Key, TableBuilder> tables = new LinkedHashMap<>();
        boolean truncated = false;
        try (PreparedStatement statement = ReadOnlySession.prepare(connection, MYSQL_TABLES, deadline.require())) {
            statement.setString(1, database);
            statement.setInt(2, maxTables + 1);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    if (tables.size() == maxTables) {
                        truncated = true;
                        break;
                    }
                    TableType type = "VIEW".equals(rs.getString("TABLE_TYPE")) ? TableType.VIEW : TableType.TABLE;
                    Key key = new Key(database, rs.getString("TABLE_NAME"));
                    tables.put(key, new TableBuilder(key, type));
                }
            }
        }
        try (PreparedStatement statement = ReadOnlySession.prepare(connection, MYSQL_COLUMNS, deadline.require())) {
            statement.setString(1, database);
            statement.setInt(2, maxTables);
            statement.setString(3, database);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    TableBuilder table = tables.get(new Key(database, rs.getString("TABLE_NAME")));
                    if (table == null) {
                        continue; // created between the two statements
                    }
                    String columnType = rs.getString("COLUMN_TYPE");
                    String dataType = rs.getString("DATA_TYPE");
                    TypeMapper.MappedType mapped = kind == DatabaseKind.MARIADB
                            ? TypeMapper.mariaDb(dataType, columnType) : TypeMapper.mysql(dataType, columnType);
                    table.columns.add(new MetadataSnapshot.Column(rs.getString("COLUMN_NAME"),
                            rs.getInt("ORDINAL_POSITION"), columnType, mapped.dataType(), mapped.tzAware(),
                            "YES".equals(rs.getString("IS_NULLABLE"))));
                }
            }
        }
        deadline.require();
        return snapshot(tables, truncated);
    }

    private static MetadataSnapshot snapshot(Map<Key, TableBuilder> tables, boolean truncated) {
        List<MetadataSnapshot.Table> result = new ArrayList<>(tables.size());
        for (TableBuilder table : tables.values()) {
            result.add(new MetadataSnapshot.Table(table.key.schema(), table.key.name(), table.type, table.columns));
        }
        return new MetadataSnapshot(result, truncated);
    }

    private static char firstChar(String value) {
        return value == null || value.isEmpty() ? '\0' : value.charAt(0);
    }

    private record Key(String schema, String name) {
    }

    private static final class TableBuilder {
        final Key key;
        final TableType type;
        final List<MetadataSnapshot.Column> columns = new ArrayList<>();

        TableBuilder(Key key, TableType type) {
            this.key = key;
            this.type = type;
        }
    }
}
