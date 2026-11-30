package org.aibi.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class HealthControllerTest {

    @Test
    void reportsDownWhenMetadbRefusesConnections() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        when(dataSource.getConnection()).thenThrow(new SQLException("connection refused"));

        var response = new HealthController(new JdbcTemplate(dataSource)).health();

        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getBody()).isEqualTo(Map.of("status", "DOWN"));
    }

    @Test
    void reportsDownWithinTimeoutWhenBorrowingAConnectionHangs() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        when(dataSource.getConnection()).thenAnswer(invocation -> {
            Thread.sleep(10_000);
            return mock(Connection.class);
        });
        var controller = new HealthController(new JdbcTemplate(dataSource), Duration.ofMillis(300));

        long started = System.nanoTime();
        var response = controller.health();
        Duration elapsed = Duration.ofNanos(System.nanoTime() - started);

        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(elapsed).isLessThan(Duration.ofSeconds(2));
    }
}
