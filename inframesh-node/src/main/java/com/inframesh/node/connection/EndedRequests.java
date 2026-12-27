package com.inframesh.node.connection;

import com.inframesh.node.dto.connection.NodeRequestsEnded.Ended;
import com.inframesh.node.enums.NodeRequestOutcome;

import java.net.http.WebSocket;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Inference requests that have ended here but whose slot Console may still hold, because the connection they arrived on was lost
 * (0.1.15, wire-protocol.md §4.5.1). Console holds a Worker slot per request; when the Console that sent the request is gone, only
 * this node knows that the request is over.
 *
 * Only the requestId, how and when it ended and its connection are kept - never a prompt, a result, an error text or a credential.
 * An entry leaves when Console acknowledges it, not when it was sent or received: receiving proves nothing about the slot. Without
 * an acknowledgement it is bounded by count and age; what is dropped is recovered by Console's own lease expiry.
 * In memory only: a restarted node reports nothing.
 */
final class EndedRequests {

    static final int MAX_ENTRIES = 1024;
    static final long RETENTION_NANOS = TimeUnit.MINUTES.toNanos(10);

    /** @param connection the connection the request arrived on, {@code null} once that connection is known to be lost */
    private record Entry(NodeRequestOutcome outcome, long atNanos, WebSocket connection) {
    }

    // Guarded by this. Insertion order = oldest first.
    private final Map<String, Entry> entries = new LinkedHashMap<>();

    synchronized void add(String requestId, NodeRequestOutcome outcome, WebSocket connection, long nowNanos) {
        entries.remove(requestId);
        entries.put(requestId, new Entry(outcome, nowNanos, connection));
        if (entries.size() > MAX_ENTRIES) {
            // Requests of a live connection are normally released by their own final message - give those up before the ones only
            // this node knows about, however many requests complete meanwhile.
            String oldest = entries.keySet().iterator().next();
            entries.remove(entries.entrySet().stream().filter(entry -> entry.getValue().connection != null)
                    .map(Map.Entry::getKey).findFirst().orElse(oldest));
        }
    }

    /** Console is done with these. */
    synchronized void acknowledged(Collection<String> requestIds) {
        requestIds.forEach(entries::remove);
    }

    synchronized boolean contains(String requestId) {
        return entries.containsKey(requestId);
    }

    /** The ends to report on {@code current}: those of every earlier connection, oldest first. They stay until acknowledged. */
    synchronized List<Ended> toReport(WebSocket current, long nowNanos) {
        entries.values().removeIf(entry -> nowNanos - entry.atNanos > RETENTION_NANOS);
        List<Ended> report = new ArrayList<>();
        entries.replaceAll((requestId, entry) -> {
            if (entry.connection == current) {
                return entry;
            }
            report.add(new Ended(requestId, entry.outcome));
            return entry.connection == null ? entry : new Entry(entry.outcome, entry.atNanos, null);
        });
        return report;
    }

    synchronized int size() {
        return entries.size();
    }
}
