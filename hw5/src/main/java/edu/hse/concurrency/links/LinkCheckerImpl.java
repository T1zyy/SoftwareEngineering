package edu.hse.concurrency.links;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.StructuredTaskScope;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

public class LinkCheckerImpl implements LinkChecker {
    private final PageFetcher fetcher;
    private final ThreadFactory threadFactory;

    public LinkCheckerImpl(PageFetcher fetcher) {
        this(fetcher, Thread.ofVirtual().factory());
    }

    public LinkCheckerImpl(PageFetcher fetcher, ThreadFactory threadFactory) {
        this.fetcher = Objects.requireNonNull(fetcher);
        this.threadFactory = Objects.requireNonNull(threadFactory);
    }

    @Override
    public CheckReport check(CheckRequest request) throws InterruptedException {
        Objects.requireNonNull(request);
        long deadline = System.nanoTime() + request.timeout().toNanos();
        checkInterrupted();
        CheckReport report = ScopedValue.where(CheckContext.CHECK_ID, request.checkId())
                .call(() -> new Traversal(request, deadline).run());
        checkInterrupted();
        return report;
    }

    private static void checkInterrupted() throws InterruptedException {
        if (Thread.interrupted()) {
            throw new InterruptedException();
        }
    }

    private final class Traversal {
        private final CheckRequest request;
        private final long deadline;
        private final Semaphore total;
        private final Map<String, Semaphore> hosts = new HashMap<>();
        private final Set<URI> seen = ConcurrentHashMap.newKeySet();
        private final Map<URI, LinkResult> results = new ConcurrentHashMap<>();

        Traversal(CheckRequest request, long deadline) {
            this.request = request;
            this.deadline = deadline;
            total = new Semaphore(request.maxConcurrentRequests());
        }

        CheckReport run() throws InterruptedException {
            Collection<URI> level = request.startUris();
            seen.addAll(level);
            for (int depth = 0; !level.isEmpty(); depth++) {
                checkInterrupted();
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    return new CheckReport(true, results);
                }
                Set<URI> next = ConcurrentHashMap.newKeySet();
                int currentDepth = depth;
                var finishedInTime = new AtomicInteger();
                try (var scope = StructuredTaskScope.open(StructuredTaskScope.Joiner.awaitAllSuccessfulOrThrow(),
                        config -> config.withThreadFactory(threadFactory).withTimeout(Duration.ofNanos(remaining)))) {
                    for (URI uri : level) {
                        checkInterrupted();
                        if (scope.isCancelled() || deadline - System.nanoTime() <= 0) {
                            break;
                        }
                        Semaphore host = hosts.computeIfAbsent(uri.getHost(),
                                ignored -> new Semaphore(request.maxRequestsPerHost()));
                        scope.fork(() -> {
                            visit(uri, currentDepth, host, next);
                            if (deadline - System.nanoTime() > 0) {
                                finishedInTime.incrementAndGet();
                            }
                            return null;
                        });
                    }
                    scope.join();
                } catch (StructuredTaskScope.TimeoutException timeout) {
                    // The owner may wake after the deadline even if every page finished in time.
                }
                if (finishedInTime.get() < level.size()) {
                    return new CheckReport(true, results);
                }
                level = next;
            }
            return new CheckReport(false, results);
        }

        private void visit(URI uri, int depth, Semaphore host, Set<URI> next) throws InterruptedException {
            Page page;
            host.acquire();
            try {
                total.acquire();
                try {
                    if (deadline - System.nanoTime() <= 0) {
                        return;
                    }
                    page = fetcher.fetch(uri);
                    if (deadline - System.nanoTime() <= 0) {
                        return;
                    }
                    int code = page.statusCode();
                    boolean ok = code >= 200 && code < 300;
                    results.put(uri, new LinkResult(depth, ok ? LinkResult.Status.OK : LinkResult.Status.HTTP_ERROR, code));
                    if (!ok || depth == request.maxDepth()) {
                        return;
                    }
                } catch (IOException error) {
                    if (deadline - System.nanoTime() > 0) {
                        results.put(uri, new LinkResult(depth, LinkResult.Status.IO_ERROR, null));
                    }
                    return;
                } finally {
                    total.release();
                }
            } finally {
                host.release();
            }
            for (URI link : page.links()) {
                checkInterrupted();
                if (deadline - System.nanoTime() <= 0) {
                    return;
                }
                PageUris.follow(uri, link).filter(seen::add).ifPresent(next::add);
            }
        }
    }
}
