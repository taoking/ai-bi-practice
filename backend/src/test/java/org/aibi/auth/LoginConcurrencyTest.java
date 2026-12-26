package org.aibi.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.time.ServerTimeZone;
import org.aibi.support.MutableClock;
import org.aibi.user.api.AuthInfo;
import org.aibi.user.api.LockedUser;
import org.aibi.user.api.LoginCheck;
import org.aibi.user.api.UserDirectory;
import org.aibi.user.api.UserProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * PR #63 review: parallel logins cannot try more passwords than the threshold (PRD US-04). The password check
 * is held open by a latch, so every request is in flight at the same time; only "threshold" of them may reach
 * {@link UserDirectory#checkLogin}, the rest get 429 at once. Thresholds: 3 per (username, IP), 4 per IP.
 */
class LoginConcurrencyTest {

    private static final String IP = "198.51.100.7";
    private static final int REQUESTS = 10;

    private final BlockingDirectory users = new BlockingDirectory();
    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-01T08:00:00Z"));
    private final LoginProperties limits = new LoginProperties(3, 4, 15);
    private final AuthService auth = new AuthService(users, new LoginRateLimiter(limits, clock),
            new LoginAudit(new RecordingAuditRecorder(), limits, clock), SecurityConfig.csrfTokenRepository(false), clock,
            new ServerTimeZone(ZoneId.of("Asia/Shanghai")), "BI_SESSION", false);
    private final ExecutorService pool = Executors.newFixedThreadPool(REQUESTS);

    @AfterEach
    void stop() {
        users.open.countDown();
        pool.shutdownNow();
    }

    @Test
    void sameUsernameAndIpReachThePasswordCheckAtMostThreeTimes() throws Exception {
        List<ErrorCode> codes = loginInParallel(i -> "admin");

        assertThat(users.calls).hasValue(3);
        assertThat(codes).filteredOn(ErrorCode.BAD_CREDENTIALS::equals).hasSize(3);
        assertThat(codes).filteredOn(ErrorCode.LOGIN_RATE_LIMITED::equals).hasSize(REQUESTS - 3);
        // The three failures locked the pair: the next one is 429 for the whole window.
        assertThat(code(() -> login("admin"))).isEqualTo(ErrorCode.LOGIN_RATE_LIMITED);
        assertThat(users.calls).hasValue(3);
    }

    @Test
    void oneIpReachesThePasswordCheckAtMostFourTimesAcrossUsernames() throws Exception {
        List<ErrorCode> codes = loginInParallel(i -> "user" + i);

        assertThat(users.calls).hasValue(4);
        assertThat(codes).filteredOn(ErrorCode.BAD_CREDENTIALS::equals).hasSize(4);
        assertThat(codes).filteredOn(ErrorCode.LOGIN_RATE_LIMITED::equals).hasSize(REQUESTS - 4);
        assertThat(code(() -> login("someone-else"))).isEqualTo(ErrorCode.LOGIN_RATE_LIMITED);
        assertThat(users.calls).hasValue(4);
    }

    /** Starts all logins, waits until the granted ones block in checkLogin and the others are answered, then lets go. */
    private List<ErrorCode> loginInParallel(IntFunction<String> username) throws Exception {
        CountDownLatch finished = new CountDownLatch(REQUESTS);
        List<Future<ErrorCode>> results = new ArrayList<>();
        for (int i = 0; i < REQUESTS; i++) {
            String name = username.apply(i);
            results.add(pool.submit(() -> {
                ErrorCode code = code(() -> login(name));
                finished.countDown();
                return code;
            }));
        }
        // Everything not let through finishes while the others are still inside the password check.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (users.calls.get() + (REQUESTS - finished.getCount()) < REQUESTS && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertThat(users.waiting.get()).as("requests held in the password check").isEqualTo(users.calls.get());
        users.open.countDown();
        List<ErrorCode> codes = new ArrayList<>();
        for (Future<ErrorCode> result : results) {
            codes.add(result.get(10, TimeUnit.SECONDS));
        }
        return codes;
    }

    private void login(String username) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/auth/login");
        request.setRemoteAddr(IP);
        auth.login(new LoginRequest(username, "Wrong-pass-1"), request, new MockHttpServletResponse());
    }

    private static ErrorCode code(Runnable login) {
        try {
            login.run();
            return null;
        } catch (ApiException e) {
            return e.code();
        }
    }

    /** Every password is wrong; each check waits until the test opens the latch. */
    static final class BlockingDirectory implements UserDirectory {

        final CountDownLatch open = new CountDownLatch(1);
        final AtomicInteger calls = new AtomicInteger();
        final AtomicInteger waiting = new AtomicInteger();

        @Override
        public LoginCheck checkLogin(String username, String rawPassword) {
            calls.incrementAndGet();
            waiting.incrementAndGet();
            try {
                open.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                waiting.decrementAndGet();
            }
            return LoginCheck.BAD_CREDENTIALS;
        }

        @Override
        public Optional<AuthInfo> findAuthInfo(long id) {
            return Optional.empty();
        }

        @Override
        public Optional<UserProfile> findProfile(long id) {
            return Optional.empty();
        }

        @Override
        public java.util.Map<Long, String> findDisplayNames(java.util.Collection<Long> ids) {
            return java.util.Map.of();
        }

        @Override
        public java.util.Map<Long, LockedUser> lockForGrant(java.util.Collection<Long> ids) {
            throw new UnsupportedOperationException();
        }
    }
}
