package com.inframesh.node.worker;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;

/**
 * For a WebFlux Worker whose DIRECT invoke handler does blocking work ({@link com.inframesh.node.enums.NodeCapability#DIRECT_WORKER_CALL_STATUS},
 * since 0.1.15).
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
}
