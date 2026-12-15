package com.inframesh.node.collector;

import com.inframesh.node.dto.NodeHealthResponse.CpuInfo;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** AU-04: CPU usage from tick differences - no blocking sample, no value before the first full interval, never a made-up 0. */
class SystemHealthCollectorTest {

    @Test
    void readingDoesNotBlock_andHasNoValueBeforeTheFirstInterval() {
        AtomicLong clock = new AtomicLong(0);
        SystemHealthCollector collector = new SystemHealthCollector(clock::get);

        long started = System.nanoTime();
        CpuInfo first = collector.getCpuInfo();
        assertThat((System.nanoTime() - started) / 1_000_000).as("no 1s sample any more").isLessThan(200);
        assertThat(first.name()).isNotBlank();
        assertThat(first.usage()).as("not measured yet - null, not 0").isNull();
    }

    @Test
    void usageIsTheAverageSinceThePreviousReading_andIsReusedWithinTheInterval() throws Exception {
        AtomicLong clock = new AtomicLong(0);
        SystemHealthCollector collector = new SystemHealthCollector(clock::get);
        Thread.sleep(300); // let real CPU ticks accumulate

        clock.set(SystemHealthCollector.MIN_SAMPLE_NANOS);
        Double usage = collector.getCpuInfo().usage();
        assertThat(usage).isNotNull().isBetween(0.0, 100.0);

        clock.addAndGet(SystemHealthCollector.MIN_SAMPLE_NANOS / 2);
        assertThat(collector.getCpuInfo().usage()).as("within the interval: the last value").isEqualTo(usage);
    }

    @Test
    void appleGpuNameDoesNotReadTheCpuUsage() {
        AtomicLong clock = new AtomicLong(0);
        SystemHealthCollector collector = new SystemHealthCollector(clock::get);
        assertThat(collector.cpuName()).isEqualTo(collector.getCpuInfo().name());
    }
}
