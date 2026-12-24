package hexacloud.core.utils.network;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Per-client sliding-window rate limiter.
 *
 * <p>Memory is bounded: idle client windows are evicted after one window elapses and
 * the tracking map is capped at {@code gatebridge.rate.limit.max.clients} entries
 * (default 10,000). Each active client uses a preallocated {@code long[]} ring buffer,
 * so the hot path performs no boxing, no queue allocation and no lock creation.</p>
 */
public class RateLimiter {

    private static final int MAX_TRACKED_CLIENTS = Math.max(64,
            Integer.getInteger("gatebridge.rate.limit.max.clients", 10_000));

    private static final int CLEANUP_INTERVAL_MASK = 1023;

    private volatile int maxRequests;

    private volatile long windowSizeMs;

    private final ConcurrentHashMap<String, ClientWindow> clientRequestWindows = new ConcurrentHashMap<>();

    private final AtomicInteger callsSinceCleanup = new AtomicInteger();

    public RateLimiter(int maxRequests, int durationSeconds) {
        this.maxRequests = maxRequests;
        this.windowSizeMs = durationSeconds * 1000L;
    }

    public void updateLimits(int maxRequests, int durationSeconds) {
        this.maxRequests = maxRequests;
        this.windowSizeMs = durationSeconds * 1000L;
    }

    public boolean allowRequest(String clientId) {
        int maxReq = maxRequests;
        long windowSize = windowSizeMs;

        if (maxReq <= 0 || windowSize <= 0) {
            return true;
        }

        String key = clientId != null ? clientId : "unknown";
        long now = System.currentTimeMillis();
        ClientWindow window = clientRequestWindows.get(key);
        if (window == null) {
            window = clientRequestWindows.computeIfAbsent(key, ignored -> new ClientWindow());
        }
        boolean allowed = window.tryAcquire(now, maxReq, windowSize);

        if ((callsSinceCleanup.incrementAndGet() & CLEANUP_INTERVAL_MASK) == 0
                || clientRequestWindows.size() > MAX_TRACKED_CLIENTS) {
            evictIdle(now, windowSize);
        }
        return allowed;
    }

    /**
     * Visible for tests: number of tracked client windows.
     */
    int trackedClients() {
        return clientRequestWindows.size();
    }

    private void evictIdle(long now, long windowSize) {
        clientRequestWindows.entrySet().removeIf(entry -> now - entry.getValue().lastSeenMs() > windowSize);
        int excess = clientRequestWindows.size() - MAX_TRACKED_CLIENTS;
        if (excess <= 0) {
            return;
        }
        Iterator<Map.Entry<String, ClientWindow>> iterator = clientRequestWindows.entrySet().iterator();
        while (iterator.hasNext() && excess > 0) {
            iterator.next();
            iterator.remove();
            excess--;
        }
    }

    private static final class ClientWindow {
        private long[] timestamps;

        private int head;

        private int size;

        private volatile long lastSeenMs;

        synchronized boolean tryAcquire(long now, int maxReq, long windowSizeMs) {
            lastSeenMs = now;
            if (timestamps == null || timestamps.length < maxReq) {
                long[] grown = new long[Math.max(maxReq, 1)];
                if (timestamps != null) {
                    int length = timestamps.length;
                    for (int i = 0; i < size; i++) {
                        grown[i] = timestamps[(head + i) % length];
                    }
                }
                timestamps = grown;
                head = 0;
            }

            while (size > 0 && now - timestamps[head] > windowSizeMs) {
                head = (head + 1) % timestamps.length;
                size--;
            }

            if (size < maxReq) {
                timestamps[(head + size) % timestamps.length] = now;
                size++;
                return true;
            }
            return false;
        }

        long lastSeenMs() {
            return lastSeenMs;
        }
    }
}
