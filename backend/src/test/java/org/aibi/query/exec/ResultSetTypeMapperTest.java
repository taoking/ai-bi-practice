package org.aibi.query.exec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.ResultSetMetaData;
import java.sql.Types;
import java.util.List;

import org.aibi.common.type.DataType;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.query.exec.ResultSetTypeMapper.MappedType;
import org.aibi.query.result.InferredColumn;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Row-by-row coverage of 数据模型 §4.1 (PostgreSQL) &amp; §4.2 (MySQL) for {@link ResultSetTypeMapper}. */
class ResultSetTypeMapperTest {

    // ---- PostgreSQL (数据模型 §4.1) ---------------------------------------------------------------

    @ParameterizedTest
    @CsvSource({
            "text, STRING, false",
            "varchar, STRING, false",
            "bpchar, STRING, false",
            "name, STRING, false",
            "citext, STRING, false",
            "int2, INTEGER, false",
            "int4, INTEGER, false",
            "int8, INTEGER, false",
            "smallserial, INTEGER, false",
            "serial, INTEGER, false",
            "bigserial, INTEGER, false",
            "numeric, DECIMAL, false",
            "float4, DECIMAL, false",
            "float8, DECIMAL, false",
            "date, DATE, false",
            "timestamp, DATETIME, false",
            "timestamptz, DATETIME, true",
            "bool, BOOLEAN, false"
    })
    void postgresMappedTypes(String rawType, DataType expected, boolean tzAware) {
        assertThat(ResultSetTypeMapper.postgres(rawType)).isEqualTo(new MappedType(expected, tzAware));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "json", "jsonb", "bytea", "uuid", "time", "timetz", "interval", "money",
            "inet", "cidr", "macaddr", "xml", "point", "tsvector", "_int4", "_text", "my_enum", ""
    })
    void postgresUnknownTypes(String rawType) {
        assertThat(ResultSetTypeMapper.postgres(rawType)).isEqualTo(new MappedType(DataType.UNKNOWN, false));
    }

    @Test
    void postgresNullTypeIsUnknown() {
        assertThat(ResultSetTypeMapper.postgres(null)).isEqualTo(new MappedType(DataType.UNKNOWN, false));
    }

    // ---- MySQL (数据模型 §4.2) --------------------------------------------------------------------

    @ParameterizedTest
    @CsvSource({
            "CHAR, 10, STRING, false",
            "VARCHAR, 255, STRING, false",
            "TINYTEXT, 255, STRING, false",
            "TEXT, 65535, STRING, false",
            "MEDIUMTEXT, 16777215, STRING, false",
            "LONGTEXT, 2147483647, STRING, false",
            "ENUM, 10, STRING, false",
            "SET, 10, STRING, false",
            "BOOLEAN, 1, BOOLEAN, false",
            "TINYINT, 1, BOOLEAN, false",
            "TINYINT, 4, INTEGER, false",
            "TINYINT UNSIGNED, 1, INTEGER, false",
            "TINYINT UNSIGNED, 3, INTEGER, false",
            "SMALLINT, 5, INTEGER, false",
            "SMALLINT UNSIGNED, 5, INTEGER, false",
            "MEDIUMINT, 8, INTEGER, false",
            "MEDIUMINT UNSIGNED, 8, INTEGER, false",
            "INT, 10, INTEGER, false",
            "INT UNSIGNED, 10, INTEGER, false",
            "BIGINT, 19, INTEGER, false",
            "BIGINT UNSIGNED, 20, INTEGER, false",
            "YEAR, 4, INTEGER, false",
            "DECIMAL, 10, DECIMAL, false",
            "DECIMAL UNSIGNED, 10, DECIMAL, false",
            "FLOAT, 12, DECIMAL, false",
            "FLOAT UNSIGNED, 12, DECIMAL, false",
            "DOUBLE, 22, DECIMAL, false",
            "DOUBLE UNSIGNED, 22, DECIMAL, false",
            "DATE, 10, DATE, false",
            "DATETIME, 19, DATETIME, false",
            "TIMESTAMP, 19, DATETIME, true",
            "BIT, 1, BOOLEAN, false",
            "BIT, 8, UNKNOWN, false"
    })
    void mysqlMappedTypes(String rawType, int precision, DataType expected, boolean tzAware) {
        assertThat(ResultSetTypeMapper.mysql(rawType, precision, Types.OTHER))
                .isEqualTo(new MappedType(expected, tzAware));
    }

    @Test
    void mysqlTinyintWithJdbcBitOrBooleanTypeMapsToBoolean() {
        assertThat(ResultSetTypeMapper.mysql("TINYINT", 3, Types.BIT))
                .isEqualTo(new MappedType(DataType.BOOLEAN, false));
        assertThat(ResultSetTypeMapper.mysql("TINYINT", 3, Types.BOOLEAN))
                .isEqualTo(new MappedType(DataType.BOOLEAN, false));
        // Unsigned stays INTEGER regardless of JDBC type
        assertThat(ResultSetTypeMapper.mysql("TINYINT UNSIGNED", 1, Types.BIT))
                .isEqualTo(new MappedType(DataType.INTEGER, false));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "JSON", "BINARY", "VARBINARY", "TINYBLOB", "BLOB", "MEDIUMBLOB", "LONGBLOB",
            "TIME", "GEOMETRY", "VECTOR", "NULL", "UNKNOWN", ""
    })
    void mysqlUnknownTypes(String rawType) {
        assertThat(ResultSetTypeMapper.mysql(rawType, 16, Types.OTHER))
                .isEqualTo(new MappedType(DataType.UNKNOWN, false));
    }

    @Test
    void inferColumnsReadsLabelsOrdinalsAndFallbackDbType() throws Exception {
        ResultSetMetaData meta = mock(ResultSetMetaData.class);
        when(meta.getColumnCount()).thenReturn(3);
        when(meta.getColumnLabel(1)).thenReturn("paid_at");
        when(meta.getColumnTypeName(1)).thenReturn("timestamptz");
        when(meta.getColumnLabel(2)).thenReturn("total");
        when(meta.getColumnTypeName(2)).thenReturn("numeric");
        when(meta.getColumnLabel(3)).thenReturn(null);
        when(meta.getColumnTypeName(3)).thenReturn(null);

        List<InferredColumn> cols = ResultSetTypeMapper.inferColumns(meta, DatabaseKind.POSTGRESQL);

        assertThat(cols).containsExactly(
                new InferredColumn("paid_at", 1, "timestamptz", DataType.DATETIME, true),
                new InferredColumn("total", 2, "numeric", DataType.DECIMAL, false),
                new InferredColumn("", 3, "unknown", DataType.UNKNOWN, false));
    }

    @ParameterizedTest
    @CsvSource({
            "BOOLEAN, 1, 16, true, BOOLEAN",
            "BOOLEAN, 1, 16, false, INTEGER",
            "BIT, 1, 16, false, BOOLEAN",
            "BIT, 8, -7, false, UNKNOWN",
            "BIGINT UNSIGNED, 20, -5, false, INTEGER",
            "YEAR, 4, 91, false, INTEGER",
            "JSON, 0, -1, true, STRING",
            "LONGTEXT, 0, -1, true, STRING",
            "uuid, 36, 1111, false, UNKNOWN",
            "CHAR, 15, 1, false, UNKNOWN",
            "CHAR, 39, 1, false, UNKNOWN",
            "CHAR, 15, 1, true, STRING",
            "CHAR, 39, 1, true, STRING"
    })
    void mariaDbDriverTypes(String name, int precision, int jdbcType, boolean signed, DataType expected) {
        assertThat(ResultSetTypeMapper.mariaDb(name, precision, jdbcType, signed))
                .isEqualTo(new MappedType(expected, false));
    }
}
