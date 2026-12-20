package org.aibi.query.exec;

import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.aibi.common.type.DataType;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.query.result.InferredColumn;

/**
 * Maps {@link ResultSetMetaData} columns of a SQL dataset query to system types and {@code tzAware} flags
 * (数据模型 §4.1 &amp; §4.2, PRD US-33). Kept in {@code query.exec} so {@code query} does not depend on
 * {@code datasource.metadata} (架构 §2.3).
 */
public final class ResultSetTypeMapper {

    private ResultSetTypeMapper() {
    }

    /** A system type and whether a DATETIME column carries a time zone. */
    public record MappedType(DataType dataType, boolean tzAware) {

        static final MappedType UNKNOWN = new MappedType(DataType.UNKNOWN, false);

        static MappedType of(DataType dataType) {
            return new MappedType(dataType, false);
        }
    }

    /** Reads every column of {@code meta} in 1-based ordinal order. */
    public static List<InferredColumn> inferColumns(ResultSetMetaData meta, DatabaseKind kind) throws SQLException {
        int count = meta.getColumnCount();
        List<InferredColumn> columns = new ArrayList<>(count);
        for (int i = 1; i <= count; i++) {
            String label = meta.getColumnLabel(i);
            if (label == null) {
                label = "";
            }
            String rawType = meta.getColumnTypeName(i);
            String dbType = (rawType == null || rawType.isBlank()) ? "unknown" : rawType;
            int precision = safePrecision(meta, i);
            int jdbcType = meta.getColumnType(i);
            MappedType mapped = switch (kind) {
                case POSTGRESQL -> postgres(rawType);
                case MYSQL -> mysql(rawType, precision, jdbcType);
                case MARIADB -> mariaDb(rawType, precision, jdbcType, meta.isSigned(i));
            };
            columns.add(new InferredColumn(label, i, dbType, mapped.dataType(), mapped.tzAware()));
        }
        return columns;
    }

    /**
     * 数据模型 §4.1: pgjdbc's {@code getColumnTypeName} returns {@code pg_type.typname}, except auto-increment
     * integer columns return {@code smallserial} / {@code serial} / {@code bigserial}.
     */
    public static MappedType postgres(String columnTypeName) {
        if (columnTypeName == null) {
            return MappedType.UNKNOWN;
        }
        String type = columnTypeName.strip().toLowerCase(Locale.ROOT);
        return switch (type) {
            case "text", "varchar", "bpchar", "name", "citext" -> MappedType.of(DataType.STRING);
            case "int2", "int4", "int8", "smallserial", "serial", "bigserial" -> MappedType.of(DataType.INTEGER);
            case "numeric", "float4", "float8" -> MappedType.of(DataType.DECIMAL);
            case "date" -> MappedType.of(DataType.DATE);
            case "timestamp" -> new MappedType(DataType.DATETIME, false);
            case "timestamptz" -> new MappedType(DataType.DATETIME, true);
            case "bool" -> MappedType.of(DataType.BOOLEAN);
            default -> MappedType.UNKNOWN;
        };
    }

    /**
     * 数据模型 §4.2: Connector/J's {@code getColumnTypeName} returns {@code MysqlType.getName()} (uppercase, with
     * {@code " UNSIGNED"} suffix for unsigned numeric types). Signed {@code TINYINT(1)} (precision 1 or JDBC
     * {@code BIT}/{@code BOOLEAN}) and {@code BIT(1)} map to {@code BOOLEAN}; {@code TINYINT UNSIGNED} stays
     * {@code INTEGER}; {@code BIT(n > 1)} is {@code UNKNOWN}.
     */
    public static MappedType mysql(String columnTypeName, int precision, int jdbcType) {
        if (columnTypeName == null) {
            return MappedType.UNKNOWN;
        }
        String type = columnTypeName.strip().toUpperCase(Locale.ROOT);
        return switch (type) {
            case "CHAR", "VARCHAR", "TINYTEXT", "TEXT", "MEDIUMTEXT", "LONGTEXT", "ENUM", "SET" ->
                    MappedType.of(DataType.STRING);
            case "BOOLEAN" -> MappedType.of(DataType.BOOLEAN);
            case "TINYINT" -> MappedType.of(
                    (precision == 1 || jdbcType == Types.BIT || jdbcType == Types.BOOLEAN)
                            ? DataType.BOOLEAN : DataType.INTEGER);
            case "TINYINT UNSIGNED", "SMALLINT", "SMALLINT UNSIGNED", "MEDIUMINT", "MEDIUMINT UNSIGNED",
                    "INT", "INT UNSIGNED", "BIGINT", "BIGINT UNSIGNED", "YEAR" ->
                    MappedType.of(DataType.INTEGER);
            case "DECIMAL", "DECIMAL UNSIGNED", "FLOAT", "FLOAT UNSIGNED", "DOUBLE", "DOUBLE UNSIGNED" ->
                    MappedType.of(DataType.DECIMAL);
            case "DATE" -> MappedType.of(DataType.DATE);
            case "DATETIME" -> new MappedType(DataType.DATETIME, false);
            case "TIMESTAMP" -> new MappedType(DataType.DATETIME, true);
            case "BIT" -> precision == 1 ? MappedType.of(DataType.BOOLEAN) : MappedType.UNKNOWN;
            default -> MappedType.UNKNOWN;
        };
    }

    /**
     * MariaDB Connector/J 3.5.11 reports both TINYINT(1) variants as BOOLEAN. Its signed flag also distinguishes
     * native INET4/6 from real CHAR columns of the same width (see MariaDbResultIT).
     */
    static MappedType mariaDb(String rawType, int precision, int jdbcType, boolean signed) {
        if (rawType == null) {
            return MappedType.UNKNOWN;
        }
        return switch (rawType.strip().toUpperCase(Locale.ROOT)) {
            case "BOOLEAN", "TINYINT" -> signed ? mysql(rawType, precision, jdbcType) : MappedType.of(DataType.INTEGER);
            case "INTEGER", "INTEGER UNSIGNED" -> MappedType.of(DataType.INTEGER);
            case "JSON" -> MappedType.of(DataType.STRING);
            case "CHAR" -> !signed && (precision == 15 || precision == 39)
                    ? MappedType.UNKNOWN : MappedType.of(DataType.STRING);
            default -> mysql(rawType, precision, jdbcType);
        };
    }

    private static int safePrecision(ResultSetMetaData meta, int index) {
        try {
            return meta.getPrecision(index);
        } catch (SQLException e) {
            return 0;
        }
    }
}
