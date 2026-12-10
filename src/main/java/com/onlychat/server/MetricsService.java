package com.onlychat.server;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicLong;

/**
 * MetricsService.java
 *
 * Live server numbers, served by GET /api/stats:
 *   active_connections  open WebSocket connections right now
 *   messages_per_sec    messages delivered in the last 10 seconds / 10
 *   avg_latency_ms      average (server received -> push finished), over all messages since start
 *   total_messages      messages delivered since the server started
 *
 * Thread safety:
 *   recordMessage() is called from WebSocket threads AND HTTP threads at the same time.
 *   - AtomicLong: a counter that many threads can add to without losing updates
 *     (a plain "count++" is read-add-write and two threads can overwrite each other).
 *   - ConcurrentLinkedDeque: a thread-safe queue of timestamps for the sliding window.
 *
 * Sliding window:
 *   Every delivered message adds "now" to the back of the queue. Timestamps older than
 *   10 s are dropped from the front (oldest are always at the front, because time only
 *   moves forward). Whatever is left = messages in the last 10 s.
 */
public class MetricsService {

    private static final long WINDOW_MS = 10_000;

    private final ConnectionRegistry registry;

    private final AtomicLong totalMessages  = new AtomicLong();
    private final AtomicLong totalLatencyMs = new AtomicLong();
    private final ConcurrentLinkedDeque<Long> recentTimestamps = new ConcurrentLinkedDeque<>();

    public MetricsService(ConnectionRegistry registry) {
        this.registry = registry;
    }

    /** Called once per delivered message. latencyMs = server receive -> push done. */
    public void recordMessage(long latencyMs) {
        totalMessages.incrementAndGet();
        totalLatencyMs.addAndGet(latencyMs);

        long now = System.currentTimeMillis();
        recentTimestamps.addLast(now);
        dropOlderThanWindow(now);   // also prune here so the queue can't grow forever
    }

    /** A fresh copy of the current numbers, ready to be turned into JSON. */
    public Map<String, Object> snapshot() {
        dropOlderThanWindow(System.currentTimeMillis());

        long total   = totalMessages.get();
        long latency = totalLatencyMs.get();
        // Note: total and latency are read one after the other, so under load they can be
        // off by a single in-flight message. Fine for a live dashboard number.
        double avgLatency = (total == 0) ? 0.0 : (double) latency / total;

        Map<String, Object> stats = new LinkedHashMap<>();   // keeps key order in the JSON
        stats.put("active_connections", registry.activeConnections());
        stats.put("messages_per_sec", recentTimestamps.size() / (WINDOW_MS / 1000.0));
        stats.put("avg_latency_ms", avgLatency);
        stats.put("total_messages", total);
        return stats;
    }

    /** Remove timestamps from the front of the queue that fell out of the 10 s window. */
    private void dropOlderThanWindow(long now) {
        long cutoff = now - WINDOW_MS;
        Long oldest;
        while ((oldest = recentTimestamps.peekFirst()) != null && oldest < cutoff) {
            recentTimestamps.pollFirst();
        }
    }
}
