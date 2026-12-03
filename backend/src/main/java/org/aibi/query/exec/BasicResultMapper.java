package org.aibi.query.exec;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;

import org.aibi.query.ir.Projection;
import org.springframework.stereotype.Component;

/**
 * The skeleton's result mapping (#92), checked on PostgreSQL only: {@code STRING} → {@code String},
 * {@code INTEGER} → {@code Long}, {@code DECIMAL} → {@code BigDecimal} as returned, {@code BOOLEAN} →
 * {@code Boolean}, {@code DATE} → {@code LocalDate}, {@code DATETIME} → {@code LocalDateTime} in the datasource's
 * time zone without fractions of a second, {@code UNKNOWN} → {@code null} (数据模型 §4.3). Never
 * {@code java.sql.Timestamp} or {@code java.util.Date} (架构 §2.8.2).
 *
 * <p>Left for #96: MySQL's {@code TIMESTAMP} (read as {@code LocalDateTime} already converted by the session),
 * {@code bigint unsigned} beyond {@code Long}, and the JSON form of each value.
 */
@Component
public class BasicResultMapper implements ResultMapper {

    @Override
    public Object read(ResultSet rs, int index, Projection.Output column, ZoneId zone) throws SQLException {
        return switch (column.type()) {
            case STRING -> rs.getString(index);
            case INTEGER -> {
                long value = rs.getLong(index);
                yield rs.wasNull() ? null : value;
            }
            case DECIMAL -> rs.getBigDecimal(index);
            case BOOLEAN -> {
                boolean value = rs.getBoolean(index);
                yield rs.wasNull() ? null : value;
            }
            case DATE -> rs.getObject(index, LocalDate.class);
            case DATETIME -> {
                LocalDateTime value;
                if (column.tzAware()) {
                    OffsetDateTime instant = rs.getObject(index, OffsetDateTime.class);
                    value = instant == null ? null : instant.atZoneSameInstant(zone).toLocalDateTime();
                } else {
                    value = rs.getObject(index, LocalDateTime.class);
                }
                yield value == null ? null : value.truncatedTo(ChronoUnit.SECONDS);
            }
            case UNKNOWN -> null;
        };
    }
}
