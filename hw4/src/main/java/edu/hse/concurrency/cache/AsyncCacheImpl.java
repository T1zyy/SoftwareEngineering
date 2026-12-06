package edu.hse.concurrency.cache;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;

import static java.util.concurrent.TimeUnit.NANOSECONDS;

public class AsyncCacheImpl<K, V> implements AsyncCache<K, V> {
    private record Entry<V>(V value, long publishedAt) {}

    private final CacheLoader<K, V> loader;
    private final LongSupplier nanoTime;
    private final long freshTtl;
    private final long maxAge;
    private final long loadTimeout;
    private final ThreadPoolExecutor workers;
    private final ScheduledThreadPoolExecutor timer;

    private final Object lock = new Object();
    private final Map<K, Entry<V>> entries = new HashMap<>();
    private final Map<K, Attempt> attempts = new HashMap<>();
    private boolean closed;

    public AsyncCacheImpl(CacheConfig config, CacheLoader<K, V> loader) {
        this(config, loader, System::nanoTime);
    }

    public AsyncCacheImpl(CacheConfig config, CacheLoader<K, V> loader, LongSupplier nanoTime) {
        Objects.requireNonNull(config);
        this.loader = Objects.requireNonNull(loader);
        this.nanoTime = Objects.requireNonNull(nanoTime);
        freshTtl = config.freshTtl().toNanos();
        maxAge = freshTtl + config.staleTtl().toNanos();
        loadTimeout = config.loadTimeout().toNanos();
        workers = new ThreadPoolExecutor(config.workers(), config.workers(), 0, NANOSECONDS,
                new ArrayBlockingQueue<>(config.queueCapacity()), new ThreadPoolExecutor.AbortPolicy());
        timer = new ScheduledThreadPoolExecutor(1);
        timer.setRemoveOnCancelPolicy(true);
    }

    @Override
    public CompletableFuture<V> get(K key) {
        Objects.requireNonNull(key);
        synchronized (lock) {
            if (closed) {
                return CompletableFuture.failedFuture(new IllegalStateException("Cache is closed"));
            }
            Entry<V> entry = entries.get(key);
            long age = entry == null ? Long.MAX_VALUE : nanoTime.getAsLong() - entry.publishedAt();
            if (age < freshTtl) {
                return CompletableFuture.completedFuture(entry.value());
            }
            Attempt attempt = attempts.get(key);
            if (attempt != null && !attempt.started && attempt.expired()) {
                attempt.timeout();
                attempt = null;
            }
            if (attempt == null) {
                attempt = new Attempt(key);
                attempts.put(key, attempt);
                try {
                    workers.execute(attempt);
                    attempt.alarm = timer.schedule(attempt::timeout,
                            attempt.deadline - System.nanoTime(), NANOSECONDS);
                } catch (RejectedExecutionException full) {
                    attempts.remove(key);
                    if (age >= maxAge) {
                        return CompletableFuture.failedFuture(full);
                    }
                }
            }
            if (age < maxAge) {
                return CompletableFuture.completedFuture(entry.value());
            }
            if (attempt.expired()) {
                return CompletableFuture.failedFuture(new TimeoutException());
            }
            var waiter = new CompletableFuture<V>();
            attempt.waiters.add(waiter);
            return waiter;
        }
    }

    private final class Attempt implements Runnable {
        final K key;
        final long deadline = System.nanoTime() + loadTimeout;
        final List<CompletableFuture<V>> waiters = new ArrayList<>();
        ScheduledFuture<?> alarm;
        boolean started;

        Attempt(K key) {
            this.key = key;
        }

        boolean expired() {
            return System.nanoTime() - deadline >= 0;
        }

        @Override
        public void run() {
            synchronized (lock) {
                if (attempts.get(key) != this) {
                    return;
                }
                if (expired()) {
                    timeout();
                    return;
                }
                started = true;
            }
            try {
                loader.load(key, AsyncCacheImpl.this).whenComplete(this::finish);
            } catch (Throwable error) {
                finish(null, error);
            }
        }

        void timeout() {
            synchronized (lock) {
                if (attempts.get(key) != this) {
                    return;
                }
                if (!started) {
                    workers.remove(this);
                    attempts.remove(key);
                    alarm.cancel(false);
                }
                deliver(null, new TimeoutException());
            }
        }

        void finish(V value, Throwable error) {
            synchronized (lock) {
                if (!attempts.remove(key, this)) {
                    return;
                }
                alarm.cancel(false);
                if (expired()) {
                    error = new TimeoutException();
                } else if (error == null && value == null) {
                    error = new NullPointerException("Loader returned null");
                } else if (error == null) {
                    entries.put(key, new Entry<>(value, nanoTime.getAsLong()));
                }
                while (error instanceof CompletionException && error.getCause() != null) {
                    error = error.getCause();
                }
                deliver(value, error);
            }
        }

        void deliver(V value, Throwable error) {
            // A caller's continuation can block. Keep it off the timer and the cache lock.
            for (var waiter : waiters) {
                Thread.startVirtualThread(() -> {
                    if (error == null) {
                        waiter.complete(value);
                    } else {
                        waiter.completeExceptionally(error);
                    }
                });
            }
            waiters.clear();
        }
    }

    @Override
    public void close() {
        var pending = new ArrayList<CompletableFuture<V>>();
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            for (Attempt attempt : attempts.values()) {
                pending.addAll(attempt.waiters);
                attempt.waiters.clear();
                attempt.alarm.cancel(false);
            }
            attempts.clear();
            entries.clear();
        }
        workers.shutdownNow();
        timer.shutdownNow();
        for (var waiter : pending) {
            waiter.completeExceptionally(new IllegalStateException("Cache is closed"));
        }
    }
}
