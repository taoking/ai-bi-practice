package org.aibi.query.result;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

/** {@link ReportKeyDetails} and {@link QueryRowsLimitDetails}: a source that is not known is left out. */
class ReportErrorDetailsTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void keyDetailsNameTheCellAndMaybeTheSource() {
        assertThat(JSON.readTree(JSON.writeValueAsString(
                new ReportKeyDetails(ReportKeyDetails.KEY_COLLATION_MISMATCH, "c-a3", "s2"))))
                .isEqualTo(JSON.readTree(
                        "{\"reason\":\"KEY_COLLATION_MISMATCH\",\"cellId\":\"c-a3\",\"sourceKey\":\"s2\"}"));
        assertThat(JSON.readTree(JSON.writeValueAsString(
                new ReportKeyDetails(ReportKeyDetails.KEY_AMBIGUOUS, "c-a3", null))))
                .isEqualTo(JSON.readTree("{\"reason\":\"KEY_AMBIGUOUS\",\"cellId\":\"c-a3\"}"));
    }

    @Test
    void keyDetailsRefuseOtherReasons() {
        assertThatThrownBy(() -> new ReportKeyDetails("VALUE_NOT_UNIQUE", "c-a3", "s2"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rowsLimitOfASingleSourceHasNoSourceKey() {
        assertThat(new QueryRowsLimitDetails(10).sourceKey()).isNull();
        assertThat(JSON.readTree(JSON.writeValueAsString(new QueryRowsLimitDetails(10))))
                .isEqualTo(JSON.readTree("{\"limit\":\"QUERY_ROWS\",\"max\":10}"));
    }
}
