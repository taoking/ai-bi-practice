package org.aibi.report.template;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import org.aibi.report.template.Templates.Sample;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import tools.jackson.databind.JsonNode;

/**
 * The shared samples in docs/03-设计/report-samples against the checks there are: reading and normalizing, and NUL in
 * filter values. The other reasons belong to #533, which also checks {@code leftParents}.
 */
class ReportSamplesTest {

    /** Found by later steps; these samples must get through the first ones. */
    private static final Set<ReportInvalidReason> LATER = EnumSet.range(ReportInvalidReason.FIELD_NOT_FOUND,
            ReportInvalidReason.CELLS_OVERLAP);

    static List<Sample> valid() {
        return Templates.samples("valid");
    }

    static List<Sample> invalid() {
        return Templates.samples("invalid");
    }

    static List<Sample> planned() {
        return Templates.samples("planned");
    }

    @Test
    void thereAreSamplesOfEachKind() {
        assertThat(valid()).hasSizeGreaterThanOrEqualTo(7);
        assertThat(invalid()).hasSizeGreaterThanOrEqualTo(25);
        assertThat(planned()).isNotEmpty();
    }

    /** The normal form is stable: writing it and reading it again gives the same. */
    @ParameterizedTest
    @MethodSource("valid")
    void validSamplesPassAndTheirNormalFormIsStable(Sample sample) {
        ReportTemplate template = Templates.normalized(sample.template());
        TemplateValidator.validate(template);

        assertThat(template.cells()).hasSize(sample.template().get("cells").size());
        JsonNode stored = Templates.JSON.valueToTree(template);
        assertThat(Templates.normalized(stored)).isEqualTo(template);
    }

    @ParameterizedTest
    @MethodSource("invalid")
    void invalidSamplesFailForTheExpectedReason(Sample sample) {
        ReportInvalidReason reason = ReportInvalidReason.valueOf(sample.expect().get("reason").asString());
        boolean nul = sample.name().equals("invalid/filter-value-nul.json");
        if (LATER.contains(reason) && !nul) {
            TemplateValidator.validate(Templates.normalized(sample.template()));
            return;
        }

        List<ReportProblem> problems = Templates.problems(
                () -> TemplateValidator.validate(Templates.normalized(sample.template())));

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
