package org.aibi.query.spec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.type.DataType;
import org.aibi.query.ir.QueryIr;
import org.aibi.query.ir.SpecToIr;
import org.aibi.query.result.Aggregation;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.query.spi.FieldRole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Parameterized verification of the shared chart spec samples in {@code docs/03-设计/spec-samples/} (架构 §5.3,
 * ADR-002): every {@code valid/} sample passes and converts to IR, every {@code invalid/} sample fails with its exact
 * {@code path} and {@code reason}, and every {@code order/} sample reports its expected first problem.
 */
class SpecSamplesTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Path SAMPLES_DIR = Path.of("..", "docs", "03-设计", "spec-samples");
    private static final Fixture FIXTURE = loadFixture();

    record Fixture(int maxRows, DatasetLookup lookup) {
    }

    record Sample(String name, String description, JsonNode spec, String expectedPath, ChartSpecErrorReason expectedReason) {
        @Override
        public String toString() {
            return name;
        }
    }

    private static Fixture loadFixture() {
        JsonNode root = JSON.readTree(SAMPLES_DIR.resolve("dataset-fixture.json").toFile());
        int maxRows = root.get("maxRows").asInt();
        Map<Long, DatasetLookup.Dataset> byId = new HashMap<>();
        for (JsonNode ds : root.get("datasets")) {
            long id = ds.get("id").asLong();
            DatasetKind kind = DatasetKind.valueOf(ds.get("kind").asString());
            List<DatasetLookup.Field> fields = new ArrayList<>();
            int ordinal = 1;
            for (JsonNode f : ds.get("fields")) {
                Aggregation defaultAgg = f.has("defaultAggregation") && !f.get("defaultAggregation").isNull()
                        ? Aggregation.valueOf(f.get("defaultAggregation").asString())
                        : null;
                fields.add(new DatasetLookup.Field(
                        f.get("id").asLong(),
                        f.get("columnName").asString(),
                        ordinal++,
                        DataType.valueOf(f.get("dataType").asString()),
                        false,
                        f.get("columnName").asString(),
                        FieldRole.valueOf(f.get("role").asString()),
                        defaultAgg,
                        f.get("hidden").asBoolean()));
            }
            byId.put(id, new DatasetLookup.Dataset(id, 1L, kind, "sample", "orders", null, fields));
        }
        return new Fixture(maxRows, id -> Optional.ofNullable(byId.get(id)));
    }

    private static Stream<Sample> readDir(String subDir, boolean expectError) throws IOException {
        Path dir = SAMPLES_DIR.resolve(subDir);
        try (Stream<Path> paths = Files.list(dir)) {
            List<Path> sorted = paths.filter(p -> p.toString().endsWith(".json")).sorted().toList();
            List<Sample> samples = new ArrayList<>(sorted.size());
            for (Path file : sorted) {
                JsonNode root = JSON.readTree(file.toFile());
                String name = subDir + "/" + file.getFileName();
                String description = root.get("description").asString();
                JsonNode spec = root.get("spec");
                String expectedPath = null;
                ChartSpecErrorReason expectedReason = null;
                if (expectError) {
                    JsonNode expect = root.get("expect");
                    expectedPath = expect.get("path").asString();
                    expectedReason = ChartSpecErrorReason.valueOf(expect.get("reason").asString());
                }
                samples.add(new Sample(name, description, spec, expectedPath, expectedReason));
            }
            return samples.stream();
        }
    }

    static Stream<Sample> validSamples() throws IOException {
        return readDir("valid", false);
    }

    static Stream<Sample> invalidSamples() throws IOException {
        return readDir("invalid", true);
    }

    static Stream<Sample> orderSamples() throws IOException {
        return readDir("order", true);
    }

    @Test
    void findsAllSharedSampleDirectories() throws IOException {
        assertThat(validSamples().count()).isGreaterThanOrEqualTo(10);
        assertThat(invalidSamples().count()).isGreaterThanOrEqualTo(30);
        assertThat(orderSamples().count()).isGreaterThanOrEqualTo(2);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("validSamples")
    void validSamplePassesValidationAndBuildsIr(Sample sample) {
        ChartSpec parsed = ChartSpecParser.parse(sample.spec());
        ResolvedSpec resolved = SpecValidator.validate(parsed, FIXTURE.lookup(), FIXTURE.maxRows());
        QueryIr ir = SpecToIr.toIr(resolved, FIXTURE.maxRows());

        assertThat(ir.datasourceId()).isEqualTo(1L);
        assertThat(ir.limit()).isBetween(1, FIXTURE.maxRows());

        // Normalized JSON round-trips cleanly to the exact same model.
        JsonNode normalized = JSON.valueToTree(resolved.spec());
        ChartSpec reparsed = ChartSpecParser.parse(normalized);
        assertThat(reparsed).isEqualTo(parsed);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidSamples")
    void invalidSampleFailsWithExpectedPathAndReason(Sample sample) {
        assertFailsWith(sample);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("orderSamples")
    void orderSampleReportsExpectedFirstProblem(Sample sample) {
        assertFailsWith(sample);
    }

    private static void assertFailsWith(Sample sample) {
        assertThatThrownBy(() -> {
            ChartSpec parsed = ChartSpecParser.parse(sample.spec());
            SpecValidator.validate(parsed, FIXTURE.lookup(), FIXTURE.maxRows());
        }).as(sample.name() + ": " + sample.description())
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.CHART_SPEC_INVALID);
                    assertThat(e.code().status().value()).isEqualTo(422);
                    assertThat(e.getMessage()).isNotBlank();
                    assertThat(e.details()).isEqualTo(new SpecError(sample.expectedPath(), sample.expectedReason()));
                });
    }

    @Test
    void errorReasonEnumMatchesOpenapiContract() throws IOException {
        List<String> lines = Files.readAllLines(Path.of("..", "docs", "03-设计", "openapi.yaml"));
        List<String> contractReasons = new ArrayList<>();
        boolean inReason = false;
        boolean inEnum = false;
        for (String line : lines) {
            if (line.equals("    ChartSpecErrorReason:")) {
                inReason = true;
                continue;
            }
            if (inReason && line.equals("      enum:")) {
                inEnum = true;
                continue;
            }
            if (inEnum) {
                if (line.startsWith("        - ")) {
                    contractReasons.add(line.substring("        - ".length()).trim());
                } else {
                    break;
                }
            }
        }
        assertThat(contractReasons).isNotEmpty();
        assertThat(Stream.of(ChartSpecErrorReason.values()).map(Enum::name).toList())
                .containsExactlyElementsOf(contractReasons);
    }
}
