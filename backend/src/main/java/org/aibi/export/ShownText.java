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
    static final String CHINESE_AM_PM = "上午/下午";
    private static final String MARK = "\uF8FF";

    /**
     * Digits, which can have a text before and after; not with a comma at the end, which divides by 1000. Each comma
     * goes with the digit after it, as trying every way to split hundreds of them takes long.
     */
    private static final Pattern SIMPLE_NUMBER =
            Pattern.compile("[^0#?,.]*(?:,*[#?])*+(?:,*0)*+(\\.[0#?]*)?[^0#?,.]*");
    private static final Pattern SCIENTIFIC = Pattern.compile("(?<before>[^0#?,.%E]?)(?<integer>#*0*)(?<point>\\.?)"
            + "(?<decimals>0*)(?<optional>#*)(?<between>[^0#?,.%E]?)E(?<sign>[+-])(?<exponent>0+)(?<after>[^0#?,.%E]?)");
    private static final Pattern FRACTION =
            Pattern.compile("[^0-9#?/]?([0#?]+[^0-9#?/]+)?[0#?]+/[0-9#?]+[^0-9#?/]?");
    /** Shown rightly by {@code DataFormatter}, which leaves out what is around, even a minus sign. */
    private static final Pattern SIMPLE_FRACTION = Pattern.compile("[#? ]+/[#?1-9]*[#?]");

    private static final Pattern FRACTION_OF_SECOND = Pattern.compile("\\.(0+)");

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
                text = section.withFixedText(text);
                // of [<9]-0 the format has the sign itself
                boolean hasTwoSigns = value < 0 && !section.dropsSign() && section.hasConditions() && text.startsWith("--");
                text = hasTwoSigns ? text.substring(1) : text;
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

    /** Without the fixed text; {@code null} if the value cannot be shown that way. */
    private String format(double value, FormatCode.Section section) {
        double shown = section.dropsSign() ? Math.abs(value) : value;
        String code = section.code();
        return switch (section.type()) {
            case FIXED -> code.isEmpty() ? "" : signed(shown, code);
            case GENERAL -> signed(shown, code.replaceFirst("(?i)General", general(Math.abs(shown))));
            case NUMBER -> number(shown, code);
            case SCIENTIFIC -> scientific(shown, code);
            case FRACTION -> !FRACTION.matcher(code).matches() ? null
                    : SIMPLE_FRACTION.matcher(code).matches() ? dataFormat(shown, code) : cellFormat(shown, code);
            case DATE -> {
                double date = value + (date1904 ? DAYS_TO_1904 : 0);
                // Excel fills the cell with #
                yield value < 0 || !DateUtil.isValidExcelDate(date) ? null : date(date, code);
            }
            case ELAPSED_TIME -> DateUtil.isValidExcelDate(Math.abs(shown)) ? date(shown, code) : null;
        };
    }

    private static String signed(double value, String text) {
        return value < 0 ? "-" + text : text;
    }

    /** With {@code CellFormat}, as {@code DataFormatter} takes the calendar from the locale of the server. */
    private static String date(double value, String code) {
        Matcher fraction = FRACTION_OF_SECOND.matcher(code);
        double rounded = value;
        if (fraction.find()) {
            // POI shows 59.97 seconds as 59.0, not as 60.0
            double parts = 86400 * Math.pow(10, Math.min(3, fraction.group(1).length()));
            rounded = Math.rint(value * parts) / parts;
        }
        return cellFormat(rounded, code.replace(CHINESE_AM_PM, MARK + AM_PM + MARK))
                .replace(MARK + "AM" + MARK, "上午").replace(MARK + "PM" + MARK, "下午");
    }

    private String number(double value, String code) {
        // several points mean nothing, and what several % mean is not the same everywhere
        if (code.indexOf('.') != code.lastIndexOf('.') || code.indexOf('%') != code.lastIndexOf('%')) {
            return null;
        }
        // Java's formats only know numbers with text before and after, and one way to show digits; they do not show a
        // zero without a 0, and do not divide by 1000
        boolean isSimple = SIMPLE_NUMBER.matcher(code).matches() && code.contains("0");
        return isSimple ? dataFormat(value, code) : cellFormat(value, code);
    }

    private String dataFormat(double value, String code) {
        fallback.used = false;
        String text = formatter.formatRawCellContents(value, -1, code);
        return fallback.used ? null : text;
    }

    private static String cellFormat(double value, String code) {
        CellFormat format = CellFormat.getInstance(Locale.US, code);
        // POI shares it between threads with a DecimalFormat in it, which is not promised to be safe for that
        synchronized (format) {
            return format.apply((Object) value).text;
        }
    }

    /** Not with POI, which rounds in several ways. The exponent is a multiple of the number of places in front. */
    private static String scientific(double value, String code) {
        Matcher parts = SCIENTIFIC.matcher(code);
        if (!parts.matches() || parts.group("integer").isEmpty()
                || (parts.group("point").isEmpty() && !(parts.group("decimals") + parts.group("optional")).isEmpty())) {
            return null;
        }
        int places = parts.group("integer").length();
        int minDecimals = parts.group("decimals").length();
        int decimals = minDecimals + parts.group("optional").length();
        BigDecimal number = new BigDecimal(Double.toString(Math.abs(value)));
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
        String digits = number.toPlainString();
        int integerLength = decimals == 0 ? digits.length() : digits.indexOf('.');
        int end = digits.length();
        while (end > integerLength + 1 + minDecimals && digits.charAt(end - 1) == '0') {
            end--;
        }
        String sign = exponent < 0 ? "-" : parts.group("sign").replace("-", "");
        return signed(value, parts.group("before")
                + withZeros(digits.substring(0, integerLength), parts.group("integer").replace("#", "").length())
                + parts.group("point") + digits.substring(Math.min(integerLength + 1, end), end) + parts.group("between")
                + "E" + sign + withZeros(Integer.toString(Math.abs(exponent)), parts.group("exponent").length())
                + parts.group("after"));
    }

    private static String withZeros(String digits, int length) {
        return "0".repeat(Math.max(0, length - digits.length())) + digits;
    }
}
