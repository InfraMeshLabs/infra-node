package com.inframesh.node.connection;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Exponential backoff with jitter, bounded by a max delay.
 *
 * Attempt {@code n} (0-based) waits a uniformly random delay in
 * {@code [initialDelay, min(initialDelay * 2^max(n, 1), maxDelay)]} - attempt 0 and 1
 * share the range {@code [initialDelay, min(2 * initialDelay, maxDelay)]} (1-2s with the
 * defaults). {@code initialDelay} stays the minimum delay of every attempt. The jitter -
 * including on the very first reconnect - spreads reconnects of many nodes after a Console
 * restart instead of having them all hit Console at the same instant.
 */
final class ReconnectBackoff {

    private final long initialMillis;
    private final long maxMillis;
    private final AtomicInteger attempts = new AtomicInteger(0);

    ReconnectBackoff(Duration initialDelay, Duration maxDelay) {
        // An empty setting binds to null: fail startup naming the setting (no silent default), not with a bare NullPointerException.
        if (initialDelay == null) {
            throw new IllegalStateException("inframesh.node.outbound.reconnect.initial-delay must be set (an empty value is not allowed)");
        }
        if (maxDelay == null) {
            throw new IllegalStateException("inframesh.node.outbound.reconnect.max-delay must be set (an empty value is not allowed)");
        }
        this.initialMillis = Math.max(1, initialDelay.toMillis());
        this.maxMillis = Math.max(initialMillis, maxDelay.toMillis());
    }

    long nextDelayMillis() {
        return ThreadLocalRandom.current().nextLong(initialMillis, upperBoundMillis(attempts.getAndIncrement()) + 1);
    }

    /**
     * Upper bound of the jittered delay for the given 0-based attempt.
     */
    long upperBoundMillis(int attempt) {
        // Attempt 0 is jittered too (B4-O1): with [initial, initial] every node dropped at the same instant retried at the same instant.
        attempt = Math.max(attempt, 1);
        // Shifting by >= 63 overflows; by then the cap has long since been reached.
        if (attempt >= 62) {
            return maxMillis;
        }
        long exponential = initialMillis << attempt;
        // A shift that overflowed into negative/smaller values also means "past the cap".
        if (exponential <= 0 || exponential >>> attempt != initialMillis) {
            return maxMillis;
        }
        return Math.min(exponential, maxMillis);
    }

    void reset() {
        attempts.set(0);
    }

    int attempts() {
        return attempts.get();
    }
}
