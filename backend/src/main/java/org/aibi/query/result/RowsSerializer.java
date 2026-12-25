package org.aibi.query.result;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoUnit;
import java.util.List;

import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ser.std.StdSerializer;

/**
 * The JSON form of result cells (PRD US-24, 数据模型 §4.3, openapi.yaml {@code CellValue}), written here rather
 * than left to the mapper's settings so it does not change with them:
 * <ul>
 *   <li>{@code Long}, {@code BigInteger} → JSON integer;</li>
 *   <li>{@code BigDecimal} → JSON number in plain notation with the scale as read: never {@code 1.234E-7}, trailing
 *       zeros kept (ADR-007 rule 4);</li>
 *   <li>{@code LocalDate} → {@code "YYYY-MM-DD"};</li>
 *   <li>{@code LocalDateTime} → {@code "YYYY-MM-DDTHH:mm:ss"}, seconds always written, fractions dropped, no
 *       offset;</li>
 *   <li>{@code String}, {@code Boolean} as they are, {@code null} → {@code null}.</li>
 * </ul>
 * Any other value is a bug in the result mapper and fails the response rather than guessing a form.
 */
public final class RowsSerializer extends StdSerializer<List<List<Object>>> {

    /** {@code YYYY-MM-DD}: ISO, which always writes four year digits for years 0 to 9999. */
    public static final DateTimeFormatter DATE = DateTimeFormatter.ISO_LOCAL_DATE;
    /** {@code YYYY-MM-DDTHH:mm:ss}: unlike {@code ISO_LOCAL_DATE_TIME}, seconds are always written. */
    public static final DateTimeFormatter DATE_TIME = new DateTimeFormatterBuilder()
            .append(DateTimeFormatter.ISO_LOCAL_DATE)
            .appendLiteral('T')
            .appendPattern("HH:mm:ss")
            .toFormatter();

    @SuppressWarnings({"unchecked", "rawtypes"})
    public RowsSerializer() {
        super((Class) List.class);
    }

    @Override
    public void serialize(List<List<Object>> rows, JsonGenerator gen, SerializationContext ctxt) {
        gen.writeStartArray();
        for (List<Object> row : rows) {
            gen.writeStartArray();
            for (Object cell : row) {
                writeCell(cell, gen);
            }
            gen.writeEndArray();
        }
        gen.writeEndArray();
    }

    /**
     * What a client has after parsing the JSON of a cell: two cells with equal results are the same value to it. JSON numbers
     * become doubles, so integers above 2^53 may not be told apart, and date-times have no fractions.
     */
    public static Object asParsed(Object cell) {
        return switch (cell) {
            case null -> null;
            case BigDecimal d -> Double.valueOf(d.toPlainString());
            case Number n -> Double.valueOf(n.toString());
            case LocalDateTime t -> t.truncatedTo(ChronoUnit.SECONDS);
            default -> cell;
        };
    }

    /** Writes one value as {@link RowsSerializer} describes; also for values outside of rows, such as a report's cells. */
    public static void writeCell(Object cell, JsonGenerator gen) {
        switch (cell) {
            case null -> gen.writeNull();
            case String s -> gen.writeString(s);
            case Long l -> gen.writeNumber(l);
            case BigInteger b -> gen.writeNumber(b);
            case BigDecimal d -> gen.writeNumber(d.toPlainString());
            case Boolean b -> gen.writeBoolean(b);
            case LocalDate d -> gen.writeString(DATE.format(d));
            case LocalDateTime t -> gen.writeString(DATE_TIME.format(t.truncatedTo(ChronoUnit.SECONDS)));
            default -> throw new IllegalStateException("unexpected cell type " + cell.getClass().getName());
        }
    }
}
