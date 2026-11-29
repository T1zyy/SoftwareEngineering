package edu.hse.concurrency.metrics;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;

final class HistogramTimer implements Timer {
    private final long[] bounds;
    private final AtomicReference<State> state;

    HistogramTimer(long[] bounds) {
        this.bounds = bounds;
        state = new AtomicReference<>(new State(0, 0, new long[bounds.length + 1]));
    }

    long upperBound(int index) {
        return bounds[index];
    }

    @Override
    public void record(long nanos) {
        if (nanos < 0) {
            throw new IllegalArgumentException("Negative duration: " + nanos);
        }
        int index = Arrays.binarySearch(bounds, nanos);
        int bucket = index >= 0 ? index : -index - 1;
        state.updateAndGet(previous -> previous.record(bucket, nanos));
    }

    @Override
    public TimerSnapshot snapshot() {
        State current = state.get();
        var cumulative = new ArrayList<Long>(current.frequencies.length);
        long count = 0;
        for (long frequency : current.frequencies) {
            count += frequency;
            cumulative.add(count);
        }
        return new TimerSnapshot(count, current.total, current.max, cumulative);
    }

    // The array belongs to one state and is never modified after publication.
    private record State(long total, long max, long[] frequencies) {
        State record(int bucket, long nanos) {
            long[] next = frequencies.clone();
            next[bucket]++;
            return new State(total + nanos, Math.max(max, nanos), next);
        }
    }
}
