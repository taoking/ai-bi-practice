package org.aibi.report.formula;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.ToIntFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.aibi.report.formula.Expr.Fn;
import org.aibi.report.formula.Expr.Op;

/**
 * Reads a formula as it is stored, with {@code {cell ID}} for a reference (openapi {@code ReportFormulaContent}).
 * Recursive descent; every level of recursion counts as nesting, so its depth is limited. Shared cases with the frontend:
 * {@code report-samples/formulas.json}.
 *
 * <p>NUL characters are left to the caller, as they are refused for another reason.
 */
public final class FormulaParser {

    static final int MAX_LENGTH = 500;
    /**
     * What a reference counts for {@link #MAX_LENGTH}, whatever its ID and its place: inserting a row must not make a
     * formula too long (ADR-008 rule 10). {@code AX200}, the longest name, has as many.
     */
    static final int REFERENCE_LENGTH = 5;
    static final int MAX_DEPTH = 20;
    /** Of a number, without leading zeros; as many as the calculation keeps. */
    static final int MAX_DIGITS = 34;
    static final int MAX_PERIODS = 366;
    static final int MAX_DECIMALS = 8;

    private static final Pattern REFERENCE = Pattern.compile("\\{([A-Za-z0-9_-]{1,64})}");
    private static final Pattern NUMBER = Pattern.compile("[0-9]+(?:\\.[0-9]+)?");
    private static final Pattern NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_]*");
    private static final Pattern FUNCTION_NAME = Pattern.compile(
            "SUM|AVG|COUNT|MIN|MAX|PREV_PERIOD|PREV_ROW|RUNNING|IF|IFNULL|ISNULL|ROUND|ABS");

    private enum Kind { NUMBER, TEXT, REFERENCE, NAME, SYMBOL, END }

    /**
     * @param start index in the source
     * @param value the cell ID of a reference, the unescaped content of a text, otherwise as written
     */
    private record Token(Kind kind, int start, String value) {

        boolean is(String symbol) {
            return kind == Kind.SYMBOL && value.equals(symbol);
        }
    }

    /**
     * @param missingReferenceAt position of the first reference to a cell that does not exist, counted as in the messages;
     *                           {@code null} when there is none
     */
    public record Parsed(Expr expr, Integer missingReferenceAt) {
    }

    private final String source;
    private final Function<String, String> cellNames;
    /** Exclusive, without the white space after the formula. */
    private final int end;
    private Integer missingReferenceAt;
    private int next;
    private Token token;

    private FormulaParser(String source, Function<String, String> cellNames) {
        this.source = source;
        this.cellNames = cellNames;
        int start = 0;
        int last = source.length();
        while (start < last && isBlank(source.charAt(start))) {
            start++;
        }
        while (last > start && isBlank(source.charAt(last - 1))) {
            last--;
        }
        this.next = start;
        this.end = last;
    }

    /**
     * The only white space of a formula (openapi {@code ReportFormulaContent}), around it and in it. Not
     * {@link String#strip()}, which knows more of them, and others than a browser does.
     */
    private static boolean isBlank(char c) {
        return c == ' ' || c == '\t' || c == '\r' || c == '\n';
    }

    /** The formula without the white space around it, as it is stored. */
    public static String strip(String source) {
        FormulaParser parser = new FormulaParser(source, ignored -> null);
        return source.substring(parser.next, parser.end);
    }

    /**
     * @param cellNames cell ID → the name the user sees, like {@code C4}, or {@code null} without such a cell. Positions
     *                  are told as the user counts them: from 1, a reference as long as its name.
     * @throws FormulaSyntaxException also when it is too long or nested too deep
     */
    public static Parsed parse(String source, Function<String, String> cellNames) {
        Objects.requireNonNull(source, "source");
        FormulaParser parser = new FormulaParser(source, cellNames);
        Expr expr = parser.read();
        return new Parsed(expr, parser.missingReferenceAt);
    }

    private Expr read() {
        if (next >= end) {
            throw new FormulaSyntaxException("公式是空的，请填写公式");
        }
        int length = width(next, end, ignored -> REFERENCE_LENGTH);
        if (length > MAX_LENGTH) {
            throw new FormulaSyntaxException("公式最多 " + MAX_LENGTH + " 个字符（引用一个格子算 " + REFERENCE_LENGTH
                    + " 个），现在有 " + length + " 个，请拆成几个公式格");
        }
        advance();
        Expr expr = formula(0);
        if (token.kind() != Kind.END) {
            throw token.is(")") ? error(token, "右括号多了，或缺少左括号") : error(token, "前面缺少运算符，或有多余的内容");
        }
        return expr;
    }

    // ---- grammar -----------------------------------------------------------------------------------

    /** @param depth how many parentheses, functions and minus signs it is in */
    private Expr formula(int depth) {
        Expr left = additive(depth);
        Op op = comparison();
        if (op == null) {
            return left;
        }
        advance();
        Expr right = additive(depth);
        if (comparison() != null) {
            throw error(token, "比较不能连写，请加括号");
        }
        return new Expr.Binary(op, left, right);
    }

    private Op comparison() {
        for (Op op : Op.values()) {
            if (op.isComparison() && token.is(op.symbol())) {
                return op;
            }
        }
        return null;
    }

    private Expr additive(int depth) {
        Expr left = multiplicative(depth);
        while (token.is("+") || token.is("-")) {
            Op op = token.is("+") ? Op.ADD : Op.SUBTRACT;
            advance();
            left = new Expr.Binary(op, left, multiplicative(depth));
        }
        return left;
    }

    private Expr multiplicative(int depth) {
        Expr left = unary(depth);
        while (token.is("*") || token.is("/")) {
            Op op = token.is("*") ? Op.MULTIPLY : Op.DIVIDE;
            advance();
            left = new Expr.Binary(op, left, unary(depth));
        }
        return left;
    }

    private Expr unary(int depth) {
        if (!token.is("-")) {
            return primary(depth);
        }
        int inside = nested(depth);
        advance();
        return new Expr.Negate(unary(inside));
    }

    private Expr primary(int depth) {
        Token first = token;
        switch (first.kind()) {
            case NUMBER -> {
                advance();
                return new Expr.Num(new BigDecimal(first.value()));
            }
            case TEXT -> {
                advance();
                return new Expr.Text(first.value());
            }
            case REFERENCE -> {
                return new Expr.Ref(reference());
            }
            case NAME -> {
                return call(depth);
            }
            default -> {
                if (!first.is("(")) {
                    throw error(first, "这里应该是数字、文字、格子、函数或左括号");
                }
                int inside = nested(depth);
                advance();
                Expr expr = formula(inside);
                expect(")", "括号没有配对，缺少右括号");
                return expr;
            }
        }
    }

    private Expr call(int depth) {
        Token name = token;
        if (!FUNCTION_NAME.matcher(name.value()).matches()) {
            throw error(name, unknownName(name.value()));
        }
        int inside = nested(depth);
        advance();
        expect("(", "函数名后面要有左括号");
        Expr call = switch (name.value()) {
            case "PREV_PERIOD" -> prevPeriod();
            case "PREV_ROW" -> new Expr.PrevRow(reference("PREV_ROW 的第一个参数只能是格子"), direction());
            case "RUNNING" -> new Expr.Running(reference("RUNNING 的第一个参数只能是格子"), direction());
            case "IF" -> {
                String usage = "IF 要写三个参数：条件、是、否";
                Expr condition = formula(inside);
                expect(",", usage);
                Expr then = formula(inside);
                expect(",", usage);
                yield new Expr.If(condition, then, formula(inside));
            }
            case "IFNULL" -> {
                Expr value = formula(inside);
                expect(",", "IFNULL 要写两个参数：值、为空时的代替");
                yield new Expr.IfNull(value, formula(inside));
            }
            case "ISNULL" -> new Expr.IsNull(formula(inside));
            case "ROUND" -> {
                Expr value = formula(inside);
                expect(",", "ROUND 要写两个参数：数、小数位数");
                yield new Expr.Round(value, integer(0, MAX_DECIMALS, "小数位数"));
            }
            case "ABS" -> new Expr.Abs(formula(inside));
            default -> aggregate(Fn.valueOf(name.value()));
        };
        expect(")", token.is(",") ? "参数多了" : "参数写法不对，或缺少右括号");
        return call;
    }

    private static String unknownName(String name) {
        if (name.equals("PREV")) {
            return "没有 PREV，请在 PREV_PERIOD（上一期）和 PREV_ROW（上一行）里选一个";
        }
        if (name.equals("ALL")) {
            return "ALL 只能写在 SUM、AVG、COUNT、MIN、MAX 的第二个参数里";
        }
        return FUNCTION_NAME.matcher(name.toUpperCase(Locale.ROOT)).matches() ? "函数名要大写" : "没有这个函数";
    }

    private Expr aggregate(Fn fn) {
        String cellId = reference(fn + " 的参数只能是一个格子");
        if (!token.is(",")) {
            return new Expr.Aggregate(fn, cellId, false);
        }
        advance();
        if (token.kind() != Kind.NAME || !token.value().equals("ALL")) {
            throw error(token, fn + " 的第二个参数只能是 ALL");
        }
        advance();
        return new Expr.Aggregate(fn, cellId, true);
    }

    private Expr prevPeriod() {
        String cellId = reference("PREV_PERIOD 的第一个参数只能是格子");
        String directionId = null;
        int periods = 1;
        if (token.is(",")) {
            advance();
            boolean direction = token.kind() == Kind.REFERENCE;
            if (direction) {
                directionId = reference();
            }
            if (!direction || token.is(",")) {
                if (direction) {
                    advance();
                }
                periods = integer(1, MAX_PERIODS, "期数");
            }
        }
        return new Expr.PrevPeriod(cellId, directionId, periods);
    }

    /** An optional last parameter; {@code null} without. */
    private String direction() {
        if (!token.is(",")) {
            return null;
        }
        advance();
        return reference("方向只能是一个向下或向右展开的格子");
    }

    private String reference(String otherwise) {
        if (token.kind() != Kind.REFERENCE) {
            throw error(token, otherwise);
        }
        return reference();
    }

    private String reference() {
        String cellId = token.value();
        if (missingReferenceAt == null && cellNames.apply(cellId) == null) {
            missingReferenceAt = position(token.start());
        }
        advance();
        return cellId;
    }

    private int integer(int min, int max, String what) {
        boolean whole = token.kind() == Kind.NUMBER && token.value().indexOf('.') < 0;
        BigInteger value = whole ? new BigInteger(token.value()) : null;
        if (!whole || value.compareTo(BigInteger.valueOf(min)) < 0 || value.compareTo(BigInteger.valueOf(max)) > 0) {
            throw error(token, what + "必须是 " + min + "～" + max + " 的整数");
        }
        advance();
        return value.intValue();
    }

    private void expect(String symbol, String otherwise) {
        if (!token.is(symbol)) {
            throw error(token, otherwise);
        }
        advance();
    }

    private int nested(int depth) {
        if (depth == MAX_DEPTH) {
            throw error(token, "括号、函数和负号最多套 " + MAX_DEPTH + " 层，请拆成几个公式格");
        }
        return depth + 1;
    }

    // ---- tokens ------------------------------------------------------------------------------------

    private void advance() {
        while (next < end && isBlank(source.charAt(next))) {
            next++;
        }
        token = next >= end ? new Token(Kind.END, end, "") : read(next);
    }

    /** Moves {@link #next} behind it. */
    private Token read(int start) {
        char c = source.charAt(start);
        if (c == '"') {
            return text(start);
        }
        Matcher matcher;
        if ((matcher = at(REFERENCE, start)) != null) {
            next = matcher.end();
            return new Token(Kind.REFERENCE, start, matcher.group(1));
        }
        if ((matcher = at(NUMBER, start)) != null) {
            next = matcher.end();
            Token number = new Token(Kind.NUMBER, start, matcher.group());
            if (new BigDecimal(number.value()).precision() > MAX_DIGITS) {
                throw error(number, "数字最多 " + MAX_DIGITS + " 位");
            }
            return number;
        }
        if ((matcher = at(NAME, start)) != null) {
            next = matcher.end();
            return new Token(Kind.NAME, start, matcher.group());
        }
        String two = source.substring(start, Math.min(start + 2, end));
        String symbol = two.equals("<>") || two.equals("<=") || two.equals(">=") ? two : String.valueOf(c);
        if (symbol.length() == 1 && "+-*/=<>(),".indexOf(c) < 0) {
            throw error(new Token(Kind.SYMBOL, start, symbol), switch (c) {
                case '{' -> "格子的引用没有写对";
                case '.' -> "小数点前后都要有数字";
                case '\'' -> "文字要用双引号";
                default -> Character.isWhitespace(c) || Character.isSpaceChar(c) || c == '\uFEFF'
                        ? "不支持这种空白字符，请换成半角空格"
                        : "不认识这个符号";
            });
        }
        next = start + symbol.length();
        return new Token(Kind.SYMBOL, start, symbol);
    }

    private Token text(int start) {
        StringBuilder value = new StringBuilder();
        for (int i = start + 1; i < end; i++) {
            char c = source.charAt(i);
            if (c != '"') {
                value.append(c);
            } else if (i + 1 < end && source.charAt(i + 1) == '"') {
                value.append(c);
                i++;
            } else {
                next = i + 1;
                return new Token(Kind.TEXT, start, value.toString());
            }
        }
        throw error(new Token(Kind.TEXT, start, ""), "文字的双引号没有配对");
    }

    private Matcher at(Pattern pattern, int start) {
        Matcher matcher = pattern.matcher(source).region(start, end);
        return matcher.lookingAt() ? matcher : null;
    }

    // ---- positions ---------------------------------------------------------------------------------

    private FormulaSyntaxException error(Token at, String what) {
        return new FormulaSyntaxException(at.kind() == Kind.END
                ? "公式在第 " + (position(end) - 1) + " 个字符后面没有写完：" + what
                : "公式第 " + position(at.start()) + " 个字符有误：" + what);
    }

    /** From 1, in the formula as the user sees it. */
    private int position(int index) {
        return 1 + width(0, index, cellId -> {
            String name = cellNames.apply(cellId);
            return name == null ? cellId.length() + 2 : name.length();
        });
    }

    /** In code points, but for references. Inside a text {@code {c-a3}} is no reference. */
    private int width(int from, int to, ToIntFunction<String> ofReference) {
        int width = 0;
        boolean inText = false;
        Matcher matcher = REFERENCE.matcher(source);
        for (int i = from; i < to;) {
            char c = source.charAt(i);
            if (!inText && c == '{' && matcher.region(i, to).lookingAt()) {
                width += ofReference.applyAsInt(matcher.group(1));
                i = matcher.end();
                continue;
            }
            if (c == '"') {
                // An escaped one is two of them: out and in again.
                inText = !inText;
            }
            width++;
            i += Character.charCount(source.codePointAt(i));
        }
        return width;
    }
}
