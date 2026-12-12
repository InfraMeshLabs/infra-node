package com.inframesh.node.router;

import com.inframesh.node.dto.router.DirectRouteCancelResponse;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * The DIRECT route calls a Router is running right now, keyed by Console's per-call id
 * ({@link com.inframesh.node.controller.NodeEndpoints#ROUTE_CALL_ID_HEADER}), so {@code POST /api/v1/route/cancel} can interrupt
 * the thread running exactly that call ({@link com.inframesh.node.enums.NodeCapability#DIRECT_ROUTE_CANCEL}).
 * <ul>
 *     <li>A call is tracked only while its handler runs on the request thread ({@link DirectRouteCallFilter}); it leaves the
 *     registry when the handler returns or throws. The running entries are therefore bounded by the server's request threads.</li>
 *     <li>A cancel for a running call interrupts its thread once; a repeated cancel only answers again. The interrupt and the call's
 *     end are decided under one lock, so a thread that has left the handler (a pooled thread, possibly serving another call by
 *     now) is never interrupted.</li>
 *     <li>A cancel for a call that is not running leaves a tombstone, so the same call arriving later (it was still queued in
 *     the server) is refused before its handler starts. Tombstones expire after {@link #TOMBSTONE_TTL} and are capped at
 *     {@link #MAX_TOMBSTONES}; when the cap is reached a new one is not recorded and the cancel says so
 *     ({@link DirectRouteCancelResponse.Status#NOT_RUNNING_UNRECORDED}) - that call can still start later.</li>
 * </ul>
 * Nothing is shared across Router instances or restarts. An interrupt is a signal to the handler: whether the handler, and the
 * runtime it calls, actually stops is up to them.
 */
public final class DirectRouteRegistry {

    // Console gives up on a Router call after at most its Router Timeout and cancels then; a call still waiting in this server's
    // queue after that is pointless work. 5 minutes covers the queue wait of a loaded Router; a call that starts later than that
    // is not refused (it ends by itself - Console no longer reads the answer).
    public static final Duration TOMBSTONE_TTL = Duration.ofMinutes(5);
    // Tomcat's default max-connections: the most requests a Router holds before their handlers start. About 1-2 MB at the cap.
    public static final int MAX_TOMBSTONES = 8192;

    // ponytail: one lock for both maps - two short critical sections per route call; per-key locking if it ever shows up in a profile.
    private final Map<String, Call> running = new HashMap<>();
    private final Map<String, Long> tombstones = new HashMap<>();   // call id -> expiry (nanoTime)
    private final LongSupplier nanoTime;
    private final long ttlNanos;
    private final int maxTombstones;

    public DirectRouteRegistry() {
        this(System::nanoTime, TOMBSTONE_TTL, MAX_TOMBSTONES);
    }

    DirectRouteRegistry(LongSupplier nanoTime, Duration ttl, int maxTombstones) {
        this.nanoTime = nanoTime;
        this.ttlNanos = ttl.toNanos();
        this.maxTombstones = maxTombstones;
    }

    /** Tracks the call on the current thread. False: refused - already running, or cancelled before it started. */
    synchronized boolean start(String callId) {
        if (running.containsKey(callId)) {
            return false;
        }
        Long expiry = tombstones.remove(callId);
        if (expiry != null && expiry - nanoTime.getAsLong() > 0) {
            return false;
        }
        running.put(callId, new Call(Thread.currentThread()));
        return true;
    }

    /** Called on the thread that {@link #start started} the call, after its handler returned or threw. */
    void end(String callId) {
        synchronized (this) {
            Call call = running.get(callId);
            if (call != null && call.thread == Thread.currentThread()) {
                running.remove(callId);
            }
        }
        Thread.interrupted(); // a cancel the handler did not consume must not reach the next request on this pooled thread
    }

    synchronized DirectRouteCancelResponse.Status cancel(String callId) {
        Call call = running.get(callId);
        if (call != null) {
            if (!call.cancelled) {
                call.cancelled = true;
                call.thread.interrupt();
            }
            return DirectRouteCancelResponse.Status.CANCEL_REQUESTED;
        }
        long now = nanoTime.getAsLong();
        if (tombstones.containsKey(callId)) {
            return DirectRouteCancelResponse.Status.NOT_RUNNING;
        }
        if (tombstones.size() >= maxTombstones) {
            tombstones.values().removeIf(expiry -> expiry - now <= 0);
            if (tombstones.size() >= maxTombstones) {
                return DirectRouteCancelResponse.Status.NOT_RUNNING_UNRECORDED;
            }
        }
        tombstones.put(callId, now + ttlNanos);
        return DirectRouteCancelResponse.Status.NOT_RUNNING;
    }

    private static final class Call {
        private final Thread thread;
        private boolean cancelled;   // guarded by the registry

        private Call(Thread thread) {
            this.thread = thread;
        }
    }

    /** Package-private test seam. */
    synchronized int runningCount() {
        return running.size();
    }

    /** Package-private test seam. */
    synchronized int tombstoneCount() {
        return tombstones.size();
    }
}
