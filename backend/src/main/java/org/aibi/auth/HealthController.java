package org.aibi.auth;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * GET /api/health (PRD US-83): UP when the metadata database answers SELECT 1 within 2 seconds.
 *
 * <p>The whole probe is bounded, not just the statement: borrowing a connection from the pool
 * can otherwise block for the pool's connection timeout (30 s by default) when the database is down.
 */
@RestController
public class HealthController {

    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(2);
    private static final Executor PROBE_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    private final JdbcTemplate jdbc;
    private final Duration timeout;

    @Autowired
    public HealthController(JdbcTemplate jdbc) {
        this(jdbc, PROBE_TIMEOUT);
    }

    HealthController(JdbcTemplate jdbc, Duration timeout) {
        this.jdbc = new JdbcTemplate(jdbc.getDataSource());
        this.jdbc.setQueryTimeout((int) Math.max(1, timeout.toSeconds()));
        this.timeout = timeout;
    }

    @GetMapping("/api/health")
    public ResponseEntity<Map<String, String>> health() {
        CompletableFuture<Integer> probe = CompletableFuture.supplyAsync(
                () -> jdbc.queryForObject("SELECT 1", Integer.class), PROBE_EXECUTOR);
        try {
            probe.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            return ResponseEntity.ok(Map.of("status", "UP"));
        } catch (TimeoutException | ExecutionException e) {
            probe.cancel(true);
            return down();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return down();
        }
    }

    private static ResponseEntity<Map<String, String>> down() {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("status", "DOWN"));
    }
}
