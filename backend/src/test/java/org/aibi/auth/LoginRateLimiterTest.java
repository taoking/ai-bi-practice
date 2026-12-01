package org.aibi.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.aibi.support.MutableClock;
import org.junit.jupiter.api.Test;

/** PRD US-04 semantics of 架构 §2.5.2 {@code LoginRateLimiter}, with a hand-moved clock. */
class LoginRateLimiterTest {

    private static final String IP = "198.51.100.1";
    private static final String OTHER_IP = "198.51.100.2";

    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-01T08:00:00Z"));
    /** The production defaults: 5 per (username, IP), 20 per IP, 15 minutes. */
    private final LoginRateLimiter limiter = new LoginRateLimiter(new LoginProperties(5, 20, 15), clock);

    // ---- window and lock (sequential) ----------------------------------------------------------

    @Test
    void fifthFailureLocksTheUserIpPairForTheWholeWindow() {
        fail("admin", IP, 4);
        assertThat(retryAfter("admin", IP)).isEmpty();

        fail("admin", IP, 1);

        assertThat(retryAfter("admin", IP)).hasValue(900);
    }

    @Test
    void retryAfterCountsDownFromTheLockingFailureAndRoundsUp() {
        fail("admin", IP, 5);

        clock.advance(Duration.ofSeconds(100).plusMillis(400));

        assertThat(retryAfter("admin", IP)).hasValue(800);
        clock.advance(Duration.ofSeconds(799).plusMillis(599));
        assertThat(retryAfter("admin", IP)).hasValue(1);
    }

    @Test
    void lockEndsAfterTheWindowAndCountingStartsFromZero() {
        fail("admin", IP, 5);

        clock.advance(Duration.ofMinutes(15));

        assertThat(retryAfter("admin", IP)).isEmpty();
        // The failures from before the lock are gone: four new ones do not lock again.
        fail("admin", IP, 4);
        assertThat(retryAfter("admin", IP)).isEmpty();
        fail("admin", IP, 1);
        assertThat(retryAfter("admin", IP)).hasValue(900);
    }

    @Test
    void failuresOlderThanTheWindowDoNotCount() {
        fail("admin", IP, 4);
        clock.advance(Duration.ofMinutes(15));

        fail("admin", IP, 1);

        assertThat(retryAfter("admin", IP)).isEmpty();
    }

    @Test
    void windowSlides() {
        fail("admin", IP, 2);
        clock.advance(Duration.ofMinutes(10));
        fail("admin", IP, 2);
        clock.advance(Duration.ofMinutes(6));

        // The first two are older than 15 minutes now: 2 + 1 = 3 within the window.
        fail("admin", IP, 1);
        assertThat(retryAfter("admin", IP)).isEmpty();
        fail("admin", IP, 2);
        assertThat(retryAfter("admin", IP)).hasValue(900);
    }

    @Test
    void otherIpIsNotAffectedByAUserIpLock() {
        fail("admin", IP, 5);

        assertThat(retryAfter("admin", OTHER_IP)).isEmpty();
        assertThat(retryAfter("someone", IP)).isEmpty();
    }

    @Test
    void usernameIsComparedIgnoringCase() {
        fail("Admin", IP, 2);
        fail("ADMIN", IP, 3);

        assertThat(retryAfter("admin", IP)).hasValue(900);
    }

    @Test
    void twentyFailuresFromOneIpLockTheIpForAllUsernames() {
        for (int i = 0; i < 20; i++) {
            fail("user" + i, IP, 1);
        }

        assertThat(retryAfter("never-tried", IP)).hasValue(900);
        assertThat(retryAfter("never-tried", OTHER_IP)).isEmpty();
    }

    @Test
    void successClearsTheUserIpFailuresButNotTheIpFailures() {
        fail("admin", IP, 4);

        succeed("admin", IP);

        fail("admin", IP, 4);
        assertThat(retryAfter("admin", IP)).isEmpty();
        // The IP still has all 8 failures: 12 more make 20.
        for (int i = 0; i < 12; i++) {
            fail("other" + i, IP, 1);
        }
        assertThat(retryAfter("someone", IP)).hasValue(900);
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
        assertThat(retryAfter("admin", IP)).hasValue(14 * 60);
        assertThat(retryAfter("admin", OTHER_IP)).isEmpty();
    }

    @Test
    void rejectedAttemptsDoNotExtendTheLock() {
        fail("admin", IP, 5);
        clock.advance(Duration.ofMinutes(5));

        for (int i = 0; i < 10; i++) {
            assertThat(limiter.begin("admin", IP).granted()).isFalse();
        }

        assertThat(retryAfter("admin", IP)).hasValue(600);
    }

    @Test
    void thresholdsComeFromTheProperties() {
        LoginRateLimiter small = new LoginRateLimiter(new LoginProperties(2, 3, 1), clock);
        small.failed(small.begin("admin", IP));
        small.failed(small.begin("admin", IP));

        assertThat(small.begin("admin", IP).retryAfterSeconds()).isEqualTo(60);
    }

    // ---- slots: check and reserve in one step (PR #63 review) ---------------------------------

    @Test
    void openAttemptsTakeTheSlotsBeforeAnyFailureIsCounted() {
        List<LoginRateLimiter.Attempt> attempts = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            attempts.add(limiter.begin("admin", IP));
        }

        assertThat(attempts).filteredOn(LoginRateLimiter.Attempt::granted).hasSize(5);
        // No lock yet (the slots may still be given back): come back in a second.
        assertThat(attempts).filteredOn(a -> !a.granted())
                .allSatisfy(a -> assertThat(a.retryAfterSeconds()).isEqualTo(1));

        attempts.stream().filter(LoginRateLimiter.Attempt::granted).forEach(limiter::failed);
        assertThat(retryAfter("admin", IP)).hasValue(900);
    }

    @Test
    void slotsOfFailedAttemptsCountAgainstTheRest() {
        fail("admin", IP, 3);

        assertThat(limiter.begin("admin", IP).granted()).isTrue();
        assertThat(limiter.begin("admin", IP).granted()).isTrue();
        assertThat(limiter.begin("admin", IP).granted()).isFalse();
    }

    @Test
    void abandonedAttemptsGiveTheirSlotsBack() {
        List<LoginRateLimiter.Attempt> attempts = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            attempts.add(limiter.begin("admin", IP));
        }
        attempts.forEach(limiter::abandoned);

        fail("admin", IP, 4);
        assertThat(retryAfter("admin", IP)).isEmpty();
    }

    @Test
    void secondCompletionOfAnAttemptIsIgnored() {
        LoginRateLimiter.Attempt attempt = limiter.begin("admin", IP);
        limiter.failed(attempt);
        limiter.failed(attempt);
        limiter.abandoned(attempt);

        fail("admin", IP, 3);
        // 1 + 3 = 4 failures, and the slot was given back exactly once.
        assertThat(retryAfter("admin", IP)).isEmpty();
    }

    @Test
    void successGivesBackItsSlotAndKeepsTheOthersOpen() {
        List<LoginRateLimiter.Attempt> open = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            open.add(limiter.begin("admin", IP));
        }
        succeed("admin", IP);

        // Still 3 open slots out of 5.
        assertThat(limiter.begin("admin", IP).granted()).isTrue();
        assertThat(limiter.begin("admin", IP).granted()).isTrue();
        assertThat(limiter.begin("admin", IP).granted()).isFalse();
        open.forEach(limiter::abandoned);
    }

    @Test
    void ipSlotsAreLimitedAcrossUsernamesAndARejectedAttemptLeavesNoUserSlot() {
        List<LoginRateLimiter.Attempt> attempts = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            attempts.add(limiter.begin("user" + i, IP));
        }
        assertThat(attempts).allMatch(LoginRateLimiter.Attempt::granted);

        LoginRateLimiter.Attempt twentyFirst = limiter.begin("late", IP);
        assertThat(twentyFirst.granted()).isFalse();
        assertThat(twentyFirst.retryAfterSeconds()).isEqualTo(1);

        attempts.forEach(limiter::abandoned);
        // "late" got its (username, IP) slot back when the IP said no.
        fail("late", IP, 4);
        assertThat(retryAfter("late", IP)).isEmpty();
    }

    /** Real threads: however the requests interleave, at most "threshold" of them reach the password check. */
    @Test
    void parallelAttemptsNeverExceedTheThreshold() throws Exception {
        int threads = 50;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    LoginRateLimiter.Attempt attempt = limiter.begin("admin", IP);
                    if (attempt.granted()) {
                        Thread.sleep(20);
                        limiter.failed(attempt);
                    }
                    return attempt.granted();
                }));
            }
            start.countDown();
            int granted = 0;
            for (Future<Boolean> result : results) {
                granted += result.get() ? 1 : 0;
            }

            assertThat(granted).isEqualTo(5);
            assertThat(retryAfter("admin", IP)).hasValue(900);
        } finally {
            pool.shutdownNow();
        }
    }

    // ---- helpers ------------------------------------------------------------------------------

    /** Empty when a login would be let through (the probe gives its slot back), otherwise Retry-After. */
    private OptionalLong retryAfter(String username, String ip) {
        LoginRateLimiter.Attempt attempt = limiter.begin(username, ip);
        if (attempt.granted()) {
            limiter.abandoned(attempt);
            return OptionalLong.empty();
        }
        return OptionalLong.of(attempt.retryAfterSeconds());
    }

    private void fail(String username, String ip, int times) {
        for (int i = 0; i < times; i++) {
            LoginRateLimiter.Attempt attempt = limiter.begin(username, ip);
            assertThat(attempt.granted()).as("attempt %d for %s", i, username).isTrue();
            limiter.failed(attempt);
        }
    }

    private void succeed(String username, String ip) {
        LoginRateLimiter.Attempt attempt = limiter.begin(username, ip);
        assertThat(attempt.granted()).isTrue();
        limiter.succeeded(attempt);
    }
}
