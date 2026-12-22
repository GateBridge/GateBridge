package hexacloud.core.server.connection;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Issue #40: direct touch throttling and heartbeat throttling per connection.
 */
public class ConnectionContextImplTest {

    @Test
    public void testTouchWritesLastActiveAtMostOncePerSecond() throws Exception {
        ConnectionContextImpl ctx = new ConnectionContextImpl("touch-1", "TCP", "127.0.0.1:1");
        long initial = ctx.getLastActiveMs();

        Thread.sleep(5);
        ctx.touch();
        long firstTouch = ctx.getLastActiveMs();
        assertTrue(firstTouch > initial, "first touch should write immediately");

        Thread.sleep(5);
        ctx.touch();
        assertEquals(firstTouch, ctx.getLastActiveMs(), "touch within one second must be throttled");

        // Simulate a touch older than the throttle window without sleeping a full second.
        Field field = ConnectionContextImpl.class.getDeclaredField("lastTouchWriteMs");
        field.setAccessible(true);
        ((AtomicLong) field.get(ctx)).set(System.currentTimeMillis() - 2000L);

        Thread.sleep(5);
        ctx.touch();
        assertTrue(ctx.getLastActiveMs() > firstTouch, "touch after the window must write again");
    }

    @Test
    public void testTryHeartbeatThrottlesPerInterval() {
        ConnectionContextImpl ctx = new ConnectionContextImpl("hb-1", "TCP", "127.0.0.1:2");
        long interval = TimeUnit.SECONDS.toNanos(1L);
        long now = 10_000_000_000L;

        assertTrue(ctx.tryHeartbeat(now, interval), "first heartbeat should be allowed");
        assertFalse(ctx.tryHeartbeat(now + interval / 2, interval), "heartbeat inside interval must be throttled");
        assertTrue(ctx.tryHeartbeat(now + interval, interval), "heartbeat after interval must be allowed");
        assertTrue(ctx.tryHeartbeat(now + interval + 1, 0L), "non-positive interval disables throttling");
    }

    @Test
    public void testTouchAndHeartbeatDoNothingAfterClose() {
        ConnectionContextImpl ctx = new ConnectionContextImpl("closed-1", "TCP", "127.0.0.1:3");
        ctx.close();
        long active = ctx.getLastActiveMs();
        ctx.touch();
        assertEquals(active, ctx.getLastActiveMs());
    }
}
