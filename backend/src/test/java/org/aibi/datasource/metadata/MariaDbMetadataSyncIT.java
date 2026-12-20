package org.aibi.datasource.metadata;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.time.Duration;

import org.aibi.common.type.DataType;
import org.aibi.datasource.SampleMariaDb;
import org.aibi.datasource.api.DatasourceHandle;
import org.aibi.datasource.pool.DatasourcePoolRegistry;
import org.junit.jupiter.api.Test;

class MariaDbMetadataSyncIT {
    @Test
    void readsSampleTablesAndViewsAndVendorTypes() throws SQLException {
        try (var c = SampleMariaDb.admin(); var s = c.createStatement()) {
            s.execute("CREATE TABLE vendor_types (j JSON, t LONGTEXT, u UUID, a INET4, b INET6)");
            try {
                var snapshot = read(100);
                assertThat(snapshot.truncated()).isFalse();
                assertThat(snapshot.columnCount()).isEqualTo(SampleScripts.expectedColumnCount() + 5);
                for (var table : snapshot.tables()) {
                    assertThat(table.schema()).isEqualTo("sample");
                    if (table.name().equals("vendor_types")) {
                        assertThat(table.columns()).extracting(MetadataSnapshot.Column::dataType)
                                .containsExactly(DataType.STRING, DataType.STRING, DataType.UNKNOWN,
                                        DataType.UNKNOWN, DataType.UNKNOWN);
                    } else {
                        assertThat(table.columns()).extracting(col -> col.dataType().name())
                                .isEqualTo(SampleScripts.systemTypes(table.name(), "mariadb"));
                    }
                }
                assertThat(snapshot.tables()).extracting(MetadataSnapshot.Table::name)
                        .contains("vendor_types", "sales_orders", "slow_view").isSorted();
                var limited = read(2);
                assertThat(limited.truncated()).isTrue();
                assertThat(limited.tables()).isEqualTo(snapshot.tables().subList(0, 2));
            } finally {
                s.execute("DROP TABLE vendor_types");
            }
        }
    }

    private MetadataSnapshot read(int limit) throws SQLException {
        var spec = SampleMariaDb.reader();
        var handle = new DatasourceHandle(1, spec.kind(), spec.timezone(), spec.identity());
        var pools = mock(DatasourcePoolRegistry.class);
        try (var c = SampleMariaDb.open(spec)) {
            c.setAutoCommit(false);
            when(pools.borrow(handle.id())).thenReturn(c);
            return new SourceMetadataReader(pools).read(handle, limit, Deadline.after(Duration.ofSeconds(5)));
        }
    }
}
