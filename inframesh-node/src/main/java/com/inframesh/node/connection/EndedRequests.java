package com.inframesh.node.connection;

import java.net.http.WebSocket;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Inference requests that have ended here but whose end Console may not have received, because the connection they arrived
 * on was lost (0.1.15, wire-protocol.md §4.5). Console holds a Worker slot per request; when the Console that sent the
 * request is gone, only this node knows that the request is over.
 *
 * Only the requestId, the time it ended and the connection its final message went out on are kept - never a prompt, a result,
 * an error text or a credential. Bounded by count and age; what is dropped is recovered by Console's own lease expiry.
 * In memory only: a restarted node reports nothing.
 */
final class EndedRequests {

    static final int MAX_ENTRIES = 1024;
    static final long RETENTION_NANOS = TimeUnit.MINUTES.toNanos(10);

    /** @param sentOn the connection the end was sent on, {@code null} once that connection is known to be lost */
    private record Ended(long atNanos, WebSocket sentOn) {
    }

    // Guarded by this. Insertion order = oldest first.
    private final Map<String, Ended> entries = new LinkedHashMap<>();

    synchronized void add(String requestId, WebSocket sentOn, long nowNanos) {
        entries.remove(requestId);
        entries.put(requestId, new Ended(nowNanos, sentOn));
        if (entries.size() > MAX_ENTRIES) {
            Iterator<String> oldest = entries.keySet().iterator();
            oldest.next();
            oldest.remove();
        }
    }

    /** Console read everything sent on {@code webSocket} before {@code nanos} (it answered a Ping sent then): forget those ends. */
    synchronized void delivered(WebSocket webSocket, long nanos) {
        entries.values().removeIf(ended -> ended.sentOn == webSocket && ended.atNanos - nanos < 0);
    }

    /**
     * The ends to report on {@code current}: those of every earlier connection, oldest first. They stay here until they
     * expire, so they are reported again after the next loss - a sent report proves neither that Console received it nor
     * that the slot was released, and repeating it is harmless.
     */
    synchronized List<String> toReport(WebSocket current, long nowNanos) {
        entries.values().removeIf(ended -> nowNanos - ended.atNanos > RETENTION_NANOS);
        List<String> ids = new ArrayList<>();
        entries.replaceAll((requestId, ended) -> {
            if (ended.sentOn == current) {
                return ended;
            }
            ids.add(requestId);
            return ended.sentOn == null ? ended : new Ended(ended.atNanos, null);
        });
        return ids;
    }

    synchronized int size() {
        return entries.size();
    }
}
