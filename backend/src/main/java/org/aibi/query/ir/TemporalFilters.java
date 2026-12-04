package org.aibi.query.ir;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.time.temporal.Temporal;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

import org.aibi.query.result.DataType;

/**
 * Filters on {@code DATE} and {@code DATETIME} columns as the contract states them (openapi.yaml {@code Filter},
 * PRD US-24), turned into IR conditions with {@code LocalDate} / {@code LocalDateTime} values that are bound as
 * parameters. {@code SpecToIr} (Sprint 3) calls it for date filters; the value checks of R10 can use
 * {@link #parse}.
 *
 * <ul>
 *   <li>Values: a date {@code YYYY-MM-DD}, or on a {@code DATETIME} column also a date-time
 *       {@code YYYY-MM-DDTHH:mm:ss} in the datasource's time zone (no offset, no fractions). Years 0001 to 9999.
 *       The session time zone is the datasource's ({@code ReadOnlySession}), so a time-zone aware column compares
 *       in that zone without any conversion here (架构 §2.8.1).</li>
 *   <li>A {@code DATE} column, or a date-time value: compared literally, {@code BETWEEN} includes both ends.</li>
 *   <li>A date-only value on a {@code DATETIME} column means the whole day: {@code EQ d} → {@code [d, d+1)};
 *       {@code GT d} → {@code >= d+1}; {@code GTE d} → {@code >= d}; {@code LT d} → {@code < d};
 *       {@code LTE d} → {@code < d+1}; {@code BETWEEN [a, b]} → {@code >= a AND < b+1}, all at 00:00:00. There is
 *       no day after 9999-12-31, so there {@code < d+1} is {@code <= 9999-12-31 23:59:59.999999} and
 *       {@code >= d+1} is {@code >} that.</li>
 * </ul>
 */
public final class TemporalFilters {

    /** The operators the contract allows on {@code DATE} and {@code DATETIME} with values (FilterOperator). */
    public enum Operator {
        EQ, GT, GTE, LT, LTE, BETWEEN;

        /** Number of values the operator takes (R9). */
        public int valueCount() {
            return this == BETWEEN ? 2 : 1;
        }
    }

    private static final Pattern DATE_TEXT = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
    private static final Pattern DATE_TIME_TEXT = Pattern.compile("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}");
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("uuuu-MM-dd")
            .withResolverStyle(ResolverStyle.STRICT);
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss")
            .withResolverStyle(ResolverStyle.STRICT);

    /** The last day a value can name (years 0001 to 9999). */
    static final LocalDate LAST_DAY = LocalDate.of(9999, 12, 31);
    /**
     * Stands in for "the next day" after {@link #LAST_DAY}: year 10000 is not a valid MySQL {@code DATETIME} /
     * {@code TIMESTAMP} value, so the bound becomes {@code <= 9999-12-31 23:59:59.999999} (or {@code >} it). Both
     * databases store at most microseconds, so this is the same set of rows.
     */
    static final LocalDateTime LAST_MICROSECOND = LocalDateTime.of(9999, 12, 31, 23, 59, 59, 999_999_000);

    private TemporalFilters() {
    }

    /**
     * A filter value for a column of {@code type}: {@code LocalDate} for {@code YYYY-MM-DD}, and on
     * {@code DATETIME} {@code LocalDateTime} for {@code YYYY-MM-DDTHH:mm:ss}. Empty when the text is not a real
     * date or time in that form (such as {@code 2026-02-30}, {@code 24:00:00}, year 0000, fractions, an offset or
     * {@code Z}), or is a date-time for a {@code DATE} column.
     *
     * @throws IllegalArgumentException if {@code type} is not {@code DATE} or {@code DATETIME}
     */
    public static Optional<Temporal> parse(DataType type, String text) {
        Objects.requireNonNull(text, "text");
        if (!type.isTemporal()) {
            throw new IllegalArgumentException("not a date type: " + type);
        }
        try {
            if (DATE_TEXT.matcher(text).matches()) {
                return yearInRange(LocalDate.parse(text, DATE));
            }
            if (type == DataType.DATETIME && DATE_TIME_TEXT.matcher(text).matches()) {
                return yearInRange(LocalDateTime.parse(text, DATE_TIME));
            }
        } catch (DateTimeParseException e) {
            return Optional.empty();
        }
        return Optional.empty();
    }

    private static Optional<Temporal> yearInRange(LocalDate date) {
        return date.getYear() >= 1 ? Optional.of(date) : Optional.empty();
    }

    private static Optional<Temporal> yearInRange(LocalDateTime dateTime) {
        return dateTime.getYear() >= 1 ? Optional.of(dateTime) : Optional.empty();
    }

    /**
     * The condition for {@code column <operator> values} as the class describes.
     *
     * @param values texts as in the request; one value, two for {@code BETWEEN}
     * @throws IllegalArgumentException if the column is not {@code DATE} / {@code DATETIME}, the number of values
     *                                  does not fit the operator, a value does not {@link #parse}, or the two values
     *                                  of a {@code BETWEEN} are not both dates or both date-times. The spec
     *                                  validation (R9, R10) rejects these before
     */
    public static Condition condition(ColumnRef column, Operator operator, List<String> values) {
        Objects.requireNonNull(column, "column");
        Objects.requireNonNull(operator, "operator");
        if (!column.type().isTemporal()) {
            throw new IllegalArgumentException("not a date column: " + column.name() + " (" + column.type() + ")");
        }
        if (values.size() != operator.valueCount()) {
            throw new IllegalArgumentException(operator + " takes " + operator.valueCount() + " value(s), got "
                    + values.size());
        }
        Temporal first = value(column, values.get(0));
        if (operator == Operator.BETWEEN) {
            Temporal second = value(column, values.get(1));
            if (first.getClass() != second.getClass()) {
                // The values themselves stay out of the message: they are user input and may end up in the log.
                throw new IllegalArgumentException("BETWEEN on " + column.name()
                        + " needs two dates or two date-times, not one of each");
            }
            if (first instanceof LocalDate from && column.type() == DataType.DATETIME) {
                return new Condition.And(List.of(compare(column, Condition.Operator.GTE, from.atStartOfDay()),
                        beforeNextDay(column, (LocalDate) second)));
            }
            return new Condition.Between(column, first, second);
        }
        if (first instanceof LocalDate day && column.type() == DataType.DATETIME) {
            LocalDateTime start = day.atStartOfDay();
            return switch (operator) {
                case EQ -> new Condition.And(List.of(compare(column, Condition.Operator.GTE, start),
                        beforeNextDay(column, day)));
                case GT -> fromNextDay(column, day);
                case GTE -> compare(column, Condition.Operator.GTE, start);
                case LT -> compare(column, Condition.Operator.LT, start);
                case LTE -> beforeNextDay(column, day);
                case BETWEEN -> throw new AssertionError("handled above");
            };
        }
        return compare(column, switch (operator) {
            case EQ -> Condition.Operator.EQ;
            case GT -> Condition.Operator.GT;
            case GTE -> Condition.Operator.GTE;
            case LT -> Condition.Operator.LT;
            case LTE -> Condition.Operator.LTE;
            case BETWEEN -> throw new AssertionError("handled above");
        }, first);
    }

    private static Temporal value(ColumnRef column, String text) {
        Objects.requireNonNull(text, "filter values must not be null");
        return parse(column.type(), text).orElseThrow(() -> new IllegalArgumentException(
                "not a " + (column.type() == DataType.DATE ? "date (YYYY-MM-DD)" : "date or date-time")
                        + " value for " + column.name()));
    }

    /** {@code column < day+1 00:00:00}; for 9999-12-31 {@code column <= }{@link #LAST_MICROSECOND}. */
    private static Condition beforeNextDay(ColumnRef column, LocalDate day) {
        return day.equals(LAST_DAY) ? compare(column, Condition.Operator.LTE, LAST_MICROSECOND)
                : compare(column, Condition.Operator.LT, day.plusDays(1).atStartOfDay());
    }

    /** {@code column >= day+1 00:00:00}; for 9999-12-31 {@code column > }{@link #LAST_MICROSECOND}. */
    private static Condition fromNextDay(ColumnRef column, LocalDate day) {
        return day.equals(LAST_DAY) ? compare(column, Condition.Operator.GT, LAST_MICROSECOND)
                : compare(column, Condition.Operator.GTE, day.plusDays(1).atStartOfDay());
    }

    private static Condition compare(ColumnRef column, Condition.Operator operator, Object value) {
        return new Condition.Compare(column, operator, value);
    }
}
