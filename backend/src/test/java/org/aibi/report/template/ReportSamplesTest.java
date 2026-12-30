package org.aibi.report.template;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.aibi.query.spi.DatasetLookup;
import org.aibi.report.render.ParameterResolver;
import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.Templates.Sample;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.JsonNode;

/**
 * The shared samples in docs/03-设计/report-samples against steps 1 to 10 (excluding step 3 dataset existence):
 * parsing, normalizing, {@link Parents}, {@link TemplateValidator}, {@link TemplateUsage} and query count.
 */
class ReportSamplesTest {

    private static final Map<Long, DatasetLookup.Dataset> DATASETS = Templates.fixtureDatasets();

    static List<Sample> valid() {
        return Templates.implementedSamples("valid");
    }

    static List<Sample> invalid() {
        return Templates.implementedSamples("invalid");
    }

    @Test
    void thereAreSamplesOfEachKind() {
        assertThat(valid()).hasSizeGreaterThanOrEqualTo(39);
        assertThat(invalid()).hasSizeGreaterThanOrEqualTo(137);
    }

    /** Else the samples of a new sprint would be left out without a failure. */
    @ParameterizedTest
    @ValueSource(strings = {"valid", "invalid"})
    void noSampleIsOfALaterSprint(String directory) {
        assertThat(Templates.samples(directory)).isNotEmpty().allMatch(Sample::isAvailable);
    }

    /** Refused, not read without what they need: what is stored would have no effect. */
    @Test
    void validSamplesThatAreNotImplementedAreRefused() {
        assertThat(Templates.samples("valid")).filteredOn(sample -> !sample.isImplemented()).allSatisfy(sample ->
                assertThat(Templates.problems(() -> Templates.validate(sample.template(), DATASETS)))
                        .isNotEmpty()
                        .allMatch(problem -> problem.reason() == ReportInvalidReason.INVALID_STRUCTURE
                                && (problem.path().equals("page") || problem.path().contains(".style.")
                                || problem.path().endsWith(".conditions"))));
    }

    static List<Arguments> wizardCases() {
        return Templates.wizard().get("cases").valueStream()
                .map(wizard -> Arguments.of(wizard.get("name").asString(), wizard.get("template"))).toList();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("wizardCases")
    void whatTheWizardsCreateIsValid(String name, JsonNode template) {
        assertThat(Templates.validate(template, DATASETS)).as(name).isNotNull();
    }

    /** Valid samples pass all checks, match the parents, {@code datasetIds} and {@code queryCount} of {@code expect}. */
    @ParameterizedTest
    @MethodSource("valid")
    void validSamplesPassAndMatchExpectedParentsAndQueryCount(Sample sample) {
        assertValidSample(sample.template(), sample.expect());
    }

    @Test
    void t1WithParameterSampleReadsItsOptionsAndInterpolatesTheTitle() {
        Sample sample = Templates.sample("valid", "t1-with-parameter.json");
        ReportTemplate template = Templates.normalized(sample.template());
        assertThat(TemplateUsage.fields(template)).contains(new TemplateUsage.FieldRef(2, 202));

        ParameterResolver.Resolved resolved = ParameterResolver.resolve(template, DATASETS, null,
                LocalDate.of(2026, 6, 15));
        assertThat(ParameterResolver.interpolateTexts(template, resolved).get("c-a1"))
                .isEqualTo(sample.expect().get("titleWithDefaults").asString());
    }

    private static void assertValidSample(JsonNode rawTemplate, JsonNode expect) {
        ReportTemplate template = Templates.normalized(rawTemplate);
        Parents parents = Templates.validate(rawTemplate, DATASETS);

        assertThat(template.cells()).hasSize(rawTemplate.get("cells").size());
        JsonNode stored = Templates.JSON.valueToTree(template);
        assertThat(Templates.normalized(stored)).isEqualTo(template);

        expect.path("styles").forEachEntry((name, style) -> {
            JsonNode cell = stored.get("cells").valueStream()
                    .filter(c -> name.equals(TemplateParser.cellName(c.get("row").asInt(), c.get("column").asInt())))
                    .findFirst().orElseThrow();
            if (style.isEmpty()) {
                assertThat(cell.has("style")).isFalse();
            } else {
                assertThat(cell.get("style")).isEqualTo(style);
            }
        });
        expect.path("conditions").forEachEntry((name, conditions) -> {
            JsonNode cell = stored.get("cells").valueStream()
                    .filter(c -> name.equals(TemplateParser.cellName(c.get("row").asInt(), c.get("column").asInt())))
                    .findFirst().orElseThrow();
            assertThat(cell.get("conditions")).as(name).isEqualTo(conditions.isNull() ? null : conditions);
        });
        if (expect.has("datasetIds")) {
            List<Long> expectedIds = new ArrayList<>();
            expect.get("datasetIds").forEach(n -> expectedIds.add(n.asLong()));
            assertThat(TemplateUsage.datasetIds(template)).containsExactlyElementsOf(expectedIds);
        }

        assertParents(template, parents::leftParent, expect.get("leftParents"));
        if (expect.has("upParents")) {
            assertParents(template, parents::upParent, expect.get("upParents"));
        } else {
            assertThat(template.cells()).allSatisfy(cell -> assertThat(parents.upParent(cell.id())).isNull());
        }

        if (expect.has("queryCount")) {
            assertThat(TemplateValidator.queryCount(template, parents, DATASETS))
                    .isEqualTo(expect.get("queryCount").asInt());
        }
    }

    private static void assertParents(ReportTemplate template, Function<String, Cell> parentOf, JsonNode expected) {
        Map<String, String> actual = new LinkedHashMap<>();
        for (Cell cell : template.cells()) {
            Cell parent = parentOf.apply(cell.id());
            actual.put(TemplateParser.cellName(cell.row(), cell.column()),
                    parent == null ? null : TemplateParser.cellName(parent.row(), parent.column()));
        }
        Map<String, String> names = new LinkedHashMap<>();
        for (String key : expected.propertyNames()) {
            JsonNode value = expected.get(key);
            names.put(key, value.isNull() ? null : value.asString());
        }
        assertThat(actual).isEqualTo(names);
    }

    @ParameterizedTest
    @MethodSource("invalid")
    void invalidSamplesFailForTheExpectedReason(Sample sample) {
        ReportInvalidReason reason = ReportInvalidReason.valueOf(sample.expect().get("reason").asString());

        List<ReportProblem> problems = Templates.problems(() -> Templates.validate(sample.template(), DATASETS));

        assertThat(problems).hasSize(1);
        ReportProblem problem = problems.getFirst();
        assertThat(problem.reason()).isEqualTo(reason);
        if (sample.expect().has("cellId")) {
            assertThat(problem.cellId()).isEqualTo(sample.expect().get("cellId").asString());
        }
        if (sample.expect().has("relatedCellId")) {
            assertThat(problem.relatedCellId()).isEqualTo(sample.expect().get("relatedCellId").asString());
        }
        if (sample.expect().has("sourceId")) {
            assertThat(problem.sourceId()).isEqualTo(sample.expect().get("sourceId").asString());
        }
        if (sample.expect().has("path")) {
            assertThat(problem.path()).isEqualTo(sample.expect().get("path").asString());
        }
    }
}
