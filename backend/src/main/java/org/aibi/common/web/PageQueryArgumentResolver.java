package org.aibi.common.web;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.ValidationFailedException;
import org.springframework.core.MethodParameter;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

/**
 * Resolves a {@link PageQuery} controller parameter from {@code page}, {@code size}, {@code sort} and
 * {@code q} (PRD §2.6, openapi.yaml {@code components.parameters}). All problems are collected into one
 * 400 {@code VALIDATION_FAILED} with a field error per parameter.
 *
 * <p>Absent or empty parameters take their defaults. A missing {@link SortWhitelist}, or one that is not an
 * enum, is a programming error and fails with {@link IllegalStateException}.
 */
public class PageQueryArgumentResolver implements HandlerMethodArgumentResolver {

    private static final Pattern SORT = Pattern.compile("^([A-Za-z]+),(asc|desc)$");

    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return PageQuery.class.equals(parameter.getParameterType());
    }

    @Override
    public PageQuery resolveArgument(MethodParameter parameter, ModelAndViewContainer mavContainer,
            NativeWebRequest request, WebDataBinderFactory binderFactory) {
        SortWhitelist whitelist = verify(parameter);
        return parse(whitelist, request.getParameter("page"), request.getParameter("size"),
                request.getParameter("sort"), request.getParameter("q"));
    }

    /**
     * Checks a {@link PageQuery} parameter's declaration: it needs a {@link SortWhitelist} naming a non-empty
     * enum, the whitelist's {@code defaultSort} must be one of its fields and {@code defaultSize} a valid size.
     * Run for every controller method at startup ({@link SortWhitelistVerifier}), so a typo fails the start instead
     * of the first request.
     *
     * @throws IllegalStateException describing the programming error
     */
    static SortWhitelist verify(MethodParameter parameter) {
        SortWhitelist whitelist = parameter.getParameterAnnotation(SortWhitelist.class);
        if (whitelist == null) {
            throw new IllegalStateException("PageQuery parameter of " + parameter.getMethod()
                    + " needs @SortWhitelist");
        }
        if (toSort(fields(whitelist), whitelist.defaultSort()) == null) {
            throw new IllegalStateException("defaultSort " + whitelist.defaultSort() + " of " + parameter.getMethod()
                    + " is not in " + whitelist.value().getName());
        }
        if (whitelist.defaultSize() < 1 || whitelist.defaultSize() > PageQuery.MAX_SIZE) {
            throw new IllegalStateException("defaultSize " + whitelist.defaultSize() + " of " + parameter.getMethod()
                    + " must be 1-" + PageQuery.MAX_SIZE);
        }
        return whitelist;
    }

    static PageQuery parse(SortWhitelist whitelist, String pageText, String sizeText, String sortText,
            String qText) {
        List<FieldErrorItem> errors = new ArrayList<>();
        Integer page = parseInt("page", pageText, PageQuery.DEFAULT_PAGE, 1, Integer.MAX_VALUE,
                "必须是大于等于 1 的整数", errors);
        Integer size = parseInt("size", sizeText, whitelist.defaultSize(), 1, PageQuery.MAX_SIZE,
                "必须是 1 到 " + PageQuery.MAX_SIZE + " 之间的整数", errors);
        PageQuery.Sort sort = parseSort(whitelist, whitelist.fixed() ? null : sortText, errors);
        String q = parseQ(qText, errors);
        if (!errors.isEmpty()) {
            throw new ValidationFailedException(errors);
        }
        return new PageQuery(page, size, sort, q);
    }

    private static Integer parseInt(String name, String text, int defaultValue, int min, int max, String rangeMessage,
            List<FieldErrorItem> errors) {
        if (text == null || text.isBlank()) {
            return defaultValue;
        }
        long value;
        try {
            value = Long.parseLong(text.strip());
        } catch (NumberFormatException e) {
            errors.add(new FieldErrorItem(name, FieldErrorItem.INVALID_VALUE, rangeMessage));
            return null;
        }
        if (value < min || value > max) {
            errors.add(new FieldErrorItem(name, FieldErrorItem.RANGE, rangeMessage));
            return null;
        }
        return (int) value;
    }

    private static PageQuery.Sort parseSort(SortWhitelist whitelist, String text, List<FieldErrorItem> errors) {
        SortField[] fields = fields(whitelist);
        if (text == null || text.isBlank()) {
            PageQuery.Sort fallback = toSort(fields, whitelist.defaultSort());
            if (fallback == null) {
                throw new IllegalStateException("defaultSort " + whitelist.defaultSort() + " is not in "
                        + whitelist.value().getName());
            }
            return fallback;
        }
        if (!SORT.matcher(text).matches()) {
            errors.add(new FieldErrorItem("sort", FieldErrorItem.PATTERN, "格式必须是“字段,asc”或“字段,desc”"));
            return null;
        }
        PageQuery.Sort sort = toSort(fields, text);
        if (sort == null) {
            String allowed = Arrays.stream(fields).map(SortField::apiName).collect(Collectors.joining("、"));
            errors.add(new FieldErrorItem("sort", FieldErrorItem.INVALID_VALUE, "不支持按该字段排序，可选：" + allowed));
        }
        return sort;
    }

    /** {@code null} when the text is malformed or names a field outside the whitelist. */
    private static PageQuery.Sort toSort(SortField[] fields, String text) {
        Matcher matcher = SORT.matcher(text);
        if (!matcher.matches()) {
            return null;
        }
        Optional<SortField> field = Arrays.stream(fields).filter(f -> f.apiName().equals(matcher.group(1))).findFirst();
        PageQuery.Direction direction = "asc".equals(matcher.group(2)) ? PageQuery.Direction.ASC : PageQuery.Direction.DESC;
        return field.map(f -> new PageQuery.Sort(f, direction)).orElse(null);
    }

    private static String parseQ(String text, List<FieldErrorItem> errors) {
        if (text == null) {
            return null;
        }
        String q = text.strip();
        if (q.codePointCount(0, q.length()) > PageQuery.MAX_Q_LENGTH) {
            errors.add(new FieldErrorItem("q", FieldErrorItem.SIZE, "最长 " + PageQuery.MAX_Q_LENGTH + " 个字符"));
            return null;
        }
        // PostgreSQL text cannot hold NUL; rejecting it here avoids a 500 from the driver.
        if (q.indexOf('\u0000') >= 0) {
            errors.add(new FieldErrorItem("q", FieldErrorItem.INVALID_VALUE, "包含不允许的字符"));
            return null;
        }
        return q.isEmpty() ? null : q;
    }

    private static SortField[] fields(SortWhitelist whitelist) {
        SortField[] fields = whitelist.value().getEnumConstants();
        if (fields == null || fields.length == 0) {
            throw new IllegalStateException(whitelist.value().getName() + " must be a non-empty enum");
        }
        return fields;
    }
}
