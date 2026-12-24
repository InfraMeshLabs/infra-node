package com.inframesh.node.worker;

import com.inframesh.node.dto.worker.DirectCallStatusResponse;
import com.inframesh.node.dto.worker.DirectCallStatusResponse.Status;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * Which DIRECT inference calls run or have ended on this Worker, so a Console that took over from a killed one can ask about exactly
 * the calls it holds a capacity slot for ({@link com.inframesh.node.enums.NodeCapability#DIRECT_WORKER_CALL_STATUS}).
 * <ul>
 *     <li>Keyed by Console's per-call id and guarded by the call's own token: the node keeps only the token's SHA-256, and an id
 *     asked with another token is answered like one it never saw.</li>
 *     <li>A call goes from running to ended once and never back; the same id is refused while either is remembered.</li>
 *     <li>A running call is never dropped to make room: past {@link #MAX_RUNNING} a new call is served untracked. At most
 *     {@link #MAX_ENDED} ended calls are kept, for {@link #ENDED_TTL}, oldest first out.</li>
 *     <li>A cancelled call whose handler declared nothing (see the two filters) is remembered as exactly that: its end is unknown, and
 *     Console may be told that it is unknown because nothing was declared - not because of a restart or a limit.</li>
 * </ul>
 * In memory only: a restarted Worker knows nothing. Nothing of the request or its result is kept.
 */
public final class DirectCallRegistry {

    // Console's lease on a slot is 5 minutes after the Console that held it is gone; later nobody asks any more.
    public static final Duration ENDED_TTL = Duration.ofMinutes(10);
    public static final int MAX_ENDED = 1024;
    public static final int MAX_RUNNING = 8192;

    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{32,128}");

    // ponytail: one lock for everything - a few short critical sections per call; per-key locking if it ever shows up in a profile.
    private final Map<String, Call> running = new HashMap<>();
    private final LinkedHashMap<String, Ended> ended = new LinkedHashMap<>();
    private final LongSupplier nanoTime;
    private final int maxRunning;

    private static final DirectCallStatusResponse CANNOT_SAY = new DirectCallStatusResponse(Status.UNKNOWN, null);

    /** @param known false: cancelled, and the handler had not declared its work - whether that still runs is unknown */
    private record Ended(byte[] tokenHash, long atNanos, boolean known) {
    }

    public DirectCallRegistry() {
        this(System::nanoTime, MAX_RUNNING);
    }

    DirectCallRegistry(LongSupplier nanoTime, int maxRunning) {
        this.nanoTime = nanoTime;
        this.maxRunning = maxRunning;
    }

    static boolean isToken(String token) {
        return token != null && TOKEN.matcher(token).matches();
    }

    /** Registers a call that is about to run; {@code null}: refused, this id runs or has already run here. */
    synchronized Call start(String callId, String token) {
        dropExpired();
        if (running.containsKey(callId) || ended.containsKey(callId)) {
            return null;
        }
        Call call = new Call(callId, sha256(token));
        if (running.size() < maxRunning) {
            running.put(callId, call);
        }
        return call;
    }

    synchronized DirectCallStatusResponse status(String callId, String token) {
        dropExpired();
        byte[] hash = sha256(token);
        Call call = running.get(callId);
        if (call != null) {
            // A handler that has not declared anything yet still may - that is not "false".
            return MessageDigest.isEqual(call.tokenHash, hash) ? new DirectCallStatusResponse(Status.RUNNING, call.work.declared() ? true : null) : CANNOT_SAY;
        }
        Ended end = ended.get(callId);
        if (end == null || !MessageDigest.isEqual(end.tokenHash, hash)) {
            return CANNOT_SAY;
        }
        return end.known ? new DirectCallStatusResponse(Status.FINISHED, null) : new DirectCallStatusResponse(Status.UNKNOWN, false);
    }

    private void dropExpired() {
        long now = nanoTime.getAsLong();
        Iterator<Ended> oldest = ended.values().iterator();
        while (oldest.hasNext() && now - oldest.next().atNanos > ENDED_TTL.toNanos()) {
            oldest.remove();
        }
    }

    private static byte[] sha256(String token) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // every Java platform has SHA-256
        }
    }

    /** One call. It has ended when its handling is over <em>and</em> no work it described with {@link WorkerCalls} still runs. */
    final class Call {

        final TrackedCall work = new TrackedCall(() -> { });
        private final String callId;
        private final byte[] tokenHash;

        private Call(String callId, byte[] tokenHash) {
            this.callId = callId;
            this.tokenHash = tokenHash;
        }

        /** The handler returned, or its response completed or failed. */
        void finished() {
            work.over(true, this::ended);
        }

        /** The caller is gone and the handling was cancelled, which by itself does not say that the work stopped. */
        void cancelled() {
            work.over(false, this::ended);
        }

        private void ended(boolean known) {
            synchronized (DirectCallRegistry.this) {
                if (running.remove(callId, this)) {
                    ended.put(callId, new Ended(tokenHash, nanoTime.getAsLong(), known));
                    if (ended.size() > MAX_ENDED) {
                        ended.remove(ended.keySet().iterator().next());
                    }
                }
            }
        }
    }

    /** Package-private test seam. */
    synchronized int runningCount() {
        return running.size();
    }

    /** Package-private test seam. */
    synchronized int endedCount() {
        return ended.size();
    }
}
