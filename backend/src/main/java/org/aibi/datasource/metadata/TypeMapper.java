package org.aibi.datasource.metadata;

import java.util.Locale;

import org.aibi.common.type.DataType;

/**
 * Database type → system type (数据模型 §4, PRD US-16). One {@code switch} per dialect; everything not listed is
 * {@code UNKNOWN}. Used by metadata sync, and later by the field inference of SQL datasets.
 */
public final class TypeMapper {

    /** {@code pg_type.typtype} of a base type; enums ({@code e}), composites, ranges etc. are all UNKNOWN. */
    static final char PG_BASE_TYPE = 'b';
    /** {@code pg_type.typcategory} of arrays. */
    static final char PG_ARRAY_CATEGORY = 'A';

    /** MariaDB JSON is a LONGTEXT alias. UUID, INET4 and INET6 remain UNKNOWN. */
    public static MappedType mariaDb(String dataType, String columnType) {
        return "json".equalsIgnoreCase(dataType) ? MappedType.of(DataType.STRING) : mysql(dataType, columnType);
    }

    private TypeMapper() {
    }

    /** A system type and whether a DATETIME carries a time zone ({@code source_column.tz_aware}). */
    public record MappedType(DataType dataType, boolean tzAware) {

        static final MappedType UNKNOWN = new MappedType(DataType.UNKNOWN, false);

        static MappedType of(DataType dataType) {
            return new MappedType(dataType, false);
        }
    }

    /**
     * 数据模型 §4.1. The caller resolves domains to their base type first ({@code typbasetype}, also for domains
     * over domains), so these are the base type's catalog values.
     *
     * @param typname     {@code pg_type.typname}, e.g. {@code int4}, {@code bpchar}, {@code timestamptz}
     * @param typtype     {@code pg_type.typtype}
     * @param typcategory {@code pg_type.typcategory}
     */
    public static MappedType postgres(String typname, char typtype, char typcategory) {
        if (typname == null || typtype != PG_BASE_TYPE || typcategory == PG_ARRAY_CATEGORY) {
            return MappedType.UNKNOWN;
        }
        return switch (typname) {
            case "text", "varchar", "bpchar", "name", "citext" -> MappedType.of(DataType.STRING);
            case "int2", "int4", "int8" -> MappedType.of(DataType.INTEGER);
            case "numeric", "float4", "float8" -> MappedType.of(DataType.DECIMAL);
            case "date" -> MappedType.of(DataType.DATE);
            case "timestamp" -> new MappedType(DataType.DATETIME, false);
            case "timestamptz" -> new MappedType(DataType.DATETIME, true);
            case "bool" -> MappedType.of(DataType.BOOLEAN);
            default -> MappedType.UNKNOWN;
        };
    }

    /**
     * 数据模型 §4.2, by {@code information_schema.COLUMNS}. {@code tinyint} and {@code bit} also look at
     * {@code COLUMN_TYPE}: only exactly {@code tinyint(1)} (what {@code BOOLEAN} becomes) and {@code bit(1)} are
     * BOOLEAN. MySQL 8.0.19+ drops the display width of integer types in {@code COLUMN_TYPE} except for signed
     * {@code tinyint(1)} and {@code ZEROFILL} columns (checked on 8.4.13, #139), so {@code tinyint(1) unsigned}
     * shows as {@code tinyint unsigned} and stays INTEGER, like {@code tinyint(1) unsigned zerofill}.
     *
     * @param dataType   {@code DATA_TYPE}, e.g. {@code varchar}, {@code tinyint}
     * @param columnType {@code COLUMN_TYPE}, e.g. {@code varchar(20)}, {@code tinyint(1)}, {@code int unsigned}
     */
    public static MappedType mysql(String dataType, String columnType) {
        if (dataType == null) {
            return MappedType.UNKNOWN;
        }
        String type = dataType.toLowerCase(Locale.ROOT);
        String column = columnType == null ? "" : columnType.strip().toLowerCase(Locale.ROOT);
        return switch (type) {
            case "char", "varchar", "tinytext", "text", "mediumtext", "longtext", "enum", "set" ->
                    MappedType.of(DataType.STRING);
            case "tinyint" -> MappedType.of(column.equals("tinyint(1)") ? DataType.BOOLEAN : DataType.INTEGER);
            case "smallint", "mediumint", "int", "bigint", "year" -> MappedType.of(DataType.INTEGER);
            case "decimal", "float", "double" -> MappedType.of(DataType.DECIMAL);
            case "date" -> MappedType.of(DataType.DATE);
            case "datetime" -> new MappedType(DataType.DATETIME, false);
            case "timestamp" -> new MappedType(DataType.DATETIME, true);
            case "bit" -> column.equals("bit(1)") ? MappedType.of(DataType.BOOLEAN) : MappedType.UNKNOWN;
            default -> MappedType.UNKNOWN;
        };
    }
}
