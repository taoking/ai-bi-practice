package org.aibi.report.render;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;

import org.aibi.common.error.ApiException;
import org.aibi.common.security.Role;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.report.formula.CrossReports;
import org.aibi.report.formula.CrossReports.CrossReport;
import org.aibi.report.template.ReportTemplate;
import org.aibi.report.template.SentPositions;
import org.aibi.report.template.TemplateValidator;
import org.aibi.report.template.Templates;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Random reports in which several sources, formulas, crosstabs, details, linked dates, and parameters with offsets come
 * together (#606), from the parameters of the request to the result as sent to the client: every copy of every cell against
 * {@link CrossReports}, what {@code SUM} and {@code RUNNING} add up against the real totals, and how many groups of the
 * sources are not in the report. {@link ReportSourcesRandomTest} has stranger templates, but no formulas and no dates.
 */
class ReportCrossRandomTest {

    private static final int REPORTS = 2000 * Integer.getInteger("report.exhaustive", 1);
    private static final int ATTEMPTS = 60;
    private static final QueryContext CONTEXT = QueryContext.ofReport(1, Role.ADMIN, QueryEntry.REPORT_PREVIEW, null);
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();

    /** Of {@link CrossReport#features}. */
    private static final List<List<String>> TOGETHER = List.of(
            List.of("datasources", "crosstab", "linked dates", "offset", "no row", "unmatched"),
            List.of("datasources", "linked detail", "linked dates", "offset"),
            List.of("datasources", "crosstab", "linked VALUE", "linked dates"));
    /** With each seed, about half of what there is, so that templates or formulas nearly all refused do not go unnoticed. */
    private static final Map<String, Integer> AT_LEAST = Map.ofEntries(Map.entry("datasources", 2000),
            Map.entry("crosstab", 1800), Map.entry("detail", 1400), Map.entry("linked detail", 400),
            Map.entry("linked dates", 1700), Map.entry("linked VALUE", 200), Map.entry("offset", 1500),
            Map.entry("no row", 1600), Map.entry("unmatched", 2000), Map.entry("MIN ALL", 250),
            Map.entry("MAX ALL", 250), Map.entry("COUNT ALL", 400), Map.entry("SUM ALL", 180),
            Map.entry("PREV_PERIOD linked", 120), Map.entry("RUNNING linked", 30),
            Map.entry(TOGETHER.get(0).toString(), 100), Map.entry(TOGETHER.get(1).toString(), 40),
            Map.entry(TOGETHER.get(2).toString(), 45));

    private CrossReport current;
    private final ReportRenderer renderer = new MemoryQueries(dataset -> current.rows().get(dataset),
            CrossReports.FIELDS_PER_DATASET).renderer();

    @ParameterizedTest
    @ValueSource(longs = {606, 20261227, 42})
    void everythingTogetherGivesWhatTheRawRowsSay(long seed) {
        Random random = new Random(seed);
        Map<String, Integer> features = new TreeMap<>();
        Map<String, Integer> totals = new TreeMap<>();
        int notUnique = 0;
        int withUnmatched = 0;
        int formulas = 0;
        int values = 0;
        for (int i = 0; i < REPORTS; i++) {
            current = CrossReports.next(random, ATTEMPTS);
            try {
                Set<String> several = current.notUnique();
                if (!several.isEmpty()) {
                    requireRefused(several);
                    notUnique++;
                    continue;
                }
                ReportResult result = render();
                Map<String, List<String>> expected = current.expected();
                Map<String, List<String>> actual = current.report().copies(JSON.readTree(JSON.writeValueAsString(result)));
                expected.forEach((cell, copies) -> requireSame(cell, copies, actual.get(cell)));
                current.compareTotals(totals);
                long unmatched = current.unmatchedGroups();
                assertThat(result.notices()).isEqualTo(unmatched == 0 ? List.of()
                        : List.of(new ReportResult.Notice("UNMATCHED_GROUPS", "有 " + unmatched
                                + " 组数据在表里没有对应的行。合计格包含它们，按行相加的公式不包含。")));
                withUnmatched += unmatched == 0 ? 0 : 1;
                for (Set<String> ofFormula : current.features()) {
                    formulas++;
                    ofFormula.forEach(feature -> features.merge(feature, 1, Integer::sum));
                    TOGETHER.stream().filter(ofFormula::containsAll).forEach(all -> features.merge(all.toString(), 1,
                            Integer::sum));
                }
                values += expected.values().stream().mapToInt(List::size).sum();
            } catch (AssertionError | RuntimeException e) {
                throw new AssertionError("report " + i + ": " + e.getMessage() + "\n" + current.report() + "\n"
                        + current.parameters() + "\n" + current.report().template(), e);
            }
        }

        System.out.printf("ReportCrossRandomTest: seed %d, %,d formulas of several sources, %,d values, "
                + "%,d reports with unmatched groups, %,d with a value that is not unique%n"
                + "  formulas with: %s%n  totals compared: %s%n", seed, formulas, values, withUnmatched, notUnique, features,
                totals);
        assertThat(formulas).isGreaterThan(4_000);
        assertThat(withUnmatched).isGreaterThan(500);
        assertThat(notUnique).isGreaterThan(70);
        AT_LEAST.forEach((feature, count) -> assertThat(features.getOrDefault(feature, 0)).as(feature)
                .isGreaterThanOrEqualTo(count));
        for (String total : List.of("SUM of a formula", "RUNNING of a formula", "nested SUM")) {
            assertThat(totals.getOrDefault(total + " of several sources", 0)).as(total).isGreaterThanOrEqualTo(20);
        }
    }

    private ReportResult render() {
        ReportTemplate template = Templates.normalized(current.report().template());
        TemplateValidator.Checked checked = TemplateValidator.validate(template, CrossReports.DATASETS,
                SentPositions.of(template));
        return renderer.render(template, checked.parents(), checked.formulas(), CrossReports.DATASETS,
                current.parameters(), CONTEXT, true);
    }

    /** An assertion for each of a million values would take too long. */
    private static void requireSame(String cell, List<String> expected, List<String> actual) {
        if (!expected.equals(actual)) {
            int first = 0;
            while (first < Math.min(expected.size(), actual.size())
                    && Objects.equals(expected.get(first), actual.get(first))) {
                first++;
            }
            throw new AssertionError(cell + " has " + actual.size() + " copies instead of " + expected.size()
                    + ", the first that differs is no. " + (first + 1) + ": " + actual.stream().skip(first).limit(5).toList()
                    + " instead of " + expected.stream().skip(first).limit(5).toList());
        }
    }

    private void requireRefused(Set<String> cellIds) {
        try {
            render();
        } catch (ApiException e) {
            ReportDataInvalidDetails details = (ReportDataInvalidDetails) e.details();
            assertThat(details.reason()).isEqualTo(ReportDataInvalidDetails.Reason.VALUE_NOT_UNIQUE);
            assertThat(details.cellId()).isIn(cellIds);
            return;
        }
        throw new AssertionError("a value that is not unique is shown in " + cellIds);
    }
}
