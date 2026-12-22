package org.aibi.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import org.aibi.TestcontainersConfig;
import org.aibi.support.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.config.FixedRateTask;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.scheduling.config.ScheduledTaskHolder;

import tools.jackson.databind.json.JsonMapper;

/**
 * The purge on postgres:18.7 with {@code BI_AUDIT_RETENTION_DAYS=30} (架构 §2.13.4, PRD US-93). A real port, because
 * the default mock environment puts a mock request on the test thread, which the scheduler's thread never has.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "BI_AUDIT_RETENTION_DAYS=30")
@Import({TestcontainersConfig.class, AuditPurgeJobIT.ClockConfig.class})
class AuditPurgeJobIT {

    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");
    private static final Instant CUTOFF = NOW.minus(Duration.ofDays(30));

    @Autowired
    AuditPurgeJob job;

    @Autowired
    ScheduledTaskHolder scheduled;

    @Autowired
    JdbcClient jdbc;

    @BeforeEach
    void reset() {
        jdbc.sql("TRUNCATE audit_log").update();
    }

    @Test
    void runsTenMinutesAfterStartAndThenDaily() {
        List<FixedRateTask> tasks = scheduled.getScheduledTasks().stream().map(ScheduledTask::getTask)
                .filter(FixedRateTask.class::isInstance).map(FixedRateTask.class::cast).toList();

        assertThat(tasks).singleElement().satisfies(task -> {
            assertThat(task.toString()).contains("AuditPurgeJob.run");
            assertThat(task.getInitialDelayDuration()).isEqualTo(Duration.ofMinutes(10));
            assertThat(task.getIntervalDuration()).isEqualTo(Duration.ofHours(24));
        });
    }

    @Test
    void deletesOnlyRowsBeforeTheCutoffAndAuditsItself() {
        insert("before", CUTOFF.minus(1, ChronoUnit.MICROS));
        insert("long-before", CUTOFF.minus(Duration.ofDays(400)));
        insert("at-cutoff", CUTOFF);
        insert("after", CUTOFF.plus(1, ChronoUnit.MICROS));

        job.run();

        assertThat(requestIds()).containsExactly("after", "at-cutoff");
        Map<String, Object> purged = jdbc.sql("SELECT * FROM audit_log WHERE action = 'AUDIT_PURGED'").query()
                .singleRow();
        assertThat(purged).containsEntry("actor_type", "SYSTEM").containsEntry("actor_id", null)
                .containsEntry("target_type", null).containsEntry("client_ip", null).containsEntry("request_id", null);
        assertThat(JsonMapper.builder().build().readTree(purged.get("details").toString()))
                .isEqualTo(JsonMapper.builder().build().readTree("""
                        {"retentionDays": 30, "cutoff": "2026-11-22T10:00:00Z", "rowCount": 2}"""));

        // Nothing is left to delete, so the next run writes no second row.
        job.run();
        assertThat(purgedRows()).isEqualTo(1);
    }

    @Test
    void nothingExpiredWritesNoRow() {
        insert("at-cutoff", CUTOFF);

        job.run();

        assertThat(requestIds()).containsExactly("at-cutoff");
        assertThat(purgedRows()).isZero();
    }

    @Test
    void deletesMoreRowsThanOneBatch() {
        int expired = AuditPurgeJob.BATCH_SIZE + 1;
        jdbc.sql("""
                INSERT INTO audit_log (occurred_at, action, actor_type, details)
                SELECT ?::timestamptz - n * interval '1 second', 'LOGIN_FAILED', 'ANONYMOUS', '{}'
                  FROM generate_series(1, ?) n""").params(CUTOFF.atOffset(ZoneOffset.UTC), expired).update();
        insert("at-cutoff", CUTOFF);

        job.run();

        assertThat(requestIds()).containsExactly("at-cutoff");
        assertThat(jdbc.sql("SELECT count(*) FROM audit_log").query(Integer.class).single()).isEqualTo(2);
        assertThat(jdbc.sql("SELECT (details->>'rowCount')::int FROM audit_log WHERE action = 'AUDIT_PURGED'")
                .query(Integer.class).single()).isEqualTo(expired);
    }

    @Test
    void oneBatchTakesTheOldestRowsFirst(@Autowired AuditQueries queries) {
        insert("newer", CUTOFF.minusSeconds(1));
        insert("oldest", CUTOFF.minusSeconds(3));
        insert("older", CUTOFF.minusSeconds(2));

        assertThat(queries.deleteBatchBefore(CUTOFF, 2)).isEqualTo(2);

        assertThat(requestIds()).containsExactly("newer");
    }

    @Test
    void deletesNothingWhenThePurgeCannotBeAudited() {
        insert("expired", CUTOFF.minusSeconds(1));
        jdbc.sql("ALTER TABLE audit_log ADD CONSTRAINT ck_test_no_purge CHECK (action <> 'AUDIT_PURGED')").update();
        try {
            job.run();
            assertThat(requestIds()).containsExactly("expired");
            assertThat(purgedRows()).isZero();
        } finally {
            jdbc.sql("ALTER TABLE audit_log DROP CONSTRAINT ck_test_no_purge").update();
        }

        // The next run catches up.
        job.run();
        assertThat(requestIds()).isEmpty();
        assertThat(purgedRows()).isEqualTo(1);
    }

    private void insert(String requestId, Instant occurredAt) {
        jdbc.sql("""
                INSERT INTO audit_log (occurred_at, action, actor_type, request_id, details)
                VALUES (?, 'LOGIN_FAILED', 'ANONYMOUS', ?, '{}')""")
                .params(occurredAt.atOffset(ZoneOffset.UTC), requestId).update();
    }

    private List<String> requestIds() {
        return jdbc.sql("SELECT request_id FROM audit_log WHERE request_id IS NOT NULL ORDER BY request_id")
                .query(String.class).list();
    }

    private int purgedRows() {
        return jdbc.sql("SELECT count(*) FROM audit_log WHERE action = 'AUDIT_PURGED'").query(Integer.class).single();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockConfig {

        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock(NOW);
        }
    }
}
