package org.aibi.report.render;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

import org.aibi.query.spi.DatasetLookup;
import org.aibi.report.formula.RandomFormulas;
import org.aibi.report.formula.RandomFormulas.Report;
import org.aibi.report.template.ReportTemplate;
import org.aibi.report.template.SentPositions;
import org.aibi.report.template.TemplateValidator;
import org.aibi.report.template.Templates;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Random formulas that can be saved (CR-008 §5.5.4): every copy against {@link RandomFormulas#expected}, and that the rules
 * of what may be added up are right. {@code ReportFormulaIT} has some of them on the databases.
 */
class FormulaRandomTest {

    private static final int REPORTS = 800 * Integer.getInteger("report.exhaustive", 1);
    private static final Map<Long, DatasetLookup.Dataset> DATASETS = Templates.fixtureDatasets();
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();

    @ParameterizedTest
    @ValueSource(longs = {591, 20261227, 42})
    void formulasGiveWhatTheRawRowsSay(long seed) {
        Random random = new Random(seed);
        Map<String, Integer> totals = new TreeMap<>();
        int formulas = 0;
        int values = 0;
        for (int i = 0; i < REPORTS; i++) {
            Report report = RandomFormulas.report(random, i);
            List<Object[]> rows = i % 50 < 4 ? List.of() : RandomFormulas.rows(seed + i % 7);
            try {
                Map<String, List<String>> expected = RandomFormulas.expected(report, rows);
                Map<String, List<String>> actual = report.copies(
                        JSON.readTree(JSON.writeValueAsString(layout(report.template(), rows))));
                if (!actual.equals(expected)) {
                    assertThat(actual).isEqualTo(expected);
                }
                RandomFormulas.compareTotals(report, rows, totals);
                formulas += expected.size();
                values += expected.values().stream().mapToInt(List::size).sum();
            } catch (AssertionError | RuntimeException e) {
                throw new AssertionError("report " + i + ": " + report + "\n" + e.getMessage(), e);
            }
        }

        System.out.printf("FormulaRandomTest: seed %d, %,d formulas with %,d values; totals compared: %s%n", seed,
                formulas, values, totals);
        assertThat(formulas).isGreaterThan(REPORTS * 4);
        assertThat(totals).containsOnlyKeys("RUNNING", "RUNNING of a formula", "SUM", "SUM of a formula", "nested SUM");
        assertThat(totals.values()).allMatch(count -> count > REPORTS / 4);
    }

    private static ReportResult layout(ObjectNode raw, List<Object[]> rows) {
        ReportTemplate template = Templates.normalized(raw);
        TemplateValidator.Checked checked = TemplateValidator.validate(template, DATASETS,
                SentPositions.of(template));
        return ReportLayout.layout(template, checked.parents(), checked.formulas(),
                new RawData(template, checked.parents(), rows), DATASETS, Map.of(), 100_000, Instant.EPOCH);
    }
}
