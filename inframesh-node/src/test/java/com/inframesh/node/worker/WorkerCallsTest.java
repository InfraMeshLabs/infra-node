package com.inframesh.node.worker;

import com.inframesh.node.dto.worker.DirectCallStatusResponse.Status;
import org.junit.jupiter.api.Test;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** What a handler's declaration means for its call, however the handler composes it. */
class WorkerCallsTest {

    private static final String ID = "00000000-0000-0000-0000-000000000001";
    private static final String TOKEN = "t".repeat(43);

    private final DirectCallRegistry registry = new DirectCallRegistry();
    private final DirectCallRegistry.Call call = registry.start(ID, TOKEN);

    private Disposable subscribe(Flux<?> handler) {
        return handler.contextWrite(context -> context.put(WorkerCalls.CONTEXT_KEY, call.work)).subscribe(x -> { }, e -> { });
    }

    private void awaitFinished() throws InterruptedException {
        for (int i = 0; i < 250 && registry.status(ID, TOKEN) != Status.FINISHED; i++) {
            Thread.sleep(20);
        }
        assertThat(registry.status(ID, TOKEN)).isEqualTo(Status.FINISHED);
    }

    @Test
    void nestedAndRepeatedDeclarations_countOnce() throws Exception {
        Flux<Long> source = WorkerCalls.endsOnCancel(WorkerCalls.endsOnCancel(Flux.interval(Duration.ofMillis(5)).take(2)).repeat());
        Disposable running = subscribe(source);
        Thread.sleep(50);
        assertThat(registry.status(ID, TOKEN)).isEqualTo(Status.RUNNING);
        running.dispose();
        call.cancelled();
        call.cancelled();
        awaitFinished();
    }

    /** endsOnCancel never overrules blocking work of the same call, even one that ignores the cancel. */
    @Test
    void blockingWorkNextToADeclaredStream_isWaitedFor() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Disposable running = subscribe(Flux.merge(WorkerCalls.endsOnCancel(Flux.never()), WorkerCalls.blocking(() -> {
            started.countDown();
            while (true) {
                try {
                    release.await();
                    return "done";
                } catch (InterruptedException e) {
                    // keep working
                }
            }
        })));
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        running.dispose();
        call.cancelled();
        assertThat(registry.status(ID, TOKEN)).isEqualTo(Status.RUNNING);
        release.countDown();
        awaitFinished();
    }

    /** A retry that comes after the call is over does not start its work again. */
    @Test
    void retryAfterTheCallIsOver_startsNothing() throws Exception {
        AtomicInteger runs = new AtomicInteger();
        CountDownLatch over = new CountDownLatch(1);
        Mono<String> work = WorkerCalls.blocking(() -> {
            runs.incrementAndGet();
            throw new IllegalStateException("runtime failed");
        });
        CountDownLatch ended = new CountDownLatch(1);
        work.retryWhen(reactor.util.retry.Retry.from(failures -> failures.take(3).concatMap(failure -> Mono.fromCallable(() -> over.await(5, TimeUnit.SECONDS))
                        .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()))))
                .contextWrite(context -> context.put(WorkerCalls.CONTEXT_KEY, call.work)).doFinally(signal -> ended.countDown()).subscribe(x -> { }, e -> { });
        while (runs.get() == 0) {
            Thread.sleep(5);
        }
        call.cancelled();
        awaitFinished();
        over.countDown();
        assertThat(ended.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(runs).hasValue(1);
    }

    /** The end of the call and its cancel may race: whichever comes first, an observed call is finished exactly once. */
    @Test
    void completionAndCancelTogether_settleOnce() throws Exception {
        for (int i = 0; i < 500; i++) {
            DirectCallRegistry each = new DirectCallRegistry();
            DirectCallRegistry.Call raced = each.start(ID, TOKEN);
            raced.work.declare();
            Thread canceller = new Thread(raced::cancelled);
            canceller.start();
            raced.finished();
            canceller.join();
            assertThat(each.status(ID, TOKEN)).isEqualTo(Status.FINISHED);
            assertThat(each.endedCount()).isEqualTo(1);
            assertThat(each.runningCount()).isZero();
        }
    }
}
