package org.aibi.export;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * A number format split into its sections, e.g. {@code #,##0.00;(#,##0.00);"-";@} for positive numbers, negative ones,
 * zero and text. Finds out what POI formats wrongly, see {@link ShownText}.
 */
final class FormatCode {

    private static final String GENERAL = "General";
    private static final String DIGITS = "0#?";

    private static final Pattern COLOR_OR_LANGUAGE = Pattern.compile("\\[([a-z]+|color ?\\d+|\\$-.*)]",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ELAPSED_TIME = Pattern.compile("\\[(h+|m+|s+)]", Pattern.CASE_INSENSITIVE);
    private static final Pattern LANGUAGE = Pattern.compile("\\[\\$-.*]");
    private static final Pattern CONDITION = Pattern.compile("\\[[<>=].*");

    /** Every letter that means something in a section for numbers. POI knows an exponent only with a capital. */
    private static final Pattern KNOWN_LETTERS = Pattern.compile("(?i:General|AM/PM|A/P|[ymdhs])|E[+-](?=[0#?])");
    private static final Pattern LETTER = Pattern.compile("[A-Za-z]");
    /** Shown with a number by a section that has other letters, which are not quoted. */
    static final String UNKNOWN = "\uE001";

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

    private final List<List<Token>> sections;
    /** With Chinese or Japanese numerals, which are not supported. */
    private final boolean hasNumerals;

    private FormatCode(List<List<Token>> sections, boolean hasNumerals) {
        this.sections = sections;
        this.hasNumerals = hasNumerals;
    }

    static FormatCode parse(String code) {
        List<List<Token>> sections = new ArrayList<>();
        List<Token> section = new ArrayList<>();
        sections.add(section);
        boolean numerals = false;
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
                case '[' -> {
                    if (source.toLowerCase(Locale.ROOT).startsWith("[dbnum")) {
                        numerals = true;
                    } else {
                        section.add(new Token(Kind.BRACKET, source));
                    }
                }
                // fills the width of the column, which text does not have
                case '*' -> { }
                default -> section.add(new Token(Kind.CHARACTER, source));
            }
        }
        return new FormatCode(sections, numerals);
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

    private static boolean hasTextPlaceholder(List<Token> section) {
        return section.stream().anyMatch(token -> token.isOneOf("@"));
    }

    // ---- numbers ----------------------------------------------------------------------------------

    /** The sections for numbers, written so that POI shows them like Excel. */
    FormatCode forNumbers() {
        List<List<Token>> kept = new ArrayList<>(sections);
        // with fewer than four sections the last one is for text if it has a place for it
        if (kept.size() < 4 && hasTextPlaceholder(kept.getLast())) {
            kept.removeLast();
        }
        return new FormatCode(kept.stream().map(FormatCode::withEnglishWeekdays).map(FormatCode::withoutLanguage)
                .map(FormatCode::withUnknownMarked).toList(), hasNumerals);
    }

    /** Names are always English, and POI does not know all of these, e.g. {@code [$-x-sysdate]}. */
    private static List<Token> withoutLanguage(List<Token> section) {
        List<Token> others = section.stream().filter(token -> !token.matches(LANGUAGE)).toList();
        // a section with only a language is not an empty one, which shows nothing
        return others.isEmpty() && !section.isEmpty() ? List.of(new Token(Kind.CHARACTER, GENERAL)) : others;
    }

    /**
     * POI shows letters it does not know in place of the number, e.g. {@code e}, a year in Excel. Only this section
     * is marked, as others can be fine: {@code 0.0;-0.0;none}.
     */
    private static List<Token> withUnknownMarked(List<Token> section) {
        // the quote keeps letters apart that are not next to each other
        String unquoted = section.stream().map(token -> token.kind == Kind.CHARACTER ? token.source : "\"")
                .collect(Collectors.joining());
        if (!LETTER.matcher(KNOWN_LETTERS.matcher(unquoted).replaceAll("\"")).find()) {
            return section;
        }
        List<Token> marked = new ArrayList<>(section);
        marked.add(new Token(Kind.LITERAL, "\"" + UNKNOWN + "\""));
        return marked;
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

    boolean hasNumerals() {
        return hasNumerals;
    }

    boolean isGeneral() {
        return sections.isEmpty()
                || (sections.size() == 1 && (sections.getFirst().isEmpty() || isGeneral(sections.getFirst())));
    }

    /** Also with only a color or language. */
    private static boolean isGeneral(List<Token> section) {
        String code = section.stream().filter(token -> !token.matches(COLOR_OR_LANGUAGE) || token.matches(ELAPSED_TIME))
                .map(Token::source).collect(Collectors.joining());
        return code.equalsIgnoreCase(GENERAL) || (code.isEmpty() && !section.isEmpty());
    }

    /** Whether a section shows a date or time of day; POI's {@code DateUtil.isADateFormat} misses some. */
    boolean isDate() {
        return !hasElapsedTime() && sections.stream().anyMatch(FormatCode::isDate);
    }

    /** With letters for parts of a date, and no digits other than the fractions in {@code ss.000}. */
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

    /** Whether sections are for values of some size, e.g. {@code [>=10000]}, and not for their sign. */
    boolean hasCondition() {
        return sections.stream().flatMap(List::stream).anyMatch(token -> token.matches(CONDITION));
    }

    /** Hours, minutes or seconds that go on counting, e.g. {@code [h]:mm}. */
    boolean hasElapsedTime() {
        return sections.stream().flatMap(List::stream).anyMatch(token -> token.matches(ELAPSED_TIME));
    }

    /**
     * Whether POI's {@code CellFormat} is needed for a number. Its {@code DataFormatter} uses Java's formats, which only know
     * numbers with text before and after, and one way to show digits; {@code CellFormat} on the other hand rounds
     * exponents and simple fractions wrongly.
     */
    boolean needsCellFormat() {
        if (sections.size() > 1) {
            return sections.size() > 2 || sections.stream().noneMatch(FormatCode::hasExponent);
        }
        List<Token> section = sections.getFirst();
        return section.isEmpty() || hasElapsedTime() || hasCondition()
                || (hasDigits(section) && !hasExponent(section) && hasDigitsOutOfOrder(section));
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
            return digits.stream().anyMatch(token -> !token.isOneOf("#?/ 123456789"));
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

    @Override
    public String toString() {
        return sections.stream().map(section -> section.stream().map(Token::source).collect(Collectors.joining()))
                .collect(Collectors.joining(";"));
    }
}
