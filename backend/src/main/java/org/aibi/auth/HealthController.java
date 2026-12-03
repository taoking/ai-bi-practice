package org.aibi.auth;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import org.aibi.common.security.PublicEndpoint;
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
 *
 * <p>At most one probe runs at a time (single flight): requests arriving while a probe is still running
 * wait for that probe instead of starting another. The endpoint is public, so without this every request
 * during a database outage would leave one more thread waiting in the pool for up to 30 s.
 *
 * <p>A shared probe is given up after {@link #PROBE_MAX_LIFETIME} (PR #59 review, #60). When packets to the
 * database are silently dropped, the statement timeout cannot help: its cancel request goes over the same dead
 * network, and the probe would hang until the operating system's TCP timeout (often 15 minutes or more), with
 * every health check joining it and reporting DOWN long after the database is back. After the lifetime the
 * next request starts a fresh probe; the abandoned one keeps its virtual thread until the socket fails.
 */
@RestController
public class HealthController {

    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(2);
    static final Duration PROBE_MAX_LIFETIME = Duration.ofSeconds(5);
    private static final Executor PROBE_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    private final JdbcTemplate jdbc;
    private final Duration timeout;
    private final Duration maxLifetime;
    private final AtomicReference<CompletableFuture<Integer>> running = new AtomicReference<>();

    @Autowired
    public HealthController(JdbcTemplate jdbc) {
        this(jdbc, PROBE_TIMEOUT, PROBE_MAX_LIFETIME);
    }

    HealthController(JdbcTemplate jdbc, Duration timeout) {
        this(jdbc, timeout, PROBE_MAX_LIFETIME);
    }

    HealthController(JdbcTemplate jdbc, Duration timeout, Duration maxLifetime) {
        this.jdbc = new JdbcTemplate(jdbc.getDataSource());
        this.jdbc.setQueryTimeout((int) Math.max(1, timeout.toSeconds()));
        this.timeout = timeout;
        this.maxLifetime = maxLifetime;
    }

    @PublicEndpoint
    @GetMapping("/api/health")
    public ResponseEntity<HealthStatus> health() {
        try {
            probe().get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            return ResponseEntity.ok(HealthStatus.UP);
        } catch (TimeoutException | ExecutionException e) {
            // A timed-out probe keeps running and stays shared until it finishes or reaches its maximum lifetime.
            return down();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return down();
        }
    }

    /** The running probe, or a new one if none is running. */
    private CompletableFuture<Integer> probe() {
        while (true) {
            CompletableFuture<Integer> current = running.get();
            if (current != null && !current.isDone()) {
                return current;
            }
            CompletableFuture<Integer> fresh = new CompletableFuture<>();
            // Completes the shared future exceptionally after the lifetime, so isDone() lets the next request
            // start over even if the JDBC call never returns.
            fresh.orTimeout(maxLifetime.toMillis(), TimeUnit.MILLISECONDS);
            if (running.compareAndSet(current, fresh)) {
                PROBE_EXECUTOR.execute(() -> {
                    try {
                        fresh.complete(jdbc.queryForObject("SELECT 1", Integer.class));
                    } catch (Throwable t) {
                        fresh.completeExceptionally(t);
                    }
                });
                return fresh;
            }
        }
    }

    private static ResponseEntity<HealthStatus> down() {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(HealthStatus.DOWN);
    }

    /** openapi {@code HealthStatus}: {@code {"status":"UP"}} or {@code {"status":"DOWN"}}, nothing else. */
    public record HealthStatus(String status) {

        static final HealthStatus UP = new HealthStatus("UP");
        static final HealthStatus DOWN = new HealthStatus("DOWN");
    }
}
