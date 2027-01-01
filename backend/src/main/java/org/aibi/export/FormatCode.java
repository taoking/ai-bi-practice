package org.aibi.export;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * A number format split into its sections, e.g. {@code #,##0.00;(#,##0.00);"-";@} for positive numbers, negative ones,
 * zero and text. Tells what is for the number from what is shown as it is, see {@link Section}.
 */
final class FormatCode {

    private static final String GENERAL = "General";
    private static final List<String> AM_PM = List.of("AM/PM", "A/P", ShownText.CHINESE_AM_PM);
    /** With a meaning as a whole. */
    private static final List<String> WORDS = List.of(GENERAL, AM_PM.get(0), AM_PM.get(1), AM_PM.get(2));

    private static final String DIGITS = "0#?";
    private static final String DATE_LETTERS = "yYmMdDhHsS";

    private static final Pattern COLOR = Pattern.compile("\\[([a-z]+|color ?\\d+)]", Pattern.CASE_INSENSITIVE);
    private static final Pattern ELAPSED_TIME = Pattern.compile("\\[(h+|m+|s+)]", Pattern.CASE_INSENSITIVE);
    /** A currency, a language or both, e.g. {@code [$€-407]}. */
    private static final Pattern CURRENCY = Pattern.compile("\\[\\$([^]-]*)(-.*)?]");
    /** Chinese or Japanese numerals, which are not supported. */
    private static final Pattern NUMERALS = Pattern.compile("\\[dbnum.*", Pattern.CASE_INSENSITIVE);
    private static final Pattern CONDITION = Pattern.compile("\\[(<=|>=|<>|<|>|=) *([-+]?[0-9.]+(?:E[-+]?[0-9]+)?) *]",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ANY_CONDITION = Pattern.compile("\\[[<>=].*");

    private static final Pattern LETTER = Pattern.compile("[A-Za-z]");
    private static final Pattern FRACTION = Pattern.compile("[0#?]/[0-9#?]");
    // the next two are for lookingAt() and start at the first digit: with find() they would start again at each digit,
    // which takes most of the time for a format with hundreds of them
    /** Not clear whether it divides by 1000. */
    private static final Pattern COMMA_AFTER_TEXT = Pattern.compile("[^0#?]*+[0#?].*[^0#?,],", Pattern.DOTALL);
    private static final Pattern DIGITS_AROUND_SLASH = Pattern.compile("[^0#?]*+[0#?][^/]*+/[^0#?]*+[0#?]");

    private enum Kind {
        /** Shown as it is, was quoted or escaped. */
        FIXED,
        /** One character that is not quoted, or a word: has a meaning, or is shown as it is. */
        CHARACTER,
        /** Color, condition, elapsed time, language or numerals in brackets. */
        BRACKET,
        /** As wide as some character. */
        SPACE
    }

    /** @param source as written in the format, but without quotes */
    private record Token(Kind kind, String source) {

        boolean isOneOf(String characters) {
            return kind == Kind.CHARACTER && source.length() == 1 && characters.contains(source);
        }

        boolean isSpace() {
            return kind == Kind.SPACE || isOneOf(" ");
        }

        boolean isWord(String word) {
            return kind == Kind.CHARACTER && source.equalsIgnoreCase(word);
        }

        boolean isAmPm() {
            return AM_PM.stream().anyMatch(this::isWord);
        }

        boolean isPartOfDate() {
            return isOneOf(DATE_LETTERS) || isAmPm();
        }

        /** Only with a capital; with {@code e} it is reported. */
        boolean isExponent() {
            return kind == Kind.CHARACTER && (source.equals("E+") || source.equals("E-"));
        }

        boolean matches(Pattern bracket) {
            return kind == Kind.BRACKET && bracket.matcher(source).matches();
        }
    }

    enum Type {
        /** The same for every number, maybe nothing. */
        FIXED,
        GENERAL, NUMBER, SCIENTIFIC, FRACTION, DATE, ELAPSED_TIME
    }

    /**
     * The one section that shows a number. The text in it is taken out, with a mark left in its place: to POI and Java
     * characters like {@code ‰ * _ ? '} mean something even where they are quoted.
     *
     * @param code          only what is for the number, and the marks
     * @param fixed         text for each mark, the first one is {@link #MARKS}
     * @param dropsSign     whether a negative number is shown without its sign, which the section has if needed
     * @param hasConditions whether any section has one, e.g. {@code [<0]}; then the sign can be in the section, too
     * @param hasNumerals   whether it asks for other numerals than these
     */
    record Section(Type type, String code, List<String> fixed, boolean dropsSign, boolean hasConditions,
            boolean hasNumerals) {

        /** @param shown for the code */
        String withFixedText(String shown) {
            StringBuilder text = new StringBuilder();
            for (int i = 0; i < shown.length(); i++) {
                int mark = shown.charAt(i) - MARKS;
                if (mark >= 0 && mark < fixed.size()) {
                    text.append(fixed.get(mark));
                } else {
                    text.append(shown.charAt(i));
                }
            }
            return text.toString();
        }
    }

    /** The first of them. For private use, so nobody gives them a meaning; more than a format has characters. */
    static final char MARKS = '\uE000';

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
            int wordLength = lengthOfWord(code, i);
            end = Math.min(code.length(), i + switch (c) {
                case '\\', '_', '*' -> 2;
                // another way to escape; not in the documentation, where it is shown as it is
                case '!' -> code.startsWith(";", i + 1) ? 1 : 2;
                case '"' -> lengthTo('"', code, i);
                case '[' -> lengthTo(']', code, i);
                default -> wordLength;
            });
            String source = code.substring(i, end);
            switch (c) {
                case ';' -> {
                    section = new ArrayList<>();
                    sections.add(section);
                }
                case '"' -> section.add(new Token(Kind.FIXED, source.replace("\"", "")));
                case '\\', '!' -> section.add(new Token(Kind.FIXED, source.length() > 1 ? source.substring(1) : source));
                case '_' -> section.add(new Token(Kind.SPACE, source));
                case '[' -> {
                    Matcher currency = CURRENCY.matcher(source);
                    section.add(currency.matches() && !currency.group(1).isEmpty()
                            ? new Token(Kind.FIXED, currency.group(1)) : new Token(Kind.BRACKET, source));
                }
                // fills the width of the column, which text does not have
                case '*' -> { }
                default -> section.add(new Token(Kind.CHARACTER, source));
            }
        }
        return new FormatCode(sections);
    }

    /** 1 if there is none. */
    private static int lengthOfWord(String code, int start) {
        for (String word : WORDS) {
            if (code.regionMatches(true, start, word, 0, word.length())) {
                return word.length();
            }
        }
        boolean isExponent = (code.startsWith("E+", start) || code.startsWith("E-", start))
                && start + 2 < code.length() && DIGITS.indexOf(code.charAt(start + 2)) >= 0;
        return isExponent ? 2 : 1;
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
                case FIXED -> shown.append(token.source);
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

    /** Also with only a color or language. */
    private static boolean isGeneral(List<Token> section) {
        String code = section.stream().filter(token -> !isWithoutEffect(token)).map(Token::source)
                .collect(Collectors.joining());
        return code.equalsIgnoreCase(GENERAL) || (code.isEmpty() && !section.isEmpty());
    }

    /** A color or language: names are always English, and there is only one kind of numerals. */
    private static boolean isWithoutEffect(Token token) {
        return !token.matches(ELAPSED_TIME)
                && (token.matches(COLOR) || token.matches(CURRENCY) || token.matches(NUMERALS));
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
        boolean dropsSign = value < 0 && isFirstOnlyForNegative(all);
        if (all.size() == 1) {
            return isFor(first, value, true) ? read(first, dropsSign, conditions) : read(GENERAL_SECTION, false, false);
        }
        List<Token> second = all.get(1);
        boolean hasThird = all.size() > 2;
        if (isFor(first, value, hasThird ? value > 0 : value >= 0)) {
            return read(first, dropsSign, conditions);
        }
        if (isFor(second, value, !hasThird || value < 0)) {
            dropsSign = value < 0 && (hasCondition(second)
                    ? hasCondition(first) && comparesToZero(second, "<", "<=")
                    : hasThird || !hasCondition(first) || comparesToZero(first, ">", ">="));
            return read(second, dropsSign, conditions);
        }
        return hasThird ? read(all.get(2), false, conditions) : null;
    }

    /**
     * Whether the first section shows negative numbers without a sign, out of {@code all} for numbers. As in
     * LibreOffice only if the next section is for all others; e.g. in {@code [<0]0.0;[<50]0.0;0.0}, which only differ
     * in color, the sign would be missed.
     */
    private boolean isFirstOnlyForNegative(List<List<Token>> all) {
        List<Token> first = all.getFirst();
        if (!comparesToZero(first, "<", "<=")) {
            return false;
        }
        if (all.size() == 1) {
            return sections.size() == 1;
        }
        List<Token> second = all.get(1);
        return hasCondition(second)
                ? comparesToZero(second, ">") || (comparesToZero(first, "<") && comparesToZero(second, ">=", "="))
                : all.size() == 2;
    }

    /** @param otherwise for a section without a condition */
    private static boolean isFor(List<Token> section, double value, boolean otherwise) {
        Matcher condition = condition(section);
        if (condition == null) {
            return otherwise;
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

    private static boolean comparesToZero(List<Token> section, String... operators) {
        Matcher condition = condition(section);
        return condition != null && List.of(operators).contains(condition.group(1))
                && Double.parseDouble(condition.group(2)) == 0;
    }

    private static boolean hasCondition(List<Token> section) {
        return condition(section) != null;
    }

    private static Matcher condition(List<Token> section) {
        for (Token token : section) {
            if (token.matches(ANY_CONDITION)) {
                Matcher condition = CONDITION.matcher(token.source);
                if (!condition.matches()) {
                    throw new IllegalArgumentException("condition");
                }
                return condition;
            }
        }
        return null;
    }

    // ---- one section ------------------------------------------------------------------------------

    /** {@code null} if there is something in it that is not known. */
    private static Section read(List<Token> source, boolean dropsSign, boolean hasConditions) {
        List<Token> section = withoutBrackets(source);
        Type type = section == null ? null : typeOf(section);
        if (type == null) {
            return null;
        }
        boolean isDate = type == Type.DATE || type == Type.ELAPSED_TIME;
        StringBuilder code = new StringBuilder();
        List<String> fixed = new ArrayList<>();
        boolean isAfterFixed = false;
        for (int i = 0; i < section.size(); i++) {
            Token token = section.get(i);
            boolean isFixed = !isForNumber(section, i, type);
            if (!isFixed) {
                // capitals mean the same; POI does not know them everywhere, e.g. [H]:MM
                code.append(isDate && !token.isAmPm() ? token.source.toLowerCase(Locale.ROOT) : token.source);
            } else if (token.kind == Kind.CHARACTER && LETTER.matcher(token.source).find()) {
                // e.g. e, which can be a year
                return null;
            } else if (isAfterFixed) {
                fixed.add(fixed.removeLast() + token.source);
            } else {
                code.append((char) (MARKS + fixed.size()));
                fixed.add(token.source);
            }
            isAfterFixed = isFixed;
        }
        return new Section(type, code.toString(), fixed, dropsSign, hasConditions,
                source.stream().anyMatch(token -> token.matches(NUMERALS)));
    }

    /** Only with those for elapsed time, and without spaces at both ends; {@code null} if there is an unknown one. */
    private static List<Token> withoutBrackets(List<Token> source) {
        List<Token> section = new ArrayList<>();
        for (Token token : source) {
            if (token.kind == Kind.BRACKET && !token.matches(ELAPSED_TIME)) {
                if (!isWithoutEffect(token) && !token.matches(ANY_CONDITION)) {
                    return null;
                }
            } else if (!section.isEmpty() || !token.isSpace()) {
                section.add(token);
            }
        }
        while (!section.isEmpty() && section.getLast().isSpace()) {
            section.removeLast();
        }
        section.replaceAll(token -> token.kind == Kind.SPACE ? new Token(Kind.FIXED, " ") : token);
        boolean isOnlyBrackets = !source.isEmpty() && source.stream().allMatch(token -> token.kind == Kind.BRACKET);
        return section.isEmpty() && isOnlyBrackets ? GENERAL_SECTION : withEnglishWeekdays(section);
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

    /** {@code null} for what does not go together, e.g. a year and digits. */
    private static Type typeOf(List<Token> section) {
        boolean elapsed = section.stream().anyMatch(token -> token.kind == Kind.BRACKET);
        boolean date = elapsed || section.stream().anyMatch(Token::isPartOfDate);
        boolean digits = false;
        for (int i = 0; i < section.size(); i++) {
            digits |= section.get(i).isOneOf(DIGITS) && !(date && isFractionOfSecond(section, i));
        }
        long generals = section.stream().filter(token -> token.isWord(GENERAL)).count();
        boolean percent = section.stream().anyMatch(token -> token.isOneOf("%"));
        if (hasTextPlaceholder(section) || (date ? 1 : 0) + (digits ? 1 : 0) + generals > 1 || (percent && !digits)) {
            return null;
        }
        if (date) {
            // POI shows it as it is written if it is alone or after an elapsed time, and only the first one
            long amPm = section.stream().filter(Token::isAmPm).count();
            if (amPm > 1 || (amPm == 1 && (elapsed || section.stream().noneMatch(token -> token.isOneOf(DATE_LETTERS))))) {
                return null;
            }
            return elapsed ? Type.ELAPSED_TIME : Type.DATE;
        }
        if (!digits) {
            return generals > 0 ? Type.GENERAL : Type.FIXED;
        }
        if (section.stream().anyMatch(Token::isExponent)) {
            return Type.SCIENTIFIC;
        }
        // whatever is not quoted
        String code = section.stream().map(token -> token.kind == Kind.CHARACTER ? token.source : "\"")
                .collect(Collectors.joining());
        if (FRACTION.matcher(code).find()) {
            return percent ? null : Type.FRACTION;
        }
        return DIGITS_AROUND_SLASH.matcher(code).lookingAt() || COMMA_AFTER_TEXT.matcher(code).lookingAt()
                ? null : Type.NUMBER;
    }

    /** As opposed to text. */
    private static boolean isForNumber(List<Token> section, int index, Type type) {
        Token token = section.get(index);
        return switch (type) {
            case FIXED -> false;
            case GENERAL -> token.isWord(GENERAL);
            case NUMBER, SCIENTIFIC -> token.isOneOf(DIGITS + "%") || token.isExponent()
                    || (token.isOneOf(".") && hasDigit(section.subList(index, section.size())))
                    || (token.isOneOf(",") && isAfter(section, index, ",", DIGITS));
            // other digits are for the denominator; ShownText does not take them elsewhere, as in 1 ?/?
            case FRACTION -> token.isOneOf(DIGITS + "123456789") || isFractionBar(section, index)
                    // between the integer and the fraction
                    || (token.source.equals(" ") && hasDigit(section.subList(0, index))
                            && IntStream.range(index, section.size()).anyMatch(i -> isFractionBar(section, i)));
            case DATE, ELAPSED_TIME -> token.isPartOfDate() || token.kind == Kind.BRACKET
                    || isFractionOfSecond(section, index);
        };
    }

    private static boolean isFractionBar(List<Token> section, int index) {
        return section.get(index).isOneOf("/") && index > 0 && section.get(index - 1).isOneOf(DIGITS)
                && index + 1 < section.size() && section.get(index + 1).isOneOf("0123456789#?");
    }

    private static boolean hasDigit(List<Token> section) {
        return section.stream().anyMatch(token -> token.isOneOf(DIGITS));
    }

    /** {@code .000} in {@code ss.000}. */
    private static boolean isFractionOfSecond(List<Token> section, int index) {
        int point = index;
        while (point > 0 && section.get(point).isOneOf("0")) {
            point--;
        }
        return point > 0 && point + 1 < section.size() && section.get(point).isOneOf(".")
                && section.get(point + 1).isOneOf("0")
                && (section.get(point - 1).isOneOf("sS") || section.get(point - 1).source.matches("(?i)\\[s+]"));
    }

    /** Whether one of {@code first} comes before, with only {@code between} in between. */
    private static boolean isAfter(List<Token> section, int index, String between, String first) {
        int before = index - 1;
        while (before >= 0 && section.get(before).isOneOf(between)) {
            before--;
        }
        return before >= 0 && section.get(before).isOneOf(first);
    }
}
