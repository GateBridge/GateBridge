package hexacloud.core.utils.network;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

public class RateLimiterTest {

    @Test
    public void testAllowsUpToLimitWithinWindow() {
        RateLimiter limiter = new RateLimiter(3, 60);
        assertTrue(limiter.allowRequest("client-a"));
        assertTrue(limiter.allowRequest("client-a"));
        assertTrue(limiter.allowRequest("client-a"));
        assertFalse(limiter.allowRequest("client-a"));
        assertTrue(limiter.allowRequest("client-b"));
    }

    @Test
    public void testIdleClientsAreEvictedAndMemoryStaysBounded() throws Exception {
        RateLimiter limiter = new RateLimiter(5, 1);
        int clients = 500;
        for (int i = 0; i < clients; i++) {
            assertTrue(limiter.allowRequest("client-" + i));
        }
        assertTrue(limiter.trackedClients() <= clients);

        Thread.sleep(1100);
        limiter.allowRequest("fresh-client");
        assertTrue(limiter.trackedClients() <= 1024,
                "idle clients should be evicted, tracked=" + limiter.trackedClients());
    }

    @Test
    public void testConcurrentRequestsRespectLimit() throws Exception {
        RateLimiter limiter = new RateLimiter(50, 60);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        AtomicInteger allowed = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        try {
            for (int i = 0; i < 200; i++) {
                pool.submit(() -> {
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    if (limiter.allowRequest("shared-client")) {
                        allowed.incrementAndGet();
                    }
                });
            }
            start.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
            assertEquals(50, allowed.get());
        } finally {
            pool.shutdownNow();
        }
    }
}
