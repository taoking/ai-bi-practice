package org.aibi.auth;

/** {@code details} of 429 {@code LOGIN_RATE_LIMITED} (openapi {@code RateLimitedDetails}); same value as {@code Retry-After}. */
record RateLimitedDetails(long retryAfterSeconds) {
}
