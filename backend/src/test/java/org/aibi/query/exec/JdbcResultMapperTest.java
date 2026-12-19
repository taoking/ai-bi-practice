package org.aibi.query.exec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;

import org.aibi.common.type.DataType;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.Projection;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Reading cells by system type (数据模型 §4.3, 架构 §2.8.2); the real drivers are in {@code TimeZoneQueryIT}. */
class JdbcResultMapperTest {

    static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    final JdbcResultMapper mapper = new JdbcResultMapper();
    final ResultSet rs = mock(ResultSet.class);

    static Projection.Output output(DataType type, boolean tzAware) {
        return new Projection.Detail(java.util.List.of(new ColumnRef("c", type, tzAware))).outputs().getFirst();
    }

    Object read(DataType type, DatabaseKind kind) throws SQLException {
        return mapper.read(rs, 1, output(type, false), kind, SHANGHAI);
    }

    // ---- integers ----------------------------------------------------------------------------------

    @Test
    void integersOfEveryDriverTypeBecomeLong() throws SQLException {
        for (Object value : new Object[] {7, 7L, (short) 7, (byte) 7, BigInteger.valueOf(7), new BigDecimal("7"),
                new BigDecimal("7.000"), new BigDecimal("7E+0")}) {
            when(rs.getObject(1)).thenReturn(value);
            assertThat(read(DataType.INTEGER, DatabaseKind.MYSQL)).as("%s", value).isEqualTo(7L);
        }
    }

    @Test
    void integersBeyondLongStayBigInteger() throws SQLException {
        BigInteger unsignedMax = new BigInteger("18446744073709551615");
        when(rs.getObject(1)).thenReturn(unsignedMax);
        assertThat(read(DataType.INTEGER, DatabaseKind.MYSQL)).isEqualTo(unsignedMax);

        // PG SUM(int8) is numeric.
        when(rs.getObject(1)).thenReturn(new BigDecimal("-9223372036854775809"));
        assertThat(read(DataType.INTEGER, DatabaseKind.POSTGRESQL)).isEqualTo(new BigInteger("-9223372036854775809"));

        when(rs.getObject(1)).thenReturn(BigInteger.valueOf(Long.MAX_VALUE));
        assertThat(read(DataType.INTEGER, DatabaseKind.MYSQL)).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void anIntegerWithAFractionIsABug() throws SQLException {
        when(rs.getObject(1)).thenReturn(new BigDecimal("7.5"));

        assertThatThrownBy(() -> read(DataType.INTEGER, DatabaseKind.MYSQL)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void otherIntegerRepresentationsAreReadAsLong() throws SQLException {
        // MySQL YEAR comes as a date with yearIsDateType.
        when(rs.getObject(1)).thenReturn(Date.valueOf("2026-01-01"));
        when(rs.getLong(1)).thenReturn(2026L);

        assertThat(read(DataType.INTEGER, DatabaseKind.MYSQL)).isEqualTo(2026L);
    }

    @Test
    void nullStaysNull() throws SQLException {
        when(rs.getObject(1)).thenReturn(null);
        assertThat(read(DataType.INTEGER, DatabaseKind.POSTGRESQL)).isNull();

        when(rs.getBoolean(1)).thenReturn(false);
        when(rs.wasNull()).thenReturn(true);
        assertThat(read(DataType.BOOLEAN, DatabaseKind.POSTGRESQL)).isNull();
        assertThat(read(DataType.DECIMAL, DatabaseKind.MYSQL)).isNull();
        verify(rs).getBigDecimal(1);
        verify(rs, never()).getString(1);
        assertThat(read(DataType.DATE, DatabaseKind.POSTGRESQL)).isNull();
        assertThat(mapper.read(rs, 1, output(DataType.DATETIME, true), DatabaseKind.POSTGRESQL, SHANGHAI)).isNull();
        assertThat(mapper.read(rs, 1, output(DataType.DATETIME, true), DatabaseKind.MYSQL, SHANGHAI)).isNull();
    }

    // ---- other types -------------------------------------------------------------------------------

    @Test
    void decimalsKeepTheirScale() throws SQLException {
        BigDecimal avg = new BigDecimal("0.000000123400000000000000000000");
        when(rs.getBigDecimal(1)).thenReturn(avg);

        assertThat(read(DataType.DECIMAL, DatabaseKind.MYSQL)).isSameAs(avg);
        verify(rs).getBigDecimal(1);
        verify(rs, never()).getString(1);

        when(rs.getString(1)).thenReturn(avg.toPlainString());
        assertThat(read(DataType.DECIMAL, DatabaseKind.POSTGRESQL)).isSameAs(avg);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"NaN", "Infinity", "-Infinity"})
    void postgresSkipsDecimalConversionForNullAndNonFiniteValues(String value) throws SQLException {
        when(rs.getString(1)).thenReturn(value);

        assertThat(read(DataType.DECIMAL, DatabaseKind.POSTGRESQL)).isNull();
        verify(rs, never()).getBigDecimal(1);
    }

    @Test
    void finiteDecimalReadErrorsPropagate() throws SQLException {
        when(rs.getString(1)).thenReturn("1.20");
        SQLException failure = new SQLException("read failed");
        when(rs.getBigDecimal(1)).thenThrow(failure);

        assertThatThrownBy(() -> read(DataType.DECIMAL, DatabaseKind.MYSQL)).isSameAs(failure);
        assertThatThrownBy(() -> read(DataType.DECIMAL, DatabaseKind.POSTGRESQL)).isSameAs(failure);
    }

    @Test
    void stringsBooleansAndDates() throws SQLException {
        when(rs.getString(1)).thenReturn("华东");
        when(rs.getBoolean(1)).thenReturn(true);
        when(rs.getObject(1, LocalDate.class)).thenReturn(LocalDate.of(2025, 12, 31));

        assertThat(read(DataType.STRING, DatabaseKind.POSTGRESQL)).isEqualTo("华东");
        assertThat(read(DataType.BOOLEAN, DatabaseKind.MYSQL)).isEqualTo(true);
        assertThat(read(DataType.DATE, DatabaseKind.MYSQL)).isEqualTo(LocalDate.of(2025, 12, 31));
    }

    @Test
    void unknownColumnsAreNotRead() throws SQLException {
        assertThat(read(DataType.UNKNOWN, DatabaseKind.POSTGRESQL)).isNull();
        verifyNoInteractions(rs);
    }

    // ---- date-times (架构 §2.8.2) ------------------------------------------------------------------

    @Test
    void dateTimesWithoutZoneAreTheStoredValueWithoutFractions() throws SQLException {
        when(rs.getObject(1, LocalDateTime.class)).thenReturn(LocalDateTime.of(2025, 12, 31, 23, 59, 59, 999_999_000));

        for (DatabaseKind kind : DatabaseKind.values()) {
            assertThat(read(DataType.DATETIME, kind)).isEqualTo(LocalDateTime.of(2025, 12, 31, 23, 59, 59));
        }
        verify(rs, never()).getObject(1, OffsetDateTime.class);
    }

    @Test
    void pgTimeZoneAwareValuesAreConvertedToTheDatasourceZone() throws SQLException {
        when(rs.getObject(1, OffsetDateTime.class))
                .thenReturn(OffsetDateTime.of(2025, 12, 31, 17, 45, 25, 500_000_000, ZoneOffset.UTC));

        Object value = mapper.read(rs, 1, output(DataType.DATETIME, true), DatabaseKind.POSTGRESQL, SHANGHAI);

        assertThat(value).isEqualTo(LocalDateTime.of(2026, 1, 1, 1, 45, 25));
        verify(rs, never()).getObject(1, LocalDateTime.class);
    }

    /** MySQL converts {@code TIMESTAMP} to the session time zone itself, so the value is taken as it comes. */
    @Test
    void mysqlTimeZoneAwareValuesAreAlreadyInTheSessionZone() throws SQLException {
        when(rs.getObject(1, LocalDateTime.class)).thenReturn(LocalDateTime.of(2026, 1, 1, 1, 45, 25, 123));

        Object value = mapper.read(rs, 1, output(DataType.DATETIME, true), DatabaseKind.MYSQL, SHANGHAI);

        assertThat(value).isEqualTo(LocalDateTime.of(2026, 1, 1, 1, 45, 25));
        verify(rs, never()).getObject(1, OffsetDateTime.class);
    }
}
