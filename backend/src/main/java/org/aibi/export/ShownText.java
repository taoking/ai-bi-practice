package org.aibi.export;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.FieldPosition;
import java.text.Format;
import java.text.ParsePosition;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import org.apache.poi.ss.format.CellFormat;
import org.apache.poi.ss.format.CellFormatPart;
import org.apache.poi.ss.format.CellNumberFormatter;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.ExcelGeneralNumberFormat;
import org.apache.poi.util.LocaleUtil;
import org.slf4j.LoggerFactory;

/**
 * Turns values into the text that Excel shows for them, the same on every server: English names, {@code .} and
 * {@code ,} in numbers, no time zone (contract {@code importReportTemplate}).
 */
final class ShownText {

    /** Of the short date, {@code numFmtId} 14 and 22, which Excel takes from the system. */
    static final String SHORT_DATE = "yyyy/m/d";
    static final String SHORT_DATE_TIME = "yyyy/m/d h:mm";

    /** They log every number they cannot format, with the format and a stack trace. */
    private static final List<Class<?>> NOISY =
            List.of(DataFormatter.class, CellFormat.class, CellFormatPart.class, CellNumberFormatter.class);

    /** From January 1, 1900, where serial numbers start, to January 1, 1904. */
    private static final int DAYS_TO_1904 = 1462;

    private static final String AM_PM = "AM/PM";
    /** Not known to {@code CellFormat}, so it gets the English one between marks. */
    private static final String CHINESE_AM_PM = "上午/下午";
    private static final String MARK = "\uE000";

    /** Exponents that are multiples of the number of places in front, e.g. {@code ##0.0E+0}. */
    private static final Pattern ENGINEERING = Pattern.compile("(#+0)(?:\\.(0+))?[eE]\\+(0+)");

    /** @param isFormatKnown {@code false} if the number is not shown the way the format says */
    record Shown(String text, boolean isFormatKnown) {
    }

    private final boolean date1904;
    private final Fallback fallback = new Fallback();
    private final DataFormatter formatter = new DataFormatter(Locale.US) {
        @Override
        protected Format createFormat(double value, int formatIndex, String format) {
            Format created = super.createFormat(value, formatIndex, format);
            return created == null ? fallback : created;
        }
    };

    ShownText(boolean date1904) {
        this.date1904 = date1904;
        this.formatter.setDefaultNumberFormat(fallback);
        // each time, as levels are reset when logging is configured; not left to the configuration, because the
        // formats are contents of the file
        for (Class<?> type : NOISY) {
            if (LoggerFactory.getLogger(type) instanceof Logger logger) {
                logger.setLevel(Level.OFF);
            }
        }
    }

    /** Used by POI for formats it does not understand. */
    @SuppressWarnings("serial")
    private static final class Fallback extends Format {
        private final ExcelGeneralNumberFormat general = new ExcelGeneralNumberFormat(Locale.US);
        private boolean used;

        @Override
        public StringBuffer format(Object value, StringBuffer text, FieldPosition position) {
            used = true;
            return general.format(value, text, position);
        }

        @Override
        public Object parseObject(String source, ParsePosition position) {
            throw new UnsupportedOperationException();
        }
    }

    /** @param code format of the cell, {@code null} if there is none with its number */
    String ofText(String text, String code) {
        return code == null ? text : FormatCode.parse(code).showText(text);
    }

    /** {@code TRUE}, {@code #N/A} and the like, which are shown as they are, or not at all with {@code ;;;}. */
    String ofBooleanOrError(String text, String code) {
        return code == null || FormatCode.parse(code).showsText(text) ? text : "";
    }

    /** @param code format of the cell, {@code null} if there is none with its number */
    Shown ofNumber(double value, String code) {
        if (code == null) {
            return new Shown(general(value), false);
        }
        // POI takes the calendar and time zone for dates from the server; some hours do not exist in a time zone
        LocaleUtil.setUserLocale(Locale.US);
        LocaleUtil.setUserTimeZone(LocaleUtil.TIMEZONE_UTC);
        try {
            FormatCode.Section section = FormatCode.parse(code).forNumber(value);
            String text = section == null ? null : format(value, section);
            if (text != null) {
                // of [<0]-0 the format has the sign itself
                text = section.hasConditions() && text.startsWith("--") ? text.substring(1) : text;
                return new Shown(text.strip(), !section.hasNumerals());
            }
        } catch (RuntimeException e) {
            // POI cannot use the format; its message quotes it
        } finally {
            LocaleUtil.resetUserLocale();
            LocaleUtil.resetUserTimeZone();
        }
        return new Shown(general(value), false);
    }

    private String general(double value) {
        return formatter.formatRawCellContents(value, 0, "General");
    }

    /** {@code null} if the value cannot be shown that way. */
    private String format(double value, FormatCode.Section section) {
        double shown = section.dropsSign() ? Math.abs(value) : value;
        if (section.isEmpty()) {
            return "";
        }
        if (section.isGeneral()) {
            return general(shown);
        }
        String code = section.code();
        if (section.isDate()) {
            shown = value + (date1904 ? DAYS_TO_1904 : 0);
        }
        // Excel fills the cell with #
        if ((section.isDate() && (value < 0 || !DateUtil.isValidExcelDate(shown)))
                || (section.hasElapsedTime() && !DateUtil.isValidExcelDate(Math.abs(shown)))) {
            return null;
        }
        // DataFormatter takes the calendar from the locale of the server
        if (section.isDate() || section.needsCellFormat()) {
            String text = cellFormat(shown, code.replace(CHINESE_AM_PM, MARK + AM_PM + MARK));
            return text.replace(MARK + "AM" + MARK, "上午").replace(MARK + "PM" + MARK, "下午");
        }
        Matcher engineering = ENGINEERING.matcher(code);
        if (engineering.matches()) {
            return engineering(shown, engineering.group(1).length(),
                    engineering.group(2) == null ? 0 : engineering.group(2).length(), engineering.group(3).length());
        }
        fallback.used = false;
        String text = formatter.formatRawCellContents(shown, -1, code);
        return fallback.used ? null : text;
    }

    private static String cellFormat(double value, String code) {
        CellFormat format = CellFormat.getInstance(Locale.US, code);
        // POI shares it between threads with a DecimalFormat in it, which is not promised to be safe for that
        synchronized (format) {
            return format.apply((Object) value).text;
        }
    }

    private static String engineering(double value, int places, int decimals, int exponentDigits) {
        BigDecimal number = new BigDecimal(Double.toString(value));
        int exponent = 0;
        if (number.signum() != 0) {
            exponent = Math.floorDiv(number.precision() - number.scale() - 1, places) * places;
            number = number.scaleByPowerOfTen(-exponent);
        }
        number = number.setScale(decimals, RoundingMode.HALF_UP);
        if (number.precision() - number.scale() > places) {
            exponent += places;
            number = number.scaleByPowerOfTen(-places).setScale(decimals, RoundingMode.HALF_UP);
        }
        String digits = Integer.toString(Math.abs(exponent));
        return number.toPlainString() + "E" + (exponent < 0 ? "-" : "+")
                + "0".repeat(Math.max(0, exponentDigits - digits.length())) + digits;
    }
}
