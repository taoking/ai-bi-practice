package org.aibi.query.result;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Objects;

import org.aibi.common.type.DataType;

/**
 * One bind value of a {@link GeneratedSql}, mirrors {@code GeneratedSqlParam} in openapi.yaml (架构 §2.6.4).
 *
 * @param index position of the {@code ?}, from 1
 * @param type  type of the bound value, never {@code UNKNOWN}
 * @param value the bound value, always as text: JSON numbers lose the digits of large integers and decimals in the
 *              browser
 */
public record GeneratedSqlParam(int index, DataType type, String value) {

    /**
     * Most digits PG {@code numeric} holds before the decimal point; MySQL and MariaDB hold fewer. Only a backstop:
     * specs and dashboard filters already reject such numbers ({@code JsonNumbers.fitsJsonb}, #256), but
     * {@code 1e999999999} written out in full would exhaust the heap.
     */
    private static final int MAX_DECIMAL_SCALE = 131_072;

    public GeneratedSqlParam {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(value, "value");
        if (index < 1) {
            throw new IllegalArgumentException("index starts at 1");
        }
    }

    /**
     * @throws IllegalArgumentException for a type no {@code Param} can hold (a bug), or a decimal whose exponent is
     *                                  beyond what any supported database can store
     */
    public static GeneratedSqlParam of(int index, Object bound) {
        return switch (bound) {
            case String s -> new GeneratedSqlParam(index, DataType.STRING, s);
            case Long l -> new GeneratedSqlParam(index, DataType.INTEGER, l.toString());
            case BigDecimal d -> new GeneratedSqlParam(index, DataType.DECIMAL, plain(d));
            case Boolean b -> new GeneratedSqlParam(index, DataType.BOOLEAN, b.toString());
            case LocalDate d -> new GeneratedSqlParam(index, DataType.DATE, d.toString());
            // Not toString(): it leaves the seconds out when they are 0.
            case LocalDateTime t -> new GeneratedSqlParam(index, DataType.DATETIME,
                    DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(t));
            default -> throw new IllegalArgumentException("unsupported bind value type: " + bound.getClass().getName());
        };
    }

    private static String plain(BigDecimal value) {
        if (Math.abs((long) value.scale()) > MAX_DECIMAL_SCALE) {
            throw new IllegalArgumentException("decimal bind value out of range");
        }
        return value.toPlainString();
    }

    /** Leaves the value out: it must not reach logs or exception messages (PRD §2.9). */
    @Override
    public String toString() {
        return "GeneratedSqlParam[index=" + index + ", type=" + type + "]";
    }
}
