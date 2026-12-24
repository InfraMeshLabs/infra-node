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
        for (int i = 0; i < 250 && registry.status(ID, TOKEN).status() != Status.FINISHED; i++) {
            Thread.sleep(20);
        }
        assertThat(registry.status(ID, TOKEN).status()).isEqualTo(Status.FINISHED);
    }

    @Test
    void nestedAndRepeatedDeclarations_countOnce() throws Exception {
        Flux<Long> source = WorkerCalls.endsOnCancel(WorkerCalls.endsOnCancel(Flux.interval(Duration.ofMillis(5)).take(2)).repeat());
        Disposable running = subscribe(source);
        Thread.sleep(50);
        assertThat(registry.status(ID, TOKEN).status()).isEqualTo(Status.RUNNING);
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
        assertThat(registry.status(ID, TOKEN).status()).isEqualTo(Status.RUNNING);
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
            assertThat(each.status(ID, TOKEN).status()).isEqualTo(Status.FINISHED);
            assertThat(each.endedCount()).isEqualTo(1);
            assertThat(each.runningCount()).isZero();
        }
    }

    private String answer() {
        var answer = registry.status(ID, TOKEN);
        return answer.status() + " " + answer.declared();
    }

    private static final Flux<String> OWN_THREAD = Flux.create(sink -> new Thread(() -> sink.next("x")).start());

    /** Where a declaration may sit in the handler's pipeline: the subscriber's context finds it on any thread. */
    static java.util.stream.Stream<Flux<?>> declaredSomewhere() {
        reactor.core.scheduler.Scheduler other = reactor.core.scheduler.Schedulers.boundedElastic();
        return java.util.stream.Stream.of(
                WorkerCalls.endsOnCancel(Flux.never()).subscribeOn(other),
                WorkerCalls.endsOnCancel(Flux.never()).publishOn(other),
                Flux.just(1).publishOn(other).concatMap(x -> WorkerCalls.endsOnCancel(Flux.never())),
                Mono.fromCallable(() -> 1).subscribeOn(other).flatMapMany(x -> Flux.defer(() -> WorkerCalls.endsOnCancel(Flux.never()))),
                Flux.just(1).concatWith(WorkerCalls.endsOnCancel(Flux.<Integer>error(new IllegalStateException())).retryWhen(reactor.util.retry.Retry.fixedDelay(100, Duration.ofMillis(5)))),
                WorkerCalls.endsOnCancel(WorkerCalls.endsOnCancel(Flux.never())));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.MethodSource("declaredSomewhere")
    void declarationAnywhereInThePipeline_isSeen(Flux<?> handler) throws Exception {
        Disposable running = subscribe(handler);
        for (int i = 0; i < 250 && !answer().equals("RUNNING true"); i++) {
            Thread.sleep(10);
        }
        assertThat(answer()).isEqualTo("RUNNING true");
        running.dispose();
        call.cancelled();
        awaitFinished();
        assertThat(registry.runningCount()).isZero();
    }

    /** False is said only once nothing can be declared any more - never while the handler may still do so. */
    @Test
    void undeclared_isSaidOnlyAfterTheCallIsOver() {
        Disposable running = subscribe(OWN_THREAD);
        assertThat(answer()).isEqualTo("RUNNING null");
        running.dispose();
        call.cancelled();
        assertThat(answer()).isEqualTo("UNKNOWN false");
        call.work.declare();
        assertThat(answer()).as("too late to change it").isEqualTo("UNKNOWN false");
        assertThat(call.work.enter()).as("and nothing it declares starts").isFalse();
    }

    /** The handling may be over before the cancel has reached the declared source (another thread, another stack): not an end yet. */
    @Test
    void declaredStream_isRunningUntilItsOwnSubscriptionIsOver() throws Exception {
        Disposable running = subscribe(WorkerCalls.endsOnCancel(Flux.never()));
        call.cancelled();
        assertThat(answer()).isEqualTo("RUNNING true");
        running.dispose();
        awaitFinished();
    }

    /** Two subscriptions of one declared source in the same call: the call has ended with the last one. */
    @Test
    void severalSubscriptions_endWithTheLast() throws Exception {
        Flux<Object> source = WorkerCalls.endsOnCancel(Flux.never());
        Disposable first = subscribe(source);
        Disposable second = subscribe(source);
        call.cancelled();
        first.dispose();
        assertThat(answer()).isEqualTo("RUNNING true");
        second.dispose();
        awaitFinished();
    }

    /** What the SDK cannot see, by contract: a declaration made by a thread or a subscription that has no connection to the call. */
    @Test
    void declarationOutsideTheCallsPipeline_isNotSeen() throws Exception {
        CountDownLatch ran = new CountDownLatch(1);
        Disposable running = subscribe(Flux.create(sink -> new Thread(() -> {
            WorkerCalls.blocking(() -> "x").block();
            ran.countDown();
        }).start()));
        assertThat(ran.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(answer()).isEqualTo("RUNNING null");
        running.dispose();
        call.cancelled();
        assertThat(answer()).isEqualTo("UNKNOWN false");
    }
}
