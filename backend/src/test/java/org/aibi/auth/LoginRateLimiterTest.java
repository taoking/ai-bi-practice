package org.aibi.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.OptionalLong;

import org.aibi.support.MutableClock;
import org.junit.jupiter.api.Test;

/** PRD US-04 semantics of 架构 §2.5.2 {@code LoginRateLimiter}, with a hand-moved clock. */
class LoginRateLimiterTest {

    private static final String IP = "198.51.100.1";
    private static final String OTHER_IP = "198.51.100.2";

    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-01T08:00:00Z"));
    /** The production defaults: 5 per (username, IP), 20 per IP, 15 minutes. */
    private final LoginRateLimiter limiter = new LoginRateLimiter(new LoginProperties(5, 20, 15), clock);

    @Test
    void fifthFailureLocksTheUserIpPairForTheWholeWindow() {
        fail("admin", IP, 4);
        assertThat(limiter.retryAfterSeconds("admin", IP)).isEmpty();

        fail("admin", IP, 1);

        assertThat(limiter.retryAfterSeconds("admin", IP)).hasValue(900);
    }

    @Test
    void retryAfterCountsDownFromTheLockingFailureAndRoundsUp() {
        fail("admin", IP, 5);

        clock.advance(Duration.ofSeconds(100).plusMillis(400));

        assertThat(limiter.retryAfterSeconds("admin", IP)).hasValue(800);
        clock.advance(Duration.ofSeconds(799).plusMillis(599));
        assertThat(limiter.retryAfterSeconds("admin", IP)).hasValue(1);
    }

    @Test
    void lockEndsAfterTheWindowAndCountingStartsFromZero() {
        fail("admin", IP, 5);

        clock.advance(Duration.ofMinutes(15));

        assertThat(limiter.retryAfterSeconds("admin", IP)).isEmpty();
        // The failures from before the lock are gone: four new ones do not lock again.
        fail("admin", IP, 4);
        assertThat(limiter.retryAfterSeconds("admin", IP)).isEmpty();
        fail("admin", IP, 1);
        assertThat(limiter.retryAfterSeconds("admin", IP)).hasValue(900);
    }

    @Test
    void failuresOlderThanTheWindowDoNotCount() {
        fail("admin", IP, 4);
        clock.advance(Duration.ofMinutes(15));

        fail("admin", IP, 1);

        assertThat(limiter.retryAfterSeconds("admin", IP)).isEmpty();
    }

    @Test
    void windowSlides() {
        fail("admin", IP, 2);
        clock.advance(Duration.ofMinutes(10));
        fail("admin", IP, 2);
        clock.advance(Duration.ofMinutes(6));

        // The first two are older than 15 minutes now: 2 + 1 = 3 within the window.
        fail("admin", IP, 1);
        assertThat(limiter.retryAfterSeconds("admin", IP)).isEmpty();
        fail("admin", IP, 2);
        assertThat(limiter.retryAfterSeconds("admin", IP)).hasValue(900);
    }

    @Test
    void otherIpIsNotAffectedByAUserIpLock() {
        fail("admin", IP, 5);

        assertThat(limiter.retryAfterSeconds("admin", OTHER_IP)).isEmpty();
        assertThat(limiter.retryAfterSeconds("someone", IP)).isEmpty();
    }

    @Test
    void usernameIsComparedIgnoringCase() {
        fail("Admin", IP, 2);
        fail("ADMIN", IP, 3);

        assertThat(limiter.retryAfterSeconds("admin", IP)).hasValue(900);
    }

    @Test
    void twentyFailuresFromOneIpLockTheIpForAllUsernames() {
        for (int i = 0; i < 20; i++) {
            fail("user" + i, IP, 1);
        }

        assertThat(limiter.retryAfterSeconds("never-tried", IP)).hasValue(900);
        assertThat(limiter.retryAfterSeconds("never-tried", OTHER_IP)).isEmpty();
    }

    @Test
    void successClearsTheUserIpFailuresButNotTheIpFailures() {
        fail("admin", IP, 4);

        limiter.recordSuccess("admin", IP);

        fail("admin", IP, 4);
        assertThat(limiter.retryAfterSeconds("admin", IP)).isEmpty();
        // The IP still has all 8 failures: 12 more make 20.
        for (int i = 0; i < 12; i++) {
            fail("other" + i, IP, 1);
        }
        assertThat(limiter.retryAfterSeconds("someone", IP)).hasValue(900);
    }

    @Test
    void successDoesNotLiftALockOfTheIp() {
        for (int i = 0; i < 20; i++) {
            fail("user" + i, IP, 1);
        }

        limiter.recordSuccess("admin", IP);

        assertThat(limiter.retryAfterSeconds("admin", IP)).hasValue(900);
    }

    @Test
    void retryAfterIsTheLaterOfBothLocks() {
        fail("admin", IP, 5);
        clock.advance(Duration.ofMinutes(5));
        for (int i = 0; i < 15; i++) {
            fail("user" + i, IP, 1);
        }
        clock.advance(Duration.ofMinutes(1));

        // (admin, IP) is locked for 9 more minutes, the IP for 14.
        assertThat(limiter.retryAfterSeconds("admin", IP)).hasValue(14 * 60);
        assertThat(limiter.retryAfterSeconds("admin", OTHER_IP)).isEmpty();
    }

    @Test
    void failureWhileLockedDoesNotExtendTheLock() {
        fail("admin", IP, 5);
        clock.advance(Duration.ofMinutes(5));

        // Only a concurrent request can record a failure on a locked key.
        fail("admin", IP, 1);

        assertThat(limiter.retryAfterSeconds("admin", IP)).hasValue(600);
    }

    @Test
    void thresholdsComeFromTheProperties() {
        LoginRateLimiter small = new LoginRateLimiter(new LoginProperties(2, 3, 1), clock);
        small.recordFailure("admin", IP);
        small.recordFailure("admin", IP);

        assertThat(small.retryAfterSeconds("admin", IP)).isEqualTo(OptionalLong.of(60));
    }

    private void fail(String username, String ip, int times) {
        for (int i = 0; i < times; i++) {
            limiter.recordFailure(username, ip);
        }
    }
}
