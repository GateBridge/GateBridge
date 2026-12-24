# Concurrency & ThreadManager API

`ThreadManager` (`java/src/hexacloud/core/utils/concurrent/ThreadManager.java`) is the
small concurrency utility used by GateBridge. On Java 21 it maps directly to virtual
threads (Project Loom); the Java 17 overlay
(`java/src-java17/hexacloud/core/utils/concurrent/ThreadManager.java`) provides a
bounded platform-thread pool fallback because virtual threads do not exist on JDK 17.

## Java 21 (default build)

- `newVirtualThreadPool()` → `Executors.newVirtualThreadPerTaskExecutor()`
- `startVirtual(task)` / `startVirtual(name, task)` → `Thread.ofVirtual().start(...)`
- `virtualThreadFactory(prefix)` → named virtual thread factory
- `newScheduledThreadPool(corePoolSize, prefix)` → `ScheduledExecutorService` whose
  tasks run on virtual threads (a sleeping task does not pin a platform thread)
- `spinWait()` → `Thread.onSpinWait()`

## Java 17 overlay

`newVirtualThreadPool()` returns a bounded `ThreadPoolExecutor` with
`max(4, min(256, availableProcessors * 2))` daemon platform threads, an unbounded
queue and `CallerRunsPolicy`. `startVirtual(...)` creates daemon platform threads.
Scheduled pools use platform daemon threads. The overlay exists so the library can be
embedded on JDK 17 without virtual-thread APIs; it does not have Loom's scalability.

## Thread footprint is not a fixed number

GateBridge does **not** guarantee a fixed number of OS threads. The actual thread
count depends on:

- JVM/G1GC threads
- Undertow IO threads and worker threads (configured from
  `Runtime.availableProcessors()`, CPU sets and `PerformanceProfile`)
- enabled transports (HTTP, WebSocket, Telnet, TCP proxy)
- the ping scheduler (`ThreadPingScheduler` uses
  `ThreadManager.newScheduledThreadPool(1, "ping-scheduler-")`)
- virtual-thread carrier pool(s) on Java 21, and the bounded pool on Java 17

Use `jcmd <pid> Thread.print`, `ps -L` or `/proc/<pid>/status` for the real count in a
given deployment. Older documentation claiming "exactly 9 OS threads" was stale and
has been removed.

## Usage example

```java
import hexacloud.core.utils.concurrent.ThreadManager;

ThreadManager.startVirtual("MyWorker", () -> System.out.println("running"));

var scheduler = ThreadManager.newScheduledThreadPool(1, "PingTask");
scheduler.scheduleAtFixedRate(() -> System.out.println("checking..."), 0, 5, TimeUnit.SECONDS);

var executor = ThreadManager.newVirtualThreadPool();
executor.submit(() -> performBlockingIo());
```

On Java 21, closing the executor/scheduler shuts down its virtual tasks; on Java 17 the
overlay's platform threads are daemon threads.
