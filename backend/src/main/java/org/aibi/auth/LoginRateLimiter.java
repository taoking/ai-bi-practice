package org.aibi.auth;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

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
 *
 * <p><b>Check and reserve are one atomic step.</b> A login first takes a slot in both keys
 * ({@link #begin}), then checks the password, then turns the slot into a failure ({@link #failed}) or gives it
 * back ({@link #succeeded}, {@link #abandoned}). A key never hands out more slots than
 * {@code threshold - failures in the window}, so parallel requests cannot try more passwords than the
 * threshold allows: once the slots are taken, further requests get 429 at once, with {@code Retry-After: 1}
 * when no lock exists yet (the slots may still be given back).
 *
 * <p>Counters live in memory and are lost on restart (single instance, known limitation). Correctness only
 * depends on what each entry stores; Caffeine's expiry just frees memory.
 */
class LoginRateLimiter {

    private final Clock clock;
    private final FailureWindow perUserIp;
    private final FailureWindow perIp;

    LoginRateLimiter(LoginProperties properties, Clock clock) {
        this.clock = clock;
        this.perUserIp = new FailureWindow(properties.maxFailuresPerUserIp(), properties.window());
        this.perIp = new FailureWindow(properties.maxFailuresPerIp(), properties.window());
    }

    /**
     * Takes a slot in both dimensions, or reports how long to wait. A granted attempt must end with exactly one
     * of {@link #failed}, {@link #succeeded} or {@link #abandoned}; further calls are ignored.
     *
     * @param username as typed; compared ignoring case (ASCII, like the usernames it can match, US-05)
     */
    Attempt begin(String username, String ip) {
        Instant now = clock.instant();
        String userIpKey = userIpKey(username, ip);
        Instant userIpUntil = perUserIp.reserve(userIpKey, now);
        if (userIpUntil != null) {
            Instant ipUntil = perIp.lockedUntil(ip, now);
            Instant until = ipUntil != null && ipUntil.isAfter(userIpUntil) ? ipUntil : userIpUntil;
            return Attempt.rejected(ceilSeconds(Duration.between(now, until)));
        }
        Instant ipUntil = perIp.reserve(ip, now);
        if (ipUntil != null) {
            perUserIp.release(userIpKey);
            return Attempt.rejected(ceilSeconds(Duration.between(now, ipUntil)));
        }
        return new Attempt(userIpKey, ip, 0);
    }

    /** Wrong password or unknown username: the slots become failures in both dimensions. */
    void failed(Attempt attempt) {
        if (attempt.complete()) {
            Instant now = clock.instant();
            perUserIp.fail(attempt.userIpKey, now);
            perIp.fail(attempt.ip, now);
        }
    }

    /** Successful login: clears the (username, IP) failures; the IP slot is given back, its failures stay. */
    void succeeded(Attempt attempt) {
        if (attempt.complete()) {
            perUserIp.clear(attempt.userIpKey);
            perIp.release(attempt.ip);
        }
    }

    /** Not a guess (disabled account with the right password) or an error: both slots are given back. */
    void abandoned(Attempt attempt) {
        if (attempt.complete()) {
            perUserIp.release(attempt.userIpKey);
            perIp.release(attempt.ip);
        }
    }

    /**
     * Java's {@code toLowerCase(Locale.ROOT)}; equal to PostgreSQL's {@code lower()} for the ASCII usernames that
     * can exist (US-05). Other input never matches a user ({@code UserDirectory.checkLogin}).
     */
    static String userIpKey(String username, String ip) {
        return username.toLowerCase(Locale.ROOT) + "\u0000" + ip;
    }

    private static long ceilSeconds(Duration duration) {
        long seconds = duration.getSeconds() + (duration.getNano() > 0 ? 1 : 0);
        return Math.max(1, seconds);
    }

    /** One login attempt: granted (holds a slot in both dimensions) or rejected with a wait time. */
    static final class Attempt {

        private final String userIpKey;
        private final String ip;
        private final long retryAfterSeconds;
        private final AtomicBoolean done = new AtomicBoolean();

        private Attempt(String userIpKey, String ip, long retryAfterSeconds) {
            this.userIpKey = userIpKey;
            this.ip = ip;
            this.retryAfterSeconds = retryAfterSeconds;
        }

        static Attempt rejected(long retryAfterSeconds) {
            Attempt attempt = new Attempt(null, null, retryAfterSeconds);
            attempt.done.set(true);
            return attempt;
        }

        boolean granted() {
            return retryAfterSeconds == 0;
        }

        /** Seconds to wait (at least 1) when rejected; 0 when granted. */
        long retryAfterSeconds() {
            return retryAfterSeconds;
        }

        /** True only for the first completion of a granted attempt. */
        private boolean complete() {
            return done.compareAndSet(false, true);
        }
    }

    /** One dimension: failures, lock and slots in use per key. All changes go through {@code compute}. */
    static final class FailureWindow {

        /** Upper bound of tracked keys, so a flood of distinct usernames or IPs cannot exhaust memory. */
        static final long MAX_KEYS = 100_000;

        private final int threshold;
        private final Duration window;
        private final Cache<String, Entry> entries;

        FailureWindow(int threshold, Duration window) {
            this.threshold = threshold;
            this.window = window;
            this.entries = Caffeine.newBuilder()
                    .maximumSize(MAX_KEYS)
                    // Not expireAfterWrite: every write would restart the timer, which is not the window. The
                    // timer is relative, so Caffeine's own ticker and the application clock need not agree.
                    .expireAfter(new Expiry<String, Entry>() {
                        @Override
                        public long expireAfterCreate(String key, Entry value, long currentTime) {
                            return value.lifetime(window).toNanos();
                        }

                        @Override
                        public long expireAfterUpdate(String key, Entry value, long currentTime, long currentDuration) {
                            return value.lifetime(window).toNanos();
                        }

                        @Override
                        public long expireAfterRead(String key, Entry value, long currentTime, long currentDuration) {
                            return currentDuration;
                        }
                    })
                    .build();
        }

        /** The end of the key's lock, or {@code null} when it is not locked. Read only. */
        Instant lockedUntil(String key, Instant now) {
            Entry entry = entries.getIfPresent(key);
            return entry != null && entry.lockedAt(now) ? entry.lockedUntil() : null;
        }

        /**
         * Atomically checks the key and takes a slot. Returns {@code null} when the slot was taken, otherwise
         * the instant to wait for: the end of the lock, or one second when all slots are in use.
         */
        Instant reserve(String key, Instant now) {
            Instant[] rejectedUntil = new Instant[1];
            entries.asMap().compute(key, (k, old) -> {
                Entry entry = current(old, now);
                if (entry.lockedAt(now)) {
                    rejectedUntil[0] = entry.lockedUntil();
                    return entry;
                }
                if (entry.failures().size() + entry.inFlight() >= threshold) {
                    rejectedUntil[0] = now.plusSeconds(1);
                    return entry;
                }
                return new Entry(entry.failures(), null, entry.now(), entry.inFlight() + 1);
            });
            return rejectedUntil[0];
        }

        /** Turns a slot into a failure; the failure that reaches the threshold locks the key. */
        void fail(String key, Instant now) {
            entries.asMap().compute(key, (k, old) -> {
                Entry entry = current(old, now);
                int inFlight = Math.max(0, entry.inFlight() - 1);
                if (entry.lockedAt(now)) {
                    return new Entry(entry.failures(), entry.lockedUntil(), now, inFlight);
                }
                List<Instant> failures = new ArrayList<>(entry.failures());
                failures.add(now);
                while (failures.size() > threshold) {
                    failures.removeFirst();
                }
                Instant lockedUntil = failures.size() >= threshold ? now.plus(window) : null;
                return new Entry(List.copyOf(failures), lockedUntil, now, inFlight);
            });
        }

        /** Gives a slot back without counting. */
        void release(String key) {
            entries.asMap().computeIfPresent(key, (k, old) -> old.withInFlight(Math.max(0, old.inFlight() - 1)).orNull());
        }

        /** Gives a slot back and forgets the failures and any lock (successful login). */
        void clear(String key) {
            entries.asMap().computeIfPresent(key, (k, old) ->
                    new Entry(List.of(), null, old.now(), Math.max(0, old.inFlight() - 1)).orNull());
        }

        /** The entry as of {@code now}: an ended lock starts the key from zero, old failures drop out. */
        private Entry current(Entry old, Instant now) {
            if (old == null) {
                return new Entry(List.of(), null, now, 0);
            }
            if (old.lockedUntil() != null) {
                return old.lockedAt(now) ? old : new Entry(List.of(), null, now, old.inFlight());
            }
            Instant windowStart = now.minus(window);
            return new Entry(old.failures().stream().filter(t -> t.isAfter(windowStart)).toList(), null, now, old.inFlight());
        }
    }

    /**
     * @param failures    failure times, oldest first, at most "threshold" of them
     * @param lockedUntil end of the lock, or {@code null} when the key is not locked
     * @param now         when the entry was last written; base of its lifetime
     * @param inFlight    slots taken by attempts whose password check has not finished
     */
    record Entry(List<Instant> failures, Instant lockedUntil, Instant now, int inFlight) {

        boolean lockedAt(Instant instant) {
            return lockedUntil != null && instant.isBefore(lockedUntil);
        }

        Entry withInFlight(int count) {
            return new Entry(failures, lockedUntil, now, count);
        }

        /** {@code null} (remove the key) when nothing is left to remember. */
        Entry orNull() {
            return failures.isEmpty() && lockedUntil == null && inFlight == 0 ? null : this;
        }

        /**
         * How long to keep the entry from {@code now}: until the last failure leaves the window or the lock ends,
         * whichever is later; a window's length while only slots are held (a leaked slot heals itself).
         */
        Duration lifetime(Duration window) {
            Instant end = now.plus(window);
            if (!failures.isEmpty()) {
                end = failures.getLast().plus(window);
            }
            if (lockedUntil != null && lockedUntil.isAfter(end)) {
                end = lockedUntil;
            }
            if (inFlight > 0 && now.plus(window).isAfter(end)) {
                end = now.plus(window);
            }
            Duration lifetime = Duration.between(now, end);
            return lifetime.isNegative() ? Duration.ZERO : lifetime;
        }
    }
}
