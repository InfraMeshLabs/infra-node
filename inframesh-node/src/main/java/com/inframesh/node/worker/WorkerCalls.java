package com.inframesh.node.worker;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.context.ContextView;

import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;

/**
 * How a Worker's inference handler says when its work is over once its caller is gone (since 0.1.15) - the same for both connection
 * modes. Console keeps the Worker slot of a cancelled call until the work described here has ended:
 * <ul>
 *     <li>DIRECT, with {@link com.inframesh.node.enums.NodeCapability#DIRECT_WORKER_CALL_STATUS}: a cancelled WebFlux call whose handler
 *     uses neither method is reported as {@code UNKNOWN} with {@code declared=false}, never as {@code FINISHED}, and its slot is free at
 *     once. In Spring MVC use them on the request thread, while building what the handler returns.</li>
 *     <li>OUTBOUND, with a Console that supports it (0.4.0): a cancelled call whose handler uses neither method is over when its stream
 *     has been cancelled or its handler has returned, whatever still runs behind it.</li>
 * </ul>
 * Use it while building or subscribing what the handler returns. An OUTBOUND {@code NodeRequestHandler} that ends in {@code .block()} has
 * no Reactor context: there it must be used on the thread that called the handler, not inside a later operator on another thread.
 */
public final class WorkerCalls {

    /** Reactor Context key of the tracked call. */
    static final Class<TrackedCall> CONTEXT_KEY = TrackedCall.class;

    private WorkerCalls() {
    }

    /**
     * {@code Mono.fromCallable(work).subscribeOn(Schedulers.boundedElastic())}, and the call it belongs to counts as running until
     * {@code work} has really returned. Cancelling a Mono only interrupts the thread: blocking work that ignores the interrupt keeps
     * running, which nothing outside can see. Outside a tracked call it is just that Mono.
     */
    public static <T> Mono<T> blocking(Callable<T> work) {
        TrackedCall built = TrackedCall.current();
        return Mono.deferContextual(context -> {
            TrackedCall call = declare(context, built);
            return Mono.fromCallable(call == null ? work : () -> {
                if (!call.enter()) {
                    throw new CancellationException("The call was cancelled before it started");
                }
                try {
                    return work.call();
                } finally {
                    call.exit();
                }
            }).subscribeOn(Schedulers.boundedElastic());
        });
    }

    /**
     * {@code source} as it is, declaring that cancelling it ends the work behind it, so a cancelled call has ended with the cancel. True
     * for a non-blocking runtime call that the cancel closes, e.g. a {@code WebClient} response body. Do not use it for blocking work
     * (that is {@link #blocking}), for work on a thread of its own or for a shared (hot) publisher: those go on after the cancel.
     * It speaks for the whole call: other work the same handler starts must end with the cancel too or run in {@link #blocking}. It says
     * nothing about whether the runtime itself stops computing once its connection is closed. Outside a tracked call it does nothing.
     */
    public static <T> Flux<T> endsOnCancel(Flux<T> source) {
        TrackedCall built = TrackedCall.current();
        return Flux.deferContextual(context -> {
            TrackedCall call = declare(context, built);
            // Counted until this subscription is really over: an answer or a failure that overtakes the cancel must not end the call first.
            return call != null && call.enter() ? source.doFinally(signal -> call.exit()) : source;
        });
    }

    // On the subscribing thread. The subscriber's own call comes first: a publisher may be built once and subscribed by many calls.
    private static TrackedCall declare(ContextView context, TrackedCall built) {
        TrackedCall current = TrackedCall.current();
        TrackedCall call = context.getOrDefault(CONTEXT_KEY, current != null ? current : built);
        if (call != null) {
            call.declare();
        }
        return call;
    }
}
