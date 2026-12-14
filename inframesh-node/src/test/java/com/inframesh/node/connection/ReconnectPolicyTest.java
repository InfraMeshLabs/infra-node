package com.inframesh.node.connection;

import org.junit.jupiter.api.Test;

import java.net.http.HttpHeaders;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** F-3 (0.1.15): classification of Console signals and the Retry-After rules. */
class ReconnectPolicyTest {

    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");
    private static final Duration MAX = Duration.ofSeconds(30); // default reconnect.max-delay

    private static HttpHeaders retryAfter(String value) {
        return HttpHeaders.of(value == null ? Map.of() : Map.of("Retry-After", List.of(value)), (k, v) -> true);
    }

    @Test
    void closeCodes_areClassified() {
        assertThat(ReconnectPolicy.fromClose(4000).kind()).isEqualTo(ReconnectPolicy.Kind.REPLACED);
        assertThat(ReconnectPolicy.fromClose(4002).kind()).isEqualTo(ReconnectPolicy.Kind.CREDENTIAL);
        assertThat(ReconnectPolicy.fromClose(4003).kind()).isEqualTo(ReconnectPolicy.Kind.CREDENTIAL);
        for (int code : new int[]{1000, 1001, 1006, 1009, 1011, 4001, 4004}) {
            assertThat(ReconnectPolicy.fromClose(code).kind()).as("close %d", code).isEqualTo(ReconnectPolicy.Kind.TRANSIENT);
        }
    }

    @Test
    void nonHandshakeFailures_areTransient() {
        assertThat(ReconnectPolicy.fromHandshakeFailure(new java.net.ConnectException("refused"), NOW).kind())
                .isEqualTo(ReconnectPolicy.Kind.TRANSIENT);
        assertThat(ReconnectPolicy.fromHandshakeFailure(new java.util.concurrent.CompletionException(new java.io.IOException("reset")), NOW).kind())
                .isEqualTo(ReconnectPolicy.Kind.TRANSIENT);
    }

    @Test
    void retryAfter_secondsAndHttpDate() {
        assertThat(ReconnectPolicy.retryAfterMillis(retryAfter("5"), NOW)).contains(5_000L);
        assertThat(ReconnectPolicy.retryAfterMillis(retryAfter(" 0 "), NOW)).contains(0L);
        String in30s = DateTimeFormatter.RFC_1123_DATE_TIME.format(NOW.plusSeconds(30).atOffset(ZoneOffset.UTC));
        assertThat(ReconnectPolicy.retryAfterMillis(retryAfter(in30s), NOW)).contains(30_000L);
        String past = DateTimeFormatter.RFC_1123_DATE_TIME.format(NOW.minusSeconds(30).atOffset(ZoneOffset.UTC));
        assertThat(ReconnectPolicy.retryAfterMillis(retryAfter(past), NOW)).contains(0L);
    }

    @Test
    void retryAfter_missingOrInvalidOrNegative_isEmpty() {
        for (String value : new String[]{null, "", "soon", "-5", "1.5", "5s"}) {
            assertThat(ReconnectPolicy.retryAfterMillis(retryAfter(value), NOW)).as("'%s'", value).isEmpty();
        }
        assertThat(ReconnectPolicy.retryAfterMillis(retryAfter("99999999999999999999"), NOW)).contains(Long.MAX_VALUE);
    }

    @Test
    void rateLimitedDelay_isAtLeastTheBackoff_andCappedAtTheLongDelay() {
        Duration longDelay = Duration.ofMinutes(5);
        assertThat(ReconnectPolicy.rateLimitedMillis(800, null, longDelay, MAX)).as("invalid -> backoff").isEqualTo(800);
        assertThat(ReconnectPolicy.rateLimitedMillis(800, 5_000L, longDelay, MAX)).as("Retry-After wins").isEqualTo(5_000);
        assertThat(ReconnectPolicy.rateLimitedMillis(800, 0L, longDelay, MAX)).as("never shorter than the backoff").isEqualTo(800);
        assertThat(ReconnectPolicy.rateLimitedMillis(800, Long.MAX_VALUE, longDelay, MAX)).as("capped").isEqualTo(longDelay.toMillis());
    }

    @Test
    void credentialDelay_hasAtMostTenPercentJitter() {
        for (int i = 0; i < 1_000; i++) {
            assertThat(ReconnectPolicy.credentialRetryMillis(Duration.ofMinutes(5), MAX)).isBetween(300_000L, 330_000L);
        }
    }

    @Test
    void longDelay_isNeverShorterThanMaxDelay_andDefaultsWhenUnset() {
        assertThat(ReconnectPolicy.longDelayMillis(Duration.ZERO, MAX)).as("zero").isEqualTo(30_000L);
        assertThat(ReconnectPolicy.longDelayMillis(Duration.ofSeconds(-5), MAX)).as("negative").isEqualTo(30_000L);
        assertThat(ReconnectPolicy.longDelayMillis(Duration.ofMillis(10), MAX)).as("below max-delay").isEqualTo(30_000L);
        assertThat(ReconnectPolicy.longDelayMillis(null, MAX)).as("unset").isEqualTo(300_000L);
        assertThat(ReconnectPolicy.longDelayMillis(Duration.ofMinutes(10), MAX)).isEqualTo(600_000L);
        assertThat(ReconnectPolicy.credentialRetryMillis(Duration.ZERO, MAX)).isBetween(30_000L, 33_000L);
        assertThat(ReconnectPolicy.rateLimitedMillis(800, Long.MAX_VALUE, Duration.ZERO, MAX)).as("Retry-After cap follows the floor").isEqualTo(30_000L);
    }

    @Test
    void absurdlyLargeSettings_saturate_neverWrapIntoAnImmediateRetry() {
        // A huge credential-failure-delay plus jitter must not overflow into a negative (= immediate) delay, and a Duration too
        // large for milliseconds must not throw out of the reconnect scheduling.
        for (int i = 0; i < 200; i++) {
            assertThat(ReconnectPolicy.credentialRetryMillis(Duration.ofMillis(Long.MAX_VALUE - 1), MAX)).isPositive();
        }
        assertThat(ReconnectPolicy.credentialRetryMillis(Duration.ofSeconds(Long.MAX_VALUE), MAX)).isEqualTo(Long.MAX_VALUE);
        assertThat(ReconnectPolicy.longDelayMillis(Duration.ofSeconds(Long.MIN_VALUE / 2), MAX)).isEqualTo(MAX.toMillis());
        assertThat(ReconnectPolicy.longDelayMillis(Duration.ofMinutes(5), Duration.ofSeconds(Long.MAX_VALUE))).isEqualTo(Long.MAX_VALUE);
        assertThat(ReconnectPolicy.rateLimitedMillis(10, Long.MAX_VALUE, Duration.ofSeconds(Long.MAX_VALUE), MAX)).isEqualTo(Long.MAX_VALUE);
    }
}
