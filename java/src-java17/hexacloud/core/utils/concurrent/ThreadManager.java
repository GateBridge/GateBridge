package hexacloud.core.utils.concurrent;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public class ThreadManager {

    /**
     * Returns an {@link ExecutorService} backed by a bounded pool of platform threads.
     * <p>JDK 17 does not have virtual threads (JEP 444, preview since JDK 19, final
     * in JDK 21). This fallback deliberately avoids {@link Executors#newCachedThreadPool()},
     * which would create an unbounded number of native threads and can exhaust native
     * thread resources when thousands of benchmark clients are submitted.</p>
     *
     * <p>The pool size is derived from the available processors so it scales with the
     * host without risking native thread exhaustion. Extra submitted tasks are queued
     * in an unbounded {@link LinkedBlockingQueue} rather than spawning new threads.</p>
     */
    public static ExecutorService newVirtualThreadPool() {
        int available = Runtime.getRuntime().availableProcessors();
        int poolSize = Math.max(4, Math.min(256, available * 2));
        ThreadFactory factory = virtualThreadFactory("gatebridge-virtual-fallback");
        return new ThreadPoolExecutor(
                poolSize,
                poolSize,
                60L,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                factory,
                new ThreadPoolExecutor.CallerRunsPolicy());
    }

    public static Thread startVirtual(Runnable task) {
        Thread t = new Thread(task);
        t.setDaemon(true);
        t.start();
        return t;
    }

    public static Thread startVirtual(String name, Runnable task) {
        Thread t = new Thread(task);
        t.setName(name);
        t.setDaemon(true);
        t.start();
        return t;
    }

    public static ThreadFactory virtualThreadFactory(String namePrefix) {
        return new ThreadFactory() {
            private int counter = 0;

            @Override
            public synchronized Thread newThread(Runnable r) {
                Thread t = new Thread(r);
                t.setName(namePrefix + "-" + counter++);
                t.setDaemon(true);
                return t;
            }
        };
    }

    public static ScheduledExecutorService newScheduledThreadPool(int corePoolSize, String namePrefix) {
        return Executors.newScheduledThreadPool(corePoolSize, virtualThreadFactory(namePrefix));
    }

    public static void spinWait() {
        try {
            Thread.sleep(1);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
