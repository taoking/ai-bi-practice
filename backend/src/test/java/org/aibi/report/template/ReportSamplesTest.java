package org.aibi.report.template;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.aibi.query.spi.DatasetLookup;
import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.Templates.Sample;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import tools.jackson.databind.JsonNode;

/**
 * The shared samples in docs/03-设计/report-samples against steps 1 to 7 (excluding step 3 dataset existence):
 * parsing, normalizing, {@link Parents}, {@link TemplateValidator} and query count.
 */
class ReportSamplesTest {

    /** Sprint 2 samples ({@code availableFrom: 2}) are enabled as #560/#563 land; {@code planned/} stays unfiltered. */
    private static final int SUPPORTED_SPRINT = 1;
    private static final Map<Long, DatasetLookup.Dataset> DATASETS = Templates.fixtureDatasets();

    static List<Sample> valid() {
        return Templates.samples("valid", SUPPORTED_SPRINT);
    }

    static List<Sample> invalid() {
        return Templates.samples("invalid", SUPPORTED_SPRINT);
    }

    static List<Sample> planned() {
        return Templates.samples("planned");
    }

    @Test
    void thereAreSamplesOfEachKind() {
        assertThat(valid()).hasSizeGreaterThanOrEqualTo(7);
        assertThat(invalid()).hasSizeGreaterThanOrEqualTo(25);
        assertThat(Templates.samples("valid")).hasSizeGreaterThanOrEqualTo(13);
        assertThat(Templates.samples("invalid")).hasSizeGreaterThanOrEqualTo(40);
        assertThat(planned()).isNotEmpty();
    }

    /** Valid samples pass all checks, match {@code expect.leftParents} and {@code expect.queryCount}, and round-trip. */
    @ParameterizedTest
    @MethodSource("valid")
    void validSamplesPassAndMatchExpectedParentsAndQueryCount(Sample sample) {
        ReportTemplate template = Templates.normalized(sample.template());
        Parents parents = Templates.validate(sample.template(), DATASETS);

        assertThat(template.cells()).hasSize(sample.template().get("cells").size());
        JsonNode stored = Templates.JSON.valueToTree(template);
        assertThat(Templates.normalized(stored)).isEqualTo(template);

        Map<String, String> actualLeftParents = new LinkedHashMap<>();
        for (Cell cell : template.cells()) {
            Cell parent = parents.leftParent(cell.id());
            actualLeftParents.put(TemplateParser.cellName(cell.row(), cell.column()),
                    parent == null ? null : TemplateParser.cellName(parent.row(), parent.column()));
        }
        Map<String, String> expectedLeftParents = new LinkedHashMap<>();
        JsonNode expectedNode = sample.expect().get("leftParents");
        for (String key : expectedNode.propertyNames()) {
            JsonNode value = expectedNode.get(key);
            expectedLeftParents.put(key, value.isNull() ? null : value.asString());
        }
        assertThat(actualLeftParents).isEqualTo(expectedLeftParents);

        if (sample.expect().has("queryCount")) {
            assertThat(TemplateValidator.queryCount(template, parents))
                    .isEqualTo(sample.expect().get("queryCount").asInt());
        }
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
    }

    @ParameterizedTest
    @MethodSource("planned")
    void plannedSamplesAreRefusedForTheirStructure(Sample sample) {
        assertThat(Templates.problems(() -> TemplateParser.parse(sample.template())))
                .extracting(ReportProblem::reason).containsOnly(ReportInvalidReason.INVALID_STRUCTURE);
    }
}
