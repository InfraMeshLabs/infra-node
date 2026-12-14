package com.inframesh.node.connection;

import java.net.http.HttpHeaders;
import java.net.http.WebSocketHandshakeException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;

/**
 * How {@link WebSocketOutboundNodeConnection} reacts to losing (or failing to open) its connection, by the signal
 * Console gave (0.1.15):
 * <ul>
 *     <li>close 4002 credential revoked / 4003 credential expired / handshake HTTP 401 - {@link Kind#CREDENTIAL}: retry
 *     only after the long credential-failure delay (default 5 min, +0-10% jitter), never on the short backoff.</li>
 *     <li>close 4000 replaced by a newer connection of the same node - {@link Kind#REPLACED}: stop reconnecting (another
 *     process took over this node identity; reconnecting would steal the connection back and forth).</li>
 *     <li>handshake HTTP 429 - {@link Kind#RATE_LIMITED}: wait at least a valid {@code Retry-After} (seconds or HTTP date,
 *     capped at the credential-failure delay), never less than the normal backoff.</li>
 *     <li>everything else (4001 heartbeat timeout, 4004 Console not active / HA switch-over, handshake 503, network
 *     errors, 1000 / 1001 / 1006 / 1011) - {@link Kind#TRANSIENT}: the existing exponential backoff.</li>
 * </ul>
 * Package-private: an implementation detail of the connection, not public API.
 */
final class ReconnectPolicy {

    static final int CLOSE_REPLACED = 4000;
    static final int CLOSE_CREDENTIAL_REVOKED = 4002;
    static final int CLOSE_CREDENTIAL_EXPIRED = 4003;

    enum Kind { TRANSIENT, CREDENTIAL, REPLACED, RATE_LIMITED }

    /** @param retryAfterMillis only for {@link Kind#RATE_LIMITED}: the valid Retry-After in ms, or null when absent / invalid */
    record Signal(Kind kind, String description, Long retryAfterMillis) {

        static Signal transientLoss(String description) {
            return new Signal(Kind.TRANSIENT, description, null);
        }
    }

    private ReconnectPolicy() {
    }

    static Signal fromClose(int statusCode) {
        return switch (statusCode) {
            case CLOSE_CREDENTIAL_REVOKED -> new Signal(Kind.CREDENTIAL, "close 4002 credential revoked", null);
            case CLOSE_CREDENTIAL_EXPIRED -> new Signal(Kind.CREDENTIAL, "close 4003 credential expired", null);
            case CLOSE_REPLACED -> new Signal(Kind.REPLACED, "close 4000 replaced by a newer connection of this node", null);
            default -> Signal.transientLoss("close " + statusCode);
        };
    }

    /** A failed {@code buildAsync}: the handshake HTTP status decides; anything without one is a network-level failure. */
    static Signal fromHandshakeFailure(Throwable error, Instant now) {
        Throwable cause = error;
        while ((cause instanceof CompletionException || cause instanceof ExecutionException) && cause.getCause() != null) {
            cause = cause.getCause();
        }
        if (!(cause instanceof WebSocketHandshakeException handshake) || handshake.getResponse() == null) {
            return Signal.transientLoss("connect failure");
        }
        int status = handshake.getResponse().statusCode();
        return switch (status) {
            case 401 -> new Signal(Kind.CREDENTIAL, "handshake HTTP 401", null);
            case 429 -> new Signal(Kind.RATE_LIMITED, "handshake HTTP 429",
                    retryAfterMillis(handshake.getResponse().headers(), now).orElse(null));
            default -> Signal.transientLoss("handshake HTTP " + status);
        };
    }

    /**
     * {@code Retry-After} as delay-seconds (non-negative integer) or an HTTP date (RFC 1123), relative to {@code now}.
     * Missing, unparsable or negative values are empty (the caller falls back to the backoff); a date in the past is 0.
     */
    static Optional<Long> retryAfterMillis(HttpHeaders headers, Instant now) {
        Optional<String> raw = headers.firstValue("Retry-After").map(String::trim);
        if (raw.isEmpty() || raw.get().isEmpty()) {
            return Optional.empty();
        }
        String value = raw.get();
        if (value.chars().allMatch(Character::isDigit)) {
            try {
                return Optional.of(Math.multiplyExact(Long.parseLong(value), 1000L));
            } catch (ArithmeticException | NumberFormatException e) {
                return Optional.of(Long.MAX_VALUE); // absurdly large - the caller caps it
            }
        }
        try {
            Instant at = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            return Optional.of(Math.max(0, Duration.between(now, at).toMillis()));
        } catch (DateTimeParseException e) {
            return Optional.empty();
        }
    }

    static final Duration DEFAULT_CREDENTIAL_FAILURE_DELAY = Duration.ofMinutes(5);

    /**
     * The effective long delay: the configured {@code credential-failure-delay}, never shorter than {@code reconnect.max-delay}
     * (a zero, negative or tiny value must not make a rejected node retry faster than the normal backoff ever does), and the
     * default 5 minutes when it is unset ({@code null}).
     */
    static long longDelayMillis(Duration credentialFailureDelay, Duration maxDelay) {
        long configured = credentialFailureDelay == null ? DEFAULT_CREDENTIAL_FAILURE_DELAY.toMillis() : saturatedMillis(credentialFailureDelay);
        long floor = maxDelay == null ? 1 : Math.max(1, saturatedMillis(maxDelay));
        return Math.max(configured, floor);
    }

    // A Duration too large for milliseconds is "as long as possible" (or, negative, "as short as possible") instead of throwing
    // out of the reconnect scheduling.
    private static long saturatedMillis(Duration duration) {
        try {
            return duration.toMillis();
        } catch (ArithmeticException tooLarge) {
            return duration.isNegative() ? Long.MIN_VALUE : Long.MAX_VALUE;
        }
    }

    /** The long delay ({@link #longDelayMillis}) plus 0-10% jitter, so many nodes rejected at once do not retry in lockstep. */
    static long credentialRetryMillis(Duration credentialFailureDelay, Duration maxDelay) {
        long base = longDelayMillis(credentialFailureDelay, maxDelay);
        long jitter = ThreadLocalRandom.current().nextLong(base / 10 + 1);
        // Saturate: an overflow would wrap into a negative delay, i.e. an immediate retry.
        return base > Long.MAX_VALUE - jitter ? Long.MAX_VALUE : base + jitter;
    }

    /** At least the backoff delay; a valid Retry-After raises it, capped at the long delay ({@link #longDelayMillis}). */
    static long rateLimitedMillis(long backoffMillis, Long retryAfterMillis, Duration credentialFailureDelay, Duration maxDelay) {
        if (retryAfterMillis == null) {
            return backoffMillis;
        }
        return Math.max(backoffMillis, Math.min(retryAfterMillis, longDelayMillis(credentialFailureDelay, maxDelay)));
    }
}
