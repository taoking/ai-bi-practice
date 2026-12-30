package org.aibi.report.render;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;

import org.aibi.report.render.ReportResult.Style;
import org.aibi.report.template.ReportTemplate.Condition;
import org.aibi.report.template.ReportTemplate.ConditionStyle;

/**
 * The style of each copy of a cell: its own, changed by the first condition that the value of the copy meets (openapi
 * {@code ReportCondition}). The result has only these styles, not the conditions: a viewer must not learn the limits.
 *
 * @param base  when there is no condition, or none is met
 * @param rules of a checked template: the operators and values are right for the type of the cell
 */
record CellStyles(Style base, List<Rule> rules) {

    /**
     * @param search for the value of a condition on what the text contains, prepared once for all copies; else {@code null}
     * @param style  that of the cell with the effect of the condition
     */
    record Rule(Condition condition, TextSearch search, Style style) {
    }

    static CellStyles of(Style base, List<Condition> conditions) {
        return new CellStyles(base, conditions.stream()
                .map(condition -> new Rule(condition, search(condition), withEffect(base, condition.style()))).toList());
    }

    private static TextSearch search(Condition condition) {
        return switch (condition.operator()) {
            case CONTAINS, NOT_CONTAINS -> new TextSearch((String) condition.values().getFirst());
            default -> null;
        };
    }

    private static Style withEffect(Style base, ConditionStyle effect) {
        return new Style(base.dataType(), base.timeGrain(), base.numberFormat(), base.align(),
                effect.bold() == null ? base.bold() : effect.bold(), base.italic(), base.fontSize(),
                effect.color() == null ? base.color() : effect.color(),
                effect.backgroundColor() == null ? base.backgroundColor() : effect.backgroundColor(), base.borders());
    }

    /** @param value of the copy, not rounded yet */
    Style of(Object value) {
        if (rules.isEmpty()) {
            return base;
        }
        Object shown = comparable(value);
        for (Rule rule : rules) {
            if (meets(shown, rule)) {
                return rule.style();
            }
        }
        return base;
    }

    /** As in the result, numbers as {@code BigDecimal} and an empty text as {@code null}. */
    private static Object comparable(Object value) {
        return switch (ReportResult.roundValue(value)) {
            case Long number -> BigDecimal.valueOf(number);
            case BigInteger number -> new BigDecimal(number);
            case String text when text.isEmpty() -> null;
            case null -> null;
            case Object other -> other;
        };
    }

    private static boolean meets(Object value, Rule rule) {
        List<Object> values = rule.condition().values();
        return switch (rule.condition().operator()) {
            case IS_EMPTY -> value == null;
            case IS_NOT_EMPTY -> value != null;
            // Nothing else is true of an empty cell, not even "is not".
            case GT -> value != null && compare(value, values.getFirst()) > 0;
            case GTE -> value != null && compare(value, values.getFirst()) >= 0;
            case LT -> value != null && compare(value, values.getFirst()) < 0;
            case LTE -> value != null && compare(value, values.getFirst()) <= 0;
            case EQ -> value != null && isSame(value, values.getFirst());
            case NE -> value != null && !isSame(value, values.getFirst());
            case BETWEEN -> value != null && compare(value, values.get(0)) >= 0 && compare(value, values.get(1)) <= 0;
            case CONTAINS -> value != null && rule.search().isIn((String) value);
            case NOT_CONTAINS -> value != null && !rule.search().isIn((String) value);
        };
    }

    private static int compare(Object value, Object limit) {
        return ((BigDecimal) value).compareTo((BigDecimal) limit);
    }

    private static boolean isSame(Object value, Object other) {
        return value instanceof BigDecimal ? compare(value, other) == 0 : value.equals(other);
    }
}
