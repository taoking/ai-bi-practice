package org.aibi.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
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
        assertThat(response.getBody()).isEqualTo(new HealthController.HealthStatus("DOWN"));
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

    /**
     * #60 (PR #59 review): a probe that never returns (network black hole, the cancel request cannot get
     * through) is given up after its maximum lifetime; the next request starts a fresh probe, which reports UP
     * as soon as the database answers again.
     */
    @Test
    void aProbeThatNeverReturnsIsAbandonedAfterItsLifetime() throws Exception {
        CountDownLatch never = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        DataSource dataSource = mock(DataSource.class);
        Connection healthy = healthyConnection();
        when(dataSource.getConnection()).thenAnswer(invocation -> {
            if (calls.incrementAndGet() == 1) {
                never.await();
                throw new SQLException("unreachable");
            }
            return healthy;
        });
        var controller = new HealthController(new JdbcTemplate(dataSource), Duration.ofMillis(100), Duration.ofMillis(500));

        try {
            assertThat(controller.health().getStatusCode().value()).isEqualTo(503);
            // Within the lifetime the hanging probe is still shared.
            assertThat(controller.health().getStatusCode().value()).isEqualTo(503);
            assertThat(calls).hasValue(1);

            Thread.sleep(600);

            var response = controller.health();
            assertThat(response.getStatusCode().value()).isEqualTo(200);
            assertThat(response.getBody()).isEqualTo(new HealthController.HealthStatus("UP"));
            assertThat(calls).hasValue(2);
        } finally {
            never.countDown();
        }
    }

    /** Answers {@code SELECT 1} with 1, the way JdbcTemplate reads it. */
    private static Connection healthyConnection() throws SQLException {
        ResultSetMetaData metaData = mock(ResultSetMetaData.class);
        when(metaData.getColumnCount()).thenReturn(1);
        ResultSet resultSet = mock(ResultSet.class);
        when(resultSet.next()).thenReturn(true, false);
        when(resultSet.getMetaData()).thenReturn(metaData);
        when(resultSet.getInt(1)).thenReturn(1);
        when(resultSet.getObject(1)).thenReturn(1);
        Statement statement = mock(Statement.class);
        when(statement.executeQuery("SELECT 1")).thenReturn(resultSet);
        Connection connection = mock(Connection.class);
        when(connection.createStatement()).thenReturn(statement);
        return connection;
    }
}
