package edu.hse.concurrency.metrics;

import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

public class MetricsRegistryImpl implements MetricsRegistry {

    private final ConcurrentHashMap<MetricId, Object> metrics = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, long[]> timerBounds = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<Subscription> subscriptions = new CopyOnWriteArrayList<>();

    @Override
    public Counter counter(String name, Map<String, String> tags) {
        MetricId id = new MetricId(name, tags);
        requireSuffix(name, "_total");
        return register(id, MetricType.COUNTER, Counter.class, CounterValue::new);
    }

    @Override
    public Gauge gauge(String name, Map<String, String> tags) {
        MetricId id = new MetricId(name, tags);
        if (name.endsWith("_total") || name.endsWith("_seconds") || name.endsWith("_bucket")
                || name.endsWith("_count") || name.endsWith("_sum")) {
            throw new IllegalArgumentException("Reserved gauge suffix: " + name);
        }
        return register(id, MetricType.GAUGE, Gauge.class, GaugeValue::new);
    }

    @Override
    public Timer timer(String name, Map<String, String> tags, long... upperBoundsNanos) {
        Objects.requireNonNull(upperBoundsNanos, "upperBoundsNanos");
        MetricId id = new MetricId(name, tags);
        requireSuffix(name, "_seconds");
        if (upperBoundsNanos.length < 1 || upperBoundsNanos.length > 20) {
            throw new IllegalArgumentException("Expected 1 to 20 timer bounds");
        }
        long[] bounds = upperBoundsNanos.clone();
        long previous = -1;
        for (long bound : bounds) {
            if (bound <= previous) {
                throw new IllegalArgumentException("Timer bounds must be nonnegative and strictly increasing");
            }
            previous = bound;
        }
        long[] existing = timerBounds.putIfAbsent(name, bounds);
        if (existing != null && !Arrays.equals(existing, bounds)) {
            throw new IllegalArgumentException("Conflicting timer bounds: " + name);
        }
        return register(id, MetricType.TIMER, Timer.class, () -> new HistogramTimer(bounds));
    }

    private static void requireSuffix(String name, String suffix) {
        if (!name.endsWith(suffix)) {
            throw new IllegalArgumentException("Expected suffix " + suffix + " in " + name);
        }
    }

    private <T> T register(MetricId id, MetricType type, Class<T> metricClass, Supplier<T> factory) {
        Object existing = metrics.get(id);
        if (existing != null) {
            return metricClass.cast(existing);
        }
        T metric = factory.get();
        existing = metrics.putIfAbsent(id, metric);
        if (existing != null) {
            return metricClass.cast(existing);
        }

        // The iterator keeps the subscription list as it was at dispatch time.
        for (Subscription subscription : subscriptions) {
            try {
                subscription.listener.onRegistration(id, type);
            } catch (RuntimeException ignored) {
                // One listener must not interrupt delivery to the others.
            }
        }
        return metric;
    }

    @Override
    public String scrape() {
        return PrometheusText.format(metrics);
    }

    @Override
    public Registration onRegistration(RegistrationListener listener) {
        Subscription subscription = new Subscription(Objects.requireNonNull(listener, "listener"));
        subscriptions.add(subscription);
        return subscription;
    }

    private final class Subscription implements Registration {
        private final RegistrationListener listener;

        Subscription(RegistrationListener listener) {
            this.listener = listener;
        }

        @Override
        public void close() {
            subscriptions.remove(this);
        }
    }

    private static final class CounterValue implements Counter {
        private final LongAdder value = new LongAdder();

        public void increment() {
            value.increment();
        }

        public long count() {
            return value.sum();
        }
    }

    private static final class GaugeValue implements Gauge {
        private final AtomicLong value = new AtomicLong();

        public void set(long next) {
            value.set(next);
        }

        public long get() {
            return value.get();
        }
    }
}
