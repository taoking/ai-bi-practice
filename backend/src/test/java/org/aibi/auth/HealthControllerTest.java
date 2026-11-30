package org.aibi.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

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

    /** PR #44 review: while the database hangs, concurrent and repeated requests share one probe. */
    @Test
    void requestsDuringAHangingProbeShareItInsteadOfStartingMore() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        DataSource dataSource = mock(DataSource.class);
        when(dataSource.getConnection()).thenAnswer(invocation -> {
            release.await(10, TimeUnit.SECONDS);
            throw new SQLException("connection timeout");
        });
        var controller = new HealthController(new JdbcTemplate(dataSource), Duration.ofMillis(200));

        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<CompletableFuture<Integer>> concurrent = IntStream.range(0, 20)
                    .mapToObj(i -> CompletableFuture.supplyAsync(() -> controller.health().getStatusCode().value(), pool))
                    .toList();
            assertThat(concurrent.stream().map(CompletableFuture::join).toList()).containsOnly(503);
        }
        // A later request, after the first ones timed out, still joins the same running probe.
        assertThat(controller.health().getStatusCode().value()).isEqualTo(503);
        verify(dataSource, times(1)).getConnection();

        // Once the probe has finished, the next request starts a fresh one.
        release.countDown();
        for (int i = 0; i < 100 && org.mockito.Mockito.mockingDetails(dataSource).getInvocations().size() < 2; i++) {
            controller.health();
            Thread.sleep(20);
        }
        verify(dataSource, times(2)).getConnection();
    }
}
