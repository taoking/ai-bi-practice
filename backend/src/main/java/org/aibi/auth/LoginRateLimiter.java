package org.aibi.auth;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalLong;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;

/**
 * In-memory login failure counters (PRD US-04, ADR-004 rule 12, 架构 §2.5.2 {@code LoginRateLimiter}).
 *
 * <p>Two dimensions, each a sliding window of length {@code W}: (username, IP) with threshold 5 and IP alone
 * with threshold 20 by default. There is deliberately no username-only dimension, so nobody can lock out
 * {@code admin} for everyone.
 * <ul>
 *   <li>A key's failures older than {@code now - W} do not count; at most "threshold" timestamps are kept.</li>
 *   <li>When a key reaches its threshold within {@code W}, it is locked until that failure + {@code W}.
 *       While locked every login for the key is rejected (429), even with the right password; rejected
 *       requests are not checked, not counted and do not extend the lock.</li>
 *   <li>After the lock ends the key starts from zero.</li>
 *   <li>A successful login clears the (username, IP) key; the IP key is kept.</li>
 * </ul>
 * Counters live in memory and are lost on restart (single instance, known limitation). Correctness only
 * depends on the timestamps stored in each entry; Caffeine's expiry just frees memory.
 */
class LoginRateLimiter {

    private final Clock clock;
    private final FailureWindow perUserIp;
    private final FailureWindow perIp;

    LoginRateLimiter(LoginProperties properties, Clock clock) {
        this.clock = clock;
        this.perUserIp = new FailureWindow(properties.maxFailuresPerUserIp(), properties.window(), clock);
        this.perIp = new FailureWindow(properties.maxFailuresPerIp(), properties.window(), clock);
    }

    /**
     * Seconds until the later of the two locks ends (rounded up, at least 1), or empty when the login may
     * proceed.
     *
     * @param username as typed; compared ignoring case
     */
    OptionalLong retryAfterSeconds(String username, String ip) {
        Instant now = clock.instant();
        Optional<Instant> userIpLock = perUserIp.lockedUntil(userIpKey(username, ip), now);
        Optional<Instant> ipLock = perIp.lockedUntil(ip, now);
        Optional<Instant> later = userIpLock.isEmpty() ? ipLock
                : ipLock.isEmpty() ? userIpLock
                : Optional.of(userIpLock.get().isAfter(ipLock.get()) ? userIpLock.get() : ipLock.get());
        return later.map(until -> OptionalLong.of(ceilSeconds(Duration.between(now, until))))
                .orElse(OptionalLong.empty());
    }

    /** Wrong password or unknown username: counts in both dimensions. */
    void recordFailure(String username, String ip) {
        Instant now = clock.instant();
        perUserIp.recordFailure(userIpKey(username, ip), now);
        perIp.recordFailure(ip, now);
    }

    /** Successful login: clears the (username, IP) failures only. */
    void recordSuccess(String username, String ip) {
        perUserIp.clear(userIpKey(username, ip));
    }

    static String userIpKey(String username, String ip) {
        return username.toLowerCase(Locale.ROOT) + "\u0000" + ip;
    }

    private static long ceilSeconds(Duration duration) {
        long seconds = duration.getSeconds() + (duration.getNano() > 0 ? 1 : 0);
        return Math.max(1, seconds);
    }

    /** One dimension: failure timestamps and lock per key. */
    static final class FailureWindow {

        /** Upper bound of tracked keys, so a flood of distinct usernames or IPs cannot exhaust memory. */
        static final long MAX_KEYS = 100_000;

        private final int threshold;
        private final Duration window;
        private final Cache<String, Entry> entries;

        FailureWindow(int threshold, Duration window, Clock clock) {
            this.threshold = threshold;
            this.window = window;
            this.entries = Caffeine.newBuilder()
                    .maximumSize(MAX_KEYS)
                    // Not expireAfterWrite: every write would restart the timer, which is not the window.
                    .expireAfter(new Expiry<String, Entry>() {
                        @Override
                        public long expireAfterCreate(String key, Entry value, long currentTime) {
                            return nanosUntil(value.expiresAt(window), clock);
                        }

                        @Override
                        public long expireAfterUpdate(String key, Entry value, long currentTime, long currentDuration) {
                            return nanosUntil(value.expiresAt(window), clock);
                        }

                        @Override
                        public long expireAfterRead(String key, Entry value, long currentTime, long currentDuration) {
                            return currentDuration;
                        }
                    })
                    .build();
        }

        Optional<Instant> lockedUntil(String key, Instant now) {
            Entry entry = entries.getIfPresent(key);
            return entry != null && entry.lockedAt(now) ? Optional.of(entry.lockedUntil()) : Optional.empty();
        }

        void recordFailure(String key, Instant now) {
            entries.asMap().compute(key, (k, old) -> {
                if (old != null && old.lockedAt(now)) {
                    // Only a concurrent request can get here: keep the lock as it is.
                    return old;
                }
                // No entry, or a lock that has ended: start from zero.
                List<Instant> recent = new ArrayList<>();
                if (old != null && old.lockedUntil() == null) {
                    Instant windowStart = now.minus(window);
                    old.failures().stream().filter(t -> t.isAfter(windowStart)).forEach(recent::add);
                }
                recent.add(now);
                while (recent.size() > threshold) {
                    recent.removeFirst();
                }
                Instant lockedUntil = recent.size() >= threshold ? now.plus(window) : null;
                return new Entry(List.copyOf(recent), lockedUntil);
            });
        }

        void clear(String key) {
            entries.invalidate(key);
        }

        private static long nanosUntil(Instant instant, Clock clock) {
            return Math.max(0, Duration.between(clock.instant(), instant).toNanos());
        }
    }

    /**
     * @param failures    failure times, oldest first, at most "threshold" of them
     * @param lockedUntil end of the lock, or {@code null} when the key is not locked
     */
    record Entry(List<Instant> failures, Instant lockedUntil) {

        boolean lockedAt(Instant now) {
            return lockedUntil != null && now.isBefore(lockedUntil);
        }

        Instant expiresAt(Duration window) {
            Instant windowEnd = failures.getLast().plus(window);
            return lockedUntil != null && lockedUntil.isAfter(windowEnd) ? lockedUntil : windowEnd;
        }
    }
}
