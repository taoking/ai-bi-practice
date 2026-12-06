package org.aibi.query.sqlguard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.datasource.api.DatabaseKind;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/**
 * Runs every allow / deny SQL sample under {@code src/test/resources/sql-guard/} (ADR-006 §5, US-19).
 *
 * <p>Regression rule: any newly discovered bypass must first be added as a file under
 * {@code sql-guard/deny/} before fixing the rule.
 */
class SqlGuardSamplesTest {

    private static final Path SAMPLES_ROOT = Path.of("src", "test", "resources", "sql-guard");

    private final SqlGuard guard = new SqlGuard();

    @TestFactory
    List<DynamicTest> allowSamples() throws IOException {
        List<Path> files = listSqlFiles(SAMPLES_ROOT.resolve("allow"));
        assertThat(files).isNotEmpty();
        return files.stream()
                .map(path -> DynamicTest.dynamicTest("allow/" + path.getFileName(), () -> runAllowSample(path)))
                .toList();
    }

    @TestFactory
    List<DynamicTest> denySamples() throws IOException {
        List<Path> files = listSqlFiles(SAMPLES_ROOT.resolve("deny"));
        assertThat(files).isNotEmpty();
        return files.stream()
                .map(path -> DynamicTest.dynamicTest("deny/" + path.getFileName(), () -> runDenySample(path)))
                .toList();
    }

    private void runAllowSample(Path path) throws IOException {
        Sample sample = parseSample(path);
        assertThat(sample.expect()).isEqualTo("ALLOW");

        ValidatedSql validated = guard.validate(sample.sql(), sample.dialect());
        assertThat(validated.kind()).isEqualTo(sample.dialect());
        assertThat(validated.sql()).isNotEmpty();
    }

    private void runDenySample(Path path) throws IOException {
        Sample sample = parseSample(path);
        assertThat(sample.expect()).isEqualTo("DENY");

        ApiException ex = catchThrowableOfType(ApiException.class, () -> guard.validate(sample.sql(), sample.dialect()));
        assertThat(ex).as("Expected %s to be rejected", path.getFileName()).isNotNull();

        ErrorCode expectedCode = ErrorCode.valueOf(sample.header("errorCode"));
        assertThat(ex.code()).isEqualTo(expectedCode);

        if (expectedCode == ErrorCode.SQL_NOT_ALLOWED) {
            assertThat(ex.details()).isInstanceOf(SqlNotAllowedDetails.class);
            SqlNotAllowedDetails details = (SqlNotAllowedDetails) ex.details();
            SqlNotAllowedReason expectedReason = SqlNotAllowedReason.valueOf(sample.header("reason"));
            assertThat(details.reason()).isEqualTo(expectedReason);

            if (expectedReason == SqlNotAllowedReason.FUNCTION_NOT_ALLOWED) {
                assertThat(details.function()).isEqualTo(sample.header("function"));
            } else {
                assertThat(details.function()).isNull();
            }
            if (expectedReason == SqlNotAllowedReason.UNSUPPORTED_SYNTAX) {
                assertThat(details.line()).isNotNull().isGreaterThanOrEqualTo(1);
                assertThat(details.column()).isNotNull().isGreaterThanOrEqualTo(1);
            }
        }
    }

    private static List<Path> listSqlFiles(Path dir) throws IOException {
        try (Stream<Path> stream = Files.list(dir)) {
            return stream
                    .filter(p -> p.getFileName().toString().endsWith(".sql"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        }
    }

    private static Sample parseSample(Path path) throws IOException {
        String content = Files.readString(path, StandardCharsets.UTF_8);
        int sep = content.indexOf("\n---\n");
        assertThat(sep).as("Sample %s must contain --- header separator", path).isPositive();

        String headerPart = content.substring(0, sep);
        String sql = content.substring(sep + "\n---\n".length());
        // Strip only the single trailing file newline added on save
        if (sql.endsWith("\n")) {
            sql = sql.substring(0, sql.length() - 1);
        }

        Map<String, String> headers = new HashMap<>();
        for (String line : headerPart.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            assertThat(trimmed).startsWith("#");
            int colon = trimmed.indexOf(':');
            assertThat(colon).isPositive();
            String key = trimmed.substring(1, colon).trim();
            String value = trimmed.substring(colon + 1).trim();
            headers.put(key, value);
        }
        return new Sample(
                DatabaseKind.valueOf(headers.get("dialect")),
                headers.get("expect"),
                headers,
                sql);
    }

    private record Sample(DatabaseKind dialect, String expect, Map<String, String> headers, String sql) {
        String header(String key) {
            String value = headers.get(key);
            assertThat(value).as("Missing header '%s'", key).isNotNull();
            return value;
        }
    }
}
