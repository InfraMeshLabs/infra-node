package com.inframesh.node.connection;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class ReconnectBackoffTest {

    @Test
    void upperBound_growsExponentiallyFromInitialDelay() {
        ReconnectBackoff backoff = new ReconnectBackoff(Duration.ofMillis(100), Duration.ofSeconds(30));

        assertThat(backoff.upperBoundMillis(0)).as("first reconnect is jittered too").isEqualTo(200);
        assertThat(backoff.upperBoundMillis(1)).isEqualTo(200);
        assertThat(backoff.upperBoundMillis(2)).isEqualTo(400);
        assertThat(backoff.upperBoundMillis(5)).isEqualTo(3_200);
    }

    @Test
    void upperBound_isCappedAtMaxDelay_evenForHugeAttemptCounts() {
        ReconnectBackoff backoff = new ReconnectBackoff(Duration.ofSeconds(1), Duration.ofSeconds(30));

        assertThat(backoff.upperBoundMillis(5)).isEqualTo(30_000);
        assertThat(backoff.upperBoundMillis(40)).isEqualTo(30_000);
        assertThat(backoff.upperBoundMillis(61)).isEqualTo(30_000); // would overflow uncapped
        assertThat(backoff.upperBoundMillis(1_000)).isEqualTo(30_000);
    }

    @Test
    void nextDelay_staysWithinInitialAndMax() {
        ReconnectBackoff backoff = new ReconnectBackoff(Duration.ofMillis(50), Duration.ofMillis(500));

        for (int i = 0; i < 200; i++) {
            assertThat(backoff.nextDelayMillis()).isBetween(50L, 500L);
        }
    }

    @Test
    void nextDelay_isJittered() {
        Set<Long> delays = new HashSet<>();
        for (int i = 0; i < 50; i++) {
            ReconnectBackoff backoff = new ReconnectBackoff(Duration.ofMillis(100), Duration.ofSeconds(30));
            backoff.nextDelayMillis();
            backoff.nextDelayMillis();
            delays.add(backoff.nextDelayMillis()); // attempt 2: uniform in [100, 400]
        }
        assertThat(delays).hasSizeGreaterThan(1);
    }

    @Test
    void reset_restartsFromFirstAttempt() {
        ReconnectBackoff backoff = new ReconnectBackoff(Duration.ofMillis(100), Duration.ofSeconds(30));
        backoff.nextDelayMillis();
        backoff.nextDelayMillis();
        assertThat(backoff.attempts()).isEqualTo(2);

        backoff.reset();

        assertThat(backoff.attempts()).isZero();
        assertThat(backoff.nextDelayMillis()).isBetween(100L, 200L); // attempt 0 again: [100, 200]
        assertThat(backoff.attempts()).isEqualTo(1);
    }

    @Test
    void firstDelay_isSpreadOverInitialToTwiceInitial_neverBelowInitial() {
        // Fresh backoff per sample = the first reconnect of many nodes dropped at once (B4-O1).
        long min = Long.MAX_VALUE;
        long max = Long.MIN_VALUE;
        for (int i = 0; i < 2_000; i++) {
            long delay = new ReconnectBackoff(Duration.ofSeconds(1), Duration.ofSeconds(30)).nextDelayMillis();
            assertThat(delay).isBetween(1_000L, 2_000L);
            min = Math.min(min, delay);
            max = Math.max(max, delay);
        }
        // Uniform over 1001 values: a 2,000-sample spread narrower than half the range has probability ~2^-2000.
        assertThat(max - min).isGreaterThan(500);
    }

    @Test
    void firstDelay_isCappedAtMaxDelay() {
        ReconnectBackoff belowTwice = new ReconnectBackoff(Duration.ofMillis(100), Duration.ofMillis(150));
        assertThat(belowTwice.upperBoundMillis(0)).isEqualTo(150);
        for (int i = 0; i < 200; i++) {
            assertThat(new ReconnectBackoff(Duration.ofMillis(100), Duration.ofMillis(150)).nextDelayMillis()).isBetween(100L, 150L);
        }

        // initial == max: no room to jitter - every attempt waits exactly that delay, as before.
        ReconnectBackoff equal = new ReconnectBackoff(Duration.ofSeconds(1), Duration.ofSeconds(1));
        for (int i = 0; i < 20; i++) {
            assertThat(equal.nextDelayMillis()).isEqualTo(1_000);
        }
    }

    @Test
    void maxDelayBelowInitial_isRaisedToInitial() {
        ReconnectBackoff backoff = new ReconnectBackoff(Duration.ofSeconds(2), Duration.ofSeconds(1));

        assertThat(backoff.upperBoundMillis(3)).isEqualTo(2_000);
    }

    @org.junit.jupiter.api.Test
    void emptySetting_failsStartupNamingTheSetting_insteadOfANullPointer() {
        // An empty value (e.g. INFRAMESH_NODE_OUTBOUND_RECONNECT_MAX_DELAY= ) binds to null. Fail fast, but say which setting.
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new ReconnectBackoff(java.time.Duration.ofSeconds(1), null))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("inframesh.node.outbound.reconnect.max-delay");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new ReconnectBackoff(null, java.time.Duration.ofSeconds(30)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("inframesh.node.outbound.reconnect.initial-delay");
    }
}
