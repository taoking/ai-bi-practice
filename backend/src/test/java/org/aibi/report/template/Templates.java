package org.aibi.report.template;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Templates for tests: the shared samples of docs/03-设计/report-samples, and JSON text with single quotes. */
public final class Templates {

    /** Reads numbers as the application does. */
    static final JsonMapper JSON = JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
    private static final Path SAMPLES = Path.of("..", "docs", "03-设计", "report-samples");

    private Templates() {
    }

    public record Sample(String name, JsonNode expect, ObjectNode template) {

        @Override
        public String toString() {
            return name;
        }
    }

    /** @param directory {@code valid}, {@code invalid} or {@code planned} */
    public static List<Sample> samples(String directory) {
        try (Stream<Path> files = Files.list(SAMPLES.resolve(directory))) {
            return files.filter(file -> file.toString().endsWith(".json")).sorted().map(file -> {
                JsonNode root = JSON.readTree(file.toFile());
                return new Sample(directory + "/" + file.getFileName(), root.get("expect"),
                        (ObjectNode) root.get("template"));
            }).toList();
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    static Sample sample(String directory, String file) {
        return samples(directory).stream().filter(sample -> sample.name().equals(directory + "/" + file)).findFirst()
                .orElseThrow();
    }

    static ObjectNode json(String singleQuoted) {
        return (ObjectNode) JSON.readTree(singleQuoted.replace('\'', '"'));
    }

    /** 5 × 5 with one source {@code s1} on dataset 1 and these cells. */
    static ObjectNode withCells(String singleQuotedCells) {
        return json("{'templateVersion':1,'rowCount':5,'columnCount':5,'sources':[{'id':'s1','name':'订单','datasetId':1}],"
                + "'cells':[" + singleQuotedCells + "]}");
    }

    static ObjectNode withSource(String singleQuotedSource) {
        return json("{'templateVersion':1,'rowCount':5,'columnCount':5,'sources':[" + singleQuotedSource
                + "],'cells':[]}");
    }

    static ReportTemplate normalized(JsonNode template) {
        return TemplateNormalizer.normalize(TemplateParser.parse(template));
    }

    static List<ReportProblem> problems(Runnable check) {
        ApiException refused = refused(check, ErrorCode.REPORT_INVALID);
        List<ReportProblem> problems = ((ReportInvalidDetails) refused.details()).problems();
        assertThat(refused).hasMessage(problems.getFirst().message());
        return problems;
    }

    static ReportTooLargeDetails tooLarge(Runnable check) {
        return (ReportTooLargeDetails) refused(check, ErrorCode.REPORT_TOO_LARGE).details();
    }

    private static ApiException refused(Runnable check, ErrorCode code) {
        ApiException refused = catchThrowableOfType(ApiException.class, check::run);
        assertThat(refused).as("refused").isNotNull();
        assertThat(refused.code()).isEqualTo(code);
        return refused;
    }
}
