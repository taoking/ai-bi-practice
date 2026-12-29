package org.aibi.report.template;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.type.DataType;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.query.spi.FieldRole;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Templates for tests: the shared samples of docs/03-设计/report-samples, and JSON text with single quotes. */
public final class Templates {

    /** Reads numbers as the application does. */
    static final JsonMapper JSON = JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
    private static final Path SAMPLES = Path.of("..", "docs", "03-设计", "report-samples");

    private static final int SPRINT = 6;
    /** Without {@code CONDITION}, which #670 adds: until then a template with conditions is refused. */
    private static final Set<Feature> IMPLEMENTED = EnumSet.of(Feature.LINKS, Feature.FORMULA, Feature.PAGE, Feature.STYLE);

    private Templates() {
    }

    /** What a sample may name in {@code requires}. */
    public enum Feature { LINKS, FORMULA, PAGE, STYLE, CONDITION }

    public record Sample(String name, int availableFrom, Set<Feature> requires, JsonNode expect, ObjectNode template) {

        boolean isAvailable() {
            return availableFrom <= SPRINT;
        }

        boolean isImplemented() {
            return isAvailable() && IMPLEMENTED.containsAll(requires);
        }

        @Override
        public String toString() {
            return name;
        }
    }

    /** @param directory {@code valid} or {@code invalid} */
    public static List<Sample> samples(String directory) {
        try (Stream<Path> files = Files.list(SAMPLES.resolve(directory))) {
            return files.filter(file -> file.toString().endsWith(".json")).sorted().map(file -> {
                JsonNode root = JSON.readTree(file.toFile());
                int availableFrom = root.has("availableFrom") ? root.get("availableFrom").asInt() : 1;
                Set<Feature> requires = root.path("requires").valueStream()
                        .map(feature -> Feature.valueOf(feature.asString())).collect(Collectors.toUnmodifiableSet());
                return new Sample(directory + "/" + file.getFileName(), availableFrom, requires, root.get("expect"),
                        (ObjectNode) root.get("template"));
            }).toList();
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    /** Samples in {@code directory} with {@code availableFrom <= maxSprint}. */
    public static List<Sample> samples(String directory, int maxSprint) {
        return samples(directory).stream().filter(s -> s.availableFrom() <= maxSprint).toList();
    }

    /** Samples in {@code directory} that need nothing but what is implemented. */
    public static List<Sample> implementedSamples(String directory) {
        return samples(directory).stream().filter(Sample::isImplemented).toList();
    }

    public static Sample sample(String directory, String file) {
        return samples(directory).stream().filter(sample -> sample.name().equals(directory + "/" + file)).findFirst()
                .orElseThrow();
    }

    /** {@code formulas.json}: the syntax of formulas, shared with the frontend. */
    public static JsonNode formulas() {
        return JSON.readTree(SAMPLES.resolve("formulas.json").toFile());
    }

    /** {@code wizard.json}: the templates that the wizards of the design page create, shared with the frontend. */
    public static JsonNode wizard() {
        return JSON.readTree(SAMPLES.resolve("wizard.json").toFile());
    }

    public static ObjectNode json(String singleQuoted) {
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

    static ObjectNode withSources(String singleQuotedSources, String singleQuotedCells) {
        return json("{'templateVersion':1,'rowCount':5,'columnCount':5,'sources':[" + singleQuotedSources + "],'cells':["
                + singleQuotedCells + "]}");
    }

    public static ReportTemplate normalized(JsonNode template) {
        return TemplateNormalizer.normalize(TemplateParser.parse(template));
    }

    /** Parses, normalizes and validates (steps 4 to 9) with the paths of the template as sent. */
    public static Parents validate(JsonNode raw, Map<Long, DatasetLookup.Dataset> datasets) {
        ReportTemplate parsed = TemplateParser.parse(raw);
        return TemplateValidator.validate(TemplateNormalizer.normalize(parsed), datasets, SentPositions.of(parsed))
                .parents();
    }

    /** Datasets from {@code docs/03-设计/report-samples/dataset-fixture.json}, keyed by dataset ID. */
    public static Map<Long, DatasetLookup.Dataset> fixtureDatasets() {
        JsonNode root = JSON.readTree(SAMPLES.resolve("dataset-fixture.json").toFile());
        Map<Long, DatasetLookup.Dataset> datasets = new LinkedHashMap<>();
        for (JsonNode ds : root.get("datasets")) {
            long id = ds.get("id").asLong();
            DatasetKind kind = DatasetKind.valueOf(ds.get("kind").asString());
            String table = ds.has("table") ? ds.get("table").asString() : null;
            List<DatasetLookup.Field> fields = new ArrayList<>();
            int ordinal = 1;
            for (JsonNode f : ds.get("fields")) {
                long fieldId = f.get("id").asLong();
                String columnName = f.get("columnName").asString();
                DataType type = DataType.valueOf(f.get("dataType").asString());
                FieldRole role = type.isNumeric() ? FieldRole.MEASURE : FieldRole.DIMENSION;
                fields.add(new DatasetLookup.Field(fieldId, columnName, ordinal++, type, false, columnName, role, null,
                        false));
            }
            datasets.put(id, new DatasetLookup.Dataset(id, ds.get("datasourceId").asLong(), kind, "sample",
                    table, null, fields));
        }
        return Map.copyOf(datasets);
    }

    public static List<ReportProblem> problems(Runnable check) {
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
