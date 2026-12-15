package com.inframesh.node.collector;

import java.util.function.Supplier;

/**
 * AU-04: the last reading of a slow collector (an external command such as {@code ioreg} / {@code nvidia-smi}), reused for
 * {@link SystemHealthCollector#MIN_SAMPLE_NANOS} - the same interval as the CPU usage - so concurrent health requests start at most
 * one command per interval instead of one each. A failed reading ({@code null} / empty) is reused the same way; it is not turned
 * into 0. Package-private: not SDK API.
 */
final class RecentReading<T> {

    private T value;
    private long readNanos;
    private boolean read;

    synchronized T get(Supplier<T> reader) {
        long now = System.nanoTime();
        if (!read || now - readNanos >= SystemHealthCollector.MIN_SAMPLE_NANOS) {
            value = reader.get();
            readNanos = System.nanoTime();
            read = true;
        }
        return value;
    }
}
