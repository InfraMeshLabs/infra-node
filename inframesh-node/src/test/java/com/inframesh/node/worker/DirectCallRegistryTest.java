package com.inframesh.node.worker;

import com.inframesh.node.dto.worker.DirectCallStatusResponse;
import com.inframesh.node.dto.worker.DirectCallStatusResponse.Status;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class DirectCallRegistryTest {

    private static final String TOKEN = "t".repeat(43);
    private final AtomicLong now = new AtomicLong();
    private final DirectCallRegistry registry = new DirectCallRegistry(now::get, 3);

    @Test
    void goesFromRunningToFinishedOnce_onlyForItsToken() {
        DirectCallRegistry.Call call = registry.start("a", TOKEN);
        assertThat(registry.status("a", TOKEN).status()).isEqualTo(Status.RUNNING);
        assertThat(registry.status("a", "x".repeat(43)).status()).isEqualTo(Status.UNKNOWN);
        assertThat(registry.start("a", TOKEN)).as("same id while running").isNull();
        call.finished();
        assertThat(registry.status("a", TOKEN).status()).isEqualTo(Status.FINISHED);
        assertThat(registry.status("a", "x".repeat(43)).status()).isEqualTo(Status.UNKNOWN);
        assertThat(registry.start("a", TOKEN)).as("same id after its end").isNull();
        assertThat(registry.status("never seen", TOKEN).status()).isEqualTo(Status.UNKNOWN);
    }

    @Test
    void blockingWorkKeepsTheCallRunning_andItsEndIsKnownEvenAfterACancel() {
        DirectCallRegistry.Call call = registry.start("a", TOKEN);
        call.work.declare();
        assertThat(call.work.enter()).isTrue();
        call.cancelled();
        assertThat(registry.status("a", TOKEN).status()).isEqualTo(Status.RUNNING);
        call.work.exit();
        assertThat(registry.status("a", TOKEN).status()).isEqualTo(Status.FINISHED);
        assertThat(call.work.enter()).as("work must not start any more").isFalse();
    }

    @Test
    void cancelWhoseEndNobodySees_isUnknown() {
        registry.start("a", TOKEN).cancelled();
        assertThat(registry.status("a", TOKEN).status()).isEqualTo(Status.UNKNOWN);
        assertThat(registry.runningCount()).isZero();
    }

    @Test
    void concurrentEnds_settleOnce_andNeverFinishAWorkThatRuns() throws Exception {
        DirectCallRegistry registry = new DirectCallRegistry();
        java.util.concurrent.ExecutorService threads = java.util.concurrent.Executors.newFixedThreadPool(4);
        try {
            for (int i = 0; i < 2_000; i++) {
                String id = "race-" + i;
                DirectCallRegistry.Call call = registry.start(id, TOKEN);
                call.work.declare();
                call.work.enter();
                java.util.concurrent.CyclicBarrier together = new java.util.concurrent.CyclicBarrier(4);
                var ends = java.util.List.<java.util.concurrent.Callable<Object>>of(
                        () -> { together.await(); call.finished(); return null; },
                        () -> { together.await(); call.cancelled(); return null; },
                        () -> { together.await(); return registry.start(id, TOKEN); },
                        () -> { together.await(); return registry.status(id, TOKEN).status(); });
                var results = threads.invokeAll(ends);
                assertThat(results.get(2).get()).as("the id is refused while it is known").isNull();
                assertThat(results.get(3).get()).isEqualTo(Status.RUNNING);
                call.work.exit();
                assertThat(registry.status(id, TOKEN).status()).isEqualTo(Status.FINISHED);
                call.finished();    // a late callback
                call.cancelled();
                assertThat(registry.status(id, TOKEN).status()).isEqualTo(Status.FINISHED);
            }
            assertThat(registry.runningCount()).isZero();
            assertThat(registry.endedCount()).as("all of them were asked about").isEqualTo(2_000);
        } finally {
            threads.shutdownNow();
        }
    }

    @Test
    void endedCallsAreBoundedByCountAndAge() {
        for (int i = 0; i <= DirectCallRegistry.MAX_ENDED; i++) {
            registry.start("c" + i, TOKEN).finished();
        }
        assertThat(registry.endedCount()).isEqualTo(DirectCallRegistry.MAX_ENDED);
        assertThat(registry.status("c0", TOKEN).status()).isEqualTo(Status.UNKNOWN);
        assertThat(registry.status("c1", TOKEN).status()).isEqualTo(Status.FINISHED);
        now.set(DirectCallRegistry.ENDED_TTL.toNanos() + 1);
        assertThat(registry.status("c1", TOKEN).status()).isEqualTo(Status.UNKNOWN);
        assertThat(registry.endedCount()).isZero();
    }

    /** Losing a record - by count, by age or by a restart - says UNKNOWN, never FINISHED; asking again and running for long lose nothing. */
    @Test
    void aLostRecordIsNeverFinished_andLongRunsAndRepeatedQuestionsLoseNothing() {
        DirectCallRegistry.Call longRun = registry.start("long", TOKEN);
        now.set(3 * DirectCallRegistry.ENDED_TTL.toNanos());
        assertThat(registry.status("long", TOKEN).status()).isEqualTo(Status.RUNNING);
        longRun.finished();
        for (int i = 0; i < 100; i++) {
            assertThat(registry.status("long", TOKEN).status()).isEqualTo(Status.FINISHED);
        }
        assertThat(registry.endedCount()).isEqualTo(1);
        assertThat(new DirectCallRegistry().status("long", TOKEN).status()).isEqualTo(Status.UNKNOWN);

        for (int i = 0; i < DirectCallRegistry.MAX_RUNNING; i++) {
            DirectCallRegistry.Call call = registry.start("w" + i, TOKEN);
            call.work.declare();
            call.cancelled();
        }
        assertThat(registry.status("long", TOKEN)).isEqualTo(new DirectCallStatusResponse(Status.UNKNOWN, null));
        assertThat(registry.status("w0", TOKEN).status()).isEqualTo(Status.FINISHED);
    }

    /** A Worker that answers thousands of calls a second still knows the few Console waits for when it is asked again a second later. */
    @Test
    void endedCallsConsoleWaitsFor_areNotPushedOutByOrdinaryOnes() {
        DirectCallRegistry.Call asked = registry.start("asked", TOKEN);
        assertThat(registry.status("asked", TOKEN).status()).isEqualTo(Status.RUNNING);
        asked.finished();
        DirectCallRegistry.Call cancelled = registry.start("cancelled", TOKEN);
        cancelled.work.declare();
        cancelled.cancelled();
        registry.start("answer lost", TOKEN).finished();
        assertThat(registry.status("answer lost", TOKEN).status()).isEqualTo(Status.FINISHED);
        DirectCallRegistry.Call probed = registry.start("probed", TOKEN);
        registry.status("probed", "x".repeat(43));      // another token does not make it one of them
        probed.finished();
        for (int i = 0; i < 3 * DirectCallRegistry.MAX_ENDED; i++) {
            registry.start("c" + i, TOKEN).finished();
        }
        for (String id : java.util.List.of("asked", "cancelled", "answer lost")) {
            assertThat(registry.status(id, TOKEN).status()).as(id).isEqualTo(Status.FINISHED);
            assertThat(registry.start(id, TOKEN)).as(id).isNull();
        }
        assertThat(registry.status("probed", TOKEN).status()).isEqualTo(Status.UNKNOWN);
        assertThat(registry.endedCount()).isEqualTo(DirectCallRegistry.MAX_ENDED + 3);
        for (int i = 0; i <= DirectCallRegistry.MAX_RUNNING; i++) {
            registry.start("w" + i, TOKEN).cancelled();
        }
        assertThat(registry.endedCount()).isEqualTo(DirectCallRegistry.MAX_ENDED + DirectCallRegistry.MAX_RUNNING);
        now.set(DirectCallRegistry.ENDED_TTL.toNanos() + 1);
        registry.status("any", TOKEN);
        assertThat(registry.endedCount()).isZero();
    }

    @Test
    void runningCallsAreNeverDropped_aCallPastTheLimitIsServedUntracked() {
        DirectCallRegistry.Call first = registry.start("1", TOKEN);
        registry.start("2", TOKEN);
        registry.start("3", TOKEN);
        DirectCallRegistry.Call untracked = registry.start("4", TOKEN);
        assertThat(untracked).isNotNull();
        assertThat(registry.status("4", TOKEN).status()).isEqualTo(Status.UNKNOWN);
        untracked.finished();
        assertThat(registry.status("4", TOKEN).status()).isEqualTo(Status.UNKNOWN);
        assertThat(registry.status("1", TOKEN).status()).isEqualTo(Status.RUNNING);
        first.finished();
        assertThat(registry.status("1", TOKEN).status()).isEqualTo(Status.FINISHED);
    }

    /** Only the cancelled, undeclared call itself says declared=false - not a limit, an expiry, another token or an id never seen here. */
    @Test
    void declaredFalse_isSaidForThatCallOnly() {
        for (String id : new String[]{"a", "b", "c"}) {
            registry.start(id, TOKEN);
        }
        DirectCallRegistry.Call untracked = registry.start("d", TOKEN);
        untracked.cancelled();
        assertThat(registry.status("d", TOKEN).declared()).as("past the limit").isNull();
        assertThat(registry.status("a", TOKEN).declared()).as("still running: it may declare").isNull();
        assertThat(registry.status("never seen", TOKEN).declared()).isNull();

        DirectCallRegistry undeclared = new DirectCallRegistry(now::get, 3);
        undeclared.start("a", TOKEN).cancelled();
        assertThat(undeclared.status("a", TOKEN).declared()).isFalse();
        assertThat(undeclared.status("a", "x".repeat(43)).declared()).as("another token").isNull();
        assertThat(undeclared.start("a", TOKEN)).as("the id is still refused").isNull();
        now.set(DirectCallRegistry.ENDED_TTL.toNanos() + 1);
        assertThat(undeclared.status("a", TOKEN).declared()).as("forgotten").isNull();
    }
}
