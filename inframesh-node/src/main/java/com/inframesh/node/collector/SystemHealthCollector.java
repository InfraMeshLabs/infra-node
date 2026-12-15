package com.inframesh.node.collector;

import com.inframesh.node.dto.NodeHealthResponse.CpuInfo;
import com.inframesh.node.dto.NodeHealthResponse.MemoryInfo;
import oshi.SystemInfo;
import oshi.hardware.CentralProcessor;
import oshi.hardware.GlobalMemory;

import java.util.function.LongSupplier;

/**
 * CPU usage is the share of busy CPU ticks between two readings - never a blocking sample. Up to the first 0.1.15 tag every call slept
 * one second ({@code getSystemCpuLoad(1000)}), which on a WebFlux node blocked the Netty event loop for every health request (AU-04).
 * Now a call reads the tick counters (no wait): the usage is the average since the previous reading, which is at least
 * {@link #MIN_SAMPLE_NANOS} old - a call within that interval returns the last value. The first reading is taken when the collector
 * is created; until one full interval has passed there is no value ({@code null} = not measured, never 0).
 */
public class SystemHealthCollector {

    static final long MIN_SAMPLE_NANOS = 1_000_000_000L;

    private final SystemInfo systemInfo = new SystemInfo();
    private final CentralProcessor processor = systemInfo.getHardware().getProcessor();
    private final String cpuName = processor.getProcessorIdentifier().getName();
    private final LongSupplier nanoTime;

    // Guarded by this.
    private long[] previousTicks;
    private long previousTicksNanos;
    private Double lastUsage;

    public SystemHealthCollector() {
        this(System::nanoTime);
    }

    SystemHealthCollector(LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
        this.previousTicks = processor.getSystemCpuLoadTicks();
        this.previousTicksNanos = nanoTime.getAsLong();
    }

    public CpuInfo getCpuInfo() {
        return new CpuInfo(cpuName, cpuUsage());
    }

    public MemoryInfo getMemoryInfo() {
        GlobalMemory memory = systemInfo.getHardware().getMemory();

        long total = memory.getTotal();
        long available = memory.getAvailable();
        long used = total - available;

        return new MemoryInfo(total, used, available);
    }

    /** The processor name only - without reading the usage (the Apple GPU name). */
    String cpuName() {
        return cpuName;
    }

    private synchronized Double cpuUsage() {
        long now = nanoTime.getAsLong();
        if (now - previousTicksNanos < MIN_SAMPLE_NANOS) {
            return lastUsage;
        }
        long[] ticks = processor.getSystemCpuLoadTicks();
        double load = processor.getSystemCpuLoadBetweenTicks(previousTicks);
        previousTicks = ticks;
        previousTicksNanos = now;
        // No ticks in the interval (or an unreadable counter) gives no new value - keep the last one.
        if (!Double.isNaN(load) && load >= 0) {
            lastUsage = round(load * 100);
        }
        return lastUsage;
    }

    private double round(double value) {
        return Math.round(value * 100.0) / 100.0;
    }
}
