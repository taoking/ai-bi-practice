package org.aibi.query.result;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.stream.Stream;

import org.aibi.common.type.DataType;
import org.aibi.datasource.api.DatabaseKind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Bind values as text, JSON form and redaction of the "view SQL" result (架构 §2.6.4, openapi.yaml GeneratedSql). */
class GeneratedSqlTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String SECRET = "SECRET_CUSTOMER_PHONE_13800138000";

    static Stream<Arguments> boundValues() {
        return Stream.of(
                Arguments.of("华东", DataType.STRING, "华东"),
                Arguments.of("%50!%%", DataType.STRING, "%50!%%"),
                Arguments.of("", DataType.STRING, ""),
                Arguments.of(Long.MAX_VALUE, DataType.INTEGER, "9223372036854775807"),
                Arguments.of(new BigDecimal("12345678901234567890.123456789012345678"), DataType.DECIMAL,
                        "12345678901234567890.123456789012345678"),
                Arguments.of(new BigDecimal("1E+20"), DataType.DECIMAL, "100000000000000000000"),
                Arguments.of(new BigDecimal("1.234E-7"), DataType.DECIMAL, "0.0000001234"),
                Arguments.of(new BigDecimal("1.50"), DataType.DECIMAL, "1.50"),
                Arguments.of(true, DataType.BOOLEAN, "true"),
                Arguments.of(false, DataType.BOOLEAN, "false"),
                Arguments.of(LocalDate.of(2026, 1, 5), DataType.DATE, "2026-01-05"),
                Arguments.of(LocalDateTime.of(2026, 1, 5, 0, 0), DataType.DATETIME, "2026-01-05T00:00:00"),
                Arguments.of(LocalDateTime.of(2026, 1, 5, 8, 9, 7), DataType.DATETIME, "2026-01-05T08:09:07"),
                Arguments.of(LocalDateTime.of(9999, 12, 31, 23, 59, 59, 999_999_000), DataType.DATETIME,
                        "9999-12-31T23:59:59.999999"));
    }

    @ParameterizedTest
    @MethodSource("boundValues")
    void everyBindValueTypeBecomesTextWithoutLosingDigits(Object bound, DataType type, String text) {
        assertThat(GeneratedSqlParam.of(3, bound)).isEqualTo(new GeneratedSqlParam(3, type, text));
    }

    @Test
    void otherTypesAndIndexZeroAreRejectedWithoutTheValue() {
        OffsetDateTime unsupported = OffsetDateTime.parse("2026-01-05T08:09:07Z");
        assertThatThrownBy(() -> GeneratedSqlParam.of(1, unsupported)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("OffsetDateTime").hasMessageNotContaining("2026");
        assertThatThrownBy(() -> GeneratedSqlParam.of(0, SECRET)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining(SECRET);
    }

    /** Written out in full these would need up to 2 GB; no supported database stores them. */
    @ParameterizedTest
    @ValueSource(strings = {"1e999999999", "1e-999999999", "1e131073"})
    void aDecimalNoDatabaseCanStoreIsNotWrittenOut(String number) {
        assertThatThrownBy(() -> GeneratedSqlParam.of(1, new BigDecimal(number)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("out of range");
    }

    @Test
    void theLargestPgNumericIsWrittenOut() {
        assertThat(GeneratedSqlParam.of(1, new BigDecimal("1e131071")).value()).hasSize(131_072);
    }

    @Test
    void jsonHasTheContractFieldsAndIgnoredFilterIdsOnlyWhenSet() {
        GeneratedSql plain = new GeneratedSql("SELECT ?", List.of(GeneratedSqlParam.of(1, 9007199254740993L)),
                DatabaseKind.MARIADB, "Asia/Shanghai", 100, "0123456789abcdef");

        assertThat(JSON.readTree(JSON.writeValueAsString(plain))).isEqualTo(JSON.readTree("""
                {"sql": "SELECT ?", "params": [{"index": 1, "type": "INTEGER", "value": "9007199254740993"}],
                 "datasourceType": "MARIADB", "timezone": "Asia/Shanghai", "limit": 100,
                 "sqlSha256": "0123456789abcdef"}
                """));

        JsonNode dashboard = JSON.readTree(JSON.writeValueAsString(plain.withIgnored(List.of("f-1"), List.of(3L))));
        assertThat(dashboard.get("ignoredFilterIds")).isEqualTo(JSON.readTree("[\"f-1\"]"));
        assertThat(dashboard.get("ignoredCrossFilterChartIds")).isEqualTo(JSON.readTree("[3]"));
        assertThat(dashboard.has("additionalStatements")).isFalse();
        GeneratedSql noneIgnored = plain.withIgnored(List.of(), List.of());
        assertThat(JSON.readTree(JSON.writeValueAsString(noneIgnored)).get("ignoredFilterIds"))
                .isEqualTo(JSON.readTree("[]"));
        assertThat(JSON.readTree(JSON.writeValueAsString(noneIgnored)).get("ignoredCrossFilterChartIds"))
                .isEqualTo(JSON.readTree("[]"));
    }

    @Test
    void additionalStatementsHaveTheContractFieldsAndSurviveWithIgnored() {
        GeneratedSqlStatement total = new GeneratedSqlStatement(0, false, "SELECT ?",
                List.of(GeneratedSqlParam.of(1, "华东")), 1, "fedcba9876543210");
        GeneratedSql pivot = new GeneratedSql("SELECT 1", List.of(), DatabaseKind.MYSQL, "UTC", 100,
                "0123456789abcdef", List.of(total), null, null);

        assertThat(JSON.readTree(JSON.writeValueAsString(pivot)).get("additionalStatements"))
                .isEqualTo(JSON.readTree("""
                        [{"rowDimensionCount": 0, "bySeries": false, "sql": "SELECT ?",
                          "params": [{"index": 1, "type": "STRING", "value": "华东"}], "limit": 1,
                          "sqlSha256": "fedcba9876543210"}]"""));
        assertThat(pivot.withIgnored(List.of("f-1"), List.of(3L))).isEqualTo(new GeneratedSql("SELECT 1", List.of(),
                DatabaseKind.MYSQL, "UTC", 100, "0123456789abcdef", List.of(total), List.of("f-1"), List.of(3L)));
    }

    @Test
    void toStringHasOnlyTheLengthAndTheParameterCount() {
        String sql = "SELECT * FROM (SELECT id FROM t WHERE phone = '" + SECRET + "') AS \"t\" WHERE \"id\" = ?";
        GeneratedSqlParam param = GeneratedSqlParam.of(1, SECRET);
        GeneratedSql generated = new GeneratedSql(sql, List.of(param), DatabaseKind.POSTGRESQL, "UTC", 100,
                "0123456789abcdef");

        assertThat(param).hasToString("GeneratedSqlParam[index=1, type=STRING]");
        assertThat(generated).hasToString("GeneratedSql[length=" + sql.length() + ", params=1]");
        assertThat(new GeneratedSqlStatement(1, true, sql, List.of(param), 100, "0123456789abcdef"))
                .hasToString("GeneratedSqlStatement[length=" + sql.length() + ", params=1]");
    }
}
