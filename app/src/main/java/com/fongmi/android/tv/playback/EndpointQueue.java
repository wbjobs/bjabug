package com.fongmi.android.tv.playback;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Per-address FIFO dispatcher for webhook deliveries. Each endpoint (keyed by {@code config.id}) gets
 * its own single-thread executor, so deliveries for one address run strictly in submission order.
 * Because all submissions originate on the main thread, this guarantees that an already-scheduled
 * stale progress is delivered before a later finalize batch, instead of racing it across a shared pool.
 */
class EndpointQueue {

    private final Map<String, ExecutorService> executors = new ConcurrentHashMap<>();
    private final AtomicInteger threadId = new AtomicInteger();

    void submit(String key, Runnable task) {
        executors.computeIfAbsent(key, k -> Executors.newSingleThreadExecutor(factory())).execute(task);
    }

    void shutdown() {
        for (ExecutorService executor : executors.values()) executor.shutdownNow();
        executors.clear();
    }

    private ThreadFactory factory() {
        return runnable -> {
            Thread thread = new Thread(runnable, "webhook-" + threadId.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }
}
