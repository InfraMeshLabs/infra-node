package com.inframesh.node.worker;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;

/**
 * How a WebFlux Worker's DIRECT handler says when its work is over once its caller is gone
 * ({@link com.inframesh.node.enums.NodeCapability#DIRECT_WORKER_CALL_STATUS}, since 0.1.15). A cancelled call whose handler uses neither
 * method is reported as {@code UNKNOWN}, never as {@code FINISHED}.
 */
public final class DirectCalls {

    /** Reactor Context key of the tracked call. */
    static final Class<DirectCallRegistry.Call> CONTEXT_KEY = DirectCallRegistry.Call.class;

    private DirectCalls() {
    }

    /**
     * {@code Mono.fromCallable(work).subscribeOn(Schedulers.boundedElastic())}, and the DIRECT call it belongs to counts as running
     * until {@code work} has really returned. Cancelling a Mono only interrupts the thread: blocking work that ignores the interrupt
     * keeps running, which nothing outside can see. Without this method a cancelled WebFlux invoke is reported as {@code UNKNOWN}.
     * Outside a tracked DIRECT call (OUTBOUND, an older Console) it is just that Mono.
     */
    public static <T> Mono<T> blocking(Callable<T> work) {
        return Mono.<T>deferContextual(context -> {
            DirectCallRegistry.Call call = context.getOrDefault(CONTEXT_KEY, null);
            if (call == null) {
                return Mono.fromCallable(work);
            }
            call.observe();
            return Mono.fromCallable(() -> {
                if (!call.enter()) {
                    throw new CancellationException("The call was cancelled before it started");
                }
                try {
                    return work.call();
                } finally {
                    call.exit();
                }
            });
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * {@code source} as it is, declaring that cancelling it ends the work behind it, so a cancelled DIRECT call counts as finished. True
     * for a non-blocking runtime call that the cancel closes, e.g. a {@code WebClient} response body. Do not use it for blocking work
     * (that is {@link #blocking}), for work on a thread of its own or for a shared (hot) publisher: those go on after the cancel.
     * It speaks for the whole call: other work the same handler starts must end with the cancel too or run in {@link #blocking}. It says
     * nothing about whether the runtime itself stops computing once its connection is closed. Outside a tracked DIRECT call it does nothing.
     */
    public static <T> Flux<T> endsOnCancel(Flux<T> source) {
        return Flux.deferContextual(context -> {
            DirectCallRegistry.Call call = context.getOrDefault(CONTEXT_KEY, null);
            if (call != null) {
                call.observe();
            }
            return source;
        });
    }
}
