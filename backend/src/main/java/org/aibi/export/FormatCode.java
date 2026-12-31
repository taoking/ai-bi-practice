package org.aibi.export;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * A number format split into its sections, e.g. {@code #,##0.00;(#,##0.00);"-";@} for positive numbers, negative ones,
 * zero and text. Finds out what POI formats wrongly, see {@link ShownText}.
 */
final class FormatCode {

    private static final String GENERAL = "General";
    private static final String DIGITS = "0#?";

    private static final Pattern COLOR_OR_LANGUAGE = Pattern.compile("\\[([a-z]+|color ?\\d+|dbnum\\d*|\\$-.*)]",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ELAPSED_TIME = Pattern.compile("\\[(h+|m+|s+)]", Pattern.CASE_INSENSITIVE);
    private static final Pattern LANGUAGE = Pattern.compile("\\[\\$-.*]");
    /** Chinese or Japanese numerals, which are not supported. */
    private static final Pattern NUMERALS = Pattern.compile("\\[dbnum.*", Pattern.CASE_INSENSITIVE);
    private static final Pattern CONDITION = Pattern.compile("\\[(<=|>=|<>|<|>|=) *([-+]?[0-9.]+(?:E[-+]?[0-9]+)?) *]",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ANY_CONDITION = Pattern.compile("\\[[<>=].*");

    /** Every letter that means something in a section for numbers. POI knows an exponent only with a capital. */
    private static final Pattern KNOWN_LETTERS = Pattern.compile("(?i:General|AM/PM|A/P|[ymdhs])|E[+-](?=[0#?])");
    private static final Pattern LETTER = Pattern.compile("[A-Za-z]");

    private enum Kind {
        /** Shown as it is, was quoted or escaped. */
        LITERAL,
        /** One character that is not quoted: a placeholder, or shown as it is. */
        CHARACTER,
        /** Color, condition, elapsed time, currency or language in brackets. */
        BRACKET,
        /** As wide as some character. */
        SPACE
    }

    /** @param source as written in the format */
    private record Token(Kind kind, String source) {

        boolean isOneOf(String characters) {
            return kind == Kind.CHARACTER && characters.contains(source);
        }

        boolean matches(Pattern bracket) {
            return kind == Kind.BRACKET && bracket.matcher(source).matches();
        }
    }

    /**
     * The one section that shows a number, written so that POI shows it like Excel.
     *
     * @param code         without its condition
     * @param isEmpty      whether it shows nothing
     * @param dropsSign    whether a negative number is shown without its sign, which the section has if needed
     * @param hasConditions whether any section has one, e.g. {@code [<0]}; then the sign can be in the section, too
     * @param hasNumerals  whether it asks for other numerals than these
     */
    record Section(String code, boolean isEmpty, boolean isGeneral, boolean isDate, boolean hasElapsedTime,
            boolean needsCellFormat, boolean dropsSign, boolean hasConditions, boolean hasNumerals) {
    }

    private static final List<Token> GENERAL_SECTION = List.of(new Token(Kind.CHARACTER, GENERAL));

    private final List<List<Token>> sections;

    private FormatCode(List<List<Token>> sections) {
        this.sections = sections;
    }

    static FormatCode parse(String code) {
        List<List<Token>> sections = new ArrayList<>();
        List<Token> section = new ArrayList<>();
        sections.add(section);
        int end;
        for (int i = 0; i < code.length(); i = end) {
            char c = code.charAt(i);
            end = Math.min(code.length(), i + switch (c) {
                case '\\', '!', '_', '*' -> 2;
                case '"' -> lengthTo('"', code, i);
                case '[' -> lengthTo(']', code, i);
                default -> 1;
            });
            String source = code.substring(i, end);
            switch (c) {
                case ';' -> {
                    section = new ArrayList<>();
                    sections.add(section);
                }
                case '"', '\\' -> section.add(new Token(Kind.LITERAL, source));
                // another way to escape, which POI only knows in part
                case '!' -> section.add(new Token(Kind.LITERAL, "\\" + source.substring(1)));
                case '_' -> section.add(new Token(Kind.SPACE, source));
                case '[' -> section.add(new Token(Kind.BRACKET, source));
                // fills the width of the column, which text does not have
                case '*' -> { }
                default -> section.add(new Token(Kind.CHARACTER, source));
            }
        }
        return new FormatCode(sections);
    }

    private static int lengthTo(char last, String code, int start) {
        int end = code.indexOf(last, start + 1);
        return end < 0 ? code.length() - start : end + 1 - start;
    }

    // ---- text -------------------------------------------------------------------------------------

    /** What is shown for a text; for {@code ;;;} that is nothing. */
    String showText(String text) {
        List<Token> section = sections.get(Math.min(sections.size(), 4) - 1);
        if ((sections.size() < 4 && !hasTextPlaceholder(section)) || isGeneral(section)) {
            return text;
        }
        StringBuilder shown = new StringBuilder();
        for (Token token : section) {
            switch (token.kind) {
                case LITERAL -> shown.append(token.source.startsWith("\"")
                        ? token.source.replace("\"", "") : token.source.substring(1));
                case CHARACTER -> shown.append(token.source.equals("@") ? text : token.source);
                case BRACKET, SPACE -> { }
            }
        }
        return shown.toString();
    }

    /** Whether the section for text shows something, as opposed to {@code ;;;}. */
    boolean showsText(String text) {
        return !showText(text).isEmpty();
    }

    private static boolean hasTextPlaceholder(List<Token> section) {
        return section.stream().anyMatch(token -> token.isOneOf("@"));
    }

    // ---- numbers ----------------------------------------------------------------------------------

    /**
     * Chosen by the number as it is stored; {@code null} if no section is for it, where Excel shows {@code #}, or if
     * the section cannot be followed.
     */
    Section forNumber(double value) {
        List<List<Token>> all = new ArrayList<>(sections);
        // with fewer than four sections the last one is for text if it has a place for it
        if (all.size() < 4 && hasTextPlaceholder(all.getLast())) {
            all.removeLast();
        }
        if (all.isEmpty() || (all.size() == 1 && all.getFirst().isEmpty())) {
            return read(GENERAL_SECTION, false, false);
        }
        boolean conditions = all.stream().anyMatch(FormatCode::hasCondition);
        List<Token> first = all.getFirst();
        if (all.size() == 1) {
            return read(isFor(first, value, true) ? first : GENERAL_SECTION, false, conditions);
        }
        List<Token> second = all.get(1);
        boolean hasThird = all.size() > 2;
        if (isFor(first, value, hasThird ? value > 0 : value >= 0)) {
            return read(first, false, conditions);
        }
        if (isFor(second, value, !hasThird || value < 0)) {
            // it is for all negative numbers, and only for them
            return read(second, value < 0 && !hasCondition(second) && (hasThird || !hasCondition(first)), conditions);
        }
        return hasThird ? read(all.get(2), false, conditions) : null;
    }

    /** @param otherwise for a section without a condition */
    private static boolean isFor(List<Token> section, double value, boolean otherwise) {
        for (Token token : section) {
            if (token.matches(ANY_CONDITION)) {
                Matcher condition = CONDITION.matcher(token.source);
                if (!condition.matches()) {
                    throw new IllegalArgumentException("condition");
                }
                double limit = Double.parseDouble(condition.group(2));
                return switch (condition.group(1)) {
                    case "<" -> value < limit;
                    case "<=" -> value <= limit;
                    case ">" -> value > limit;
                    case ">=" -> value >= limit;
                    case "=" -> value == limit;
                    default -> value != limit;
                };
            }
        }
        return otherwise;
    }

    private static boolean hasCondition(List<Token> section) {
        return section.stream().anyMatch(token -> token.matches(ANY_CONDITION));
    }

    private static Section read(List<Token> source, boolean dropsSign, boolean hasConditions) {
        // names are always English, and POI does not know all languages, e.g. [$-x-sysdate]
        List<Token> section = withEnglishWeekdays(source.stream().filter(token -> !token.matches(LANGUAGE)
                && !token.matches(NUMERALS) && !token.matches(ANY_CONDITION)).toList());
        if (section.isEmpty() && !source.isEmpty()) {
            section = GENERAL_SECTION;
        }
        if (hasUnknownLetters(section)) {
            return null;
        }
        boolean elapsed = section.stream().anyMatch(token -> token.matches(ELAPSED_TIME));
        return new Section(section.stream().map(Token::source).collect(Collectors.joining()), section.isEmpty(),
                isGeneral(section), !elapsed && isDate(section), elapsed, elapsed || needsCellFormat(section), dropsSign,
                hasConditions, source.stream().anyMatch(token -> token.matches(NUMERALS)));
    }

    /** POI shows letters it does not know in place of the number, e.g. {@code e}, a year in Excel. */
    private static boolean hasUnknownLetters(List<Token> section) {
        // the quote keeps letters apart that are not next to each other
        String unquoted = section.stream().map(token -> token.kind == Kind.CHARACTER ? token.source : "\"")
                .collect(Collectors.joining());
        return LETTER.matcher(KNOWN_LETTERS.matcher(unquoted).replaceAll("\"")).find();
    }

    /** {@code aaa} and {@code aaaa} are the days of the week in Chinese; names are always English (contract). */
    private static List<Token> withEnglishWeekdays(List<Token> section) {
        List<Token> changed = new ArrayList<>(section);
        int end;
        for (int start = 0; start < section.size(); start = Math.max(end, start + 1)) {
            end = start;
            while (end < section.size() && section.get(end).isOneOf("aA")) {
                end++;
            }
            if (end - start >= 3) {
                changed.subList(start, end).replaceAll(token -> new Token(Kind.CHARACTER, "d"));
            }
        }
        return changed;
    }

    /** Also with only a color or language. */
    private static boolean isGeneral(List<Token> section) {
        String code = section.stream().filter(token -> !token.matches(COLOR_OR_LANGUAGE) || token.matches(ELAPSED_TIME))
                .map(Token::source).collect(Collectors.joining());
        return code.equalsIgnoreCase(GENERAL) || (code.isEmpty() && !section.isEmpty());
    }

    /** POI's {@code DateUtil.isADateFormat} misses some. With letters for parts of a date, and no digits other than the fractions in {@code ss.000}. */
    private static boolean isDate(List<Token> section) {
        if (section.stream().noneMatch(token -> token.isOneOf("yYmMdDhHsS"))) {
            return false;
        }
        String before = "";
        for (Token token : section) {
            if (token.isOneOf("#?") || (token.isOneOf("0") && !before.equals("s."))) {
                return false;
            }
            if (token.isOneOf("sS")) {
                before = "s";
            } else if (token.isOneOf(".") && before.equals("s")) {
                before = "s.";
            } else if (!token.isOneOf("0")) {
                before = "";
            }
        }
        return true;
    }

    /**
     * Whether POI's {@code CellFormat} is needed for a number. Its {@code DataFormatter} uses Java's formats, which only know
     * numbers with text before and after, and one way to show digits; {@code CellFormat} on the other hand rounds
     * exponents and simple fractions wrongly.
     */
    private static boolean needsCellFormat(List<Token> section) {
        return hasDigits(section) && !hasExponent(section) && hasDigitsOutOfOrder(section);
    }

    private static boolean hasDigits(List<Token> section) {
        return section.stream().anyMatch(token -> token.isOneOf(DIGITS));
    }

    private static boolean hasExponent(List<Token> section) {
        for (int i = 0; i + 1 < section.size(); i++) {
            if (section.get(i).isOneOf("eE") && section.get(i + 1).isOneOf("+-")) {
                return true;
            }
        }
        return false;
    }

    /** Text between the digits, or places for digits other than some {@code #} and then some {@code 0}. */
    private static boolean hasDigitsOutOfOrder(List<Token> section) {
        int first = 0;
        while (!section.get(first).isOneOf(DIGITS)) {
            first++;
        }
        int last = section.size() - 1;
        while (!section.get(last).isOneOf(DIGITS)) {
            last--;
        }
        List<Token> digits = section.subList(first, last + 1);
        if (digits.stream().anyMatch(token -> token.isOneOf("/"))) {
            // DataFormatter leaves out what is around a fraction, even a minus sign
            return section.stream().filter(token -> !token.matches(COLOR_OR_LANGUAGE) && token.kind != Kind.SPACE)
                    .anyMatch(token -> !token.isOneOf("#?/ 0123456789")) || digits.stream().anyMatch(token -> !token.isOneOf("#?/ 123456789"));
        }
        boolean zero = false;
        boolean fraction = false;
        for (Token token : digits) {
            if (!token.isOneOf(DIGITS + ",.")) {
                return true;
            }
            fraction |= token.isOneOf(".");
            if (zero && !fraction && token.isOneOf("#?")) {
                return true;
            }
            zero |= token.isOneOf("0");
        }
        // a zero is not shown at all without a 0; a comma at the end divides by 1000
        return !zero || (last + 1 < section.size() && section.get(last + 1).isOneOf(","));
    }
}
