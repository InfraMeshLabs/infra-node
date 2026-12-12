package com.inframesh.node.router;

import com.inframesh.node.dto.router.DirectRouteCancelResponse.Status;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class DirectRouteRegistryTest {

    private final AtomicLong clock = new AtomicLong();
    private final DirectRouteRegistry registry = new DirectRouteRegistry(clock::get, Duration.ofSeconds(60), 3);

    private static String id() {
        return UUID.randomUUID().toString();
    }

    @Test
    void runningCallIsTrackedAndLeavesOnEnd() {
        String call = id();
        assertThat(registry.start(call)).isTrue();
        assertThat(registry.runningCount()).isEqualTo(1);
        registry.end(call);
        assertThat(registry.runningCount()).isZero();
        assertThat(registry.tombstoneCount()).isZero();
    }

    @Test
    void sameCallCannotStartTwice() {
        String call = id();
        assertThat(registry.start(call)).isTrue();
        assertThat(registry.start(call)).isFalse();
        registry.end(call);
        assertThat(registry.start(call)).isTrue();   // ended: the id is free again (Console never reuses it)
        registry.end(call);
    }

    @Test
    void cancelInterruptsTheRunningCallOnceAndOnlyThatCall() throws Exception {
        String call = id();
        String other = id();
        CountDownLatch started = new CountDownLatch(2);
        AtomicBoolean callInterrupted = new AtomicBoolean();
        AtomicBoolean otherInterrupted = new AtomicBoolean();
        AtomicReference<Integer> interruptsSeen = new AtomicReference<>(0);
        CountDownLatch release = new CountDownLatch(1);

        Thread a = new Thread(() -> {
            registry.start(call);
            started.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException e) {
                callInterrupted.set(true);
                interruptsSeen.set(1);
            }
            try {
                // a second cancel must not interrupt again
                release.await();
                interruptsSeen.set(Thread.currentThread().isInterrupted() ? 2 : 1);
            } catch (InterruptedException e) {
                interruptsSeen.set(2);
            } finally {
                registry.end(call);
            }
        });
        Thread b = new Thread(() -> {
            registry.start(other);
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                otherInterrupted.set(true);
            } finally {
                registry.end(other);
            }
        });
        a.start();
        b.start();
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

        assertThat(registry.cancel(call)).isEqualTo(Status.CANCEL_REQUESTED);
        waitUntil(callInterrupted::get);
        assertThat(registry.cancel(call)).isEqualTo(Status.CANCEL_REQUESTED);   // idempotent
        release.countDown();
        a.join(5000);
        b.join(5000);

        assertThat(interruptsSeen.get()).isEqualTo(1);
        assertThat(otherInterrupted).isFalse();
        assertThat(registry.runningCount()).isZero();
        assertThat(registry.tombstoneCount()).isZero();
    }

    @Test
    void cancelBeforeStartRefusesTheLaterStart() {
        String call = id();
        assertThat(registry.cancel(call)).isEqualTo(Status.NOT_RUNNING);
        assertThat(registry.cancel(call)).isEqualTo(Status.NOT_RUNNING);   // idempotent, one tombstone
        assertThat(registry.tombstoneCount()).isEqualTo(1);
        assertThat(registry.start(call)).isFalse();
        assertThat(registry.tombstoneCount()).isZero();                    // consumed
        assertThat(registry.runningCount()).isZero();
    }

    @Test
    void cancelOfAFinishedOrUnknownCallIsNotRunning() {
        String call = id();
        registry.start(call);
        registry.end(call);
        assertThat(registry.cancel(call)).isEqualTo(Status.NOT_RUNNING);
        assertThat(registry.cancel(id())).isEqualTo(Status.NOT_RUNNING);
        assertThat(registry.runningCount()).isZero();
    }

    @Test
    void tombstonesExpire() {
        String call = id();
        registry.cancel(call);
        clock.addAndGet(Duration.ofSeconds(60).toNanos());
        assertThat(registry.start(call)).isTrue();   // expired: no longer refused
        registry.end(call);
    }

    @Test
    void tombstonesAreCappedAndExpiredOnesMakeRoom() {
        registry.cancel(id());
        registry.cancel(id());
        registry.cancel(id());
        String late = id();
        assertThat(registry.cancel(late)).isEqualTo(Status.NOT_RUNNING_UNRECORDED);
        assertThat(registry.tombstoneCount()).isEqualTo(3);
        assertThat(registry.start(late)).isTrue();   // not recorded, so not refused
        registry.end(late);

        clock.addAndGet(Duration.ofSeconds(61).toNanos());
        assertThat(registry.cancel(id())).isEqualTo(Status.NOT_RUNNING);
        assertThat(registry.tombstoneCount()).isEqualTo(1);
    }

    @Test
    void reusedThreadIsNeverInterruptedByAnEarlierCallsCancel() {
        String first = id();
        registry.start(first);
        registry.end(first);
        String second = id();
        registry.start(second);                                       // same (pooled) thread, next call
        assertThat(registry.cancel(first)).isEqualTo(Status.NOT_RUNNING);
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
        registry.end(second);
    }

    @Test
    void endClearsAnInterruptTheHandlerDidNotConsume() {
        String call = id();
        registry.start(call);
        assertThat(registry.cancel(call)).isEqualTo(Status.CANCEL_REQUESTED);
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
        registry.end(call);
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
    }

    // Start and cancel racing: the cancel either finds the call running (and interrupts it) or leaves a tombstone that refuses it.
    @Test
    void startAndCancelRace() throws Exception {
        DirectRouteRegistry big = new DirectRouteRegistry();
        for (int i = 0; i < 500; i++) {
            String call = id();
            CyclicBarrier barrier = new CyclicBarrier(2);
            CompletableFuture<Status> cancel = CompletableFuture.supplyAsync(() -> {
                await(barrier);
                return big.cancel(call);
            });
            await(barrier);
            boolean started = big.start(call);
            // This thread plays the handler: when the cancel finds the call running it interrupts this thread, possibly before the
            // future completes. Wait uninterruptibly (join keeps the interrupt status) so the expected cancel interrupt is asserted
            // below instead of aborting the wait.
            Status status = cancel.orTimeout(5, TimeUnit.SECONDS).join();
            if (started) {
                assertThat(status).isEqualTo(Status.CANCEL_REQUESTED);
                assertThat(Thread.currentThread().isInterrupted()).as("cancel signalled the running call").isTrue();
                big.end(call);
                assertThat(Thread.currentThread().isInterrupted()).isFalse();
            } else {
                assertThat(status).isEqualTo(Status.NOT_RUNNING);
                assertThat(Thread.currentThread().isInterrupted()).as("a refused call is never interrupted").isFalse();
            }
        }
        assertThat(big.runningCount()).isZero();
    }

    // End and cancel racing: once end() returned, the thread carries no interrupt, whichever came first.
    @Test
    void endAndCancelRace() throws Exception {
        DirectRouteRegistry big = new DirectRouteRegistry();
        for (int i = 0; i < 500; i++) {
            String call = id();
            big.start(call);
            CyclicBarrier barrier = new CyclicBarrier(2);
            CompletableFuture<Status> cancel = CompletableFuture.supplyAsync(() -> {
                await(barrier);
                return big.cancel(call);
            });
            await(barrier);
            big.end(call);
            assertThat(Thread.currentThread().isInterrupted()).isFalse();
            assertThat(cancel.get(5, TimeUnit.SECONDS)).isIn(Status.CANCEL_REQUESTED, Status.NOT_RUNNING);
        }
        assertThat(big.runningCount()).isZero();
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime() - deadline).isNegative();
            Thread.onSpinWait();
        }
    }
}
