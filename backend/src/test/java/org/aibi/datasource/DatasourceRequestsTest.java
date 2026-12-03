package org.aibi.datasource;

import static org.assertj.core.api.Assertions.assertThat;

import org.aibi.datasource.api.DatabaseKind;
import org.junit.jupiter.api.Test;

/** US-10 defaults of a new datasource, and passwords kept out of {@code toString()}. */
class DatasourceRequestsTest {

    @Test
    void portDefaultsByTypeAndTimezoneToUtc() {
        DatasourceRequests.Create create = new DatasourceRequests.Create("n", DatabaseKind.POSTGRESQL, "db", null, "sample",
                "u", "pw", null, null, null);

        assertThat(create.effectivePort()).isEqualTo(5432);
        assertThat(create.effectiveTimezone()).isEqualTo("UTC");
        assertThat(new DatasourceRequests.Create("n", DatabaseKind.MYSQL, "db", null, "sample", "u", "pw", null, null,
                null).effectivePort()).isEqualTo(3306);
    }

    @Test
    void toStringHidesThePassword() {
        DatasourceRequests.Create create = new DatasourceRequests.Create("n", DatabaseKind.POSTGRESQL, "db", 1, "sample",
                "u", "Secret-1", "UTC", null, true);
        DatasourceRequests.Update update = new DatasourceRequests.Update("n", DatabaseKind.POSTGRESQL, "db", 1, "sample",
                "u", "Secret-2", "UTC", null, null, 0L);

        assertThat(create.toString()).doesNotContain("Secret-1");
        assertThat(update.toString()).doesNotContain("Secret-2");
    }
}
