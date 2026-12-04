package org.aibi.datasource.metadata;

import static org.assertj.core.api.Assertions.assertThat;

import org.aibi.common.type.DataType;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** 数据模型 §4: every row of both mapping tables, plus the special cases in their notes. */
class TypeMapperTest {

    @ParameterizedTest(name = "PG {0} ({1}/{2}) -> {3} tz={4}")
    @CsvSource({
            // STRING
            "text, b, S, STRING, false",
            "varchar, b, S, STRING, false",
            "bpchar, b, S, STRING, false",
            "name, b, S, STRING, false",
            "citext, b, S, STRING, false",
            // INTEGER
            "int2, b, N, INTEGER, false",
            "int4, b, N, INTEGER, false",
            "int8, b, N, INTEGER, false",
            // DECIMAL
            "numeric, b, N, DECIMAL, false",
            "float4, b, N, DECIMAL, false",
            "float8, b, N, DECIMAL, false",
            // DATE / DATETIME
            "date, b, D, DATE, false",
            "timestamp, b, D, DATETIME, false",
            "timestamptz, b, D, DATETIME, true",
            // BOOLEAN
            "bool, b, B, BOOLEAN, false",
            // UNKNOWN: the named examples of §4.1
            "json, b, U, UNKNOWN, false",
            "jsonb, b, U, UNKNOWN, false",
            "bytea, b, U, UNKNOWN, false",
            "uuid, b, U, UNKNOWN, false",
            "time, b, D, UNKNOWN, false",
            "timetz, b, D, UNKNOWN, false",
            "interval, b, T, UNKNOWN, false",
            "money, b, N, UNKNOWN, false",
            "inet, b, I, UNKNOWN, false",
            "cidr, b, I, UNKNOWN, false",
            "macaddr, b, U, UNKNOWN, false",
            "xml, b, U, UNKNOWN, false",
            "point, b, G, UNKNOWN, false",
            "polygon, b, G, UNKNOWN, false",
            "tsvector, b, U, UNKNOWN, false",
            "char, b, Z, UNKNOWN, false",
            "oid, b, N, UNKNOWN, false",
            // enum, range, multirange, composite: by typtype, whatever the name
            "mood, e, E, UNKNOWN, false",
            "int4range, r, R, UNKNOWN, false",
            "int4multirange, m, R, UNKNOWN, false",
            "address, c, C, UNKNOWN, false",
            // arrays: by category, even of mapped element types
            "_int4, b, A, UNKNOWN, false",
            "_text, b, A, UNKNOWN, false",
            // a domain left unresolved
            "positive_int, d, N, UNKNOWN, false",
    })
    void postgres(String typname, char typtype, char typcategory, DataType expected, boolean tzAware) {
        assertThat(TypeMapper.postgres(typname, typtype, typcategory))
                .isEqualTo(new TypeMapper.MappedType(expected, tzAware));
    }

    @ParameterizedTest(name = "MySQL {0} / {1} -> {2} tz={3}")
    @CsvSource(delimiter = '|', value = {
            // STRING
            "char | char(10) | STRING | false",
            "varchar | varchar(20) | STRING | false",
            "tinytext | tinytext | STRING | false",
            "text | text | STRING | false",
            "mediumtext | mediumtext | STRING | false",
            "longtext | longtext | STRING | false",
            "enum | enum('a','b') | STRING | false",
            "set | set('x','y') | STRING | false",
            // INTEGER (tinyint other than tinyint(1), signed or not)
            "tinyint | tinyint | INTEGER | false",
            "tinyint | tinyint unsigned | INTEGER | false",
            "tinyint | tinyint(1) unsigned zerofill | INTEGER | false",
            "tinyint | tinyint(4) | INTEGER | false",
            "smallint | smallint | INTEGER | false",
            "mediumint | mediumint unsigned | INTEGER | false",
            "int | int | INTEGER | false",
            "bigint | bigint unsigned | INTEGER | false",
            "year | year | INTEGER | false",
            // DECIMAL
            "decimal | decimal(10,2) | DECIMAL | false",
            "float | float | DECIMAL | false",
            "double | double | DECIMAL | false",
            // DATE / DATETIME
            "date | date | DATE | false",
            "datetime | datetime | DATETIME | false",
            "timestamp | timestamp | DATETIME | true",
            // BOOLEAN: BOOLEAN is tinyint(1); bit(1)
            "tinyint | tinyint(1) | BOOLEAN | false",
            "TINYINT | TINYINT(1) | BOOLEAN | false",
            "bit | bit(1) | BOOLEAN | false",
            // UNKNOWN
            "bit | bit(8) | UNKNOWN | false",
            "json | json | UNKNOWN | false",
            "binary | binary(16) | UNKNOWN | false",
            "varbinary | varbinary(255) | UNKNOWN | false",
            "tinyblob | tinyblob | UNKNOWN | false",
            "blob | blob | UNKNOWN | false",
            "mediumblob | mediumblob | UNKNOWN | false",
            "longblob | longblob | UNKNOWN | false",
            "time | time | UNKNOWN | false",
            "geometry | geometry | UNKNOWN | false",
            "point | point | UNKNOWN | false",
            "vector | vector(3) | UNKNOWN | false",
    })
    void mysql(String dataType, String columnType, DataType expected, boolean tzAware) {
        assertThat(TypeMapper.mysql(dataType, columnType)).isEqualTo(new TypeMapper.MappedType(expected, tzAware));
    }
}
