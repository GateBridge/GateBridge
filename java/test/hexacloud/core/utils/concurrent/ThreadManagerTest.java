package hexacloud.core.utils.concurrent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public class ThreadManagerTest {

    @Test
    public void testNewVirtualThreadPoolReturnsExecutor() throws InterruptedException {
        ExecutorService pool = ThreadManager.newVirtualThreadPool();
        assertNotNull(pool);

        AtomicInteger executed = new AtomicInteger(0);
        pool.execute(() -> executed.incrementAndGet());
        pool.shutdown();
        assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS), "Pool did not terminate");
        assertTrue(executed.get() == 1, "Virtual thread pool did not execute task");
    }

    @Test
    public void testNewVirtualThreadPoolHandlesManyTasksWithoutUnboundedThreads() throws InterruptedException {
        ExecutorService pool = ThreadManager.newVirtualThreadPool();
        try {
            int taskCount = 2000;
            AtomicLong completed = new AtomicLong(0);
            CountDownLatch latch = new CountDownLatch(taskCount);

            for (int i = 0; i < taskCount; i++) {
                pool.execute(() -> {
                    try {
                        // Simulate a brief blocking benchmark-client task.
                        Thread.sleep(10);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        completed.incrementAndGet();
                        latch.countDown();
                    }
                });
            }

            assertTrue(latch.await(30, TimeUnit.SECONDS), "Not all tasks completed in time");
            assertEquals(taskCount, completed.get(), "Not all submitted tasks were executed");
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS), "Pool did not terminate after shutdownNow");
        }
    }

    @Test
    public void testNewVirtualThreadPoolShutdownNowTerminates() throws InterruptedException {
        ExecutorService pool = ThreadManager.newVirtualThreadPool();
        pool.shutdownNow();
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS), "Pool did not terminate after shutdownNow");
        assertTrue(pool.isTerminated(), "Pool should be terminated");
    }

    @Test
    public void testStartVirtualReturnsRunningThread() throws InterruptedException {
        AtomicBoolean ran = new AtomicBoolean(false);
        Thread thread = ThreadManager.startVirtual("test-virtual-thread", () -> {
            ran.set(true);
        });

        assertNotNull(thread);
        thread.join(5000);
        assertTrue(ran.get(), "Virtual thread did not run");
    }

    @Test
    public void testNewScheduledThreadPoolSchedulesTask() throws InterruptedException {
        ScheduledExecutorService scheduler = ThreadManager.newScheduledThreadPool(2, "test-scheduler-");
        try {
            AtomicBoolean executed = new AtomicBoolean(false);
            scheduler.schedule(() -> executed.set(true), 100, TimeUnit.MILLISECONDS);

            Thread.sleep(300);
            assertTrue(executed.get(), "Scheduled task did not execute");
        } finally {
            scheduler.shutdownNow();
            assertTrue(scheduler.awaitTermination(5, TimeUnit.SECONDS), "Scheduler did not terminate");
        }
    }

    @Test
    public void testSpinWaitDoesNotThrow() {
        assertDoesNotThrow(ThreadManager::spinWait);
    }
}
