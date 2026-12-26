package org.aibi.report.template;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.aibi.query.spi.DatasetLookup;
import org.aibi.report.render.ParameterResolver;
import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.Templates.Sample;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The shared samples in docs/03-设计/report-samples against steps 1 to 7 (excluding step 3 dataset existence):
 * parsing, normalizing, {@link Parents}, {@link TemplateValidator}, {@link TemplateUsage} and query count.
 */
class ReportSamplesTest {

    /**
     * Sprint 1 samples plus pure parameter samples unlocked in #560. Horizontal expand / manual merge / columnWidths /
     * numberFormat samples remain gated until #563.
     */
    private static final int SUPPORTED_SPRINT = 1;
    private static final Set<String> UNLOCKED_S2_VALID = Set.of("valid/parameter-date-offset.json");
    private static final Set<String> UNLOCKED_S2_INVALID = Set.of(
            "invalid/parameter-not-found.json",
            "invalid/parameter-type-mismatch.json",
            "invalid/offset-not-allowed.json");
    private static final Map<Long, DatasetLookup.Dataset> DATASETS = Templates.fixtureDatasets();

    static List<Sample> valid() {
        return Templates.samples("valid").stream()
                .filter(s -> s.availableFrom() <= SUPPORTED_SPRINT || UNLOCKED_S2_VALID.contains(s.name()))
                .toList();
    }

    static List<Sample> invalid() {
        return Templates.samples("invalid").stream()
                .filter(s -> s.availableFrom() <= SUPPORTED_SPRINT || UNLOCKED_S2_INVALID.contains(s.name()))
                .toList();
    }

    static List<Sample> planned() {
        return Templates.samples("planned");
    }

    @Test
    void thereAreSamplesOfEachKind() {
        assertThat(valid()).hasSizeGreaterThanOrEqualTo(8);
        assertThat(invalid()).hasSizeGreaterThanOrEqualTo(28);
        assertThat(Templates.samples("valid")).hasSizeGreaterThanOrEqualTo(13);
        assertThat(Templates.samples("invalid")).hasSizeGreaterThanOrEqualTo(40);
        assertThat(planned()).isNotEmpty();
    }

    /** Valid samples pass all checks, match {@code expect.leftParents}, {@code expect.datasetIds} and {@code queryCount}. */
    @ParameterizedTest
    @MethodSource("valid")
    void validSamplesPassAndMatchExpectedParentsAndQueryCount(Sample sample) {
        assertValidSample(sample.template(), sample.expect());
    }

    /**
     * {@code valid/t1-with-parameter.json} also includes {@code c-a1.columnSpan = 5} (pending #563). Stripping only
     * that field validates all parameter definitions, {@code datasetIds = [1, 2]}, parents, query count and default
     * title interpolation.
     */
    @Test
    void t1WithParameterSampleMatchesParametersUsageParentsQueryCountAndDefaultTitle() {
        Sample sample = Templates.sample("valid", "t1-with-parameter.json");
        ObjectNode copy = sample.template().deepCopy();
        ((ObjectNode) copy.at("/cells/0")).remove("columnSpan");

        ReportTemplate template = assertValidSample(copy, sample.expect());
        assertThat(TemplateUsage.fields(template)).contains(new TemplateUsage.FieldRef(2, 202));

        ParameterResolver.Resolved resolved = ParameterResolver.resolve(template, DATASETS, null,
                Clock.fixed(Instant.parse("2026-06-15T00:00:00Z"), ZoneOffset.UTC));
        assertThat(ParameterResolver.interpolateTexts(template, resolved).get("c-a1"))
                .isEqualTo(sample.expect().get("titleWithDefaults").asString());
    }

    private static ReportTemplate assertValidSample(JsonNode rawTemplate, JsonNode expect) {
        ReportTemplate template = Templates.normalized(rawTemplate);
        Parents parents = Templates.validate(rawTemplate, DATASETS);

        assertThat(template.cells()).hasSize(rawTemplate.get("cells").size());
        JsonNode stored = Templates.JSON.valueToTree(template);
        assertThat(Templates.normalized(stored)).isEqualTo(template);

        if (expect.has("datasetIds")) {
            List<Long> expectedIds = new ArrayList<>();
            expect.get("datasetIds").forEach(n -> expectedIds.add(n.asLong()));
            assertThat(TemplateUsage.datasetIds(template)).containsExactlyElementsOf(expectedIds);
        }

        Map<String, String> actualLeftParents = new LinkedHashMap<>();
        for (Cell cell : template.cells()) {
            Cell parent = parents.leftParent(cell.id());
            actualLeftParents.put(TemplateParser.cellName(cell.row(), cell.column()),
                    parent == null ? null : TemplateParser.cellName(parent.row(), parent.column()));
        }
        Map<String, String> expectedLeftParents = new LinkedHashMap<>();
        JsonNode expectedNode = expect.get("leftParents");
        for (String key : expectedNode.propertyNames()) {
            JsonNode value = expectedNode.get(key);
            expectedLeftParents.put(key, value.isNull() ? null : value.asString());
        }
        assertThat(actualLeftParents).isEqualTo(expectedLeftParents);

        if (expect.has("queryCount")) {
            assertThat(TemplateValidator.queryCount(template, parents))
                    .isEqualTo(expect.get("queryCount").asInt());
        }
        return template;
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
    }

    @ParameterizedTest
    @MethodSource("planned")
    void plannedSamplesAreRefusedForTheirStructure(Sample sample) {
        assertThat(Templates.problems(() -> TemplateParser.parse(sample.template())))
                .extracting(ReportProblem::reason).containsOnly(ReportInvalidReason.INVALID_STRUCTURE);
    }
}
