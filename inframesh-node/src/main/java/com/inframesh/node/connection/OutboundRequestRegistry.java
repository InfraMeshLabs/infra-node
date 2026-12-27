package com.inframesh.node.connection;

import com.inframesh.node.dto.connection.NodeEnvelope;
import com.inframesh.node.dto.connection.NodeError;
import com.inframesh.node.dto.router.RoutingRequest;
import com.inframesh.node.dto.worker.WorkerRequest;
import com.inframesh.node.enums.NodeMessageType;
import com.inframesh.node.enums.NodeRequestOutcome;
import com.inframesh.node.monitor.ActiveRequestCounter;
import com.inframesh.node.worker.TrackedCall;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.http.WebSocket;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Runs the non-streaming REQUESTs a {@link NodeRequestHandler} serves on behalf of
 * {@link WebSocketOutboundNodeConnection}: one {@link ActiveRequest} per in-flight REQUEST,
 * keyed by the connection it arrived on and its {@code requestId}.
 *
 * A CANCEL for a request that has not started yet stops it from starting; for a running one it
 * interrupts the handler's thread. Either way the request leaves the registry, the active count
 * and sends its single final message only when the handler call has actually returned (or never
 * started) and the work it described with {@code WorkerCalls} has ended - not when the cancel was requested. A handler that ignores the interrupt therefore
 * stays tracked and counted until it returns. A cancelled request ends with
 * {@code ERROR(}{@link NodeError#CANCELLED}{@code )}, never a RESPONSE, even if the handler returns a result.
 *
 * Every request ends exactly once, whichever of completion / failure / cancellation decides it
 * first; the decision and the interrupt are taken under the request's lock so the handler thread
 * is never interrupted after it left the handler (it is a pooled thread).
 *
 * Request deadline (0.1.15): a {@code WorkerRequest} / {@code RoutingRequest} carrying {@code timeoutMillis} is measured
 * from its arrival. Already expired when its turn comes (zero / negative, or used up while queued) - it never reaches the
 * handler and ends with {@code ERROR(}{@link NodeError#REQUEST_FAILED}{@code )}. Otherwise the remaining budget cancels it
 * exactly like a CANCEL would (interrupt, {@code ERROR(CANCELLED)}) - whichever of the two comes first. Without the field
 * nothing changes.
 */
final class OutboundRequestRegistry {

    private static final Logger log = LoggerFactory.getLogger(OutboundRequestRegistry.class);

    private enum State { QUEUED, RUNNING, DONE }

    private record Key(WebSocket webSocket, String requestId) {
    }

    private final WebSocketOutboundNodeConnection connection;
    private final NodeRequestHandler<?, ?> handler;
    private final Executor executor;
    // Fires request deadlines; the task only takes the request's lock and interrupts (cheap), so it may share the
    // connection's scheduler.
    private final ScheduledExecutorService timers;
    private final ActiveRequestCounter activeRequestCounter;
    private final JsonMapper jsonMapper = JsonMapper.shared();
    private final Map<Key, ActiveRequest> activeRequests = new ConcurrentHashMap<>();
    // Only inference holds a Worker slot in Console; a Router's decision has nothing to report after a connection loss.
    private final boolean inference;

    OutboundRequestRegistry(WebSocketOutboundNodeConnection connection,
                            NodeRequestHandler<?, ?> handler,
                            Executor executor,
                            ScheduledExecutorService timers,
                            ActiveRequestCounter activeRequestCounter) {
        this.connection = connection;
        this.handler = handler;
        this.executor = executor;
        this.timers = timers;
        this.activeRequestCounter = activeRequestCounter;
        this.inference = WorkerRequest.class.isAssignableFrom(handler.requestType());
    }

    /**
     * Called on the WebSocket listener thread: the request is registered before it is handed to the
     * executor, so a CANCEL arriving right behind its REQUEST always finds it.
     */
    void start(WebSocket webSocket, NodeEnvelope<JsonNode> envelope) {
        ActiveRequest request = new ActiveRequest(new Key(webSocket, envelope.requestId()), envelope.payload());
        if (activeRequests.putIfAbsent(request.key, request) != null) {
            log.warn("Received REQUEST for an already active request, ignoring. requestId={}", envelope.requestId());
            return;
        }
        if (inference) {
            connection.requestStarted(envelope.requestId(), request.call);
        }

        try {
            executor.execute(request::run);
        } catch (RejectedExecutionException e) {
            // The node is shutting down. Nothing ran, so nothing to count down - just leave the registry.
            log.warn("Could not start REQUEST, executor rejected it. requestId={}", envelope.requestId());
            request.finish(connection.newEnvelope(NodeMessageType.ERROR, envelope.requestId(),
                    new NodeError(NodeError.REQUEST_FAILED, "Node is shutting down")));
        }
    }

    /** A CANCEL for an unknown or already finished request is a no-op. */
    void cancel(WebSocket webSocket, String requestId) {
        ActiveRequest request = activeRequests.get(new Key(webSocket, requestId));
        if (request != null) {
            request.cancel("CANCEL received");
        }
    }

    /** Cancels every request that arrived on {@code webSocket} ({@code null}: on any connection). */
    void cancelAll(WebSocket webSocket, String reason) {
        for (ActiveRequest request : List.copyOf(activeRequests.values())) {
            if (webSocket == null || request.key.webSocket == webSocket) {
                request.cancel(reason);
            }
        }
    }

    /** Package-private test seam: requests not yet ended (queued, running, or cancelled but still running). */
    int size() {
        return activeRequests.size();
    }

    private final class ActiveRequest {

        private final Key key;
        private final JsonNode payload;
        // Guarded by this: the state, the cancel decision and the interrupt are one atomic step.
        private State state = State.QUEUED;
        private boolean cancelRequested;
        private Thread runner;
        // Arrival on the listener thread - the deadline budget counts from here, queueing included.
        private final long receivedNanos = System.nanoTime();
        private volatile ScheduledFuture<?> deadlineTask;
        // Console always waits for the end of a cancelled request (ERROR(CANCELLED)) - nothing to mark, unlike a stream.
        private final TrackedCall call = new TrackedCall(() -> { });

        private ActiveRequest(Key key, JsonNode payload) {
            this.key = key;
            this.payload = payload;
        }

        void run() {
            synchronized (this) {
                if (state != State.QUEUED) {
                    return; // cancelled before it started - cancel() already ended it
                }
                state = State.RUNNING;
                runner = Thread.currentThread();
            }

            NodeEnvelope<?> outcome = null;
            boolean counted = false;
            try {
                Object request;
                try {
                    request = jsonMapper.treeToValue(payload, handler.requestType());
                } catch (RuntimeException e) {
                    log.warn("Failed to parse REQUEST payload, requestId={}", key.requestId, e);
                    outcome = connection.newEnvelope(NodeMessageType.ERROR, key.requestId,
                            new NodeError(NodeError.MALFORMED_PAYLOAD, "Malformed request payload"));
                    return;
                }

                Long timeoutMillis = timeoutMillis(request);
                if (timeoutMillis != null) {
                    long remainingMillis = timeoutMillis - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - receivedNanos);
                    if (remainingMillis <= 0) {
                        log.info("Outbound request expired before it started, not running it. requestId={}, timeoutMillis={}", key.requestId, timeoutMillis);
                        outcome = connection.newEnvelope(NodeMessageType.ERROR, key.requestId,
                                new NodeError(NodeError.REQUEST_FAILED, "Request deadline already passed"));
                        return;
                    }
                    scheduleDeadline(remainingMillis);
                }

                // Active only while the handler runs - sending the RESPONSE/ERROR afterwards is not inference.
                activeRequestCounter.increment();
                counted = true;
                try {
                    outcome = connection.newEnvelope(NodeMessageType.RESPONSE, key.requestId, handle(request));
                } catch (RuntimeException e) {
                    outcome = failure(e);
                }
            } finally {
                end(outcome, counted);
            }
        }

        // The handler call has returned (or never started): from here on nothing may interrupt this
        // pooled thread. outcome is null only if the handler threw an Error: an uncancelled request then
        // sends nothing, as before cancellation existed (only its end is recorded); a cancelled one still sends ERROR(CANCELLED) -
        // the handler did end - and the Error keeps propagating to the executor either way.
        private void end(NodeEnvelope<?> outcome, boolean counted) {
            ScheduledFuture<?> deadline = deadlineTask;
            if (deadline != null) {
                deadline.cancel(false);
            }
            boolean cancelled;
            synchronized (this) {
                state = State.DONE;
                runner = null;
                cancelled = cancelRequested;
            }
            Thread.interrupted(); // clear an interrupt the handler did not consume
            if (cancelled) {
                // Its client is gone, so the end is reported only once the work the handler described (WorkerCalls) has ended too: a
                // .block() returns at the interrupt, blocking work behind it may not.
                call.over(true, known -> {
                    if (counted) {
                        activeRequestCounter.decrement();
                    }
                    log.info("Cancelled outbound request ended, requestId={}", key.requestId);
                    finish(cancelledEnvelope());
                });
                return;
            }
            if (counted) {
                activeRequestCounter.decrement();
            }
            // Answered at once, whatever still runs - the client waits for it.
            if (outcome != null) {
                finish(outcome);
            } else {
                activeRequests.remove(key, this);
                if (inference) {
                    connection.requestEnded(key.webSocket, key.requestId, call, NodeRequestOutcome.FAILED, false);
                }
            }
        }

        private void scheduleDeadline(long remainingMillis) {
            try {
                deadlineTask = timers.schedule(() -> cancel("request deadline (timeoutMillis) exceeded"), remainingMillis, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException e) {
                // Shutting down: every request is cancelled with the connection anyway; Console's own deadline still applies.
                log.debug("Could not schedule the request deadline, scheduler is shut down. requestId={}", key.requestId);
            }
        }

        @SuppressWarnings("unchecked")
        private Object handle(Object request) {
            return call.handle(() -> ((NodeRequestHandler<Object, ?>) handler).handle(request));
        }

        private NodeEnvelope<?> failure(RuntimeException e) {
            log.warn("Outbound request failed, requestId={}", key.requestId, e);
            return connection.newEnvelope(NodeMessageType.ERROR, key.requestId, NodeErrorCarrier.toNodeError(e));
        }

        void cancel(String reason) {
            boolean endNow;
            synchronized (this) {
                if (state == State.DONE || cancelRequested) {
                    return; // already ended, or already cancelled
                }
                cancelRequested = true;
                endNow = state == State.QUEUED;
                if (endNow) {
                    state = State.DONE; // the queued run() will see this and not start the handler
                } else {
                    runner.interrupt();
                }
            }
            log.info("Cancelling outbound request, requestId={}, started={}, reason={}", key.requestId, !endNow, reason);
            if (endNow) {
                finish(cancelledEnvelope());
            }
        }

        private NodeEnvelope<?> cancelledEnvelope() {
            return connection.newEnvelope(NodeMessageType.ERROR, key.requestId, new NodeError(NodeError.CANCELLED, "Request cancelled"));
        }

        // The one place a request leaves the registry; its final message is sent at most once, after
        // that, and only over the connection it arrived on. Once that connection is lost only the fact that an inference
        // request has ended is reported on the next one (EndedRequests), never this message.
        void finish(NodeEnvelope<?> finalMessage) {
            activeRequests.remove(key, this);
            if (inference) {
                connection.sendFinal(key.webSocket, call, finalMessage);
            } else {
                connection.sendIfSameConnection(key.webSocket, finalMessage);
            }
        }
    }

    // The request types that carry a deadline; any other handler request type has none.
    private static Long timeoutMillis(Object request) {
        if (request instanceof WorkerRequest worker) {
            return worker.timeoutMillis();
        }
        if (request instanceof RoutingRequest routing) {
            return routing.timeoutMillis();
        }
        return null;
    }
}
