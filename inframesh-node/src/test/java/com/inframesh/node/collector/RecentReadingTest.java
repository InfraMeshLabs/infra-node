package com.inframesh.node.collector;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** AU-04: a slow GPU command runs at most once per interval; an unavailable reading stays unavailable (null), not 0. */
class RecentReadingTest {

    @Test
    void readsOncePerInterval_andKeepsAFailedReadingAsIs() throws Exception {
        RecentReading<Double> recent = new RecentReading<>();
        AtomicInteger reads = new AtomicInteger();

        assertThat(recent.get(() -> {
            reads.incrementAndGet();
            return null;
        })).isNull();
        assertThat(recent.get(() -> {
            reads.incrementAndGet();
            return 5.0;
        })).as("within the interval: reused, not re-read").isNull();
        assertThat(reads).hasValue(1);

        Thread.sleep(SystemHealthCollector.MIN_SAMPLE_NANOS / 1_000_000 + 50);
        assertThat(recent.get(() -> {
            reads.incrementAndGet();
            return 5.0;
        })).isEqualTo(5.0);
        assertThat(reads).hasValue(2);
    }
}
