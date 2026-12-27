package org.aibi.report.render;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.aibi.query.request.ReportQuery;
import org.aibi.query.result.ReportRows;
import org.aibi.query.result.RowsSerializer;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.report.render.AxisLayout.Placement;
import org.aibi.report.render.QueryPlan.SourcePlan;
import org.aibi.report.render.QueryPlan.ValueAlignment;
import org.aibi.report.render.ReportResult.Notice;
import org.aibi.report.template.ReportTemplate;
import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.TemplateParser;

/**
 * What a reader has to know about data of a source that is not where one would look for it (openapi {@code ReportNotice}, 架构
 * §2.15.10). Two versions: with sources, fields and values for those who may see the details of errors, and for everyone else
 * only that there is something, since the values are not in the report.
 */
final class ReportNotices {

    static final String UNMATCHED_GROUPS = "UNMATCHED_GROUPS";
    static final String SIMILAR_GROUPS = "SIMILAR_GROUPS";
    /** Of combinations or texts in a message, and of spellings of a text. */
    static final int MAX_LISTED = 10;
    /** Of a value, in code points. */
    static final int MAX_VALUE_LENGTH = 50;
    /**
     * Of the fields and of the combinations in a message, each in UTF-16 code units: there is no limit to how many groups a
     * combination has, and an export has the message in one cell, which holds
     * {@value org.aibi.export.ExcelExporter#MAX_CELL_TEXT_LENGTH}. The rest of a message is short.
     */
    static final int MAX_LIST_LENGTH = 15_000;

    private static final String TOTALS = "合计格包含它们，按行相加的公式不包含。";

    private final Map<String, Cell> cells = new HashMap<>();
    private final QueryPlan plan;
    private final Map<String, ReportRows> rowsBySource;
    private final Map<Long, DatasetLookup.Dataset> datasets;

    private ReportNotices(ReportTemplate template, QueryPlan plan, Map<String, ReportRows> rowsBySource,
            Map<Long, DatasetLookup.Dataset> datasets) {
        template.cells().forEach(cell -> cells.put(cell.id(), cell));
        this.plan = plan;
        this.rowsBySource = rowsBySource;
        this.datasets = datasets;
    }

    /**
     * @param rowsBySource by source ID, with the numbers of the owner of each group
     * @param generic      without sources, fields and values: then at most one notice of each kind
     */
    static List<Notice> of(ReportTemplate template, QueryPlan plan, Map<String, ReportRows> rowsBySource,
            Map<Long, DatasetLookup.Dataset> datasets, Placement rows, Placement columns, boolean generic) {
        ReportNotices notices = new ReportNotices(template, plan, rowsBySource, datasets);
        List<Notice> detailed = new ArrayList<>();
        long unmatchedGroups = 0;
        boolean similarGroups = false;
        for (SourcePlan source : plan.sources()) {
            if (source.linkedGroups().isEmpty()) {
                continue;
            }
            for (UnmatchedGroups unmatched : UnmatchedGroups.of(source, notices.rowsOf(source), notices.cells, rows,
                    columns)) {
                unmatchedGroups += unmatched.numbers().size();
                detailed.add(new Notice(UNMATCHED_GROUPS, notices.message(source, unmatched)));
            }
            for (ValueAlignment alignment : notices.textsMatchedByValue(source)) {
                List<List<String>> similar = SimilarGroups.of(alignment.groupKey(), notices.ownerValues(alignment),
                        notices.rowsOf(source));
                if (!similar.isEmpty()) {
                    similarGroups = true;
                    detailed.add(new Notice(SIMILAR_GROUPS, notices.message(source, alignment, similar)));
                }
            }
        }
        if (!generic) {
            return detailed;
        }
        List<Notice> generalized = new ArrayList<>();
        if (unmatchedGroups > 0) {
            generalized.add(new Notice(UNMATCHED_GROUPS, "有 " + unmatchedGroups + " 组数据在表里没有对应的行。" + TOTALS));
        }
        if (similarGroups) {
            generalized.add(new Notice(SIMILAR_GROUPS, "表里有几组只差大小写或首尾空格，数据可能都算在了其中一组上。"));
        }
        return generalized;
    }

    private String message(SourcePlan source, UnmatchedGroups unmatched) {
        List<ReportQuery.Group> groups = unmatched.groupKeys().stream().map(key -> groupOf(source, key)).toList();
        Map<String, Object[]> values = rowsOf(source).groupValues();
        String fields = groups.stream().map(group -> clean(fieldName(source.source(), group.fieldId(), datasets)))
                .collect(Collectors.joining("、"));
        String combinations = listed("、", unmatched.numbers(), numbers -> IntStream.range(0, numbers.length)
                .mapToObj(i -> format(values.get(groups.get(i).key())[numbers[i] - 1], groups.get(i).grain()))
                .collect(Collectors.joining(" / ")));
        return "来源“" + clean(source.source().name()) + "”有 " + unmatched.numbers().size() + " 组“" + shortened(fields)
                + "”在表里没有对应的行：" + shortened(combinations) + "。" + TOTALS
                + (hasSimilarInOwner(source, unmatched) ? "有几组只差大小写或首尾空格。" : "");
    }

    /** Whether a text the owner of the group does not have differs only in case or white space from one that it has. */
    private boolean hasSimilarInOwner(SourcePlan source, UnmatchedGroups unmatched) {
        for (ValueAlignment alignment : textsMatchedByValue(source)) {
            int position = unmatched.groupKeys().indexOf(alignment.groupKey());
            if (position < 0) {
                continue;
            }
            Object[] ownerValues = ownerValues(alignment);
            Object[] values = rowsOf(source).groupValues().get(alignment.groupKey());
            Set<String> ofOwner = new HashSet<>();
            for (Object value : ownerValues) {
                if (value instanceof String text) {
                    ofOwner.add(SimilarGroups.folded(text));
                }
            }
            for (int[] numbers : unmatched.numbers()) {
                // Up to there the numbers are those of the owner, so the text is the same.
                if (numbers[position] > ownerValues.length && values[numbers[position] - 1] instanceof String text
                        && ofOwner.contains(SimilarGroups.folded(text))) {
                    return true;
                }
            }
        }
        return false;
    }

    private String message(SourcePlan source, ValueAlignment alignment, List<List<String>> similar) {
        Cell cell = cells.get(alignment.groupKey());
        return TemplateParser.cellName(cell.row(), cell.column()) + " 有几组只差大小写或首尾空格："
                + listed("；", similar, spellings -> listed("、", spellings, text -> format(text, null))
                        + (spellings.size() > MAX_LISTED ? " " + spellings.size() + " 种" : ""))
                + "。来源“" + clean(source.source().name()) + "”的数据只对上了其中一部分，可能都算在了一组上，请统一写法。";
    }

    private static <T> String listed(String separator, List<T> items, Function<T, String> text) {
        return items.stream().limit(MAX_LISTED).map(text).collect(Collectors.joining(separator))
                + (items.size() > MAX_LISTED ? " 等" : "");
    }

    /** Not in the middle of a surrogate pair. */
    private static String shortened(String list) {
        if (list.length() <= MAX_LIST_LENGTH) {
            return list;
        }
        int end = MAX_LIST_LENGTH - 1;
        return list.substring(0, Character.isHighSurrogate(list.charAt(end - 1)) ? end - 1 : end) + "…";
    }

    // ---- what the messages are about ---------------------------------------------------------------

    private List<ValueAlignment> textsMatchedByValue(SourcePlan source) {
        return plan.valueAlignments().stream()
                .filter(alignment -> alignment.text() && alignment.linkedId().equals(source.source().id())).toList();
    }

    private ReportRows rowsOf(SourcePlan source) {
        return rowsBySource.get(source.source().id());
    }

    private Object[] ownerValues(ValueAlignment alignment) {
        return rowsBySource.get(alignment.ownerId()).groupValues().get(alignment.groupKey());
    }

    private static ReportQuery.Group groupOf(SourcePlan source, String key) {
        return source.groups().stream().filter(group -> group.key().equals(key)).findFirst().orElseThrow();
    }

    /** As the user knows the field; also for the messages of {@link ReportRenderer}. */
    static String fieldName(ReportTemplate.Source source, long fieldId, Map<Long, DatasetLookup.Dataset> datasets) {
        DatasetLookup.Field field = datasets.get(source.datasetId()).fields().stream()
                .filter(f -> f.id() == fieldId).findFirst().orElseThrow();
        return field.displayName().isBlank() ? field.columnName() : field.displayName();
    }

    // ---- values ------------------------------------------------------------------------------------

    /** As the page shows a cell with the value, in one line, and with a word for what would not be seen. */
    static String format(Object value, TimeGrain grain) {
        String text = switch (value) {
            case null -> "空";
            case String s -> s.isEmpty() ? "空文字" : clean(s);
            case Boolean b -> ParameterResolver.formatBoolean(b);
            case BigDecimal d -> ((BigDecimal) ReportResult.roundValue(d)).toPlainString();
            case LocalDate date -> format(date, grain);
            case LocalDateTime time -> grain != null ? format(time.toLocalDate(), grain)
                    : RowsSerializer.DATE_TIME.format(time).replace('T', ' ');
            default -> value.toString();
        };
        int length = text.codePointCount(0, text.length());
        return length <= MAX_VALUE_LENGTH ? text
                : text.substring(0, text.offsetByCodePoints(0, MAX_VALUE_LENGTH - 1)) + "…";
    }

    /** Same as in charts (PRD US-23). */
    private static String format(LocalDate date, TimeGrain grain) {
        String day = RowsSerializer.DATE.format(date);
        return switch (grain) {
            case null -> day;
            case DAY -> day;
            case WEEK -> day + " 周";
            case MONTH -> day.substring(0, day.lastIndexOf('-'));
            case QUARTER -> day.substring(0, day.indexOf('-', 1)) + " Q" + ((date.getMonthValue() - 1) / 3 + 1);
            case YEAR -> day.substring(0, day.indexOf('-', 1));
        };
    }

    /** Without line breaks and other control characters, also those that reverse the reading direction. */
    private static String clean(String text) {
        StringBuilder clean = new StringBuilder(text.length());
        text.codePoints().forEach(c -> clean.appendCodePoint(isControl(c) ? ' ' : c));
        return clean.toString();
    }

    /** Also line and paragraph separators, and those that reverse the reading direction. */
    private static boolean isControl(int c) {
        return Character.isISOControl(c) || c == 0x2028 || c == 0x2029 || c == 0x200E || c == 0x200F
                || (c >= 0x202A && c <= 0x202E) || (c >= 0x2066 && c <= 0x2069);
    }
}
