package edu.hse.concurrency.metrics;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(10)
class MetricsConcurrencyTest {
    private final MetricsRegistry registry = new MetricsRegistryImpl();

    @Test
    void snapshotAndScrapeSeeWholeRecordsDuringWrites() throws Exception {
        Timer timer = registry.timer("work_seconds", Map.of(), 2, 3);
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(5)) {
            var writers = new ArrayList<Future<?>>();
            for (int i = 0; i < 4; i++) {
                writers.add(executor.submit(() -> {
                    start.await();
                    for (int n = 0; n < 10_000; n++) {
                        timer.record(3);
                    }
                    return null;
                }));
            }
            var reader = executor.submit(() -> {
                start.await();
                for (int i = 0; i < 500; i++) {
                    TimerSnapshot snapshot = timer.snapshot();
                    long count = snapshot.count();
                    assertEquals(3 * count, snapshot.totalNanos());
                    assertEquals(count == 0 ? 0 : 3, snapshot.maxNanos());
                    assertEquals(List.of(0L, count, count), snapshot.cumulativeBuckets());

                    var lines = registry.scrape().lines().toList();
                    String inf = lines.stream().filter(line -> line.contains("le=\"+Inf\""))
                            .findFirst().orElseThrow();
                    assertTrue(lines.contains("work_seconds_count " + inf.substring(inf.lastIndexOf(' ') + 1)));
                }
                return null;
            });
            start.countDown();
            reader.get();
            for (var writer : writers) {
                writer.get();
            }
        }
        assertEquals(new TimerSnapshot(40_000, 120_000, 3, List.of(0L, 40_000L, 40_000L)), timer.snapshot());
    }

    @Test
    void conflictingRegistrationsPublishOnlyTheWinningFamily() throws Exception {
        var events = new AtomicInteger();
        registry.onRegistration((id, type) -> events.incrementAndGet());
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            List<Future<Boolean>> results = new ArrayList<>();
            for (long bound : List.of(1L, 2L)) {
                results.add(executor.submit(() -> {
                    start.await();
                    try {
                        registry.timer("work_seconds", Map.of("bound", Long.toString(bound)), bound);
                        return true;
                    } catch (IllegalArgumentException conflict) {
                        return false;
                    }
                }));
            }
            start.countDown();
            assertNotEquals(results.getFirst().get(), results.getLast().get());
        }
        assertEquals(1, events.get());
        assertEquals(1, registry.scrape().lines().filter(line -> line.startsWith("work_seconds_count")).count());
    }

    @Test
    void closingDuringDispatchPreservesPendingNotification() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        Registration first = registry.onRegistration((id, type) -> {
            entered.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
            throw new IllegalStateException("listener failure");
        });
        Registration second = registry.onRegistration((id, type) -> calls.incrementAndGet());
        try (var executor = Executors.newFixedThreadPool(2)) {
            var registering = executor.submit(() -> registry.gauge("waiting", Map.of()));
            try {
                entered.await();
                var existing = executor.submit(() -> registry.gauge("waiting", Map.of()));
                assertNotNull(existing.get(3, TimeUnit.SECONDS));
                second.close();
                second.close();
            } finally {
                release.countDown();
            }
            registering.get();
        }
        first.close();
        registry.gauge("another", Map.of());
        assertEquals(1, calls.get());
    }
}
