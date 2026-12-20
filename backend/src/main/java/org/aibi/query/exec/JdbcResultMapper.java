package org.aibi.query.exec;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;

import org.aibi.datasource.api.DatabaseKind;
import org.aibi.query.ir.Projection;
import org.springframework.stereotype.Component;

/**
 * Reads result cells by system type (数据模型 §4.3, 架构 §2.8.2, PRD US-24):
 * <ul>
 *   <li>{@code STRING} → {@code String};</li>
 *   <li>{@code INTEGER} → {@code Long}, or {@code BigInteger} beyond it (MySQL {@code bigint unsigned}, PG
 *       {@code SUM} of {@code int8});</li>
 *   <li>{@code DECIMAL} → {@code BigDecimal} as the driver returns it, scale untouched (ADR-007);</li>
 *   <li>{@code BOOLEAN} → {@code Boolean};</li>
 *   <li>{@code DATE} → {@code LocalDate};</li>
 *   <li>{@code DATETIME} → {@code LocalDateTime} without fractions of a second. Without time zone: the stored
 *       value. Time-zone aware: in the datasource's zone; PG returns an instant ({@code OffsetDateTime}) that is
 *       converted here, MySQL/MariaDB already convert {@code TIMESTAMP} to the session time zone that
 *       {@code ReadOnlySession} set, so its {@code LocalDateTime} is taken as is;</li>
 *   <li>{@code UNKNOWN} → {@code null}, the column is not read.</li>
 * </ul>
 * Non-finite numbers and dates outside years 0001–9999 map to null (架构 §2.8.5).
 * Never {@code java.sql.Timestamp} or {@code java.util.Date}: the driver and the JVM must not shift time zones
 * (架构 §2.8.2). The JSON form of these values is {@code QueryResult}'s.
 */
@Component
public class JdbcResultMapper implements ResultMapper {

    private static final BigInteger LONG_MIN = BigInteger.valueOf(Long.MIN_VALUE);
    private static final BigInteger LONG_MAX = BigInteger.valueOf(Long.MAX_VALUE);

    @Override
    public Object read(ResultSet rs, int index, Projection.Output column, DatabaseKind kind, ZoneId zone)
            throws SQLException {
        return switch (column.type()) {
            case STRING -> rs.getString(index);
            case INTEGER -> integer(rs, index);
            case DECIMAL -> decimal(rs, index, kind);
            case BOOLEAN -> {
                boolean value = rs.getBoolean(index);
                yield rs.wasNull() ? null : value;
            }
            case DATE -> {
                LocalDate date = rs.getObject(index, LocalDate.class);
                yield date != null && validYear(date.getYear()) ? date : null;
            }
            case DATETIME -> {
                LocalDateTime value;
                if (column.tzAware() && kind == DatabaseKind.POSTGRESQL) {
                    OffsetDateTime instant = rs.getObject(index, OffsetDateTime.class);
                    // PgJDBC infinity sentinels can overflow on zone conversion. Check finite years locally.
                    if (instant == null || instant.equals(OffsetDateTime.MAX) || instant.equals(OffsetDateTime.MIN)) {
                        yield null;
                    }
                    value = instant.atZoneSameInstant(zone).toLocalDateTime();
                } else {
                    value = rs.getObject(index, LocalDateTime.class);
                }
                yield value != null && validYear(value.getYear()) ? value.truncatedTo(ChronoUnit.SECONDS) : null;
            }
            case UNKNOWN -> null;
        };
    }

    private static BigDecimal decimal(ResultSet rs, int index, DatabaseKind kind) throws SQLException {
        if (kind == DatabaseKind.POSTGRESQL) {
            // PgJDBC cannot read non-finite numbers as BigDecimal.
            String value = rs.getString(index);
            if (value == null || "NaN".equals(value) || "Infinity".equals(value) || "-Infinity".equals(value)) {
                return null;
            }
        }
        return rs.getBigDecimal(index);
    }

    private static boolean validYear(int year) {
        return year >= 1 && year <= 9999;
    }

    /**
     * An integer as {@code Long} when it fits, else {@code BigInteger}. Drivers return integers as several types:
     * {@code Integer}, {@code Long}, {@code BigInteger} (MySQL {@code bigint unsigned}), {@code BigDecimal} with
     * scale 0 (PG {@code SUM(int8)}, MySQL {@code SUM}); anything else (MySQL/MariaDB {@code YEAR} comes as a date and
     * MariaDB {@code TINYINT(1) UNSIGNED} as a boolean, even for 255) is
     * read with {@code getLong}.
     */
    private static Object integer(ResultSet rs, int index) throws SQLException {
        Object value = rs.getObject(index);
        BigInteger big = switch (value) {
            case null -> null;
            case Long l -> BigInteger.valueOf(l);
            case Integer i -> BigInteger.valueOf(i);
            case Short s -> BigInteger.valueOf(s);
            case Byte b -> BigInteger.valueOf(b);
            case BigInteger b -> b;
            case BigDecimal d -> exactInteger(d, index);
            default -> {
                long l = rs.getLong(index);
                yield rs.wasNull() ? null : BigInteger.valueOf(l);
            }
        };
        if (big == null) {
            return null;
        }
        return big.compareTo(LONG_MIN) >= 0 && big.compareTo(LONG_MAX) <= 0 ? (Object) big.longValueExact() : big;
    }

    private static BigInteger exactInteger(BigDecimal value, int index) {
        try {
            return value.toBigIntegerExact();
        } catch (ArithmeticException e) {
            // The projection said INTEGER and the database returned a fraction: a type mapping bug, not user error.
            throw new IllegalStateException("column " + index + " is INTEGER but the database returned a fraction", e);
        }
    }
}
