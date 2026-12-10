package hexacloud.core.event;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

@ExtendWith(MockitoExtension.class)
public class EventBusManagerTest {

    private EventBusManager eventBus;

    @BeforeEach
    public void setUp() {
        eventBus = new EventBusManager();
    }

    @Test
    public void testSubAndDispatchSingleListener() {
        AtomicInteger counter = new AtomicInteger(0);
        eventBus.sub(TestEvent.class, event -> counter.incrementAndGet());

        eventBus.dispatch(new TestEvent("hello"));

        assertEquals(1, counter.get());
    }

    @Test
    public void testMultipleListenersForSameEventType() {
        List<String> received = new ArrayList<>();
        eventBus.sub(TestEvent.class, event -> received.add("listener1:" + event.value()));
        eventBus.sub(TestEvent.class, event -> received.add("listener2:" + event.value()));

        eventBus.dispatch(new TestEvent("test"));

        assertEquals(2, received.size());
        assertTrue(received.contains("listener1:test"));
        assertTrue(received.contains("listener2:test"));
    }

    @Test
    public void testNoListenersDoesNotThrow() {
        assertDoesNotThrow(() -> eventBus.dispatch(new TestEvent("no-listeners")));
    }

    @Test
    public void testInterceptorIsInvoked() {
        AtomicInteger interceptorCalls = new AtomicInteger(0);
        eventBus.addInterceptor(event -> interceptorCalls.incrementAndGet());
        eventBus.sub(TestEvent.class, event -> { });

        eventBus.dispatch(new TestEvent("intercepted"));

        assertEquals(1, interceptorCalls.get());
    }

    @Test
    public void testInterceptorExceptionDoesNotPreventDispatch() throws Exception {
        AtomicInteger listenerCalls = new AtomicInteger(0);
        eventBus.addInterceptor(event -> {
            throw new RuntimeException("interceptor failure");
        });
        eventBus.sub(TestEvent.class, event -> listenerCalls.incrementAndGet());

        assertDoesNotThrow(() -> eventBus.dispatch(new TestEvent("safe")));

        assertEquals(1, listenerCalls.get());
    }

    @Test
    public void testConcurrentSubAndDispatch() throws InterruptedException {
        int threadCount = 8;
        int iterations = 500;
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch latch = new CountDownLatch(threadCount);
        AtomicInteger totalDispatched = new AtomicInteger(0);

        eventBus.sub(ConcurrentTestEvent.class, event -> totalDispatched.incrementAndGet());

        for (int i = 0; i < threadCount; i++) {
            executor.submit(() -> {
                try {
                    for (int j = 0; j < iterations; j++) {
                        eventBus.sub(ConcurrentTestEvent.class, event -> totalDispatched.incrementAndGet());
                        eventBus.dispatch(new ConcurrentTestEvent());
                    }
                } finally {
                    latch.countDown();
                }
            });
        }

        assertTrue(latch.await(10, TimeUnit.SECONDS), "Threads did not complete in time");
        executor.shutdown();
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));

        assertTrue(totalDispatched.get() > 0, "No events were dispatched under concurrency");
    }

    private static class TestEvent implements Event {
        private final String value;

        TestEvent(String value) {
            this.value = value;
        }

        String value() {
            return value;
        }
    }

    private static class ConcurrentTestEvent implements Event {
    }
}
